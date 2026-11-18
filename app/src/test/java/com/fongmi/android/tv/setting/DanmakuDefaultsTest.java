package com.fongmi.android.tv.setting;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertTrue;

public class DanmakuDefaultsTest {

    @Test
    public void danmakuSettingsUseTheRequestedDefaults() throws Exception {
        String source = read(Path.of("app", "src", "main", "java", "com", "fongmi", "android", "tv", "setting", "DanmakuSetting.java"));

        assertContainsAll(source,
                "public static final int DEFAULT_DISPLAY_LINES = 2;",
                "public static final float DEFAULT_SCROLL_GAP_RATIO = 1.4f;",
                "public static final int DEFAULT_COLOR_MODE = DanmakuConfig.COLOR_MODE_COLORFUL;",
                "public static final long DEFAULT_DURATION_MS = 10000L;");

        assertContainsAll(methodBody(source, "public static int getColorMode()", "public static void putColorMode("),
                "Prefers.getInt(\"danmaku_color_mode\", DEFAULT_COLOR_MODE)");
        assertContainsAll(methodBody(source, "public static long getDurationMs()", "public static void putDurationMs("),
                "Prefers.getLong(\"danmaku_duration\", DEFAULT_DURATION_MS)");
        assertContainsAll(methodBody(source, "public static float getScrollGapRatio()", "public static void putScrollGapRatio("),
                "Prefers.getFloat(\"danmaku_scroll_gap_ratio\", DEFAULT_SCROLL_GAP_RATIO)");

        assertContainsAll(methodBody(source, "public static int getDisplayLines()", "public static void putDisplayLines("),
                "legacy > 0 ? clampDisplayLines(legacy) : DEFAULT_DISPLAY_LINES");
        assertContainsAll(methodBody(source, "public static void resetAppearance()", "public static void resetTiming()"),
                "putColorMode(DEFAULT_COLOR_MODE)");
        assertContainsAll(methodBody(source, "public static void resetTiming()", "public static void resetDensity()"),
                "putDurationMs(DEFAULT_DURATION_MS)");
        assertContainsAll(methodBody(source, "public static void resetDensity()", "public static void resetDisplay()"),
                "putScrollGapRatio(DEFAULT_SCROLL_GAP_RATIO)");
        assertContainsAll(methodBody(source, "public static void resetDisplay()", "public static DanmakuConfig getConfig()"),
                "putScrollGapRatio(DEFAULT_SCROLL_GAP_RATIO)",
                "putDisplayLines(DEFAULT_DISPLAY_LINES)");
    }

    private static void assertContainsAll(String source, String... values) {
        for (String value : values) assertTrue("Missing: " + value, source.contains(value));
    }

    private static String methodBody(String source, String start, String end) {
        int from = source.indexOf(start);
        int to = source.indexOf(end, from);
        assertTrue("Missing method: " + start, from >= 0);
        assertTrue("Missing method boundary: " + end, to > from);
        return source.substring(from, to);
    }

    private static String read(Path path) throws Exception {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }
}
