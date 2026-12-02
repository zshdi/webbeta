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

    @Test public void exoPlayerLogsUsePlaybackCategory() {
        // ExoPlayer 链路（含 HLS 广告过滤）原先落到 SYSTEM，只在“内核设备”下可见；
        // 应与播放器其它事件同属播放流程，这样网页“播放”tab 与开关语义一致。
        for (String tag : new String[]{"exo-hls-adblock", "exo-hls-detector", "exo-source",
                "exo-buffer", "exo-enhance", "exo-dv", "exo-tunnel", "exo-tunneling",
                "exo-seek", "exo-live-retry", "exo-capability", "exo-decoder-profile"}) {
            assertEquals("tag=" + tag, DiagnosticCategories.Category.PLAYBACK, DiagnosticCategories.text(tag));
            assertTrue("tag=" + tag, DiagnosticCategories.accepts(1, DiagnosticCategories.text(tag)));
            assertFalse("tag=" + tag, DiagnosticCategories.accepts(1 & ~1, DiagnosticCategories.text(tag)));
        }
    }

    @Test public void exoAudioAndSubtitleKeepTheirOwnCategories() {
        // imedia 专用 tag 仍由音频/字幕开关控制，不被 exo- 兜底抢走。
        assertEquals(DiagnosticCategories.Category.AUDIO, DiagnosticCategories.text("exo-audio-direct"));
        assertEquals(DiagnosticCategories.Category.SUBTITLE, DiagnosticCategories.text("exo-subtitle"));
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
