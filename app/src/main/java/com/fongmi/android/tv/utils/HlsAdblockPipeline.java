package com.fongmi.android.tv.utils;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class HlsAdblockPipeline {

    /** legacy 兜底可判为广告的 discontinuity 短块：分片数下限（单块可能是正常过场，不删）。 */
    private static final int SHORT_AD_BLOCK_MIN_SEGMENTS = 2;
    /** legacy 兜底可判为广告的 discontinuity 短块：分片数上限。真实广告块实测 4~9 片（fengbao 9 片）。 */
    private static final int SHORT_AD_BLOCK_MAX_SEGMENTS = 10;
    /** legacy 兜底可判为广告的 discontinuity 短块：块总时长上限。真实广告块实测 17~26s。 */
    private static final double SHORT_AD_BLOCK_MAX_DURATION_SEC = 30.0;
    /** 纯密集分段判定：低众数且块数超过此值即认定是视频源分段方式，放弃检测（qqqrst 163 / yaaabc 155 块）。 */
    private static final int DENSE_PLAYLIST_BLOCK_THRESHOLD = 30;
    /** 密集分段中，块大小众数占比达到此值才启用“相对众数”少数块检测（dytt 实测 82%）。 */
    private static final double MODE_BLOCK_RATIO_MIN = 0.5;
    /** 相对众数检测：块大小 < mode * 此比例 视为少数块（广告）。 */
    private static final double DENSE_AD_BLOCK_SIZE_RATIO = 0.75;
    /** 相对众数检测：少数块数量上限，超过即判定不明确放弃（旧 HlsAdsParser 为 3~6）。 */
    private static final int DENSE_AD_MAX_MINORITY_BLOCKS = 6;
    private static final String TAG_DISCONTINUITY = "#EXT-X-DISCONTINUITY";
    private static final String TAG_ENDLIST = "#EXT-X-ENDLIST";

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
        // legacy 兜底不再调用 HlsAdsParser：其 discontinuity 众数启发式（getModeSize 把最大块当
        // 众数）会把正常大/中块整段误判为广告（实测删 45% 或开头 98 片 394s 正片）。改用基于
        // discontinuity 块结构的检测：按块大小众数区分“密集分段含少数广告”与“纯密集分段”，
        // 只删可安全判为广告的短块；纯密集分段（块多且大小随机）原样透传。O(分片数)，无超时风险。
        // 具体分类见 findShortAdSegmentUris。
        if (HlsManifestCleaner.isTooLarge(manifest)) {
            return new Outcome(manifest, false, false, 0, 0);
        }
        try {
            Set<String> adUris = findShortAdSegmentUris(manifest);
            if (adUris.isEmpty()) return new Outcome(manifest, false, false, 0, 0);
            List<SegmentInfo> source = parseSegments(url, manifest);
            List<HlsManifestCleaner.RemovedSegment> removed = new ArrayList<>();
            for (SegmentInfo segment : source) {
                if (adUris.contains(segment.uri())) {
                    removed.add(new HlsManifestCleaner.RemovedSegment(
                            segment.host(), "hls.legacy-short-block", segment.startSeconds(), segment.durationSeconds()));
                }
            }
            // 双保险：即便绝对阈值仍异常（比例 > 35% 或 总时长 > 90s），也视为误杀原样透传。
            double duration = removed.stream().mapToDouble(HlsManifestCleaner.RemovedSegment::durationSec).sum();
            if (isOverRemovalLimit(removed.size(), source.size(), duration)) {
                return new Outcome(manifest, false, false, 0, 0);
            }
            String filtered = removeSegments(manifest, adUris);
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
                && (double) removedCount / totalSegments > com.fongmi.android.tv.api.config.HlsGuardConfig.getRemovalRatio();
        boolean overDuration = removedDurationSec > com.fongmi.android.tv.api.config.HlsGuardConfig.getRemovalSeconds();
        return overRatio || overDuration;
    }

    /**
     * 找出可安全判为广告的 discontinuity 短块内的分片 URI。
     * 只认“被 discontinuity 分隔、且前后都有其它块”的独立短块：分片数 2~8、块总时长<=30s。
     * 首尾块一律不删（正片开头/结尾块常被 discontinuity 标记，绝不能碰）。
     * 不使用众数/比例启发式，从根上避免把正常大块误判为广告。
     */
    static Set<String> findShortAdSegmentUris(String manifest) {
        Set<String> ads = new HashSet<>();
        if (manifest == null) return ads;
        // 每个块：分片 URI 列表 + 块总时长；块以 discontinuity 标签为边界。
        List<List<String>> blocks = new ArrayList<>();
        List<Double> blockDurations = new ArrayList<>();
        List<String> current = new ArrayList<>();
        double currentDuration = 0;
        double pendingDuration = -1;
        boolean sawDiscontinuity = false;
        for (String raw : manifest.replace("\r", "").split("\n")) {
            String line = raw.trim();
            if (line.equals(TAG_DISCONTINUITY)) {
                if (!current.isEmpty()) {
                    blocks.add(current);
                    blockDurations.add(currentDuration);
                    current = new ArrayList<>();
                    currentDuration = 0;
                }
                sawDiscontinuity = true;
                continue;
            }
            if (line.startsWith("#EXTINF:")) {
                try {
                    String value = line.substring(8);
                    int comma = value.indexOf(',');
                    pendingDuration = Double.parseDouble(comma < 0 ? value : value.substring(0, comma));
                } catch (RuntimeException e) {
                    pendingDuration = -1;
                }
            } else if (!line.isEmpty() && !line.startsWith("#") && pendingDuration >= 0) {
                current.add(line);
                currentDuration += pendingDuration;
                pendingDuration = -1;
            }
        }
        if (!current.isEmpty()) {
            blocks.add(current);
            blockDurations.add(currentDuration);
        }
        if (!sawDiscontinuity || blocks.size() < 3) return ads;
        // 块大小众数（平票取大）。用于区分“密集分段含少数广告”与“纯密集分段”。
        Map<Integer, Integer> sizeFrequency = new HashMap<>();
        for (List<String> block : blocks) {
            int size = block.size();
            sizeFrequency.put(size, sizeFrequency.getOrDefault(size, 0) + 1);
        }
        int modeSize = 0;
        int modeFrequency = 0;
        for (Map.Entry<Integer, Integer> entry : sizeFrequency.entrySet()) {
            int frequency = entry.getValue();
            int size = entry.getKey();
            if (frequency > modeFrequency || (frequency == modeFrequency && size > modeSize)) {
                modeFrequency = frequency;
                modeSize = size;
            }
        }
        double modeRatio = (double) modeFrequency / blocks.size();
        boolean decided = false;
        if (modeRatio >= MODE_BLOCK_RATIO_MIN) {
            // 高众数清单：先看是否存在“明显小于众数”的少数块（dytt：3/2/1 < 5）。
            // 首尾块都不删（旧 HlsAdsParser 亦排除尾块；正片首尾常被 discontinuity 标记）。
            double adSizeThreshold = modeSize * DENSE_AD_BLOCK_SIZE_RATIO;
            int minorityBlocks = 0;
            Set<String> minorityUris = new HashSet<>();
            for (int i = 1; i < blocks.size() - 1; i++) {
                List<String> block = blocks.get(i);
                if (block.size() < adSizeThreshold) {
                    minorityBlocks++;
                    minorityUris.addAll(block);
                }
            }
            if (minorityBlocks > 0 && minorityBlocks <= DENSE_AD_MAX_MINORITY_BLOCKS) {
                ads.addAll(minorityUris);
                decided = true;
            }
            // 高众数但没有“小于众数”的少数块：如 m1/m2 —— 众数块(4/6片)本身就是广告，
            // 正片是少数更大的块。此时回退绝对短块法（下方统一处理）。
        }
        if (!decided) {
            if (modeRatio < MODE_BLOCK_RATIO_MIN && blocks.size() > DENSE_PLAYLIST_BLOCK_THRESHOLD) {
                // 低众数 + 大量块：纯视频源密集分段（qqqrst 163 块 / yaaabc 155 块），放弃检测。
                return ads;
            }
            // 少数短块广告：删 2~10 片、总时长<=30s 的独立短块。首块绝不删（保护正片开头），尾块可删。
            // 覆盖 ffzy[89,5,330,4,292]、fengbao[100,9,700,9,108]、m1[264,4,641,4,458,4]、m2[89,6,1041,6,232,6]。
            for (int i = 1; i < blocks.size(); i++) {
                List<String> block = blocks.get(i);
                int size = block.size();
                double duration = blockDurations.get(i);
                if (size >= SHORT_AD_BLOCK_MIN_SEGMENTS && size <= SHORT_AD_BLOCK_MAX_SEGMENTS
                        && duration > 0 && duration <= SHORT_AD_BLOCK_MAX_DURATION_SEC) {
                    ads.addAll(block);
                }
            }
        }
        return ads;
    }

    /** 从清单删除 URI 命中 {@code adUris} 的分片及其 EXTINF；同时清理紧邻的孤立 discontinuity 标签。 */
    static String removeSegments(String manifest, Set<String> adUris) {
        if (adUris.isEmpty()) return manifest;
        String[] lines = manifest.replace("\r", "").split("\n");
        // 第一遍：标记要删除的行。分片由其紧邻的前一个 #EXTINF 行配对；广告分片连同 EXTINF 一起删。
        boolean[] drop = new boolean[lines.length];
        int extinfLine = -1;
        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            if (trimmed.startsWith("#EXTINF:")) {
                extinfLine = i;
            } else if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                if (extinfLine >= 0 && adUris.contains(trimmed)) {
                    drop[extinfLine] = true;
                    drop[i] = true;
                    // 同时删掉 EXTINF 之前紧挨着的非结构性注释（如 PROGRAM-DATE-TIME 之外的普通注释）。
                    for (int j = extinfLine - 1; j >= 0 && lines[j].trim().startsWith("#")
                            && !isStructuralTag(lines[j].trim()) && !drop[j]; j--) {
                        drop[j] = true;
                    }
                }
                extinfLine = -1;
            }
        }
        // 第二遍：输出未删除行，并移除被删分片留下的孤立 discontinuity。
        List<String> cleaned = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            if (drop[i]) continue;
            String line = lines[i];
            if (line.trim().equals(TAG_DISCONTINUITY)) {
                int prev = i - 1;
                while (prev >= 0 && drop[prev]) prev--;
                int next = i + 1;
                while (next < lines.length && drop[next]) next++;
                boolean prevBoundary = prev < 0 || lines[prev].trim().equals(TAG_DISCONTINUITY);
                String nextText = next < lines.length ? lines[next].trim() : TAG_ENDLIST;
                boolean nextBoundary = nextText.equals(TAG_DISCONTINUITY) || nextText.equals(TAG_ENDLIST);
                if (prevBoundary || nextBoundary) continue;
            }
            cleaned.add(line);
        }
        return String.join("\n", cleaned);
    }

    private static boolean isStructuralTag(String trimmedLine) {
        return trimmedLine.equals(TAG_DISCONTINUITY)
                || trimmedLine.startsWith("#EXT-X-KEY:")
                || trimmedLine.startsWith("#EXT-X-MAP:")
                || trimmedLine.startsWith("#EXT-X-PROGRAM-DATE-TIME:");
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
