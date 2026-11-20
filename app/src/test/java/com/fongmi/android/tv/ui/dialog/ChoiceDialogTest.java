package com.fongmi.android.tv.ui.dialog;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class ChoiceDialogTest {

    @Test
    public void clearsWindowBackgroundBeforeShowToAvoidFirstFrameFlash() throws Exception {
        String source = new String(Files.readAllBytes(
                Path.of("src/main/java/com/fongmi/android/tv/ui/dialog/ChoiceDialog.java")), StandardCharsets.UTF_8);
        int onCreate = source.indexOf("public Dialog onCreateDialog(");
        int onStart = source.indexOf("public void onStart()");
        assertTrue("onCreateDialog must exist", onCreate >= 0);
        String createBody = source.substring(onCreate, onStart > onCreate ? onStart : source.length());
        assertTrue("ChoiceDialog must clear the inherited window background inside onCreateDialog "
                        + "(before show), otherwise the first frame flashes the activity's blue default background",
                createBody.contains("window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT))"));
    }

    @Test
    public void lightDialogClearsWindowBackgroundBeforeShowToAvoidTvFirstFrameFlash() throws Exception {
        String source = new String(Files.readAllBytes(
                Path.of("src/main/java/com/fongmi/android/tv/ui/dialog/LightDialog.java")), StandardCharsets.UTF_8);
        int create = source.indexOf("private static Dialog createInternal(");
        int showListener = source.indexOf("dialog.setOnShowListener(", create);
        assertTrue("createInternal must exist", create >= 0);
        assertTrue("onShow listener must exist after create", showListener > create);
        String beforeShow = source.substring(create, showListener);
        assertTrue("LightDialog (appearance/language panel) must clear the inherited window background "
                        + "before show, otherwise the TV first frame flashes the activity's blue windowBackground",
                beforeShow.contains("window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT))"));
    }
    @Test
    public void keepsFocusedItemInsideViewportWhenMovingDown() {
        assertEquals(84, ChoiceDialog.calculateItemScrollY(0, 240, 540, 270, 324));
        assertEquals(262, ChoiceDialog.calculateItemScrollY(84, 240, 540, 448, 502));
    }

    @Test
    public void scrollsBackWhenMovingUpAndClampsToContent() {
        assertEquals(120, ChoiceDialog.calculateItemScrollY(180, 240, 540, 120, 174));
        assertEquals(0, ChoiceDialog.calculateItemScrollY(20, 240, 200, 0, 54));
        assertEquals(300, ChoiceDialog.calculateItemScrollY(999, 240, 540, 300, 354));
    }

    @Test
    public void doesNotScrollAlreadyVisibleItems() {
        assertEquals(40, ChoiceDialog.calculateItemScrollY(40, 240, 540, 80, 134));
    }
}
