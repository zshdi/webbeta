package com.fongmi.android.tv.dialog;
import org.junit.Test;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertFalse;

/** 一键同步默认只勾选「搜索记录」「观看记录」，其余项默认不选。 */
public class OneKeySyncDefaultSelectionTest {

    private static String read(String path) throws Exception {
        return new String(Files.readAllBytes(Path.of(path)), StandardCharsets.UTF_8);
    }

    /** 从 XML 中取某个 checkbox 的整段定义。 */
    private static String checkbox(String xml, String id) {
        String anchor = "android:id=\"@+id/" + id + "\"";
        int start = xml.indexOf(anchor);
        assertTrue("checkbox must exist: " + id, start >= 0);
        int end = xml.indexOf("/>", start);
        return xml.substring(start, end);
    }

    @Test
    public void onlySearchAndHistoryAreCheckedInLayout() throws Exception {
        String xml = read("src/main/res/layout/dialog_one_key_sync.xml");
        String[] ids = {"config", "spider", "mpvConfig", "loginState", "webHome",
                "search", "history", "keep", "follow", "settings", "remoteRelay"};
        for (String id : ids) {
            boolean checked = checkbox(xml, id).contains("android:checked=\"true\"");
            boolean expected = id.equals("search") || id.equals("history");
            assertEqualsChecked(id, expected, checked);
        }
    }

    @Test
    public void syncOptionsDefaultsMatchLayout() throws Exception {
        String source = read("src/main/java/com/fongmi/android/tv/bean/SyncOptions.java");
        assertTrue("search must default true",
                source.contains("private boolean search = true;"));
        assertTrue("history must default true",
                source.contains("private boolean history = true;"));
        for (String field : new String[]{"config", "spider", "keep", "webHome", "settings", "loginState"}) {
            assertFalse(field + " must not default true",
                    source.contains("private boolean " + field + " = true;"));
        }
    }

    private static void assertEqualsChecked(String id, boolean expected, boolean actual) {
        if (expected != actual) {
            throw new AssertionError(id + " expected checked=" + expected + " but was " + actual);
        }
    }
}