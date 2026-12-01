package com.fongmi.android.tv.ui.dialog;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertTrue;

public class AdRuleEditDialogHlsTest {

    @Test
    public void mobileEditDialogExposesRuleKindAndHlsFields() throws Exception {
        String layout = read("app/src/mobile/res/layout/dialog_ad_rule_edit.xml");
        String dialog = read("app/src/mobile/java/com/fongmi/android/tv/ui/dialog/AdRuleEditDialog.java");

        assertTrue(layout.contains("android:id=\"@+id/ruleKindGroup\""));
        assertTrue(layout.contains("android:id=\"@+id/ruleKindWeb\""));
        assertTrue(layout.contains("android:id=\"@+id/ruleKindHls\""));
        assertTrue(layout.contains("android:id=\"@+id/playlistHosts\""));
        assertTrue(layout.contains("android:id=\"@+id/playlistHostRegex\""));
        assertTrue(dialog.contains("target.setPlaylistHostRegex(playlistHostRegex)"));
        assertTrue(layout.contains("android:id=\"@+id/blockMinSegments\""));
        assertTrue(layout.contains("android:id=\"@+id/blockMaxSegments\""));
        assertTrue(layout.contains("android:id=\"@+id/blockDurationFingerprints\""));
        assertTrue(layout.contains("android:id=\"@+id/blockFingerprintTolerance\""));
        assertTrue(dialog.contains("setBlockDurationFingerprints(text(binding.blockDurationFingerprints))"));
        assertTrue(dialog.contains("validFingerprints(rule.getBlockDurationFingerprints())"));
        assertTrue(dialog.contains("setRuleKind(hls ? UserAdRule.RULE_KIND_HLS : UserAdRule.RULE_KIND_WEB)"));
        assertTrue(dialog.contains("validateHlsNumbers(target)"));
    }

    @Test
    public void tvEditDialogExposesRuleKindAndHlsFields() throws Exception {
        String layout = read("app/src/leanback/res/layout/dialog_ad_rule_edit.xml");
        String dialog = read("app/src/leanback/java/com/fongmi/android/tv/ui/dialog/AdRuleEditDialog.java");

        assertTrue(layout.contains("android:id=\"@+id/ruleKindGroup\""));
        assertTrue(layout.contains("android:id=\"@+id/ruleKindHls\""));
        assertTrue(layout.contains("android:id=\"@+id/playlistHosts\""));
        assertTrue(layout.contains("android:id=\"@+id/playlistHostRegex\""));
        assertTrue(dialog.contains("wireTextDpadFocus(binding.playlistHostRegex"));
        assertTrue(layout.contains("android:id=\"@+id/blockRequireDiscontinuity\""));
        assertTrue(layout.contains("android:id=\"@+id/blockDurationFingerprints\""));
        assertTrue(layout.contains("android:id=\"@+id/blockFingerprintTolerance\""));
        assertTrue(dialog.contains("wireTextDpadFocus(binding.blockDurationFingerprints"));
        assertTrue(dialog.contains("wireTextDpadFocus(binding.hlsName"));
        assertTrue(dialog.contains("setRuleKind(hls ? UserAdRule.RULE_KIND_HLS : UserAdRule.RULE_KIND_WEB)"));
    }

    @Test
    public void manualHlsRulesAreCompiledAndIsolatedFromWebRules() throws Exception {
        String store = read("app/src/main/java/com/fongmi/android/tv/api/config/UserAdRuleStore.java");
        String config = read("app/src/main/java/com/fongmi/android/tv/api/config/HlsRuleConfig.java");

        assertTrue(store.contains(".filter(r -> !r.isHlsRule())"));
        assertTrue(store.contains("public static List<UserAdRule> hlsRules()"));
        assertTrue(config.contains("compileManualHlsRules(UserAdRuleStore.hlsRules()"));
    }

    private static String read(String file) throws Exception {
        Path root = Files.exists(Path.of("app")) ? Path.of("") : Path.of("..");
        return Files.readString(root.resolve(file), StandardCharsets.UTF_8).replace("\r\n", "\n");
    }
}