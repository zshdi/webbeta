package com.fongmi.android.tv.api.config;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.fongmi.android.tv.bean.UserAdRule;
import com.fongmi.android.tv.utils.HlsAdblockPipeline;
import com.fongmi.android.tv.utils.HlsManifestCleaner;

import org.junit.Test;

import java.util.List;

public class ManualHlsRuleTest {

    @Test
    public void manualHlsRuleCompilesToBlockModeAndRemovesShortBlock() {
        UserAdRule manual = UserAdRule.createManual("xgplay 手动");
        manual.setPlaylistHosts(List.of("xgplay20.dibgrt.com"));
        manual.setBlockMinSegments("2");
        manual.setBlockMaxSegments("4");
        manual.setBlockMaxDuration("30");
        manual.setBlockRequireDiscontinuity(true);

        HlsManifestCleaner.Rule compiled = manual.toHlsAdRule().compile();
        HlsAdblockPipeline.Outcome outcome = HlsAdblockPipeline.apply(
                "https://xgplay20.dibgrt.com/55071/index.m3u8", manifest(), List.of(compiled), false);

        assertTrue(outcome.structured());
        assertFalse(outcome.manifest().contains("ad-1.ts"));
        assertFalse(outcome.manifest().contains("ad-2.ts"));
        assertFalse(outcome.manifest().contains("ad-3.ts"));
        assertTrue(outcome.manifest().contains("main-1.ts"));
        assertTrue(outcome.manifest().contains("main-2.ts"));
    }

    private static String manifest() {
        StringBuilder sb = new StringBuilder("#EXTM3U\n");
        for (int i = 1; i <= 10; i++) sb.append("#EXTINF:8.0,\nmain-").append(i).append(".ts\n");
        return sb.toString()
                + "#EXT-X-DISCONTINUITY\n"
                + "#EXTINF:4.0,\nad-1.ts\n"
                + "#EXTINF:4.0,\nad-2.ts\n"
                + "#EXTINF:4.0,\nad-3.ts\n"
                + "#EXT-X-ENDLIST\n";
    }
}