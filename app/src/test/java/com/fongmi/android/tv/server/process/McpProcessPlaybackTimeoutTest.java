package com.fongmi.android.tv.server.process;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * MCP 直起播工具必须用正常业务超时装载媒体。
 *
 * <p>PlayerManager.setMediaItemNow() 把 start(spec, timeout, ...) 的 timeout 直接
 * App.post(runnable, timeout) 作为起播看门狗；传 0 会立即触发 onPlaybackTimeout()，
 * 走 error → 自动线路回退 → applyHistoryPlayerKernel(true) → 强制重建并清 spec，
 * 最终播放器停在 IDLE 黑屏。换线(playbackSwitchLine)和直起播(playbackStart)都曾传 0L。
 */
public class McpProcessPlaybackTimeoutTest {

    @Test
    public void playbackStartCallsUseTheNormalBusinessTimeout() throws Exception {
        String source = Files.readString(Path.of("src/main/java/com/fongmi/android/tv/server/process/McpProcess.java"));

        assertFalse("MCP must not arm a zero-delay startup watchdog",
                source.contains("start(spec, 0L"));
        int normal = source.indexOf("start(spec, com.fongmi.android.tv.Constant.TIMEOUT_PLAY");
        assertTrue("MCP playback must use Constant.TIMEOUT_PLAY for the startup watchdog",
                normal >= 0);
        // 换线与直起播两处都要用正常超时。
        int second = source.indexOf("start(spec, com.fongmi.android.tv.Constant.TIMEOUT_PLAY", normal + 1);
        assertTrue("both playbackSwitchLine and playbackStart must use the normal timeout",
                second > normal);
    }

    @Test
    public void switchLineResolvesEpisodeByPositionAcrossFlags() throws Exception {
        String source = Files.readString(Path.of("src/main/java/com/fongmi/android/tv/server/process/McpProcess.java"));

        int method = source.indexOf("private JsonObject playbackSwitchLine(JsonObject args)");
        assertTrue("playbackSwitchLine must exist", method >= 0);
        int next = source.indexOf("private static int indexOfIgnoreCase", method);
        assertTrue("playbackSwitchLine body must be bounded", next > method);
        String body = source.substring(method, next);

        // 跨线路换线必须按当前集在原线路的序号定位新线路的对应集，
        // 不能拿旧线路的 episodeUrl 直接去新线路 playerContent（那会解析出旧线路地址）。
        assertTrue("switch line must locate the current episode index within its original flag",
                body.contains("currentIndex = j;"));
        assertTrue("switch line must fall back to the new flag episode at the same position",
                body.contains("episodes.get(currentIndex)"));
        int match = body.indexOf("com.fongmi.android.tv.bean.Episode match = null;");
        int playId = body.indexOf("String playId = match != null ? match.getUrl() : episodeUrl;");
        assertTrue("switch line must derive playId from the matched episode, not raw history url",
                match >= 0 && playId > match);
    }
}
