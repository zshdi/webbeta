package com.fongmi.android.tv.ui.dialog;
import org.junit.Test;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.Assert.assertTrue;
public class ChoiceDialogFirstFrameContractTest {
    @Test
    public void choiceDialogUsesTransparentWindowThemeToAvoidFirstFrameFlash() throws Exception {
        String source = new String(Files.readAllBytes(
                Path.of("src/main/java/com/fongmi/android/tv/ui/dialog/ChoiceDialog.java")), StandardCharsets.UTF_8);
        assertTrue("ChoiceDialog must construct its Dialog with the transparent window theme so the "
                        + "first frame never inherits the blue activity windowBackground",
                source.contains("new Dialog(requireContext(), R.style.Theme_WebHTV_TransparentDialog)"));
    }

    @Test
    public void transparentDialogThemeClearsAllWindowBackgrounds() throws Exception {
        String styles = new String(Files.readAllBytes(
                Path.of("src/main/res/values/styles.xml")), StandardCharsets.UTF_8).replace("\r\n", "\n");
        int start = styles.indexOf("<style name=\"Theme.WebHTV.TransparentDialog\"");
        assertTrue("Theme.WebHTV.TransparentDialog must be defined", start >= 0);
        String theme = styles.substring(start, styles.indexOf("</style>", start));
        assertTrue("windowBackground must be transparent",
                theme.contains("<item name=\"android:windowBackground\">@android:color/transparent</item>"));
        assertTrue("colorBackground must be transparent",
                theme.contains("<item name=\"android:colorBackground\">@android:color/transparent</item>"));
        assertTrue("colorBackgroundFloating must be transparent",
                theme.contains("<item name=\"android:colorBackgroundFloating\">@android:color/transparent</item>"));
    }

    @Test
    public void stackedSubmenuDropsDimButStandaloneDialogKeepsIt() throws Exception {
        String source = new String(Files.readAllBytes(
                Path.of("src/main/java/com/fongmi/android/tv/ui/dialog/ChoiceDialog.java")), StandardCharsets.UTF_8);
        assertTrue("dim must be conditional on being stacked over another dialog",
                source.contains("boolean overDialog = getParentFragment() instanceof DialogFragment"));
        assertTrue("stacked submenu must clear dim",
                source.contains("if (overDialog) window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)"));
        assertTrue("standalone dialog must keep dim",
                source.contains("else window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)"));
    }
}
