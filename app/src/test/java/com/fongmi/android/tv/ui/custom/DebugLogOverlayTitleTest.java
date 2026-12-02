package com.fongmi.android.tv.ui.custom;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertTrue;

public class DebugLogOverlayTitleTest {

    @Test
    public void overlayUsesChineseTitleMapping() throws Exception {
        String source = new String(Files.readAllBytes(findMainJavaPath().resolve(
                Path.of("com", "fongmi", "android", "tv", "ui", "custom", "DebugLogOverlay.java"))), StandardCharsets.UTF_8);
        assertTrue("overlay must map exo-hls-adblock to Chinese title",
                source.contains("{\"exo-hls-adblock\", \"HLS广告过滤\"}"));
        assertTrue("overlay must map tmdb to Chinese title",
                source.contains("{\"tmdb\", \"TMDB元数据\"}"));
        assertTrue("overlay must keep prefix fallback for new tags",
                source.contains("t.startsWith(\"exo-\")") && source.contains("\"ExoPlayer事件\""));
        assertTrue("unknown tags must be preserved as-is",
                source.contains("return tag;"));
        assertTrue("card summary must use the title mapping instead of raw tag",
                source.contains("summary.setText(titleOf(tag) +"));
    }

    private static Path findMainJavaPath() {
        Path moduleRelative = Path.of("src", "main", "java");
        if (Files.exists(moduleRelative)) return moduleRelative;
        return Path.of("app", "src", "main", "java");
    }
}
