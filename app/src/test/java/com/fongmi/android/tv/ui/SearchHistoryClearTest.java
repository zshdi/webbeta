package com.fongmi.android.tv.ui;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.Assert.assertTrue;

/**
 * 搜索历史一键清空的静态契约：两端 RecordAdapter 提供 clear() 并持久化，
 * TV 首页搜索界面与手机搜索界面均接线到对应入口。
 */
public class SearchHistoryClearTest {

    private static String read(String relative) throws IOException {
        Path path = Paths.get("app", relative.split("/"));
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private static void assertContains(String source, String needle, String message) {
        assertTrue(message, source.contains(needle));
    }

    @Test
    public void tvRecordAdapterClearsAndPersists() throws IOException {
        String source = read("src/leanback/java/com/fongmi/android/tv/ui/adapter/RecordAdapter.java");
        assertContains(source, "listener.onDataChanged(getItemCount());\n        Setting.putKeyword(App.gson().toJson(mItems));", "TV add() 应持久化新增历史");
        assertContains(source, "public void clear()", "TV RecordAdapter 应提供 clear()");
        assertContains(source, "mItems.clear()", "clear() 应清空内存列表");
        assertContains(source, "Setting.putKeyword(\"\")", "clear() 应持久化空历史");
        assertContains(source, "listener.onDataChanged(0)", "clear() 应通知界面刷新");
    }

    @Test
    public void mobileRecordAdapterClearsAndPersists() throws IOException {
        String source = read("src/mobile/java/com/fongmi/android/tv/ui/adapter/RecordAdapter.java");
        assertContains(source, "public void clear()", "Mobile RecordAdapter 应提供 clear()");
        assertContains(source, "mItems.clear()", "clear() 应清空内存列表");
        assertContains(source, "Setting.putKeyword(\"\")", "clear() 应持久化空历史");
        assertContains(source, "listener.onDataChanged(0)", "clear() 应通知界面刷新");
    }

    @Test
    public void tvSearchScreenWiresClearButton() throws IOException {
        String layout = read("src/leanback/res/layout/activity_search.xml");
        assertContains(layout, "@+id/recordClear", "TV 搜索布局应有清空按钮");
        assertContains(layout, "@string/search_record_clear", "TV 清空按钮应使用清空文案");
        String activity = read("src/leanback/java/com/fongmi/android/tv/ui/activity/SearchActivity.java");
        assertContains(activity, "mBinding.recordClear.setOnClickListener(v -> mRecordAdapter.clear())", "TV SearchActivity 应绑定清空按钮");
    }

    @Test
    public void mobileSearchScreenWiresClearMenu() throws IOException {
        String menu = read("src/mobile/res/menu/menu_search.xml");
        assertContains(menu, "@+id/action_clear_history", "Mobile 搜索菜单应有清空项");
        assertContains(menu, "@string/search_record_clear", "Mobile 清空项应使用清空文案");
        String fragment = read("src/mobile/java/com/fongmi/android/tv/ui/fragment/SearchFragment.java");
        assertContains(fragment, "menu.findItem(R.id.action_clear_history).setVisible", "Mobile 应按历史数量控制清空项可见");
        assertContains(fragment, "R.id.action_clear_history && mRecordAdapter != null) mRecordAdapter.clear()", "Mobile 菜单选择应触发清空");
    }

    @Test
    public void clearStringExistsInAllLocales() throws IOException {
        String[] locales = {"values", "values-zh-rCN", "values-zh-rTW"};
        for (String locale : locales) {
            String strings = read("src/main/res/" + locale + "/strings.xml");
            assertContains(strings, "name=\"search_record_clear\"", locale + " 应有清空历史文案");
        }
    }
}
