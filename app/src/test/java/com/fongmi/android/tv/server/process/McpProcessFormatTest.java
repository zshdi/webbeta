package com.fongmi.android.tv.server.process;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import androidx.media3.common.MimeTypes;

import org.junit.Test;

/**
 * MCP push/start 的 format 归一化：显式参数优先，未传时按 URL 后缀兜底识别 DASH/HLS。
 * 这是 DASH MPD 推送不再 3003（format=null）的关键。
 */
public class McpProcessFormatTest {

    @Test
    public void explicitFormatWins() {
        assertEquals(MimeTypes.APPLICATION_MPD, McpProcess.normalizeFormat("application/dash+xml", "http://x/a"));
        assertEquals(MimeTypes.APPLICATION_M3U8, McpProcess.normalizeFormat("application/x-mpegurl", "http://x/a.mpd"));
        // 其他 MIME 原样透传
        assertEquals("video/mp4", McpProcess.normalizeFormat("video/mp4", "http://x/a"));
    }

    @Test
    public void shorthandMapsToMime() {
        assertEquals(MimeTypes.APPLICATION_MPD, McpProcess.normalizeFormat("dash", "http://x/a"));
        assertEquals(MimeTypes.APPLICATION_MPD, McpProcess.normalizeFormat("MPD", "http://x/a"));
        assertEquals(MimeTypes.APPLICATION_M3U8, McpProcess.normalizeFormat("hls", "http://x/a"));
        assertEquals(MimeTypes.APPLICATION_M3U8, McpProcess.normalizeFormat("m3u8", "http://x/a"));
    }

    @Test
    public void urlSuffixFallback() {
        assertEquals(MimeTypes.APPLICATION_MPD, McpProcess.normalizeFormat("", "http://x/live.mpd"));
        assertEquals(MimeTypes.APPLICATION_MPD, McpProcess.normalizeFormat("", "http://x/live.mpd?token=abc"));
        assertEquals(MimeTypes.APPLICATION_M3U8, McpProcess.normalizeFormat("", "http://x/live.m3u8"));
        assertEquals(MimeTypes.APPLICATION_M3U8, McpProcess.normalizeFormat("", "http://x/live.M3U8?x=1"));
        assertEquals("", McpProcess.normalizeFormat("", "http://x/stream"));
        assertTrue(McpProcess.normalizeFormat(null, null).isEmpty());
    }
}