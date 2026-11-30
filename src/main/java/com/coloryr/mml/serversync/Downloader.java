package com.coloryr.mml.serversync;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLConnection;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipException;

/** HTTP 下载、平台地址解析与哈希校验。 */
final class Downloader {
    /** 字节进度两条日志的最小间隔，单位纳秒 */
    private static final long REPORT_INTERVAL = 1_000_000_000L;
    /** 单个文件最多尝试次数：Connection reset 这类瞬时错误重试往往就好 */
    private static final int DOWNLOAD_ATTEMPTS = 3;
    /** 连接超时，清单与文件下载共用的默认值 */
    static final long CONNECT_TIMEOUT = 20000L;
    /** 单次读超时，文件下载用的默认值 */
    static final long READ_TIMEOUT = 120000L;

    private final String apiKey;
    private final boolean quiet;
    private final Map<String, String> resolved = new ConcurrentHashMap<>();
    /** 清单获取的连接超时；文件下载仍用 {@link #CONNECT_TIMEOUT} */
    private long manifestConnectMs = CONNECT_TIMEOUT;
    /** 清单获取的单次读超时；文件下载仍用 {@link #READ_TIMEOUT} */
    private long manifestReadMs = READ_TIMEOUT;
    /** 连续这么多个文件都取不到就放弃一个镜像 */
    private static final int MIRROR_MAX_CONSECUTIVE_FAILURES = 6;
    /** 资源镜像，按优先级排列；空表示不用镜像，直接用清单里的地址 */
    private volatile List<Mirrors.Mirror> mirrors = Collections.emptyList();
    /** 清单的发布目录基址（清单地址去掉最后一段），只给「只写新基址」的镜像用 */
    private volatile String publishBase = "";
    /** 本轮有多少个文件是镜像取不到、改用清单地址取到的 */
    private final AtomicInteger mirrorMisses = new AtomicInteger();
    /** 各镜像的连续失败次数；下标与 {@link #mirrors} 对应，值为负表示本轮已放弃 */
    private final Map<Integer, AtomicInteger> mirrorStreaks = new ConcurrentHashMap<>();

    Downloader(String apiKey, boolean quiet) {
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.quiet = quiet;
    }

    /**
     * 配置资源镜像。
     *
     * 镜像与清单里的发布目录结构一致，所以只有落在发布目录下的地址才能换成镜像地址；
     * 清单直接写别处的绝对地址时照旧用它自己。
     *
     * - `bases`: 镜像基址，按优先级排列；空列表表示不用镜像
     * - `manifestUrl`: 本轮清单地址，用来推出发布目录基址
     */
    void configureMirrors(List<Mirrors.Mirror> bases, String manifestUrl) {
        this.mirrors = bases == null || bases.isEmpty()
                ? Collections.<Mirrors.Mirror>emptyList()
                : Collections.unmodifiableList(new ArrayList<>(bases));
        this.publishBase = publishBaseOf(manifestUrl);
        this.mirrorStreaks.clear();
    }

    /** 本轮有多少个文件从清单地址取（镜像取不到） */
    int mirrorMisses() {
        return mirrorMisses.get();
    }

    /** 清单地址去掉最后一段得到的发布目录基址；不是 http(s) 地址时返回空串 */
    private static String publishBaseOf(String manifestUrl) {
        if (manifestUrl == null) {
            return "";
        }
        String value = manifestUrl.trim();
        if (!value.startsWith("http://") && !value.startsWith("https://")) {
            return "";
        }
        int cut = value.length();
        int query = value.indexOf('?');
        int fragment = value.indexOf('#');
        if (query >= 0) {
            cut = Math.min(cut, query);
        }
        if (fragment >= 0) {
            cut = Math.min(cut, fragment);
        }
        int slash = value.lastIndexOf('/', cut - 1);
        if (slash <= value.indexOf("//") + 1) {
            return "";
        }
        return value.substring(0, slash + 1);
    }

    /**
     * 这个地址可以按镜像基址换成哪几个候选，镜像在前、原地址在最后。
     *
     * 地址不在发布目录下（清单直接写了别处的绝对地址）时只返回原地址。
     */
    private List<Candidate> mirrorUrls(String url) {
        List<Candidate> out = new ArrayList<>();
        List<Mirrors.Mirror> list = mirrors;
        if (list.isEmpty()) {
            out.add(new Candidate(url, -1));
            return out;
        }
        List<String> seen = new ArrayList<>();
        for (int index = 0; index < list.size(); index++) {
            Mirrors.Mirror mirror = list.get(index);
            String from = mirror.from.isEmpty() ? publishBase : mirror.from;
            if (from.isEmpty() || !url.startsWith(from)) {
                continue;
            }
            String candidate = mirror.to + url.substring(from.length());
            if (candidate.equals(url) || seen.contains(candidate)) {
                continue;
            }
            seen.add(candidate);
            out.add(new Candidate(candidate, index));
        }
        out.add(new Candidate(url, -1));
        return out;
    }

    /** 这个镜像还能不能试：连续失败够多就本轮放弃，免得每个文件都白等一次连接 */
    private boolean mirrorAlive(int index) {
        AtomicInteger streak = mirrorStreaks.get(index);
        return streak == null || streak.get() >= 0;
    }

    /** 记一次镜像结果；连续失败到上限时打一行日志并放弃它 */
    private void recordMirror(int index, boolean ok) {
        if (index < 0) {
            return;
        }
        AtomicInteger streak = mirrorStreaks.get(index);
        if (streak == null) {
            mirrorStreaks.putIfAbsent(index, new AtomicInteger());
            streak = mirrorStreaks.get(index);
        }
        if (streak == null) {
            return;
        }
        if (ok) {
            streak.set(0);
            return;
        }
        int count = streak.incrementAndGet();
        if (count >= MIRROR_MAX_CONSECUTIVE_FAILURES && streak.getAndSet(-1) >= 0) {
            String url = mirrors.get(index).to;
            Log.info(Text.of(Msg.MIRROR_DISABLED, count, url));
        }
    }

    /** 一个候选地址；`mirrorIndex` 为 -1 表示就是清单里的原地址 */
    private static final class Candidate {
        final String url;
        final int mirrorIndex;

        Candidate(String url, int mirrorIndex) {
            this.url = url;
            this.mirrorIndex = mirrorIndex;
        }
    }

    String resolveFile(Manifest.FileEntry item) throws IOException {
        if (!item.url.isEmpty()) {
            return item.url;
        }
        if (item.custom) {
            throw new IOException(Text.of(Msg.CUSTOM_ENTRY_HAS_NO_DOWNLOAD_URL) + item.path);
        }
        if (item.fid.isEmpty()) {
            throw new IOException(Text.of(Msg.ENTRY_HAS_NEITHER_URL_NOR_FILEID) + item.path);
        }
        String cached = resolved.get(item.fid);
        if (cached != null) {
            return cached;
        }
        String url = isCurseForge(item.pid, item.fid)
                ? resolveCurseForge(item) : resolveModrinth(item.fid);
        if (url.isEmpty()) {
            throw new IOException(Text.of(Msg.CANNOT_RESOLVE_THE_DOWNLOAD_URL) + item.path);
        }
        resolved.put(item.fid, url);
        return url;
    }

    private static boolean isCurseForge(String pid, String fid) {
        String value = pid.isEmpty() ? fid : pid;
        if (value.isEmpty()) {
            return false;
        }
        try {
            Long.parseLong(value);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private String resolveCurseForge(Manifest.FileEntry item) throws IOException {
        if (!apiKey.isEmpty() && !item.pid.isEmpty() && !item.fid.isEmpty()) {
            try {
                String api = "https://api.curseforge.com/v1/mods/" + item.pid + "/files/" + item.fid;
                Map<String, Object> root = Json.map(Json.parse(
                        fetch(api, Collections.singletonMap("x-api-key", apiKey))));
                Map<String, Object> data = root == null ? null : Json.map(root.get("data"));
                String url = data == null ? "" : Json.string(data, "downloadUrl");
                if (!url.trim().isEmpty()) {
                    return url.trim();
                }
            } catch (IOException ignored) {
                // API 不可用时退回 CDN 规则
            }
        }
        long id;
        try {
            id = Long.parseLong(item.fid);
        } catch (NumberFormatException e) {
            throw new IOException(Text.of(Msg.CURSEFORGE_FILEID_IS_NOT_A_NUMBER) + item.fid);
        }
        String name = item.fileName();
        try {
            name = java.net.URLEncoder.encode(name, "UTF-8").replace("+", "%20");
        } catch (java.io.UnsupportedEncodingException ignored) {
        }
        return "https://edge.forgecdn.net/files/" + (id / 1000) + "/" + (id % 1000) + "/" + name;
    }

    private String resolveModrinth(String fid) throws IOException {
        String api = "https://api.modrinth.com/v2/version/" + encodeSegment(fid);
        Map<String, Object> root = Json.map(Json.parse(fetch(api)));
        List<Object> files = root == null ? null : Json.list(root.get("files"));
        if (files != null) {
            Map<String, Object> first = null;
            for (Object raw : files) {
                Map<String, Object> file = Json.map(raw);
                if (file == null) {
                    continue;
                }
                if (first == null) {
                    first = file;
                }
                if (Json.bool(file, "primary")) {
                    first = file;
                    break;
                }
            }
            if (first != null) {
                return Json.string(first, "url").trim();
            }
        }
        return "";
    }

    /**
     * 下载并校验；本地文件已匹配时直接跳过。返回是否真的下载了。
     *
     * 连接被重置、读超时这类瞬时错误会重试（最多 {@link #DOWNLOAD_ATTEMPTS} 次）；
     * 哈希不匹配说明内容不对，重试没有意义，直接失败。
     */
    boolean download(String url, Path target, String sha1, String sha256) throws IOException {
        if (url == null || url.trim().isEmpty()) {
            throw new IOException(Text.of(Msg.DOWNLOAD_URL_IS_EMPTY) + target);
        }
        if (Files.isRegularFile(target) && matches(target, sha1, sha256)) {
            if (!quiet) {
                Log.info("[skip] " + target);
            }
            return false;
        }
        Files.createDirectories(target.toAbsolutePath().normalize().getParent());
        Path temp = target.resolveSibling(target.getFileName() + ".part");
        // 镜像与清单地址一起交给本轮：镜像取不到就当场换下一个，不必再来一轮重试
        List<Candidate> candidates = mirrorUrls(url);
        IOException last = null;
        for (int attempt = 1; attempt <= DOWNLOAD_ATTEMPTS; attempt++) {
            try {
                return downloadOnce(candidates, target, temp, sha1, sha256);
            } catch (VerifyException e) {
                // 文件下完了但哈希不对（常见于传输中断、只收到半截）：换一次连接也没用
                throw e;
            } catch (IOException e) {
                last = e;
                if (attempt < DOWNLOAD_ATTEMPTS) {
                    if (!quiet) {
                        Log.info(Text.of(Msg.DOWNLOAD_RETRY, attempt, target.getFileName(),
                                describe(e)));
                    }
                    sleep(400L * attempt);
                }
            }
        }
        // 失败时保留 .part：下次从断点接着下
        throw last == null ? new IOException(Text.of(Msg.DOWNLOAD_FAILED)) : last;
    }

    /**
     * 下载一次；失败时由调用方决定是否重试。
     *
     * 候选地址按顺序试：镜像取不到（4xx、连不上、下完哈希不符）就换下一个，
     * 最后一个永远是清单里的地址，它失败才算真的失败。
     */
    private boolean downloadOnce(List<Candidate> candidates, Path target, Path temp,
                                String sha1, String sha256) throws IOException {
        IOException last = null;
        for (int position = 0; position < candidates.size(); position++) {
            Candidate candidate = candidates.get(position);
            if (candidate.mirrorIndex >= 0 && !mirrorAlive(candidate.mirrorIndex)) {
                continue;
            }
            boolean more = position + 1 < candidates.size();
            // 最后一个候选就是清单里的原地址；走到这里说明前面的镜像都没取到
            boolean manifestFallback = !more && candidates.size() > 1;
            try {
                boolean downloaded = downloadFrom(candidate.url, target, temp, sha1, sha256,
                        manifestFallback);
                if (candidate.mirrorIndex >= 0) {
                    recordMirror(candidate.mirrorIndex, true);
                }
                return downloaded;
            } catch (IOException e) {
                if (candidate.mirrorIndex >= 0) {
                    recordMirror(candidate.mirrorIndex, false);
                }
                if (!more) {
                    throw e;
                }
                last = e;
                if (!quiet) {
                    Log.info(Text.of(Msg.MIRROR_FAILED_FALLBACK, candidate.url, describe(e)));
                }
            }
        }
        throw last == null ? new IOException(Text.of(Msg.DOWNLOAD_FAILED)) : last;
    }

    /** 从一个地址下载一次；回落到清单地址时记一笔，收尾时汇总 */
    private boolean downloadFrom(String url, Path target, Path temp, String sha1, String sha256,
                                 boolean manifestFallback) throws IOException {
        // 断点续传：本地已有 .part 就带 Range 从断点接着下；服务端不支持时整份重来
        long offset = Files.isRegularFile(temp) ? Files.size(temp) : 0;
        URLConnection connection = openDownload(url, offset);
        boolean append = false;
        long total = -1;
        if (connection instanceof HttpURLConnection) {
            HttpURLConnection http = (HttpURLConnection) connection;
            int code = http.getResponseCode();
            if (code == 416) {
                // 本地 .part 已经不比远端小（上次写满但没来得及校验）：作废重下
                http.disconnect();
                Files.deleteIfExists(temp);
                offset = 0;
                connection = openDownload(url, 0);
                http = (HttpURLConnection) connection;
                code = http.getResponseCode();
            }
            if (code == HttpURLConnection.HTTP_PARTIAL) {
                append = offset > 0;
                long remaining = http.getContentLengthLong();
                total = remaining > 0 ? offset + remaining : -1;
            } else if (code == HttpURLConnection.HTTP_OK) {
                // 服务端不支持 Range，或本来就是从头下
                append = false;
                total = http.getContentLengthLong();
            } else {
                throw new IOException("HTTP " + code + ": " + url);
            }
        }
        if (!append && offset > 0) {
            Files.deleteIfExists(temp);
            offset = 0;
        }
        MessageDigest sha1Digest = digest("SHA-1");
        MessageDigest sha256Digest = digest("SHA-256");
        if (append && offset > 0) {
            // 续传时先把已有的一段喂给摘要，最后才能核对整件哈希
            updateDigests(temp, sha1Digest, sha256Digest);
        }
        long done = append && offset > 0 ? offset : 0;
        long lastDone = done;
        long lastTime = System.nanoTime();
        try (InputStream input = body(connection);
             OutputStream output = append && offset > 0
                     ? Files.newOutputStream(temp, StandardOpenOption.APPEND)
                     : Files.newOutputStream(temp, StandardOpenOption.CREATE,
                             StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                // 每读一块就查一次：取消要立刻停，暂停要立刻停住（不再等 1MB 边界）
                Cancels.check();
                output.write(buffer, 0, read);
                if (!sha1.isEmpty()) {
                    sha1Digest.update(buffer, 0, read);
                }
                if (!sha256.isEmpty()) {
                    sha256Digest.update(buffer, 0, read);
                }
                done += read;
                long now = System.nanoTime();
                if (!quiet && now - lastTime >= REPORT_INTERVAL) {
                    report(target, done, total, done - lastDone, now - lastTime);
                    lastDone = done;
                    lastTime = now;
                }
            }
        }
        if (!sha1.isEmpty() && !hex(sha1Digest.digest()).equalsIgnoreCase(sha1)) {
            // 内容已经下全但对不上：留着只会让下次继续错误续传
            Files.deleteIfExists(temp);
            throw new VerifyException(Text.of(Msg.SHA1_MISMATCH) + target);
        }
        if (!sha256.isEmpty() && !hex(sha256Digest.digest()).equalsIgnoreCase(sha256)) {
            Files.deleteIfExists(temp);
            throw new VerifyException(Text.of(Msg.SHA256_MISMATCH) + target);
        }
        try {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
        if (manifestFallback) {
            mirrorMisses.incrementAndGet();
        }
        if (!quiet) {
            Log.info("[down] " + target);
        }
        return true;
    }

    /**
     * 打开一个文件下载连接；给了断点就带 Range 头，状态码交给调用方判断。
     *
     * - `text`: 地址
     * - `offset`: 已下载字节数；0 表示从头下
     */
    private static URLConnection openDownload(String text, long offset) throws IOException {
        URL url;
        try {
            url = new URL(text);
        } catch (IOException e) {
            throw new IOException(Text.of(Msg.INVALID_DOWNLOAD_URL) + text, e);
        }
        URLConnection connection = url.openConnection();
        connection.setConnectTimeout((int) CONNECT_TIMEOUT);
        connection.setReadTimeout((int) READ_TIMEOUT);
        connection.setRequestProperty("User-Agent", "MML-ServerSync/1.0");
        if (offset > 0) {
            connection.setRequestProperty("Range", "bytes=" + offset + "-");
        }
        if (connection instanceof HttpURLConnection) {
            ((HttpURLConnection) connection).setInstanceFollowRedirects(true);
        }
        return connection;
    }

    /** 把已有的下载片段喂进摘要，用于续传后的整件校验 */
    private static void updateDigests(Path file, MessageDigest sha1Digest,
                                      MessageDigest sha256Digest) throws IOException {
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                sha1Digest.update(buffer, 0, read);
                sha256Digest.update(buffer, 0, read);
            }
        }
    }

    /**
     * 下载一个文件，按候选地址逐个判断取整件还是分片。
     *
     * entry 为空时与 {@link #download(String, Path, String, String)} 完全相同。否则镜像候选里
     * 命中整件源的取原件，其余从各自的发布根取片；分片候选全部失败后用清单里的原地址整件兜底。
     */
    boolean download(ChunkIndex.Entry entry, String url, Path target, String sha1, String sha256)
            throws IOException {
        if (entry == null) {
            return download(url, target, sha1, sha256);
        }
        if (url == null || url.trim().isEmpty()) {
            throw new IOException(Text.of(Msg.DOWNLOAD_URL_IS_EMPTY) + target);
        }
        if (Files.isRegularFile(target) && matches(target, sha1, sha256)) {
            if (!quiet) {
                Log.info("[skip] " + target);
            }
            return false;
        }
        Files.createDirectories(target.toAbsolutePath().normalize().getParent());
        Path temp = target.resolveSibling(target.getFileName().toString() + ".part");
        List<Candidate> candidates = mirrorUrls(url);
        for (int position = 0; position < candidates.size(); position++) {
            Candidate candidate = candidates.get(position);
            if (candidate.mirrorIndex >= 0 && !mirrorAlive(candidate.mirrorIndex)) {
                continue;
            }
            boolean more = position + 1 < candidates.size();
            boolean manifestFallback = !more && candidates.size() > 1;
            boolean whole = entry.owner().isWholeFile(candidate.url);
            try {
                boolean downloaded = whole
                        ? downloadFrom(candidate.url, target, temp, sha1, sha256, manifestFallback)
                        : downloadChunked(entry, candidate.url, target, temp, sha1, sha256,
                                manifestFallback);
                if (candidate.mirrorIndex >= 0) {
                    recordMirror(candidate.mirrorIndex, true);
                }
                return downloaded;
            } catch (IOException e) {
                // 片缺失、哈希不符、403/451 这类都换下一个候选：分片布局只有镜像才提供
                if (!whole) {
                    // 分片残留不能留：否则整件续传会把它当成前缀
                    Files.deleteIfExists(temp);
                }
                if (candidate.mirrorIndex >= 0) {
                    recordMirror(candidate.mirrorIndex, false);
                }
                if (!more) {
                    break;
                }
                if (!quiet) {
                    Log.info(Text.of(Msg.MIRROR_FAILED_FALLBACK, candidate.url, describe(e)));
                }
            }
        }
        // 分片这条路走不通：原地址整件下载，与分片无关，能下就一定能用。
        // 先清掉分片残留，否则整件续传会把片数据当成前缀
        Files.deleteIfExists(temp);
        if (!quiet) {
            Log.info(Text.of(Msg.CHUNK_FALLBACK_WHOLE, target));
        }
        return downloadFrom(url, target, temp, sha1, sha256, false);
    }

    /**
     * 从一个候选地址按索引取片，顺序拉、逐片校验，拼完再核整件。
     */
    private boolean downloadChunked(ChunkIndex.Entry entry, String candidateUrl, Path target, Path temp,
                                    String sha1, String sha256, boolean manifestFallback)
            throws IOException {
        Files.deleteIfExists(temp);
        MessageDigest sha1Digest = digest("SHA-1");
        MessageDigest sha256Digest = digest("SHA-256");
        long total = entry.size;
        long done = 0;
        long lastDone = 0;
        long lastTime = System.nanoTime();
        try (OutputStream output = Files.newOutputStream(temp)) {
            for (ChunkIndex.Part part : entry.parts) {
                // 一片一个请求，取消与暂停都在片边界上立刻生效
                Cancels.check();
                String partUrl = entry.owner().partUrl(candidateUrl, entry, part.number);
                if (partUrl.isEmpty()) {
                    throw new IOException(Text.of(Msg.CHUNK_LAYOUT_UNAVAILABLE) + candidateUrl);
                }
                byte[] data = readPart(partUrl, part);
                output.write(data);
                if (!sha1.isEmpty()) {
                    sha1Digest.update(data);
                }
                if (!sha256.isEmpty()) {
                    sha256Digest.update(data);
                }
                done += data.length;
                long now = System.nanoTime();
                if (!quiet && now - lastTime >= REPORT_INTERVAL) {
                    report(target, done, total, done - lastDone, now - lastTime);
                    lastDone = done;
                    lastTime = now;
                }
            }
        }
        if (!sha1.isEmpty() && !hex(sha1Digest.digest()).equalsIgnoreCase(sha1)) {
            throw new VerifyException(Text.of(Msg.SHA1_MISMATCH) + target);
        }
        if (!sha256.isEmpty() && !hex(sha256Digest.digest()).equalsIgnoreCase(sha256)) {
            throw new VerifyException(Text.of(Msg.SHA256_MISMATCH) + target);
        }
        try {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
        if (manifestFallback) {
            mirrorMisses.incrementAndGet();
        }
        if (!quiet) {
            Log.info("[down] " + target);
        }
        return true;
    }

    /** 取一片；429 与瞬时 I/O 对同一片至多补试一次，长度或哈希不符换候选 */
    private byte[] readPart(String url, ChunkIndex.Part part) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                return readPartOnce(url, part);
            } catch (IOException e) {
                if (attempt > 0 || e instanceof VerifyException) {
                    throw e;
                }
                last = e;
                if (!quiet) {
                    Log.info(Text.of(Msg.CHUNK_PART_RETRY, part.number, describe(e)));
                }
                sleep(1000L);
            }
        }
        throw last == null ? new IOException(Text.of(Msg.DOWNLOAD_FAILED)) : last;
    }

    private static byte[] readPartOnce(String url, ChunkIndex.Part part) throws IOException {
        URLConnection connection = open(url, Collections.<String, String>emptyMap(), false);
        ByteArrayOutputStream out = new ByteArrayOutputStream(
                (int) Math.min(part.size, 1024L * 1024L));
        try (InputStream input = body(connection)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                Cancels.check();
                if (out.size() + (long) read > part.size) {
                    throw new VerifyException(Text.of(Msg.CHUNK_PART_MISMATCH, url, "超长"));
                }
                out.write(buffer, 0, read);
            }
        }
        if (out.size() != part.size) {
            throw new VerifyException(Text.of(Msg.CHUNK_PART_MISMATCH, url, "截断"));
        }
        byte[] data = out.toByteArray();
        if (!hex(digest("SHA-256").digest(data)).equalsIgnoreCase(part.sha256)) {
            throw new VerifyException(Text.of(Msg.CHUNK_PART_MISMATCH, url, "哈希不符"));
        }
        return data;
    }

    /** 一段字节的 SHA-1，用于核对分片索引里的清单指纹 */
    static String sha1(byte[] data) {
        return hex(digest("SHA-1").digest(data));
    }

    /**
     * 打印一条下载字节进度，约每秒一条
     *
     * - `target`: 目标文件，只取文件名
     * - `done`: 已下载字节数
     * - `total`: 总字节数，服务端没给长度时为 0 或负数
     * - `delta`: 距上一条进度新增的字节数
     * - `elapsed`: 距上一条进度的纳秒数
     */
    private static void report(Path target, long done, long total, long delta, long elapsed) {
        double elapsedSeconds = elapsed / 1_000_000_000.0;
        double speed = elapsedSeconds <= 0 ? 0 : delta / elapsedSeconds;
        String size = total > 0 ? sizeText(done) + "/" + sizeText(total) : sizeText(done);
        String percent = total > 0
                ? String.format(Locale.ROOT, " %d%%", done * 100 / total)
                : "";
        Log.info("[download] " + target.getFileName() + percent + " (" + size + ", "
                + speedText(speed) + ")");
    }

    byte[] fetch(String url) throws IOException {
        return fetch(url, Collections.<String, String>emptyMap(), null);
    }

    /** 清单下载进度回调：约每秒通知一次，与进度日志同节奏 */
    interface FetchListener {
        void progress(long done, long total);
    }

    /**
     * 取一份小文件，不打印"获取 JSON"日志
     *
     * 用于清单指纹这类每次启动都会探一次的地址。
     *
     * - `url`: 地址
     *
     * # 返回值
     *
     * 响应体内容；取不到时抛 IOException
     */
    byte[] fetchQuiet(String url) throws IOException {
        return fetchBytes(url, Collections.<String, String>emptyMap(), null, false);
    }

    byte[] fetch(String url, Map<String, String> headers) throws IOException {
        return fetch(url, headers, null);
    }

    /**
     * 取一份远程文件并读入内存，清单类请求会协商 gzip
     *
     * - `url`: 地址
     * - `headers`: 附加请求头，可为 null
     * - `listener`: 下载进度回调，可为 null；约每秒一次
     */
    /**
     * 设置清单获取的超时。
     *
     * 只影响清单与清单指纹这类小 JSON，文件下载仍用 {@link #CONNECT_TIMEOUT} 与
     * {@link #READ_TIMEOUT}：慢速发布服务器上大文件本来就该给足时间，清单则可以更快
     * 判定失败并切到下一个源。两者都不设总时限，只限单次操作。
     *
     * - `connectMs`: 连接超时，小于 1000 毫秒按 1000 处理
     * - `readMs`: 单次读超时，小于 1000 毫秒按 1000 处理
     */
    void manifestTimeout(long connectMs, long readMs) {
        this.manifestConnectMs = Math.max(1000L, connectMs);
        this.manifestReadMs = Math.max(1000L, readMs);
    }

    byte[] fetch(String url, Map<String, String> headers, FetchListener listener) throws IOException {
        if (!quiet) {
            Log.info(Text.of(Msg.FETCHING_JSON_2) + url);
        }
        return fetchBytes(url, headers, listener, !quiet);
    }

    /**
     * 取一份 JSON
     *
     * 默认带 `Accept-Encoding: gzip`：8 MB 的清单压到 1 MB 以内，慢速线路上的等待时间
     * 跟着传输字节数一起降下来。读的过程中每秒打一条字节进度，并每 256 KB 检查一次取消，
     * 免得看起来像卡死。
     *
     * 个别反代会声明 gzip 却给未压缩的内容，此时退回不压缩再取一次。
     *
     * - `url`: 地址
     * - `headers`: 额外请求头，可为 null
     * - `listener`: 进度回调，可为 null
     * - `verbose`: 是否打进度与结果日志
     *
     * # 返回值
     *
     * 解压后的响应体
     */
    private byte[] fetchBytes(String url, Map<String, String> headers, FetchListener listener,
                              boolean verbose) throws IOException {
        Map<String, String> safe = headers == null
                ? Collections.<String, String>emptyMap() : headers;
        long started = System.nanoTime();
        byte[] data;
        try {
            data = readBody(url, safe, listener, verbose, true, manifestConnectMs, manifestReadMs);
        } catch (ZipException e) {
            // 头里写了 gzip、内容却不是：按未压缩再取一次
            if (verbose) {
                Log.info(Text.of(Msg.GZIP_BODY_INVALID_RETRYING_WITHOUT_COMPRESSION, url));
            }
            data = readBody(url, safe, listener, verbose, false, manifestConnectMs, manifestReadMs);
        }
        if (verbose) {
            Log.info(Text.of(Msg.DOWNLOADER_JSON_FETCHED, data.length, seconds(started), url));
        }
        return data;
    }

    /** 打开连接并把响应体整段读进来；`gzip` 决定要不要请求压缩传输 */
    private static byte[] readBody(String url, Map<String, String> headers,
                                   FetchListener listener, boolean verbose, boolean gzip,
                                   long connectMs, long readMs)
            throws IOException {
        URLConnection connection = open(url, headers, gzip, connectMs, readMs);
        long transferTotal = connection.getContentLengthLong();
        boolean compressed = isGzip(connection.getContentEncoding());
        if (verbose && transferTotal > 0) {
            Log.info(Text.of(Msg.FETCHING_JSON_SIZE, transferTotal,
                    compressed ? Text.of(Msg.GZIP_SUFFIX) : "", url));
        } else if (verbose && compressed) {
            // chunked 响应没有 Content-Length，但压缩是否生效仍然值得写一行
            Log.info(Text.of(Msg.GZIP_TRANSFER, url));
        }
        // gzip 时长度是压缩后的，进度按"未知总长"报，免得百分比失真
        long total = compressed ? -1 : transferTotal;
        try (InputStream input = body(connection)) {
            return readAll(input, url, total, listener, verbose);
        }
    }

    /**
     * 读完一个流，顺带打进度、查取消
     *
     * - `input`: 响应体，已按 Content-Encoding 解压
     * - `url`: 地址，进进度日志
     * - `total`: 服务端给的传输字节数；未知时为 0 或负数
     * - `listener`: 进度回调，可为 null
     * - `verbose`: 是否每秒打一条进度
     */
    private static byte[] readAll(InputStream input, String url, long total,
                                  FetchListener listener, boolean verbose) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(
                total > 0 && total <= Integer.MAX_VALUE - 8 ? (int) total : 8192);
        byte[] buffer = new byte[16 * 1024];
        long done = 0;
        long lastDone = 0;
        long lastTime = System.nanoTime();
        int read;
        while ((read = input.read(buffer)) >= 0) {
            // 清单也可能几 MB：每读一块就查一次，取消与暂停都能立刻生效
            Cancels.check();
            out.write(buffer, 0, read);
            done += read;
            long now = System.nanoTime();
            if (now - lastTime >= REPORT_INTERVAL) {
                if (verbose) {
                    reportFetch(url, done, total, done - lastDone, now - lastTime);
                }
                if (listener != null) {
                    listener.progress(done, total);
                }
                lastDone = done;
                lastTime = now;
            }
        }
        return out.toByteArray();
    }

    /** 打印一条清单接收进度，约每秒一条 */
    private static void reportFetch(String url, long done, long total, long delta, long elapsed) {
        double elapsedSeconds = elapsed / 1_000_000_000.0;
        double speed = elapsedSeconds <= 0 ? 0 : delta / elapsedSeconds;
        String size = total > 0 ? sizeText(done) + "/" + sizeText(total) : sizeText(done);
        Log.info(Text.of(Msg.FETCHING_JSON_PROGRESS, size, speedText(speed), url));
    }

    private static URLConnection open(String text, Map<String, String> headers, boolean gzip)
            throws IOException {
        return open(text, headers, gzip, CONNECT_TIMEOUT, READ_TIMEOUT);
    }

    /**
     * 打开连接，超时由调用方给定。
     *
     * - `text`: 地址
     * - `headers`: 附加请求头
     * - `gzip`: 是否请求压缩传输
     * - `connectMs`: 连接超时
     * - `readMs`: 单次读超时
     */
    private static URLConnection open(String text, Map<String, String> headers, boolean gzip,
                                      long connectMs, long readMs)
            throws IOException {
        URL url;
        try {
            url = new URL(text);
        } catch (IOException e) {
            throw new IOException(Text.of(Msg.INVALID_DOWNLOAD_URL) + text, e);
        }
        URLConnection connection = url.openConnection();
        connection.setConnectTimeout((int) Math.min(Integer.MAX_VALUE, Math.max(1000L, connectMs)));
        // 单次 read 的上限；只要一直有字节进来就不会触发，慢速线路靠上面的进度日志看动静
        connection.setReadTimeout((int) Math.min(Integer.MAX_VALUE, Math.max(1000L, readMs)));
        if (gzip) {
            connection.setRequestProperty("Accept-Encoding", "gzip");
        }
        for (Map.Entry<String, String> header : headers.entrySet()) {
            connection.setRequestProperty(header.getKey(), header.getValue());
        }
        if (connection instanceof HttpURLConnection) {
            HttpURLConnection http = (HttpURLConnection) connection;
            http.setInstanceFollowRedirects(true);
            http.setRequestProperty("User-Agent", "MML-ServerSync/1.0");
            int code = http.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code + ": " + text);
            }
        }
        return connection;
    }

    /** 按 Content-Encoding 套上解压流；服务端没压缩时原样返回 */
    private static InputStream body(URLConnection connection) throws IOException {
        InputStream input = connection.getInputStream();
        if (isGzip(connection.getContentEncoding())) {
            return new GZIPInputStream(input, 16 * 1024);
        }
        return input;
    }

    private static boolean isGzip(String encoding) {
        return encoding != null && encoding.toLowerCase(Locale.ROOT).contains("gzip");
    }

    /** 字节数按 KB / MB 显示 */
    private static String sizeText(long bytes) {
        return bytes < 1048576L
                ? String.format(Locale.ROOT, "%.0f KB", bytes / 1024.0)
                : String.format(Locale.ROOT, "%.1f MB", bytes / 1048576.0);
    }

    /** 速度按 KB/s / MB/s 显示 */
    private static String speedText(double bytesPerSecond) {
        return bytesPerSecond < 1048576.0
                ? String.format(Locale.ROOT, "%.0f KB/s", bytesPerSecond / 1024.0)
                : String.format(Locale.ROOT, "%.1f MB/s", bytesPerSecond / 1048576.0);
    }

    /** 从计时起点到现在的秒数，保留一位小数 */
    private static String seconds(long startedNanos) {
        return String.format(Locale.ROOT, "%.1f",
                (System.nanoTime() - startedNanos) / 1_000_000_000.0);
    }

    static boolean matches(Path file, String sha1, String sha256) {
        if (sha1 == null || sha1.trim().isEmpty()) {
            if (sha256 == null || sha256.trim().isEmpty()) {
                return false;
            }
            return hash(file, "SHA-256").equalsIgnoreCase(sha256.trim());
        }
        return hash(file, "SHA-1").equalsIgnoreCase(sha1.trim())
                && (sha256 == null || sha256.trim().isEmpty()
                || hash(file, "SHA-256").equalsIgnoreCase(sha256.trim()));
    }

    static String hash(Path file, String algorithm) {
        MessageDigest digest = digest(algorithm);
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                digest.update(buffer, 0, read);
            }
        } catch (IOException e) {
            return "";
        }
        return hex(digest.digest());
    }

    private static MessageDigest digest(String algorithm) {
        try {
            return MessageDigest.getInstance(algorithm);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hex(byte[] data) {
        char[] digits = "0123456789abcdef".toCharArray();
        char[] out = new char[data.length * 2];
        for (int i = 0; i < data.length; i++) {
            out[i * 2] = digits[(data[i] >> 4) & 0xF];
            out[i * 2 + 1] = digits[data[i] & 0xF];
        }
        return new String(out);
    }

    private static String encodeSegment(String value) {
        try {
            return java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20");
        } catch (java.io.UnsupportedEncodingException e) {
            return value;
        }
    }
    /** 内容哈希不匹配：重试没有意义 */
    private static final class VerifyException extends IOException {
        private static final long serialVersionUID = 1L;

        VerifyException(String message) {
            super(message);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String describe(Throwable error) {
        String message = error.getMessage();
        return message == null || message.trim().isEmpty()
                ? error.getClass().getSimpleName() : message;
    }
}