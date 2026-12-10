package com.fongmi.android.tv.server.process;

import java.util.HashMap;
import java.util.Map;

/**
 * MCP push/start 请求临时透传给播放页的请求头与媒体格式。
 *
 * <p>直接起播（PlaySpec）和播放页 detail→playerContent 二次起播是两条独立链路，
 * 页面二次解析得到的 Result 不带 MCP headers/format，会在几百毫秒后以默认 UA 覆盖内核首播，
 * 或把 DASH MPD 当普通容器解析失败（format=null → 3003）。这里按播放归属 key 暂存，
 * 让播放页在 setPlayer 时合入，避免 Cookie/UA 丢失或 format 缺失导致 DASH 播不了。
 */
public final class McpPlaybackHeaders {
    private static final Map<String, Map<String, String>> HEADERS = new HashMap<>();
    private static final Map<String, String> FORMATS = new HashMap<>();
    private McpPlaybackHeaders() {
    }

    public static synchronized void put(String key, Map<String, String> headers) {
        if (key == null || key.isEmpty()) return;
        HEADERS.put(key, headers == null ? null : new HashMap<>(headers));
    }

    public static synchronized Map<String, String> take(String key) {
        if (key == null || key.isEmpty()) return null;
        return HEADERS.remove(key);
    }

    public static synchronized Map<String, String> peek(String key) {
        if (key == null || key.isEmpty()) return null;
        Map<String, String> headers = HEADERS.get(key);
        return headers == null ? null : new HashMap<>(headers);
    }

    /** 暂存 MCP 指定的播放格式（如 application/dash+xml），供播放页二次起播合入 Result。 */
    public static synchronized void putFormat(String key, String format) {
        if (key == null || key.isEmpty()) return;
        if (format == null || format.isEmpty()) FORMATS.remove(key);
        else FORMATS.put(key, format);
    }

    public static synchronized String takeFormat(String key) {
        if (key == null || key.isEmpty()) return null;
        return FORMATS.remove(key);
    }
}
