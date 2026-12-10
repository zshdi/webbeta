package com.fongmi.android.tv.server.process;

import java.util.HashMap;
import java.util.Map;

/**
 * MCP push/start 请求临时透传给播放页的请求头。
 *
 * <p>直接起播（PlaySpec）和播放页 detail→playerContent 二次起播是两条独立链路，
 * 页面二次解析得到的 Result 不带 MCP headers，会在几百毫秒后以默认 UA 覆盖内核首播。
 * 这里按播放归属 key 暂存 headers，让播放页在 setPlayer 时合入，避免 Cookie/UA 丢失。
 */
public final class McpPlaybackHeaders {

    private static final Map<String, Map<String, String>> HEADERS = new HashMap<>();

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
}
