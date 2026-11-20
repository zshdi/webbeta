package com.fongmi.android.tv.ui.dialog;
import org.junit.Test;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertFalse;

/**
 * 窗口尺寸/背景必须在 show() 之前定好。WindowManager 在 addView 时按当时的 LayoutParams
 * 计算居中位置；放到 onShow 里再改参数会让窗口先定位一次再重新居中，表现为弹窗
 * 「跳到居中位置」。LightDialog（弹窗透明度等）与 ThemeColorPickerDialog（自定义取色）
 * 都曾踩过这个坑。
 */
public class DialogWindowParamsBeforeShowTest {
    private static String read(String path) throws Exception {
        return new String(Files.readAllBytes(Path.of(path)), StandardCharsets.UTF_8);
    }

    @Test
    public void lightDialogAppliesWindowParamsBeforeShow() throws Exception {
        String source = read("src/main/java/com/fongmi/android/tv/ui/dialog/LightDialog.java");
        int apply = source.indexOf("applyWindow(dialog, context, landFactor");
        int bind = source.indexOf("ThemeController.bindDialog(dialog)", apply);
        int onShow = source.indexOf("dialog.setOnShowListener", apply);
        assertTrue("applyWindow must be present", apply >= 0);
        assertTrue("bindDialog must follow applyWindow before show", bind > apply);
        assertTrue("window params must be applied before the show callback is registered",
                onShow > bind);
        assertFalse("applyWindow must not runs inside the show callback",
                source.substring(onShow).contains("applyWindow(dialog"));
    }

    @Test
    public void colorPickerSetsWindowBackgroundBeforeShow() throws Exception {
        String source = read("src/main/java/com/fongmi/android/tv/theme/ThemeColorPickerDialog.java");
        int create = source.indexOf(".create();");
        int setBg = source.indexOf("dialog.getWindow().setBackgroundDrawable", create);
        int onShow = source.indexOf("dialog.setOnShowListener", create);
        assertTrue("create() must be present", create >= 0);
        assertTrue("window background must be set after create()", setBg > create);
        assertTrue("window background must be set before the show callback",
                onShow > setBg);
        assertFalse("the show callback must not set the window background again",
                source.substring(onShow).contains("setBackgroundDrawable"));
    }
}