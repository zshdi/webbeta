package com.fongmi.android.tv.setting;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertTrue;

public class SitePlayerTypeTest {

    @Test
    public void siteCanParsePlayerTypeWithOriginalKernelRange() throws Exception {
        String site = read(Path.of("app", "src", "main", "java", "com", "fongmi", "android", "tv", "bean", "Site.java"));
        assertContainsAll(site,
                "@SerializedName(\"playerType\")",
                "private Integer playerType;",
                "public Integer getPlayerTypeOrNull()",
                "return playerType != null && PlayerSetting.isPlayer(playerType) ? playerType : PlayerSetting.NONE;");
        // Parcel 读写必须成对，否则跨进程播放服务的 Site 字段会错位
        assertTrue("playerType must be written to Parcel", site.contains("dest.writeValue(this.playerType);"));
        assertTrue("playerType must be read from Parcel", site.contains("this.playerType = (Integer) in.readValue(Integer.class.getClassLoader());"));
    }

    @Test
    public void resolveSitePlayerUsesSiteFieldOnlyWhenPresentAndValid() throws Exception {
        String playerSetting = read(Path.of("app", "src", "main", "java", "com", "fongmi", "android", "tv", "setting", "PlayerSetting.java"));
        assertContainsAll(playerSetting,
                "public static int resolveSitePlayer(int fallback, Integer sitePlayerType)",
                "return sitePlayerType != null && isPlayer(sitePlayerType) ? sitePlayerType : resolvePlayer(fallback);");
        // 取值范围沿用原有内核常量，不新增/重排
        assertContainsAll(playerSetting,
                "public static final int EXO = 0;",
                "public static final int IJK = 1;",
                "public static final int SYSTEM = 2;",
                "public static final int MPV = 3;");
    }

    @Test
    public void bothVideoActivitiesApplySitePlayerTypeOverride() throws Exception {
        for (String path : new String[]{
                "app/src/mobile/java/com/fongmi/android/tv/ui/activity/VideoActivity.java",
                "app/src/leanback/java/com/fongmi/android/tv/ui/activity/VideoActivity.java"}) {
            String source = read(Path.of(path));
            assertTrue(path + " must apply the site playerType as kernel override",
                    source.contains("PlayerSetting.resolveSitePlayer(fallback, getSite().getPlayerTypeOrNull())"));
            assertTrue(path + " must still fall back to remembered/global kernel",
                    source.contains("mHistory.getPlaybackPlayerOrDefault(kernelFlag())"));
        }
    }

    @Test
    public void cspSiteInjectionKeepsPlayerType() throws Exception {
        String csp = read(Path.of("app", "src", "main", "java", "com", "fongmi", "android", "tv", "setting", "CustomCspSetting.java"));
        assertTrue("CSP site injection must carry playerType into the parsed Site",
                csp.contains("site.setPlayerType(getPlayerType());"));
    }

    @Test
    public void liveCanParsePlayerTypeWithNullSentinel() throws Exception {
        String live = read(Path.of("app", "src", "main", "java", "com", "fongmi", "android", "tv", "bean", "Live.java"));
        assertContainsAll(live,
                "@SerializedName(\"playerType\")",
                "private Integer playerType;",
                "public Integer getPlayerTypeOrNull()");
    }

    @Test
    public void bothLiveActivitiesApplyLivePlayerTypeOverride() throws Exception {
        for (String path : new String[]{
                "app/src/mobile/java/com/fongmi/android/tv/ui/activity/LiveActivity.java",
                "app/src/leanback/java/com/fongmi/android/tv/ui/activity/LiveActivity.java"}) {
            String source = read(Path.of(path));
            assertTrue(path + " must apply the live playerType as kernel override",
                    source.contains("PlayerSetting.resolveSitePlayer(fallback, live == null ? null : live.getPlayerTypeOrNull())"));
            assertTrue(path + " must fall back to the global setting when the field is absent",
                    source.contains("int fallback = PlayerSetting.getPlayer();"));
            assertTrue(path + " must apply on source switch",
                    source.contains("LiveConfig.get().setHome(item);\n        applyLivePlayerKernel();"));
            assertTrue(path + " must apply when the playback service connects",
                    source.contains("applyLivePlayerKernel();\n        setPlayerKernel();"));
        }
    }

    @Test
    public void tmdbInlinePlaybackAppliesSitePlayerTypeOverride() throws Exception {
        String source = read(Path.of("app", "src", "main", "java", "com", "fongmi", "android", "tv", "ui", "activity", "TmdbDetailActivity.java"));
        assertTrue("inline playback must resolve the kernel with the site playerType",
                source.contains("PlayerSetting.resolveSitePlayer(fallback, VodConfig.get().getSite(getKeyText()).getPlayerTypeOrNull())"));
        assertTrue("inline playback must still fall back to remembered/global kernel",
                source.contains("history.getPlaybackPlayerOrDefault(inlineKernelFlag())"));
    }

    private static void assertContainsAll(String source, String... values) {
        for (String value : values) assertTrue("Missing: " + value, source.contains(value));
    }

    private static String read(Path path) throws Exception {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }
}
