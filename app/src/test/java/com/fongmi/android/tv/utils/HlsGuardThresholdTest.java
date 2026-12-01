package com.fongmi.android.tv.utils;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;

public class HlsGuardThresholdTest {

    /**
     * 两条规则：一条越界（删占比高）、一条正常。旧全局判定会让两条删除都作废；
     * 新逻辑只回退越界那条，正常规则的删除必须保留。
     */
    @Test
    public void overLimitRuleDoesNotCancelOtherRules() {
        // 20 正片 + 10 greedy + 2 ad-only：greedy 删 10/32≈31%，规则级上限 10% 越界；
        // ad-only 删 2/32≈6%，默认 35% 放行。
        String manifest = manifest(20, 10);
        HlsManifestCleaner.Rule greedy = HlsManifestCleaner.Rule.builder()
                .id("greedy")
                .playlistHostSuffixes(List.of("video.example.com"))
                .segmentUrlPatterns(List.of("greedy"))
                .minimumSignals(1)
                .removalRatio(0.1) // 越界，必须回退
                .build();
        HlsManifestCleaner.Rule normal = HlsManifestCleaner.Rule.builder()
                .id("normal")
                .playlistHostSuffixes(List.of("video.example.com"))
                .segmentUrlPatterns(List.of("ad-only"))
                .minimumSignals(1)
                .build();

        HlsManifestCleaner.Result result = HlsManifestCleaner.clean(
                "https://video.example.com/index.m3u8", manifest, List.of(greedy, normal));

        assertFalse(result.fallback());
        assertTrue(result.changed());
        assertFalse(result.manifest().contains("ad-only.ts"));
        assertTrue(result.manifest().contains("greedy-0.ts"));
        assertTrue(result.ruleCounts().containsKey("normal"));
        assertFalse(result.ruleCounts().containsKey("greedy"));
    }

    /** 规则级阈值放宽后，原本会被 35% 默认值拦下的删除可以放行。 */
    @Test
    public void ruleLevelRatioOverridesGlobalDefault() {
        String manifest = manifest(10, 0); // 4 广告 / 14 总 ≈ 28%
        HlsManifestCleaner.Rule tight = HlsManifestCleaner.Rule.builder()
                .id("tight")
                .playlistHostSuffixes(List.of("video.example.com"))
                .segmentUrlPatterns(List.of("ad-only"))
                .minimumSignals(1)
                .removalRatio(0.2) // 4/14≈28% > 20%，越界
                .build();
        HlsManifestCleaner.Result blocked = HlsManifestCleaner.clean(
                "https://video.example.com/index.m3u8", manifest, List.of(tight));
        assertTrue(blocked.ruleCounts().isEmpty());

        HlsManifestCleaner.Rule relaxed = HlsManifestCleaner.Rule.builder()
                .id("relaxed")
                .playlistHostSuffixes(List.of("video.example.com"))
                .segmentUrlPatterns(List.of("ad-only"))
                .minimumSignals(1)
                .removalRatio(0.5) // 放宽到 50%，放行
                .build();
        HlsManifestCleaner.Result passed = HlsManifestCleaner.clean(
                "https://video.example.com/index.m3u8", manifest, List.of(relaxed));
        assertTrue(passed.changed());
        assertFalse(passed.ruleCounts().isEmpty());
    }

    private static String manifest(int mainCount, int greedyCount) {
        StringBuilder sb = new StringBuilder("#EXTM3U\n");
        for (int i = 0; i < mainCount; i++) sb.append("#EXTINF:8.0,\nmain-").append(i).append(".ts\n");
        for (int i = 0; i < greedyCount; i++) sb.append("#EXTINF:4.0,\ngreedy-").append(i).append(".ts\n");
        for (int i = 0; i < 4; i++) sb.append("#EXTINF:4.0,\nad-only-").append(i).append(".ts\n");
        sb.append("#EXT-X-ENDLIST\n");
        return sb.toString();
    }
}