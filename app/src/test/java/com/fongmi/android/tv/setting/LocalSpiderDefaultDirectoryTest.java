package com.fongmi.android.tv.setting;

import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** 本地脚本默认目录契约：默认 WebHTV/tmp，用户显式选过则尊重其选择。 */
public class LocalSpiderDefaultDirectoryTest {

    private static final String SOURCE =
            "app/src/main/java/com/fongmi/android/tv/setting/LocalSpiderSetting.java";

    @Test
    public void defaultsToSharedScriptDirectoryOnlyWhenUnset() throws Exception {
        Path path = Path.of(SOURCE);
        String source = Files.exists(path) ? Files.readString(path, StandardCharsets.UTF_8)
                : Files.readString(Path.of(SOURCE.substring("app/".length())), StandardCharsets.UTF_8);

        assertTrue("default dir must be shared script dir WebHTV/tmp",
                source.contains("Path.root(\"WebHTV\", \"tmp\").getAbsolutePath()"));
        assertTrue("must only prefill default when directory was never set",
                source.contains("Prefers.contains(KEY_DIR) ? Prefers.getString(KEY_DIR, \"\") : defaultDirectory()"));
        assertTrue("setDirectory must persist the user's choice",
                source.contains("Prefers.put(KEY_DIR, directory == null ? \"\" : directory)"));
    }
}
