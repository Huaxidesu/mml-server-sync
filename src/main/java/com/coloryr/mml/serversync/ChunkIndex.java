package com.coloryr.mml.serversync;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 分片索引：发布端把大文件切成固定大小的片，客户端按片取回、拼接成原文件。
 *
 * 索引与清单放在同一目录，名字是清单地址加 .chunks.json。它只描述怎么把一个文件拆成片，
 * 不改变清单本身：拿不到、看不懂、对不上号时一律按整件下载，行为与没有分片时完全一致。
 *
 * 只有资源镜像或别的发布源才走分片：清单里的整件源（例如主站）照旧按原地址取整件，
 * 那样出了问题还能用原地址兜底。
 */
final class ChunkIndex {
    /** 索引解压后的字节上限，防止被一份超长响应拖死 */
    static final int MAX_BYTES = 8 * 1024 * 1024;
    /** 单片上限，与服务端配置一致 */
    static final long MAX_CHUNK_SIZE = 8L * 1024 * 1024;
    /** 单个文件最多多少片，防止索引被写成天文数字 */
    static final int MAX_PARTS = 4096;
    /** 认得的索引版本 */
    static final int VERSION = 1;
    /** 片路径里片号补零到 6 位 */
    static final int PART_DIGITS = 6;
    /** 索引旁文件的后缀：与清单同目录同名，追加在 .json 之后 */
    static final String INDEX_SUFFIX = ".chunks.json";

    private final String publishBase;
    private final List<String> wholeFileSources;
    private final Map<String, Entry> files;

    private ChunkIndex(String publishBase, List<String> wholeFileSources, Map<String, Entry> files) {
        this.publishBase = publishBase;
        this.wholeFileSources = wholeFileSources;
        this.files = files;
    }

    String publishBase() {
        return publishBase;
    }

    int fileCount() {
        return files.size();
    }

    /** 取某个逻辑路径的分片描述；没有就是 null，调用方按整件下载 */
    Entry entry(String path) {
        return path == null ? null : files.get(path);
    }

    /**
     * 判断某个候选地址应该取整件还是分片。
     *
     * 配置项要么是主机名（大小写不敏感、必须完全相等），要么是以斜杠结尾的发布基址
     * （连同协议、端口、目录前缀一起比较）。近似域名不算命中，例如 127.0.0.10
     * 与 127.0.0.1 是两个主机。
     */
    boolean isWholeFile(String url) {
        String text = url == null ? "" : url.trim();
        if (text.isEmpty()) {
            return false;
        }
        String host;
        try {
            host = new URI(text).getHost();
        } catch (URISyntaxException e) {
            return false;
        } catch (RuntimeException e) {
            return false;
        }
        if (host == null) {
            return false;
        }
        String base = publishBaseOf(text);
        for (String source : wholeFileSources) {
            if (source.indexOf("://") >= 0) {
                // 基址必须写到目录、带尾斜杠：少了斜杠就变成字符串前缀，
                // 会把 /pub/other/ 误判成命中 /pub/
                if (source.endsWith("/") && !base.isEmpty() && base.toLowerCase(Locale.ROOT)
                        .startsWith(source.toLowerCase(Locale.ROOT))) {
                    return true;
                }
            } else if (host.equalsIgnoreCase(source)) {
                return true;
            }
        }
        return false;
    }

    /** 片地址：候选自己的发布根 + chunks/整件指纹/片大小/片号.part */
    String partUrl(String candidateUrl, Entry entry, int number) {
        String base = publishBaseOf(candidateUrl);
        if (base.isEmpty()) {
            return "";
        }
        return base + "chunks/" + entry.sha256.toLowerCase(Locale.ROOT) + "/" + entry.chunkSize
                + "/" + String.format(Locale.ROOT, "%0" + PART_DIGITS + "d", number) + ".part";
    }

    /**
     * 从资源地址推出发布根：截到 files/ 之前；不在 files/ 下的地址没有分片布局。
     */
    static String publishBaseOf(String url) {
        String text = url == null ? "" : url.trim();
        int cut = text.indexOf('?');
        if (cut >= 0) {
            text = text.substring(0, cut);
        }
        cut = text.indexOf('#');
        if (cut >= 0) {
            text = text.substring(0, cut);
        }
        int marker = text.indexOf("/files/");
        if (marker < 0) {
            return "";
        }
        return text.substring(0, marker + 1);
    }

    /**
     * 解析索引；任何一处不合约都返回 null，让调用方按整件下载。
     *
     * data 是索引原始字节（已解压）；manifestSha1 是本轮实际收到的清单字节的 SHA-1；
     * knownPaths 是主清单里的逻辑路径，索引里多出来的条目一律丢弃。
     */
    static ChunkIndex loadOptional(byte[] data, String manifestSha1, Set<String> knownPaths) {
        if (data == null || data.length == 0 || data.length > MAX_BYTES) {
            return null;
        }
        if (manifestSha1 == null || manifestSha1.trim().isEmpty()) {
            return null;
        }
        Map<String, Object> root;
        try {
            root = Json.map(Json.parse(data));
        } catch (IOException e) {
            return null;
        } catch (RuntimeException e) {
            return null;
        }
        if (root == null) {
            return null;
        }
        if (Json.number(root, "Version", -1) != VERSION) {
            return null;
        }
        if (!manifestSha1.equalsIgnoreCase(Json.string(root, "ManifestSha1").trim())) {
            return null;
        }
        String publishBase = Json.string(root, "PublishBase").trim();
        if (!validPublishBase(publishBase)) {
            return null;
        }
        List<String> sources = readSources(root, "WholeFileSources");
        Map<String, Object> rawFiles = Json.map(root.get("Files"));
        if (rawFiles == null || rawFiles.isEmpty()) {
            return null;
        }
        Map<String, Entry> parsed = new LinkedHashMap<String, Entry>();
        ChunkIndex index = new ChunkIndex(publishBase, sources, parsed);
        for (Map.Entry<String, Object> pair : rawFiles.entrySet()) {
            String path = pair.getKey();
            if (knownPaths == null || !knownPaths.contains(path)) {
                continue;
            }
            Entry entry = Entry.parse(index, path, Json.map(pair.getValue()));
            if (entry == null) {
                return null;
            }
            parsed.put(path, entry);
        }
        if (parsed.isEmpty()) {
            return null;
        }
        return index;
    }

    /** 读一份源列表字段；缺省、非数组或全是空串都得到空列表 */
    private static List<String> readSources(Map<String, Object> root, String key) {
        List<String> out = new ArrayList<String>();
        List<Object> raw = Json.list(root.get(key));
        if (raw != null) {
            for (Object item : raw) {
                if (item instanceof String && !((String) item).trim().isEmpty()) {
                    out.add(((String) item).trim());
                }
            }
        }
        return Collections.unmodifiableList(out);
    }

    private static boolean validPublishBase(String value) {
        String text = value.trim();
        if (!text.endsWith("/")) {
            return false;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return false;
        }
        if (text.indexOf('?') >= 0 || text.indexOf('#') >= 0 || text.indexOf('@') >= 0) {
            return false;
        }
        try {
            URI uri = new URI(text);
            return uri.getHost() != null;
        } catch (URISyntaxException e) {
            return false;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static boolean isHex64(String value) {
        if (value == null || value.length() != 64) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean digit = c >= '0' && c <= '9';
            boolean lower = c >= 'a' && c <= 'f';
            boolean upper = c >= 'A' && c <= 'F';
            if (!digit && !lower && !upper) {
                return false;
            }
        }
        return true;
    }

    /** 一个逻辑文件的拆片描述 */
    static final class Entry {
        final ChunkIndex owner;
        final String path;
        final long size;
        final String sha256;
        final long chunkSize;
        final List<Part> parts;

        private Entry(ChunkIndex owner, String path, long size, String sha256, long chunkSize,
                      List<Part> parts) {
            this.owner = owner;
            this.path = path;
            this.size = size;
            this.sha256 = sha256;
            this.chunkSize = chunkSize;
            this.parts = Collections.unmodifiableList(parts);
        }

        ChunkIndex owner() {
            return owner;
        }

        int partCount() {
            return parts.size();
        }

        static Entry parse(ChunkIndex owner, String path, Map<String, Object> raw) {
            if (raw == null) {
                return null;
            }
            long size = Json.number(raw, "Size", -1);
            long chunkSize = Json.number(raw, "ChunkSize", -1);
            String sha256 = Json.string(raw, "Sha256").trim();
            if (size <= 0 || chunkSize <= 0 || chunkSize > MAX_CHUNK_SIZE) {
                return null;
            }
            if (!isHex64(sha256)) {
                return null;
            }
            List<Object> rawParts = Json.list(raw.get("Parts"));
            if (rawParts == null || rawParts.isEmpty() || rawParts.size() > MAX_PARTS) {
                return null;
            }
            long expected = (size + chunkSize - 1) / chunkSize;
            if (expected != rawParts.size()) {
                return null;
            }
            List<Part> parts = new ArrayList<Part>(rawParts.size());
            long total = 0;
            for (int i = 0; i < rawParts.size(); i++) {
                Map<String, Object> item = Json.map(rawParts.get(i));
                if (item == null) {
                    return null;
                }
                long partSize = Json.number(item, "Size", -1);
                String partSha = Json.string(item, "Sha256").trim();
                if (partSize <= 0 || partSize > chunkSize || !isHex64(partSha)) {
                    return null;
                }
                boolean last = i == rawParts.size() - 1;
                if (!last && partSize != chunkSize) {
                    return null;
                }
                total += partSize;
                if (total > size) {
                    return null;
                }
                parts.add(new Part(i + 1, partSize, partSha));
            }
            if (total != size) {
                return null;
            }
            return new Entry(owner, path, size, sha256, chunkSize, parts);
        }
    }

    /** 一片：片号从 1 开始，顺序即拼接顺序 */
    static final class Part {
        final int number;
        final long size;
        final String sha256;

        Part(int number, long size, String sha256) {
            this.number = number;
            this.size = size;
            this.sha256 = sha256;
        }
    }
}
