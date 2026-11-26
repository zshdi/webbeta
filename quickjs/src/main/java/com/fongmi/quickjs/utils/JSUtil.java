package com.fongmi.quickjs.utils;

import com.whl.quickjs.wrapper.JSArray;
import com.whl.quickjs.wrapper.JSObject;
import com.whl.quickjs.wrapper.QuickJSContext;

import java.util.List;
import java.util.Map;

public class JSUtil {

    public static JSArray toArray(QuickJSContext ctx, List<String> items) {
        JSArray array = ctx.createNewJSArray();
        if (items == null || items.isEmpty()) return array;
        for (int i = 0; i < items.size(); i++) array.set(items.get(i), i);
        return array;
    }

    public static JSArray toArray(QuickJSContext ctx, byte[] bytes) {
        JSArray array = ctx.createNewJSArray();
        if (bytes == null || bytes.length == 0) return array;
        for (int i = 0; i < bytes.length; i++) array.set((int) bytes[i], i);
        return array;
    }

    /**
     * v2 契约 buffer=3：把字节以 0..255 无符号整数数组交给 JS，
     * 脚本用 {@code new Uint8Array(content)} 还原为 ArrayBuffer。
     * 与 {@link #toArray(QuickJSContext, byte[])}（buffer=1 的有符号 -128..127）语义不同，不可混用。
     */
    public static JSArray toUnsignedArray(QuickJSContext ctx, byte[] bytes) {
        JSArray array = ctx.createNewJSArray();
        int[] values = unsigned(bytes);
        for (int i = 0; i < values.length; i++) array.set(values[i], i);
        return array;
    }

    /** 把 Java 有符号字节转成 JS Uint8Array 需要的 0..255 值；null 视为空。 */
    public static int[] unsigned(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return new int[0];
        int[] values = new int[bytes.length];
        for (int i = 0; i < bytes.length; i++) values[i] = bytes[i] & 0xff;
        return values;
    }

    public static JSObject toObject(QuickJSContext ctx, Map<String, String> map) {
        JSObject obj = ctx.createNewJSObject();
        if (map == null || map.isEmpty()) return obj;
        for (String s : map.keySet()) obj.setProperty(s, map.get(s));
        return obj;
    }
}
