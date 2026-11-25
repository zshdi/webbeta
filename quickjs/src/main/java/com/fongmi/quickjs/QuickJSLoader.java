package com.fongmi.quickjs;

/**
 * 加载 libquickjs-wrapper.so（由原壳 runtime-release.aar 提取，打进本 APK）。
 * 必须在任何 {@code QuickJSContext.create()} 之前调用一次。
 */
public final class QuickJSLoader {

    private QuickJSLoader() {
    }

    public static void init() {
        System.loadLibrary("quickjs-wrapper");
    }
}