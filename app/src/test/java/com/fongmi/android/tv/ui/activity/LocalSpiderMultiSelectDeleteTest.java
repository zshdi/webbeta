package com.fongmi.android.tv.ui.activity;

import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** 本地脚本多选删除契约：长按进选择态、单击勾选、批量删文件并同步常驻/站点。 */
public class LocalSpiderMultiSelectDeleteTest {

    private static final String SOURCE =
            "app/src/mobile/java/com/fongmi/android/tv/ui/activity/LocalSpiderActivity.java";

    @Test
    public void longPressShowsMenuWhichOffersMultiSelect() throws Exception {
        String source = read(SOURCE);
        assertTrue("must track selection mode", source.contains("private boolean selectionMode = false;"));
        assertTrue("must track selected paths", source.contains("private final Set<String> selectedPaths"));
        assertTrue("non-selection long press must keep original single-item menu", source.contains("showScriptMenu(file);"));
        assertTrue("selection long press must show multi-select menu", source.contains("showSelectionMenu();"));
        assertTrue("menu must offer multi-select entry", source.contains("getString(R.string.local_spider_multi_select)"));
        assertTrue("menu multi-select must enter selection", source.contains("else enterSelectionMode(file);"));
        assertTrue("selection menu must offer select all", source.contains("R.string.local_spider_select_all_files"));
        assertTrue("selection menu must offer delete selected", source.contains("R.string.local_spider_delete_selected"));
        assertTrue("selection menu must offer exit", source.contains("R.string.local_spider_exit_select"));
        assertTrue("click must toggle selection", source.contains("toggleSelection(file);"));
        assertTrue("selection must highlight item", source.contains("holder.itemView.setBackgroundColor(selected ?"));
    }

    @Test
    public void batchDeleteCleansRegistryAndSites() throws Exception {
        String source = read(SOURCE);
        int start = source.indexOf("private void deleteSelectedFiles()");
        assertTrue("deleteSelectedFiles must exist", start >= 0);
        String body = source.substring(start, source.indexOf("\n    }", start));
        assertTrue("must delete the file", body.contains("file.delete()"));
        assertTrue("must clear persistent registry", body.contains("LocalSpiderSetting.remove(path);"));
        assertTrue("must remove local site", body.contains("VodConfig.get().removeLocalSite(path);"));
        assertTrue("must report results", body.contains("local_spider_deleted_count"));
        assertTrue("must exit selection mode", body.contains("exitSelectionMode();"));
    }

    @Test
    public void backPressExitsSelectionFirst() throws Exception {
        String source = read(SOURCE);
        int start = source.indexOf("public void onBackPressed()");
        assertTrue("onBackPressed must exist", start >= 0);
        String body = source.substring(start, source.indexOf("\n    }", start));
        assertTrue("back must exit selection before finishing activity",
                body.indexOf("exitSelectionMode();") < body.indexOf("super.onBackPressed();"));
    }

    private static String read(String path) throws Exception {
        Path direct = Path.of(path);
        if (Files.exists(direct)) return Files.readString(direct, StandardCharsets.UTF_8);
        return Files.readString(Path.of(path.substring("app/".length())), StandardCharsets.UTF_8);
    }
}