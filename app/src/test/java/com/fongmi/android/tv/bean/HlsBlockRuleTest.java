package com.fongmi.android.tv.bean;

import com.fongmi.android.tv.utils.HlsManifestCleaner;
import com.google.gson.Gson;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class HlsBlockRuleTest {

    private static final String BASE_URL = "https://video.example.com/index.m3u8";

    private static final String MANIFEST = "#EXTM3U\n"
            + "#EXT-X-TARGETDURATION:10\n"
            + "#EXTINF:10.0,\nmain-1.ts\n"
            + "#EXT-X-DISCONTINUITY\n"
            + "#EXTINF:8.0,\nad-1.ts\n"
            + "#EXTINF:8.0,\nad-2.ts\n"
            + "#EXT-X-DISCONTINUITY\n"
            + "#EXTINF:10.0,\nmain-2.ts\n"
            + "#EXTINF:10.0,\nmain-3.ts\n"
            + "#EXTINF:10.0,\nmain-4.ts\n"
            + "#EXTINF:10.0,\nmain-5.ts\n"
            + "#EXT-X-ENDLIST\n";

    @Test
    public void blockRuleFromJsonRemovesMiddleShortBlock() {
        String json = "{"
                + "\"id\":\"block.middle.v1\","
                + "\"playlistHostSuffixes\":[\"video.example.com\"],"
                + "\"blockMode\":true,"
                + "\"blockRequireDiscontinuity\":true,"
                + "\"blockMinSegments\":2,"
                + "\"blockMaxSegments\":12,"
                + "\"blockMinDuration\":5,"
                + "\"blockMaxDuration\":30,"
                + "\"blockSkipFirst\":true,"
                + "\"blockSkipLast\":true,"
                + "\"enabled\":true"
                + "}";
        HlsAdRule rule = new Gson().fromJson(json, HlsAdRule.class);

        HlsManifestCleaner.Result result = HlsManifestCleaner.clean(BASE_URL, MANIFEST, List.of(rule.compile()));

        assertTrue(result.changed());
        assertEquals(2, result.removedSegments());
        assertFalse(result.manifest().contains("ad-1.ts"));
        assertFalse(result.manifest().contains("ad-2.ts"));
        assertTrue(result.manifest().contains("main-1.ts"));
        assertTrue(result.manifest().contains("main-5.ts"));
    }

    @Test
    public void blockRuleMatchesAnyOfMultipleDomains() {
        String json = "{"
                + "\"id\":\"block.multihost.v1\","
                + "\"playlistHostSuffixes\":[\"other.example.com\",\"video.example.com\"],"
                + "\"blockMode\":true,"
                + "\"blockMinSegments\":2,"
                + "\"blockMaxSegments\":12,"
                + "\"blockMaxDuration\":30"
                + "}";
        HlsAdRule rule = new Gson().fromJson(json, HlsAdRule.class);

        HlsManifestCleaner.Result result = HlsManifestCleaner.clean(BASE_URL, MANIFEST, List.of(rule.compile()));

        assertTrue(result.changed());
        assertFalse(result.manifest().contains("ad-1.ts"));
    }

    @Test
    public void blockRuleDoesNotAffectOtherDomain() {
        String json = "{"
                + "\"id\":\"block.other.v1\","
                + "\"playlistHostSuffixes\":[\"other.example.com\"],"
                + "\"blockMode\":true,"
                + "\"blockMinSegments\":2,"
                + "\"blockMaxSegments\":12,"
                + "\"blockMaxDuration\":30"
                + "}";
        HlsAdRule rule = new Gson().fromJson(json, HlsAdRule.class);

        HlsManifestCleaner.Result result = HlsManifestCleaner.clean(BASE_URL, MANIFEST, List.of(rule.compile()));

        assertFalse(result.changed());
        assertTrue(result.manifest().contains("ad-1.ts"));
    }

    @Test
    public void fingerprintNarrowsBlockMatch() {
        String json = "{"
                + "\"id\":\"block.fingerprint.v1\","
                + "\"playlistHostSuffixes\":[\"video.example.com\"],"
                + "\"blockMode\":true,"
                + "\"blockMinSegments\":2,"
                + "\"blockMaxSegments\":12,"
                + "\"blockDurationFingerprints\":[16.0],"
                + "\"blockFingerprintTolerance\":0.5,"
                + "\"blockSkipLast\":true"
                + "}";
        HlsAdRule rule = new Gson().fromJson(json, HlsAdRule.class);

        HlsManifestCleaner.Result hit = HlsManifestCleaner.clean(BASE_URL, MANIFEST, List.of(rule.compile()));
        assertTrue(hit.changed());
        assertFalse(hit.manifest().contains("ad-2.ts"));
    }

    @Test
    public void overRemovalLimitFallsBackToOriginal() {
        String manifest = "#EXTM3U\n"
                + "#EXTINF:10.0,\nmain-1.ts\n"
                + "#EXT-X-DISCONTINUITY\n"
                + "#EXTINF:8.0,\nad-1.ts\n"
                + "#EXTINF:8.0,\nad-2.ts\n"
                + "#EXTINF:8.0,\nad-3.ts\n"
                + "#EXTINF:8.0,\nad-4.ts\n"
                + "#EXT-X-DISCONTINUITY\n"
                + "#EXTINF:10.0,\nmain-2.ts\n"
                + "#EXTINF:10.0,\nmain-3.ts\n"
                + "#EXT-X-ENDLIST\n";
        String json = "{"
                + "\"id\":\"block.unsafe.v1\","
                + "\"playlistHostSuffixes\":[\"video.example.com\"],"
                + "\"blockMode\":true,"
                + "\"blockMinSegments\":2,"
                + "\"blockMaxSegments\":12,"
                + "\"blockMaxDuration\":60"
                + "}";
        HlsAdRule rule = new Gson().fromJson(json, HlsAdRule.class);

        HlsManifestCleaner.Result result = HlsManifestCleaner.clean(BASE_URL, manifest, List.of(rule.compile()));

        assertFalse(result.changed());
        assertTrue(result.fallback());
        assertTrue(result.manifest().contains("ad-1.ts"));
    }

    @Test
    public void manualRuleBridgesDurationFingerprints() {
        UserAdRule manual = UserAdRule.createManual("manual-fp");
        manual.setRuleKind(UserAdRule.RULE_KIND_HLS);
        manual.setPlaylistHosts(List.of("video.example.com"));
        manual.setBlockMinSegments("2");
        manual.setBlockMaxSegments("12");
        manual.setBlockDurationFingerprints("16.0356, 22.5");
        manual.setBlockFingerprintTolerance("0.5");

        HlsAdRule compiled = manual.toHlsAdRule();
        HlsManifestCleaner.Result result = HlsManifestCleaner.clean(
                BASE_URL, MANIFEST, List.of(compiled.compile()));

        assertTrue(result.changed());
        assertFalse(result.manifest().contains("ad-1.ts"));
        assertFalse(result.manifest().contains("ad-2.ts"));
    }

    @Test
    public void manualRuleFingerprintsAcceptMixedSeparators() {
        UserAdRule manual = UserAdRule.createManual("manual-fp-sep");
        manual.setRuleKind(UserAdRule.RULE_KIND_HLS);
        manual.setPlaylistHosts(List.of("video.example.com"));
        manual.setBlockMinSegments("2");
        manual.setBlockMaxSegments("12");
        // 中文逗号 + 空格混合分隔，16.0356 命中 16 秒广告块
        manual.setBlockDurationFingerprints("99.0，16.0356 22.5");

        HlsManifestCleaner.Result result = HlsManifestCleaner.clean(
                BASE_URL, MANIFEST, List.of(manual.toHlsAdRule().compile()));

        assertTrue(result.changed());
        assertFalse(result.manifest().contains("ad-1.ts"));
    }

    @Test
    public void manualRulePlaylistHostRegexAloneMatchesScope() {
        UserAdRule manual = UserAdRule.createManual("manual-host-regex");
        manual.setRuleKind(UserAdRule.RULE_KIND_HLS);
        // 不填后缀，只用正则匹配播放列表域名
        manual.setPlaylistHostRegex(List.of(".*\\.example\\.com"));
        manual.setBlockMinSegments("2");
        manual.setBlockMaxSegments("12");

        HlsManifestCleaner.Result result = HlsManifestCleaner.clean(
                BASE_URL, MANIFEST, List.of(manual.toHlsAdRule().compile()));

        assertTrue(result.changed());
        assertFalse(result.manifest().contains("ad-1.ts"));
    }

    @Test(expected = IllegalArgumentException.class)
    public void blockSegmentRangeBeyondSafetyCapIsRejected() {
        String json = "{"
                + "\"id\":\"block.huge.v1\","
                + "\"playlistHostSuffixes\":[\"video.example.com\"],"
                + "\"blockMode\":true,"
                + "\"blockMaxSegments\":999"
                + "}";
        new Gson().fromJson(json, HlsAdRule.class).compile();
    }
}
