package com.fongmi.android.tv.utils;

import androidx.media3.exoplayer.hls.playlist.HlsAdsParser;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class HlsAdblockPipeline {

    private HlsAdblockPipeline() {}

    public static Outcome apply(String url, String manifest, List<HlsManifestCleaner.Rule> rules, boolean legacyFallback) {
        if (!legacyFallback) {
            HlsManifestCleaner.Result clean = HlsManifestCleaner.clean(url, manifest, rules);
            return new Outcome(clean.manifest(), clean.changed(), false,
                    clean.removedSegments(), clean.removedDurationSec(), clean.ruleCounts(),
                    clean.removedSegmentDetails());
        }
        HlsManifestCleaner.Result clean = HlsManifestCleaner.clean(url, manifest, rules);
        if (clean.changed()) {
            return new Outcome(clean.manifest(), true, false, clean.removedSegments(), clean.removedDurationSec(),
                    clean.ruleCounts(), clean.removedSegmentDetails());
        }
        if (!legacyFallback || clean.fallback() || manifest == null || !manifest.contains("#EXT-X-ENDLIST")) {
            return new Outcome(manifest, false, false, 0, 0);
        }
        // The legacy heuristics (HlsAdsParser) are O(segments x prefixLength) with no internal
        // bound. On huge VOD playlists (e.g. a 10 MB YouTube list) this blocks the Exo loader
        // thread for ~13 s and trips the 15 s media timeout. Reuse the structured cleaner's
        // size guard so oversized manifests pass through untouched.
        if (HlsManifestCleaner.isTooLarge(manifest)) {
            return new Outcome(manifest, false, false, 0, 0);
        }
        try {
            String filtered = HlsAdsParser.process(manifest);
            if (filtered.equals(manifest)) return new Outcome(manifest, false, false, 0, 0);
            List<HlsManifestCleaner.RemovedSegment> removed = legacyRemovedSegments(url, manifest, filtered);
            // HlsAdsParser 的不连续标签启发式有已知误杀：当各 block 大小都不重复时，它的
            // getModeSize 取最大值当众数，导致其余明显较短的正常块被整段判为广告。
            // 实测两例：694 分片清单被删 315 片（45%）；720 分片清单被删开头 98 片（13.6%，
            // 但总时长 394s），全是正常正片。真实广告都是小比例 + 短时长（实测 14 片 51s）。
            // 复用结构化清洗的同一保护：比例 > 35% 或 总时长 > 90s 即视为误杀，原样透传。
            int totalSegments = parseSegments(url, manifest).size();
            double duration = removed.stream().mapToDouble(HlsManifestCleaner.RemovedSegment::durationSec).sum();
            if (isOverRemovalLimit(removed.size(), totalSegments, duration)) {
                return new Outcome(manifest, false, false, 0, 0);
            }
            return new Outcome(filtered, false, true, removed.size(), duration,
                    Map.of(), List.copyOf(removed));
        } catch (Throwable ignored) {
            return new Outcome(manifest, false, false, 0, 0);
        }
    }

    /** 仅按比例判断，保留给既有测试与调用方。 */
    static boolean isOverRemovalLimit(int removedCount, int totalSegments) {
        return isOverRemovalLimit(removedCount, totalSegments, 0);
    }

    /**
     * legacy 兜底一次移除是否为误杀：分片比例超上限，或移除总时长超上限。
     * {@code totalSegments<=0} 无法按比例判断，此时仍按时长兜底。真实广告是小比例+短时长；
     * 误杀则至少在一维上明显异常，任一维度越界即原样透传，避免删掉正常正片。
     */
    static boolean isOverRemovalLimit(int removedCount, int totalSegments, double removedDurationSec) {
        boolean overRatio = totalSegments > 0
                && (double) removedCount / totalSegments > HlsManifestCleaner.MAX_REMOVAL_RATIO;
        boolean overDuration = removedDurationSec > HlsManifestCleaner.MAX_REMOVED_DURATION_SEC;
        return overRatio || overDuration;
    }

    static List<HlsManifestCleaner.RemovedSegment> legacyRemovedSegments(
            String baseUrl, String original, String filtered) {
        List<SegmentInfo> source = parseSegments(baseUrl, original);
        Map<String, Integer> kept = new HashMap<>();
        for (SegmentInfo segment : parseSegments(baseUrl, filtered)) kept.merge(segment.uri(), 1, Integer::sum);
        List<HlsManifestCleaner.RemovedSegment> removed = new ArrayList<>();
        for (SegmentInfo segment : source) {
            int count = kept.getOrDefault(segment.uri(), 0);
            if (count > 0) {
                kept.put(segment.uri(), count - 1);
                continue;
            }
            removed.add(new HlsManifestCleaner.RemovedSegment(
                    segment.host(), "hls.legacy-fallback", segment.startSeconds(), segment.durationSeconds()));
        }
        return removed;
    }

    private static List<SegmentInfo> parseSegments(String baseUrl, String manifest) {
        List<SegmentInfo> result = new ArrayList<>();
        if (manifest == null) return result;
        double start = 0;
        double duration = -1;
        for (String raw : manifest.replace("\r", "").split("\n")) {
            String line = raw.trim();
            if (line.startsWith("#EXTINF:")) {
                try {
                    String value = line.substring(8);
                    int comma = value.indexOf(',');
                    duration = Double.parseDouble(comma < 0 ? value : value.substring(0, comma));
                } catch (RuntimeException e) {
                    duration = -1;
                }
            } else if (!line.isEmpty() && !line.startsWith("#") && duration >= 0) {
                try {
                    URI resolved = URI.create(baseUrl).resolve(line);
                    result.add(new SegmentInfo(line, resolved.getHost() == null ? "" : resolved.getHost(), start, duration));
                } catch (RuntimeException e) {
                    result.add(new SegmentInfo(line, "", start, duration));
                }
                start += duration;
                duration = -1;
            }
        }
        return result;
    }

    private record SegmentInfo(String uri, String host, double startSeconds, double durationSeconds) {}

    public static boolean isCoreM3u8Proxy(String url) {
        try {
            URI uri = URI.create(url);
            String host = uri.getHost();
            boolean loopback = "127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host) || "::1".equals(host);
            return loopback && "/m3u8".equals(uri.getPath());
        } catch (RuntimeException e) {
            return false;
        }
    }

    public record Outcome(String manifest, boolean structured, boolean legacy, int removedSegments,
                          double removedDurationSec, Map<String, Long> ruleCounts,
                          List<HlsManifestCleaner.RemovedSegment> removedSegmentDetails) {
        public Outcome(String manifest, boolean structured, boolean legacy, int removedSegments, double removedDurationSec) {
            this(manifest, structured, legacy, removedSegments, removedDurationSec, Map.of(), List.of());
        }
    }
}
