package com.fongmi.android.tv.utils;

import com.github.catvod.crawler.DebugLogStore;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.crawler.diagnostics.LoadTraceContext;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/** Debug-only loading trace. Outputs raw, unredacted lines to the diagnostic log buffer. */
public final class LoadTrace {
    private static final AtomicLong SEQ = new AtomicLong();

    private LoadTrace() {}

    public static boolean enabled() {
        return DebugLogStore.isVerbose();
    }

    public static String start(String stage, String detail, Object... args) {
        if (!enabled()) return "";
        String trace = Long.toHexString(System.currentTimeMillis()) + "-" + Long.toString(SEQ.incrementAndGet(), 36);
        LoadTraceContext.begin(trace, stage);
        SpiderDebug.log("load-trace", "trace=%s stage=%s.start %s", trace, stage, format(detail, args));
        return trace;
    }

    public static void step(String trace, String stage, String detail, Object... args) {
        if (!enabled()) return;
        SpiderDebug.log("load-trace", "trace=%s stage=%s %s", trace, stage, format(detail, args));
    }

    public static void ok(String trace, String stage, long startMs, String detail, Object... args) {
        if (!enabled()) return;
        try {
            SpiderDebug.log("load-trace", "trace=%s stage=%s.ok cost=%dms %s", trace, stage, elapsed(startMs), format(detail, args));
        } finally {
            LoadTraceContext.end();
        }
    }

    public static void fail(String trace, String stage, long startMs, Throwable error) {
        if (!enabled()) return;
        try {
            SpiderDebug.log("load-trace", "trace=%s stage=%s.fail cost=%dms error=%s", trace, stage, elapsed(startMs), describe(error));
        } finally {
            LoadTraceContext.end();
        }
    }

    public static void fail(String trace, String stage, long startMs, String detail, Object... args) {
        if (!enabled()) return;
        try {
            SpiderDebug.log("load-trace", "trace=%s stage=%s.fail cost=%dms %s", trace, stage, elapsed(startMs), format(detail, args));
        } finally {
            LoadTraceContext.end();
        }
    }

    private static long elapsed(long startMs) {
        return Math.max(0, System.currentTimeMillis() - startMs);
    }

    private static String describe(Throwable error) {
        if (error == null) return "unknown";
        String message = error.getMessage();
        return error.getClass().getName() + (message == null || message.isEmpty() ? "" : ": " + message);
    }

    private static String format(String detail, Object... args) {
        if (detail == null || detail.isEmpty()) return "";
        if (args == null || args.length == 0) return detail;
        try {
            return String.format(Locale.US, detail, args);
        } catch (Throwable ignored) {
            return detail;
        }
    }
}
