package com.fongmi.android.tv.utils;

import org.junit.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class HlsAdblockPipelineTest {

    @Test
    public void recognizesOnlyLoopbackCoreM3u8Proxy() {
        assertTrue(HlsAdblockPipeline.isCoreM3u8Proxy("http://127.0.0.1:9978/m3u8?url=x"));
        assertTrue(HlsAdblockPipeline.isCoreM3u8Proxy("http://localhost:9978/m3u8?url=x"));
        assertFalse(HlsAdblockPipeline.isCoreM3u8Proxy("https://example.com/m3u8?url=x"));
        assertFalse(HlsAdblockPipeline.isCoreM3u8Proxy("http://127.0.0.1:9978/mpv/playlist?id=1"));
    }

    @Test
    public void structuredMatchFinishesBeforeLegacyFallback() {
        String manifest = "#EXTM3U\n"
                + "#EXTINF:7.0,\nhttps://ads.example.com/ad.ts\n"
                + "#EXTINF:8.0,\nmain-1.ts\n"
                + "#EXTINF:8.0,\nmain-2.ts\n"
                + "#EXT-X-ENDLIST\n";
        HlsManifestCleaner.Rule rule = HlsManifestCleaner.Rule.builder()
                .hostSuffixes(List.of("ads.example.com"))
                .minimumSignals(1)
                .build();

        HlsAdblockPipeline.Outcome outcome = HlsAdblockPipeline.apply(
                "https://video.example.com/index.m3u8", manifest, List.of(rule), true);

        assertTrue(outcome.structured());
        assertFalse(outcome.manifest().contains("ad.ts"));
        // The structured rule path must also report the total ad time, not just the segment count.
        assertEquals("已跳过 1 个广告片段，总广告时长 7.0 秒",
                HlsAdblockNotice.message(outcome.removedSegments(), outcome.removedDurationSec()));
    }

    @Test
    public void legacyFallbackReportsRemovedSegmentDomainAndTimeline() {
        String original = "#EXTM3U\n"
                + "#EXTINF:6.0,\nhttps://ads.example.com/ad-1.ts\n"
                + "#EXTINF:6.0,\nhttps://ads.example.com/ad-2.ts\n"
                + "#EXTINF:8.0,\nhttps://video.example.com/main-1.ts\n"
                + "#EXTINF:8.0,\nhttps://video.example.com/main-2.ts\n"
                + "#EXTINF:8.0,\nhttps://video.example.com/main-3.ts\n"
                + "#EXT-X-ENDLIST\n";
        String filtered = "#EXTM3U\n"
                + "#EXTINF:8.0,\nhttps://video.example.com/main-1.ts\n"
                + "#EXTINF:8.0,\nhttps://video.example.com/main-2.ts\n"
                + "#EXTINF:8.0,\nhttps://video.example.com/main-3.ts\n"
                + "#EXT-X-ENDLIST\n";

        List<HlsManifestCleaner.RemovedSegment> removed = HlsAdblockPipeline.legacyRemovedSegments(
                "https://video.example.com/index.m3u8", original, filtered);

        assertEquals(2, removed.size());
        assertEquals("ads.example.com", removed.get(0).adDomain());
        assertEquals("hls.legacy-fallback", removed.get(0).ruleId());
        assertEquals(0.0, removed.get(0).startSeconds(), 0.001);
        assertEquals(6.0, removed.get(1).startSeconds(), 0.001);
        assertEquals(12.0, removed.stream().mapToDouble(HlsManifestCleaner.RemovedSegment::durationSec).sum(), 0.001);
        // Legacy fallback carries a real duration, so the playback notice must show total ad time too.
        assertEquals("已跳过 2 个广告片段，总广告时长 12.0 秒",
                HlsAdblockNotice.message(removed.size(),
                        removed.stream().mapToDouble(HlsManifestCleaner.RemovedSegment::durationSec).sum()));
    }

    @Test
    public void exposesStructuredRuleCounts() {
        String manifest = "#EXTM3U\n"
                + "#EXTINF:7.0,\nhttps://ads.example.com/ad.ts\n"
                + "#EXTINF:8.0,\nmain-1.ts\n"
                + "#EXTINF:8.0,\nmain-2.ts\n"
                + "#EXTINF:8.0,\nmain-3.ts\n"
                + "#EXT-X-ENDLIST\n";
        HlsManifestCleaner.Rule rule = HlsManifestCleaner.Rule.builder()
                .id("rule-one")
                .hostSuffixes(List.of("ads.example.com"))
                .minimumSignals(1)
                .build();

        HlsAdblockPipeline.Outcome outcome = HlsAdblockPipeline.apply(
                "https://video.example.com/index.m3u8", manifest, List.of(rule), true);

        assertTrue(outcome.structured());
        assertEquals(Map.of("rule-one", 1L), outcome.ruleCounts());
    }

    @Test
    public void keepsStructuredSegmentDetailsWhenLegacyFallbackIsDisabled() {
        String manifest = "#EXTM3U\n"
                + "#EXTINF:7.0,\nhttps://ads.example.com/ad.ts\n"
                + "#EXTINF:8.0,\nmain-1.ts\n"
                + "#EXTINF:8.0,\nmain-2.ts\n"
                + "#EXTINF:8.0,\nmain-3.ts\n"
                + "#EXT-X-ENDLIST\n";
        HlsManifestCleaner.Rule rule = HlsManifestCleaner.Rule.builder()
                .id("rule-one")
                .hostSuffixes(List.of("ads.example.com"))
                .minimumSignals(1)
                .build();

        HlsAdblockPipeline.Outcome outcome = HlsAdblockPipeline.apply(
                "https://video.example.com/index.m3u8", manifest, List.of(rule), false);

        assertTrue(outcome.structured());
        assertEquals(1, outcome.removedSegmentDetails().size());
        HlsManifestCleaner.RemovedSegment removed = outcome.removedSegmentDetails().get(0);
        assertEquals("ads.example.com", removed.adDomain());
        assertEquals("rule-one", removed.ruleId());
        assertEquals(0.0, removed.startSeconds(), 0.001);
        assertEquals(7.0, removed.durationSec(), 0.001);
    }

    @Test
    public void skipsLegacyFallbackOnOversizedManifest() {
        // A huge VOD playlist (e.g. YouTube ~10 MB) must not run the O(n x prefix) legacy
        // heuristics: in the field that took ~13 s on the Exo loader thread and tripped the
        // 15 s media timeout. With no structured rules, clean() returns unchanged (not
        // fallback), so the pipeline must guard the legacy branch itself.
        StringBuilder builder = new StringBuilder("#EXTM3U\n");
        // 20,001 segments -> exceeds MAX_MANIFEST_LINES (20,000) while staying well under
        // MAX_MANIFEST_CHARS, so clean() reaches the empty-rules early return (unchanged,
        // not fallback) and the pipeline must catch the oversize in the legacy branch.
        for (int i = 0; i < 20001; i++) {
            builder.append("#EXTINF:6.0,\ns.ts\n");
        }
        builder.append("#EXT-X-ENDLIST\n");
        String huge = builder.toString();

        HlsAdblockPipeline.Outcome outcome = HlsAdblockPipeline.apply(
                "https://video.example.com/index.m3u8", huge, List.of(), true);

        assertFalse(outcome.structured());
        assertFalse(outcome.legacy());
        assertEquals(0, outcome.removedSegments());
        assertEquals(huge, outcome.manifest());
        assertTrue(HlsManifestCleaner.isTooLarge(huge));
    }

    @Test
    public void legacyOverRemovalLimitIsTreatedAsFalsePositive() {
        // 实测误杀一：694 分片清单被 discontinuity 启发式删掉 315 片（45%），全是正常视频。
        assertTrue(HlsAdblockPipeline.isOverRemovalLimit(315, 694));
        assertTrue(HlsAdblockPipeline.isOverRemovalLimit(36, 100));
        assertFalse(HlsAdblockPipeline.isOverRemovalLimit(35, 100));
        assertFalse(HlsAdblockPipeline.isOverRemovalLimit(1, 10));
        assertFalse(HlsAdblockPipeline.isOverRemovalLimit(1, 0));
    }

    @Test
    public void legacyOverRemovalDurationIsTreatedAsFalsePositive() {
        // 实测误杀二：720 分片清单被删开头 98 片（仅 13.6%，但总时长 394s），全是正常正片。
        // 比例维度拦不住，必须靠时长维度拦截；真实广告（14 片 51s）则放行。
        assertTrue(HlsAdblockPipeline.isOverRemovalLimit(98, 720, 394.3));
        assertTrue(HlsAdblockPipeline.isOverRemovalLimit(5, 1000, 91));
        assertFalse(HlsAdblockPipeline.isOverRemovalLimit(5, 1000, 90));
        // 真实广告：小比例 + 短时长 -> 放行，正常过滤。
        assertFalse(HlsAdblockPipeline.isOverRemovalLimit(14, 696, 51.5));
        // 比例或时长任一越界都拦截。
        assertTrue(HlsAdblockPipeline.isOverRemovalLimit(315, 694, 10));
        assertTrue(HlsAdblockPipeline.isOverRemovalLimit(1, 10, 200));
        // 两维都正常则放行。
        assertFalse(HlsAdblockPipeline.isOverRemovalLimit(2, 100, 8));
    }

    @Test
    public void disablesLegacyHeuristicsWithoutRules() {
        String manifest = "#EXTM3U\n"
                + "#EXT-X-DISCONTINUITY\n"
                + "#EXTINF:4.0,\nmain-1.ts\n"
                + "#EXT-X-DISCONTINUITY\n"
                + "#EXTINF:4.0,\nmain-2.ts\n"
                + "#EXT-X-ENDLIST\n";

        HlsAdblockPipeline.Outcome outcome = HlsAdblockPipeline.apply(
                "https://cdn.example.com/index.m3u8", manifest, List.of(), false);

        assertFalse(outcome.structured());
        assertFalse(outcome.legacy());
        assertEquals(manifest, outcome.manifest());
    }

    @Test
    public void shortBlockDetectorKeepsFirstAndLastBlocks() {
        // 模拟 ffzy/yzzy 结构：大块 - 短广告块 - 大块 - 短广告块 - 大块。
        // 首尾大块（main-a*/main-e*）绝不能被删；只有中间短块（ad-b*/ad-d*）算广告。
        StringBuilder sb = new StringBuilder("#EXTM3U\n#EXT-X-ENDLIST\n");
        for (int i = 0; i < 12; i++) sb.append("#EXTINF:4.0,\nmain-a").append(i).append(".ts\n");
        sb.append("#EXT-X-DISCONTINUITY\n");
        for (int i = 0; i < 5; i++) sb.append("#EXTINF:4.0,\nad-b").append(i).append(".ts\n");
        sb.append("#EXT-X-DISCONTINUITY\n");
        for (int i = 0; i < 20; i++) sb.append("#EXTINF:4.0,\nmain-c").append(i).append(".ts\n");
        sb.append("#EXT-X-DISCONTINUITY\n");
        for (int i = 0; i < 4; i++) sb.append("#EXTINF:4.0,\nad-d").append(i).append(".ts\n");
        sb.append("#EXT-X-DISCONTINUITY\n");
        for (int i = 0; i < 15; i++) sb.append("#EXTINF:4.0,\nmain-e").append(i).append(".ts\n");
        String manifest = sb.toString();

        Set<String> ads = HlsAdblockPipeline.findShortAdSegmentUris(manifest);

        assertEquals(9, ads.size());
        assertTrue(ads.contains("ad-b0.ts"));
        assertTrue(ads.contains("ad-d3.ts"));
        assertFalse(ads.contains("main-a0.ts"));
        assertFalse(ads.contains("main-e0.ts"));
    }

    @Test
    public void shortBlockDetectorIgnoresSingleAdjacentDiscontinuity() {
        // 只有 2 个块（无中间块）时无可判定的独立短块，避免删掉刚被 discontinuity 分隔的正常内容。
        String manifest = "#EXTM3U\n"
                + "#EXTINF:4.0,\nmain-a.ts\n"
                + "#EXT-X-DISCONTINUITY\n"
                + "#EXTINF:4.0,\nmain-b.ts\n"
                + "#EXT-X-ENDLIST\n";
        assertTrue(HlsAdblockPipeline.findShortAdSegmentUris(manifest).isEmpty());
    }

    @Test
    public void legacyShortBlockFilterRemovesAdsAndKeepsMainContent() {
        StringBuilder sb = new StringBuilder("#EXTM3U\n");
        for (int i = 0; i < 12; i++) sb.append("#EXTINF:4.0,\nmain-a").append(i).append(".ts\n");
        sb.append("#EXT-X-DISCONTINUITY\n");
        for (int i = 0; i < 5; i++) sb.append("#EXTINF:4.0,\nad-b").append(i).append(".ts\n");
        sb.append("#EXT-X-DISCONTINUITY\n");
        for (int i = 0; i < 20; i++) sb.append("#EXTINF:4.0,\nmain-c").append(i).append(".ts\n");
        sb.append("#EXT-X-DISCONTINUITY\n");
        for (int i = 0; i < 4; i++) sb.append("#EXTINF:4.0,\nad-d").append(i).append(".ts\n");
        sb.append("#EXT-X-DISCONTINUITY\n");
        for (int i = 0; i < 15; i++) sb.append("#EXTINF:4.0,\nmain-e").append(i).append(".ts\n");
        sb.append("#EXT-X-ENDLIST\n");
        String manifest = sb.toString();

        // 走完整 legacy 分支（无结构化规则命中），应只删 9 个广告分片。
        HlsAdblockPipeline.Outcome outcome = HlsAdblockPipeline.apply(
                "https://cdn.example.com/index.m3u8", manifest, List.of(), true);

        assertTrue(outcome.legacy());
        assertEquals(9, outcome.removedSegments());
        assertFalse(outcome.manifest().contains("ad-b"));
        assertFalse(outcome.manifest().contains("ad-d"));
        assertTrue(outcome.manifest().contains("main-a0.ts"));
        assertTrue(outcome.manifest().contains("main-e14.ts"));
        // 删除 9/56 片、36s，均在保护上限内。
        assertEquals("已跳过 9 个广告片段，总广告时长 36.0 秒",
                HlsAdblockNotice.message(outcome.removedSegments(), outcome.removedDurationSec()));
    }

    @Test
    public void denseDiscontinuitySegmentsAreNotInspected() {
        // 模拟 qqqrst/yaaabc：大量随机小段（每段 2s，块大小 2~8 会落入短块阈值）。
        // 块数超过上限时检测层直接放弃，不再误判正常分段，也不必依赖时长兜底。
        StringBuilder sb = new StringBuilder("#EXTM3U\n");
        for (int b = 0; b < 40; b++) {
            sb.append("#EXT-X-DISCONTINUITY\n");
            int size = 2 + (b % 7); // 2~8 片，全部满足短块阈值
            for (int i = 0; i < size; i++) sb.append("#EXTINF:2.0,\nseg-b").append(b).append('-').append(i).append(".ts\n");
        }
        sb.append("#EXT-X-ENDLIST\n");

        assertTrue(HlsAdblockPipeline.findShortAdSegmentUris(sb.toString()).isEmpty());

        // 走完整 legacy 分支也不应改动清单。
        HlsAdblockPipeline.Outcome outcome = HlsAdblockPipeline.apply(
                "https://cdn.example.com/index.m3u8", sb.toString(), List.of(), true);
        assertFalse(outcome.legacy());
        assertEquals(0, outcome.removedSegments());
        assertEquals(sb.toString(), outcome.manifest());
    }

    @Test
    public void fewBlocksStillInspectedAfterDenseGuard() {
        // 反向保护：块数在上限内时，短块检测仍须正常工作（防止阈值一刀切误伤真实广告）。
        StringBuilder sb = new StringBuilder("#EXTM3U\n");
        for (int i = 0; i < 10; i++) sb.append("#EXTINF:4.0,\nmain-a").append(i).append(".ts\n");
        sb.append("#EXT-X-DISCONTINUITY\n");
        for (int i = 0; i < 5; i++) sb.append("#EXTINF:4.0,\nad-b").append(i).append(".ts\n");
        sb.append("#EXT-X-DISCONTINUITY\n");
        for (int i = 0; i < 12; i++) sb.append("#EXTINF:4.0,\nmain-c").append(i).append(".ts\n");
        sb.append("#EXT-X-ENDLIST\n");

        Set<String> ads = HlsAdblockPipeline.findShortAdSegmentUris(sb.toString());
        assertEquals(5, ads.size());
        assertTrue(ads.contains("ad-b0.ts"));
        assertFalse(ads.contains("main-a0.ts"));
    }

    @Test
    public void nineSegmentAdBlockDetectedRegardlessOfPath() {
        // fengbao：广告块 9 片（超过旧上限 8），插在两段正片之间。
        // URI 用中性路径，验证检测与路径特征无关——站点改路径也照常过滤。
        StringBuilder sb = new StringBuilder("#EXTM3U\n");
        for (int i = 0; i < 100; i++) sb.append("#EXTINF:3.0,\nmain-a").append(i).append(".ts\n");
        sb.append("#EXT-X-DISCONTINUITY\n");
        for (int i = 0; i < 9; i++) sb.append("#EXTINF:2.86,\npromo-x").append(i).append(".ts\n");
        sb.append("#EXT-X-DISCONTINUITY\n");
        for (int i = 0; i < 108; i++) sb.append("#EXTINF:3.0,\nmain-c").append(i).append(".ts\n");
        sb.append("#EXT-X-ENDLIST\n");

        HlsAdblockPipeline.Outcome outcome = HlsAdblockPipeline.apply(
                "https://cdn.example.com/index.m3u8", sb.toString(), List.of(), true);
        assertTrue(outcome.legacy());
        assertEquals(9, outcome.removedSegments());
        assertFalse(outcome.manifest().contains("promo-x"));
        assertTrue(outcome.manifest().contains("main-a0.ts"));
        assertTrue(outcome.manifest().contains("main-c107.ts"));
    }

    @Test
    public void denseSegmentsWithUniformModeStillRemoveMinorityAdBlocks() {
        // dytt：大量 5 片正片块（块数>30 但众数占比高），中间插 3 个少数短块广告。
        // 与 qqqrst/yaaabc（块大小随机、无统一众数）区分：此处必须删少数块，不能一律放弃。
        StringBuilder sb = new StringBuilder("#EXTM3U\n");
        for (int b = 0; b < 40; b++) {
            for (int i = 0; i < 5; i++) sb.append("#EXTINF:4.0,\nmain-b").append(b).append('-').append(i).append(".ts\n");
            sb.append("#EXT-X-DISCONTINUITY\n");
            if (b == 10) {
                for (int i = 0; i < 3; i++) sb.append("#EXTINF:3.0,\nad-x").append(i).append(".ts\n");
                sb.append("#EXT-X-DISCONTINUITY\n");
            } else if (b == 20) {
                for (int i = 0; i < 2; i++) sb.append("#EXTINF:3.0,\nad-y").append(i).append(".ts\n");
                sb.append("#EXT-X-DISCONTINUITY\n");
                sb.append("#EXTINF:3.0,\nad-z0.ts\n");
                sb.append("#EXT-X-DISCONTINUITY\n");
            }
        }
        // 末尾正片块后紧跟 ENDLIST（去掉最后一个多余的 DISCONTINUITY）
        String body = sb.substring(0, sb.length() - "#EXT-X-DISCONTINUITY\n".length());
        String manifest = body + "#EXT-X-ENDLIST\n";

        Set<String> ads = HlsAdblockPipeline.findShortAdSegmentUris(manifest);
        assertEquals(6, ads.size());
        assertTrue(ads.contains("ad-x0.ts"));
        assertTrue(ads.contains("ad-y0.ts"));
        assertTrue(ads.contains("ad-z0.ts"));
        assertFalse(ads.stream().anyMatch(u -> u.startsWith("main-")));
    }

    @Test
    public void modeSizedAdBlocksAreRemovedWhenProgramBlocksAreLarger() {
        // maowushi/bfikun(m1/m2)：广告块本身就是块大小众数（[264,4,641,4,458,4] 中 4 片块占 3/6），
        // 正片是少数更大的块。高众数分支发现没有“小于众数”的块时应回退绝对短块法，删掉这些众数短块。
        // 用不同 URI 构造，验证删的是短块本身而非依赖 URI 重复。
        // 5 块 [12,4,20,4,4]：4 片广告块占 3/5=0.6（高众数），且没有任何块小于众数——
        // 与 dytt（少数块小于众数）不同。高众数分支应回退绝对短块法删掉这 3 个 4 片块。
        StringBuilder sb = new StringBuilder("#EXTM3U\n");
        for (int i = 0; i < 12; i++) sb.append("#EXTINF:4.0,\nmain-a").append(i).append(".ts\n");
        sb.append("#EXT-X-DISCONTINUITY\n");
        for (int i = 0; i < 4; i++) sb.append("#EXTINF:3.0,\nad-b0-").append(i).append(".ts\n");
        sb.append("#EXT-X-DISCONTINUITY\n");
        for (int i = 0; i < 20; i++) sb.append("#EXTINF:4.0,\nmain-c").append(i).append(".ts\n");
        sb.append("#EXT-X-DISCONTINUITY\n");
        for (int i = 0; i < 4; i++) sb.append("#EXTINF:3.0,\nad-b1-").append(i).append(".ts\n");
        sb.append("#EXT-X-DISCONTINUITY\n");
        for (int i = 0; i < 4; i++) sb.append("#EXTINF:3.0,\nad-b2-").append(i).append(".ts\n");
        sb.append("#EXT-X-ENDLIST\n");

        Set<String> ads = HlsAdblockPipeline.findShortAdSegmentUris(sb.toString());
        assertEquals(12, ads.size());
        assertTrue(ads.contains("ad-b0-0.ts"));
        assertTrue(ads.contains("ad-b2-3.ts"));
        assertFalse(ads.stream().anyMatch(u -> u.startsWith("main-")));
    }

}
