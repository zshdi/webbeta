package com.fongmi.android.tv.ui.activity;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertTrue;

/** 历史列表与「清空历史」按钮之间的电视遥控器上/下键焦点闭环契约。 */
public class SearchRecordClearFocusTest {

    private static final String ACTIVITY = "app/src/leanback/java/com/fongmi/android/tv/ui/activity/SearchActivity.java";

    private static String read() throws Exception {
        Path direct = Path.of(ACTIVITY);
        if (Files.exists(direct)) return Files.readString(direct, StandardCharsets.UTF_8);
        return Files.readString(Path.of("..").resolve(ACTIVITY), StandardCharsets.UTF_8);
    }

    private static String method(String source, String signature, String next) {
        int start = source.indexOf(signature);
        int end = source.indexOf(next, start + 1);
        assertTrue("方法必须存在: " + signature, start >= 0 && end > start);
        return source.substring(start, end);
    }

    @Test
    public void recordClearIsPartOfFocusRouting() throws Exception {
        String source = read();
        String findFocus = method(source, "private boolean findFocus(KeyEvent event)",
                "private View findNearestInLastRow");
        assertTrue("findFocus 必须把清空历史按钮交给 handleRecordClearKey 处理，"
                        + "否则它不在任何手动焦点分支里，历史项上键到不了它",
                findFocus.contains("if (current == mBinding.recordClear) return handleRecordClearKey(event);"));
    }

    @Test
    public void firstHistoryRowUpMovesFocusToClearButton() throws Exception {
        String source = read();
        String handleRecord = method(source, "private boolean handleRecordKey(KeyEvent event, View item)",
                "private RecyclerView findHotRecycler(View current)");
        assertTrue("历史列表首行按上键必须把焦点交给清空历史按钮，而不是只 return 消费事件把焦点卡在历史项",
                handleRecord.contains("if (KeyUtil.isUpKey(event) && isFirstRow(mBinding.recordRecycler, item)) {")
                        && handleRecord.contains("mBinding.recordClear.requestFocus();"));
    }

    @Test
    public void clearButtonRoutesUpToKeywordAndDownToHistory() throws Exception {
        String source = read();
        String clear = method(source, "private boolean handleRecordClearKey(KeyEvent event)",
                "private boolean handleRecordKey(KeyEvent event, View item)");
        assertTrue("清空历史按钮按上键必须回到关键字输入框",
                clear.contains("if (KeyUtil.isUpKey(event)) {")
                        && clear.contains("mBinding.keyword.requestFocus();"));
        assertTrue("清空历史按钮按下键必须落到历史列表首项",
                clear.contains("if (KeyUtil.isDownKey(event))")
                        && clear.contains("return focusFirst(mBinding.recordRecycler);"));
    }
}
