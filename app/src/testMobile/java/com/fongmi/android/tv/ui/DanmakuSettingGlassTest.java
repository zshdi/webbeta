package com.fongmi.android.tv.ui;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertTrue;

/** 弹幕设置面板必须显式套用玻璃主题，否则根背景一直是写死的紫蓝渐变。 */
public class DanmakuSettingGlassTest {

    @Test
    public void danmakuSheetAppliesGlassThemeOnBothHosts() throws Exception {
        Path root = findRepoRoot();
        Path dialog = root.resolve(Path.of("app", "src", "main", "java", "com", "fongmi", "android", "tv", "ui", "dialog", "DanmakuSettingDialog.java"));
        String src = Files.readString(dialog, StandardCharsets.UTF_8);
        int applies = count(src, "DialogGlassTheme.apply(binding.getRoot())");
        assertTrue("BottomSheet and SideSheet must both explicitly apply the glass theme to the panel root, found " + applies,
                applies >= 4); // 两处 host，每处立即 + post 各一次
        assertTrue("panel root must still declare the glass gradient",
                Files.readString(root.resolve(Path.of("app", "src", "mobile", "res", "layout", "dialog_danmaku_setting.xml")), StandardCharsets.UTF_8)
                        .contains("@drawable/shape_danmaku_setting_panel"));
    }

    private static int count(String text, String token) {
        int n = 0, i = 0;
        while ((i = text.indexOf(token, i)) >= 0) { n++; i += token.length(); }
        return n;
    }

    private static Path findRepoRoot() {
        Path p = Path.of("").toAbsolutePath();
        while (p != null && !Files.exists(p.resolve("app").resolve("src"))) p = p.getParent();
        if (p == null) throw new IllegalStateException("repo root not found");
        return p;
    }
}