package com.fongmi.android.tv.utils;

import org.junit.Test;

import java.util.List;
import java.util.Map;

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
        // 实测误杀：694 分片清单被 discontinuity 启发式删掉 315 片（45%），全是正常视频。
        // 超过 35% 上限必须判定为误杀（拦截），小比例去广告则必须放行。
        assertTrue(HlsAdblockPipeline.isOverRemovalLimit(315, 694));
        assertTrue(HlsAdblockPipeline.isOverRemovalLimit(36, 100));
        assertFalse(HlsAdblockPipeline.isOverRemovalLimit(35, 100));
        assertFalse(HlsAdblockPipeline.isOverRemovalLimit(1, 10));
        // 无法判断总数时不拦截。
        assertFalse(HlsAdblockPipeline.isOverRemovalLimit(1, 0));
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

}
