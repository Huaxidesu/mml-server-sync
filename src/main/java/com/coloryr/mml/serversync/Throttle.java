package com.coloryr.mml.serversync;

import java.io.IOException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 下载并发闸门与限流退避。
 *
 * 发布站对短时间内的并发请求会返回 HTTP 429。仅让单个文件改走回落地址既压不住总量，
 * 又会把镜像误判成内容有问题，所以这里做三件事：
 *
 * 1. 用一道闸门统一约束同时在跑的下载，初始上限等于配置的并发数；
 * 2. 收到 429 时把上限减半（不低于 1），并让所有线程按指数间隔等待，
 *    间隔为 1 / 2 / 4 / 8 / 16 / 30 秒并带随机抖动，避免同一刻一起再涌上去；
 * 3. 连续若干个请求没有再被限流后，上限逐个加一回，而不是一次性跳回初始值。
 *
 * 429 表示「请求太快」，不代表地址上的内容有问题，因此本类不参与镜像失效判定。
 */
final class Throttle {
    /** 退避间隔序列，单位毫秒；超出序列长度时取最后一个值 */
    private static final long[] BACKOFF_STEPS = {1000L, 2000L, 4000L, 8000L, 16000L, 30000L};
    /** 每次限流后最多减半到这个下限，保证下载仍能推进 */
    private static final int MIN_LIMIT = 1;
    /** 连续这么多次成功请求没有再次被限流，就把上限加回一档 */
    private static final int RECOVER_AFTER_SUCCESSES = 24;
    /** 退避等待期间检查取消状态的间隔 */
    private static final long WAIT_SLICE_MS = 200L;

    /** 初始上限，即配置的并发数 */
    private final int initialLimit;
    /** 日志开关：安静模式下只统计不打印 */
    private final boolean quiet;

    private final Object lock = new Object();
    /** 正在下载的线程数，受 {@link #lock} 保护 */
    private int active;
    /** 当前允许的并发上限，受 {@link #lock} 保护 */
    private int limit;
    /** 当前处在第几档退避：0 表示没有限流，受 {@link #lock} 保护 */
    private int backoffStep;
    /** 这一档退避的截止时刻，单位纳秒；0 表示无需等待，受 {@link #lock} 保护 */
    private long backoffUntil;
    /** 距上次降档之后累计的成功请求数，受 {@link #lock} 保护 */
    private int successStreak;

    /** 本轮共被限流多少次，收尾汇总用 */
    private final AtomicInteger throttleCount = new AtomicInteger();
    /** 本轮因限流降过几次档，收尾汇总用 */
    private final AtomicInteger throttleDrops = new AtomicInteger();

    Throttle(int permits, boolean quiet) {
        this.initialLimit = Math.max(1, permits);
        this.limit = this.initialLimit;
        this.quiet = quiet;
    }

    /** 本轮被限流的次数 */
    int throttleCount() {
        return throttleCount.get();
    }

    /** 本轮因限流降档的次数 */
    int throttleDrops() {
        return throttleDrops.get();
    }

    /** 初始并发数，即配置的线程数 */
    int initialLimit() {
        return initialLimit;
    }

    /** 当前允许的并发数，收尾汇总用 */
    int currentLimit() {
        synchronized (lock) {
            return limit;
        }
    }

    /**
     * 取一个下载许可；被限流进入退避时，这里会先等到退避结束。
     *
     * 等待期间定期检查取消状态，玩家取消更新时不会卡在退避里。
     */
    void acquire() throws IOException {
        while (true) {
            long waitMs;
            synchronized (lock) {
                long now = System.nanoTime();
                if (backoffUntil != 0L && now < backoffUntil) {
                    waitMs = Math.min(WAIT_SLICE_MS, (backoffUntil - now) / 1_000_000L + 1);
                } else if (active >= limit) {
                    waitMs = WAIT_SLICE_MS;
                } else {
                    active++;
                    return;
                }
            }
            Cancels.check();
            sleep(waitMs);
        }
    }

    /** 归还许可；与 {@link #acquire()} 成对出现，必须放在 finally 里 */
    void release() {
        synchronized (lock) {
            if (active > 0) {
                active--;
            }
        }
    }

    /**
     * 记一次限流：进入下一档退避并降低并发。
     *
     * 同一波里多个线程同时撞上 429 时只降一档，否则 16 个线程会一口气把档位推到最高。
     */
    void throttled() {
        throttleCount.incrementAndGet();
        int before;
        int after;
        long delay;
        int step;
        synchronized (lock) {
            successStreak = 0;
            if (System.nanoTime() < backoffUntil) {
                // 已经在退避里：不重复抬档，让现有等待继续生效
                return;
            }
            before = limit;
            step = Math.min(backoffStep + 1, BACKOFF_STEPS.length);
            backoffStep = step;
            long base = BACKOFF_STEPS[step - 1];
            long jitter = ThreadLocalRandom.current().nextLong(base / 4 + 1);
            delay = base + jitter;
            backoffUntil = System.nanoTime() + delay * 1_000_000L;
            limit = Math.max(MIN_LIMIT, limit / 2);
            after = limit;
        }
        if (after != before) {
            throttleDrops.incrementAndGet();
        }
        if (!quiet) {
            Log.info(Text.of(Msg.THROTTLE_SLOWDOWN, before, after, delay / 1000.0));
        }
    }

    /** 记一次成功：连续成功够多时把并发加回一档，退避档位同时回落 */
    void succeeded() {
        int before;
        int after;
        synchronized (lock) {
            if (backoffStep == 0) {
                return;
            }
            if (++successStreak < RECOVER_AFTER_SUCCESSES) {
                return;
            }
            successStreak = 0;
            before = limit;
            if (limit >= initialLimit) {
                backoffStep = 0;
                backoffUntil = 0L;
                return;
            }
            limit++;
            after = limit;
            if (backoffStep > 0) {
                backoffStep--;
            }
            if (after >= initialLimit) {
                backoffStep = 0;
                backoffUntil = 0L;
            }
        }
        if (!quiet) {
            Log.info(Text.of(Msg.THROTTLE_RECOVER, before, after));
        }
    }

    private static void sleep(long millis) throws IOException {
        try {
            Thread.sleep(Math.max(1L, millis));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(Text.of(Msg.DOWNLOAD_INTERRUPTED), e);
        }
    }
}
