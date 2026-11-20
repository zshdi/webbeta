package com.fongmi.android.tv.theme;

import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 玻璃弹窗底色/透明度设置必须真正接入全部弹窗入口：偏好层、识别与重建工具、
 * BottomSheet 与其它 Dialog 的注入点、以及两端的外观设置行。
 *
 * <p>此前这一族面板的背景是写死的紫蓝渐变，ThemeBinder 的 baseline 角色色路径碰不到，
 * 用户改「主题色彩」毫无反应。本测试锁定新增的第二条通道没有被后续改动悄悄断掉。
 */
public class DialogGlassThemeTest {

    @Test
    public void settingExposesGlassColorAndAlphaPreferences() throws Exception {
        String setting = read("src/main/java/com/fongmi/android/tv/setting/Setting.java");
        assertTrue(setting.contains("public static int getDialogGlassColor()"));
        assertTrue(setting.contains("public static void putDialogGlassColor(int color)"));
        assertTrue(setting.contains("public static int getDialogGlassAlpha()"));
        assertTrue(setting.contains("public static void putDialogGlassAlpha(int alpha)"));
        assertTrue(setting.contains("Prefers.getInt(\"dialog_glass_color\", DIALOG_GLASS_DEFAULT_COLOR)"));
        assertTrue(setting.contains("Prefers.getInt(\"dialog_glass_alpha\", DIALOG_GLASS_DEFAULT_ALPHA)"));
        // 出厂默认：黑底 100% 完全不透明
        assertTrue(setting.contains("DIALOG_GLASS_DEFAULT_COLOR = Color.BLACK"));
        assertTrue(setting.contains("DIALOG_GLASS_DEFAULT_ALPHA = 100"));
    }

    @Test
    public void glassThemeRecognizesTheThreeHardcodedGradientStops() throws Exception {
        String source = read("src/main/java/com/fongmi/android/tv/theme/DialogGlassTheme.java");
        assertTrue(source.contains("Color.parseColor(\"#2F315E\")"));
        assertTrue(source.contains("Color.parseColor(\"#282955\")"));
        assertTrue(source.contains("Color.parseColor(\"#303463\")"));
        // 默认必须零改动，否则未设置的用户会看到外观漂移。
        assertTrue(source.contains("if (color == -1 && alpha == -1) return;"));
        assertTrue(source.contains("public static void invalidate()"));
        assertTrue(source.contains("instanceof GradientDrawable"));
        assertTrue(source.contains("ColorUtils.setAlphaComponent"));
        // stroke getter 是 API 29 才公开的，CI 用 API 28 平台编译；必须走反射而非直接调用。
        assertTrue(source.contains("getMethod(\"getStrokeWidth\")"));
        assertTrue(source.contains("getMethod(\"getStrokeColor\")"));
        assertTrue("must not call API29 getStrokeWidth directly", !source.contains("source.getStrokeWidth()"));
        assertTrue("must not call API29 getStrokeColor directly", !source.contains("source.getStrokeColor()"));
        // 识别渐变 stop 时必须抹掉 base 的 alpha（Color.parseColor 带 FF），
        // 否则 0x00xxxxxx 永远不等于 0xFFxxxxxx，识别恒失败、覆盖完全无效。
        assertTrue("base color comparison must mask alpha",
                source.contains("rgb == (base & 0x00FFFFFF)"));
        // 顶部白色高光层必须一并抹成全透明，否则纯黑背景顶部泛灰、看起来像渐变。
        assertTrue("glass highlight scrim must be neutralized",
                source.contains("isGlassScrim(colors)") && source.contains("new int[]{Color.TRANSPARENT, Color.TRANSPARENT}"));
    }

    @Test
    public void everyDialogEntryPointAppliesTheGlassOverride() throws Exception {
        String controller = read("src/main/java/com/fongmi/android/tv/theme/ThemeController.java");
        assertTrue(controller.contains("DialogGlassTheme.apply(decorView)"));
        // AlertController 在 show() 时才挂内容，必须 post 一次补上。
        assertTrue(controller.contains("decorView.post(() -> DialogGlassTheme.apply(decorView))"));
        String sheet = read("src/main/java/com/fongmi/android/tv/ui/dialog/BaseBottomSheetDialog.java");
        assertTrue(sheet.contains("DialogGlassTheme.apply("));
        // 全屏选集面板继承 AppCompatDialogFragment，不走上面两个基类，必须单独注入。
        String episodeList = read("src/mobile/java/com/fongmi/android/tv/ui/dialog/EpisodeListDialog.java");
        assertTrue("fullscreen episode list must apply glass theme",
                episodeList.contains("DialogGlassTheme.apply(view)"));
    }

    @Test
    public void bothThemeDialogsExposeDialogAppearanceRows() throws Exception {
        for (String flavour : new String[]{"mobile", "leanback"}) {
            String theme = read("src/" + flavour + "/java/com/fongmi/android/tv/ui/dialog/ThemeDialog.java");
            assertTrue(flavour + " ThemeDialog must expose the dialog colour row",
                    theme.contains("R.string.setting_dialog_glass_color"));
            assertTrue(flavour + " ThemeDialog must expose the dialog opacity row",
                    theme.contains("R.string.setting_dialog_glass_alpha"));
            assertTrue(flavour + " ThemeDialog must expose the control text colour row",
                    theme.contains("R.string.setting_control_text_color"));
            assertTrue(flavour + " must invalidate cached backgrounds after a change",
                    theme.contains("DialogGlassTheme.invalidate()"));
            // 三行已从外观与语言移到主题色彩，旧位置不得残留。
            String appearance = read("src/" + flavour + "/java/com/fongmi/android/tv/ui/dialog/AppearanceDialog.java");
            assertTrue(flavour + " AppearanceDialog must no longer expose dialog colour row",
                    !appearance.contains("setting_dialog_glass_color"));
            assertTrue(flavour + " AppearanceDialog must no longer expose control text colour row",
                    !appearance.contains("setting_control_text_color"));
        }
    }

    @Test
    public void allLocalesShipTheNewLabels() throws Exception {
        String[] locales = {"values", "values-zh-rCN", "values-zh-rTW"};
        for (String locale : locales) {
            String strings = read("src/main/res/" + locale + "/strings.xml");
            assertTrue(locale + " missing dialog glass colour label",
                    strings.contains("name=\"setting_dialog_glass_color\""));
            assertTrue(locale + " missing dialog glass alpha label",
                    strings.contains("name=\"setting_dialog_glass_alpha\""));
            assertTrue(locale + " missing dialog glass black label",
                    strings.contains("name=\"setting_dialog_glass_color_black\""));
        }
    }

    @Test
    public void cornerRadiiAreReadReflectivelyToAvoidCloneNpe() throws Exception {
        String source = read("src/main/java/com/fongmi/android/tv/theme/DialogGlassTheme.java");
        // API 28 及部分设备：只设了统一 radius 时 getCornerRadii() 内部 null.clone() 抛 NPE，
        // 曾导致搜索页站点下拉崩溃。必须走反射 + try/catch，禁止直接调用。
        assertTrue("corner radii must be read via reflection helper",
                source.contains("getMethod(\"getCornerRadii\")") && source.contains("applyCorners("));
        assertTrue("reflected call must be guarded", source.contains("catch (Exception ignored)"));
        assertTrue("must not call getCornerRadii() directly", !source.contains("source.getCornerRadii()"));
    }

    @Test
    public void controlTextColorLabelsExistInAllLocales() throws Exception {
        String[] locales = {"values", "values-zh-rCN", "values-zh-rTW"};
        for (String locale : locales) {
            String strings = read("src/main/res/" + locale + "/strings.xml");
            assertTrue(locale + " missing control text colour label",
                    strings.contains("name=\"setting_control_text_color\""));
            assertTrue(locale + " missing control text colour default label",
                    strings.contains("name=\"setting_control_text_color_default\""));
        }
    }

    private static String read(String path) throws Exception {
        Path root = Files.exists(Path.of("src")) ? Path.of("") : Path.of("app");
        return Files.readString(root.resolve(path), StandardCharsets.UTF_8);
    }
}