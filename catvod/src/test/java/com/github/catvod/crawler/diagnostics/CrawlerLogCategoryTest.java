package com.github.catvod.crawler.diagnostics;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class CrawlerLogCategoryTest {
    @Test public void runtimeOutputUsesTheExistingNetworkSwitch() {
        for (String tag : new String[]{"quickjs", "python-spider", "SpiderDebug"}) {
            DiagnosticCategories.Category category = DiagnosticCategories.text(tag);
            assertEquals(DiagnosticCategories.Category.NETWORK, category);
            assertTrue(DiagnosticCategories.accepts(DiagnosticCategories.ALL, category));
            assertFalse(DiagnosticCategories.accepts(DiagnosticCategories.ALL & ~2, category));
            assertTrue(DiagnosticCategories.accepts(2, category));
        }
    }

    @Test public void siteApiDetailLogsSharePlaybackCategoryWithLoadTrace() {
        // 站源分类/详情明细属于加载链路；必须与 load-trace 同组，否则只关“内核设备”时
        // 明细被写前过滤，加载链路只剩 start/ok 骨架。
        for (String tag : new String[]{"load-trace", "category", "detail", "home", "search", "action", "vod", "play"}) {
            assertEquals("tag=" + tag, DiagnosticCategories.Category.PLAYBACK, DiagnosticCategories.text(tag));
            // 只开启播放流程(1)、关闭内核设备(32)：明细仍须放行
            assertTrue("tag=" + tag, DiagnosticCategories.accepts(1, DiagnosticCategories.text(tag)));
            // 全开但关掉“内核设备”(mask=31)：明细仍须放行（这正是用户报告的场景）
            assertTrue("tag=" + tag, DiagnosticCategories.accepts(31, DiagnosticCategories.text(tag)));
        }
    }
}
