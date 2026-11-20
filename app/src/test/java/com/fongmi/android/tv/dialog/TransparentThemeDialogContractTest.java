package com.fongmi.android.tv.dialog;
import org.junit.Test;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.Assert.assertTrue;

/**
 * 主题色彩编辑器与自定义取色窗口必须用透明窗口主题构造：window 首帧背景取自 theme 的
 * windowBackground，默认是蓝灰色，会在代码把背景换成目标面板色之前先闪一帧蓝。
 */
public class TransparentThemeDialogContractTest {
    private static void assertUsesTransparentTheme(String path, String needle) throws Exception {
        String source = new String(Files.readAllBytes(Path.of(path)), StandardCharsets.UTF_8);
        assertTrue(path + " must use the transparent window theme to avoid the first-frame blue flash",
                source.contains(needle));
    }

    @Test
    public void themeDialogLeanbackUsesTransparentTheme() throws Exception {
        assertUsesTransparentTheme(
                "src/leanback/java/com/fongmi/android/tv/ui/dialog/ThemeDialog.java",
                "new WebHtvAlertDialogBuilder(requireContext(), R.style.Theme_WebHTV_TransparentDialog)");
    }

    @Test
    public void themeDialogMobileUsesTransparentTheme() throws Exception {
        assertUsesTransparentTheme(
                "src/mobile/java/com/fongmi/android/tv/ui/dialog/ThemeDialog.java",
                "new WebHtvAlertDialogBuilder(requireContext(), R.style.Theme_WebHTV_TransparentDialog)");
    }

    @Test
    public void colorPickerUsesTransparentTheme() throws Exception {
        assertUsesTransparentTheme(
                "src/main/java/com/fongmi/android/tv/theme/ThemeColorPickerDialog.java",
                "new WebHtvAlertDialogBuilder(context, R.style.Theme_WebHTV_TransparentDialog)");
    }
}