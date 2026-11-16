package com.fongmi.android.tv.download;

import androidx.annotation.Nullable;

import com.fongmi.android.tv.utils.UrlUtil;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 轻量 HLS 清单解析：覆盖 APK 里 M3U8VideoDownloadTask 用到的能力
 * （master 选流、相对地址、#EXTINF 分片、#EXT-X-KEY AES-128、ENDLIST/DISCONTINUITY）。
 *
 * <p>不引入 jeffmony/m3u8library 或 native muxer：本仓库没有那两个产物。
 * 下载完成后产出「本地 m3u8 + 已下载 TS 分片」，可被本 app 的播放器离线播放。</p>
 */
public final class HlsPlaylist {

    public static final class Segment {
        public final String url;
        public final double duration;
        public final String keyUri;
        public final String keyIv;
        public final boolean discontinuity;

        Segment(String url, double duration, String keyUri, String keyIv, boolean discontinuity) {
            this.url = url;
            this.duration = duration;
            this.keyUri = keyUri;
            this.keyIv = keyIv;
            this.discontinuity = discontinuity;
        }
    }

    private final String text;
    private final String baseUrl;
    private final List<Segment> segments = new ArrayList<>();
    private final List<String> variants = new ArrayList<>();
    private boolean ended;
    private boolean unsupported;

    private HlsPlaylist(String text, String baseUrl) {
        this.text = text == null ? "" : text;
        this.baseUrl = baseUrl;
        parse();
    }

    public static HlsPlaylist parse(String text, String baseUrl) {
        return new HlsPlaylist(text, baseUrl);
    }

    public List<Segment> segments() {
        return segments;
    }

    public List<String> variants() {
        return variants;
    }

    public boolean ended() {
        return ended;
    }

    /** true 表示清单用了本下载器不支持的特性（BYTERANGE / 非 AES-128 加密等）。 */
    public boolean unsupported() {
        return unsupported;
    }

    public boolean isMaster() {
        return !variants.isEmpty() && segments.isEmpty();
    }

    public boolean isMedia() {
        return !segments.isEmpty();
    }

    private void parse() {
        String[] lines = text.split("\n", -1);
        String keyUri = "";
        String keyIv = "";
        boolean pendingSegment = false;
        boolean pendingDiscontinuity = false;
        boolean pendingVariant = false;
        double duration = 0;
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXT-X-KEY:")) {
                Key key = parseKey(line);
                if (key == null) {
                    unsupported = true;
                } else if (key.none) {
                    keyUri = "";
                    keyIv = "";
                } else if (!key.aes128 || key.uri.isEmpty()) {
                    unsupported = true;
                } else {
                    keyUri = UrlUtil.resolve(baseUrl, key.uri);
                    keyIv = key.iv;
                }
            } else if (line.startsWith("#EXT-X-BYTERANGE:")) {
                // 单文件 Range 分片需要按字节切片重组，纯 TS 落盘模型不成立。
                unsupported = true;
            } else if (line.startsWith("#EXT-X-MAP:")) {
                // fMP4 init segment 也可以下载，但本地清单需要额外维护；本轮不支持。
                unsupported = true;
            } else if (line.startsWith("#EXT-X-STREAM-INF")) {
                pendingVariant = true;
            } else if (line.startsWith("#EXT-X-DISCONTINUITY")) {
                pendingDiscontinuity = true;
            } else if (line.startsWith("#EXTINF:")) {
                pendingSegment = true;
                duration = parseDuration(line);
            } else if (line.startsWith("#EXT-X-ENDLIST")) {
                ended = true;
            } else if (line.startsWith("#")) {
                // 其余标签原样保留语义，不影响分片列表。
            } else {
                String resolved = UrlUtil.resolve(baseUrl, line);
                if (pendingVariant) {
                    variants.add(resolved);
                    pendingVariant = false;
                } else if (pendingSegment) {
                    segments.add(new Segment(resolved, duration, keyUri, keyIv, pendingDiscontinuity));
                    pendingSegment = false;
                    pendingDiscontinuity = false;
                    duration = 0;
                } else if (!isMasterCandidate(line)) {
                    // 无 EXTINF 的纯 URL 行不当作分片，避免把外链/广告地址误下载。
                }
            }
        }
        if (segments.isEmpty() && variants.isEmpty()) unsupported = true;
    }

    private static boolean isMasterCandidate(String line) {
        String lower = line.toLowerCase(Locale.US);
        return lower.contains(".m3u8") || lower.contains("m3u8?");
    }

    private static double parseDuration(String line) {
        try {
            String value = line.substring("#EXTINF:".length());
            int comma = value.indexOf(',');
            return Double.parseDouble((comma < 0 ? value : value.substring(0, comma)).trim());
        } catch (RuntimeException e) {
            return 0;
        }
    }

    @Nullable
    private static Key parseKey(String line) {
        String body = line.substring("#EXT-X-KEY:".length());
        String method = attribute(body, "METHOD");
        if (method.isEmpty()) return null;
        if ("NONE".equalsIgnoreCase(method)) return new Key(true, false, "", "");
        String uri = quotedUri(body);
        if (!"AES-128".equalsIgnoreCase(method) || uri.isEmpty()) return new Key(false, false, uri, "");
        return new Key(false, true, uri, attribute(body, "IV"));
    }

    private static String attribute(String body, String name) {
        for (String part : body.split(",")) {
            String item = part.trim();
            int eq = item.indexOf('=');
            if (eq < 0 || !name.equalsIgnoreCase(item.substring(0, eq).trim())) continue;
            return stripQuotes(item.substring(eq + 1).trim());
        }
        return "";
    }

    @Nullable
    private static String quotedUri(String body) {
        // URI 里可能自带逗号，不能用 attribute() 的逗号切分。
        int start = body.indexOf("URI=\"");
        if (start < 0) return "";
        start += "URI=\"".length();
        int end = body.indexOf('"', start);
        return end < 0 ? "" : body.substring(start, end);
    }

    private static String stripQuotes(String value) {
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    private static final class Key {
        final boolean none;
        final boolean aes128;
        final String uri;
        final String iv;

        Key(boolean none, boolean aes128, String uri, String iv) {
            this.none = none;
            this.aes128 = aes128;
            this.uri = uri;
            this.iv = iv;
        }
    }

    /** 构造本地可播清单：分片位于清单同级目录下的 {@code <taskId>/} 子目录。 */
    public static String localPlaylist(HlsPlaylist playlist, List<String> localNames, String taskId) {
        StringBuilder builder = new StringBuilder();
        builder.append("#EXTM3U\n");
        builder.append("#EXT-X-VERSION:3\n");
        builder.append("#EXT-X-MEDIA-SEQUENCE:0\n");
        builder.append("#EXT-X-TARGETDURATION:").append(targetDuration(playlist)).append('\n');
        for (int i = 0; i < playlist.segments.size() && i < localNames.size(); i++) {
            Segment segment = playlist.segments.get(i);
            if (segment.discontinuity) builder.append("#EXT-X-DISCONTINUITY\n");
            builder.append("#EXTINF:").append(String.format(Locale.US, "%.3f", segment.duration)).append(",\n");
            String prefix = taskId == null || taskId.isEmpty() ? "" : taskId + "/";
            builder.append(prefix).append(localNames.get(i)).append('\n');
        }
        builder.append("#EXT-X-ENDLIST\n");
        return builder.toString();
    }

    private static int targetDuration(HlsPlaylist playlist) {
        double max = 0;
        for (Segment segment : playlist.segments) max = Math.max(max, segment.duration);
        return (int) Math.max(1, Math.ceil(max));
    }
}