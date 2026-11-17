package com.github.catvod.crawler;

import android.text.TextUtils;

import com.orhanobut.logger.Logger;
import com.github.catvod.crawler.diagnostics.DiagnosticText;
import com.github.catvod.crawler.diagnostics.LoadTraceContext;

import java.util.Locale;

public class SpiderDebug {

    private static final String TAG = SpiderDebug.class.getSimpleName();

    public static boolean isEnabled() {
        return DebugLogStore.isEnabled();
    }

    /** Capture only: the runtime remains the sole owner of its Logcat/stdout output. */
    public static void console(String tag, String level, String message) {
        if (!DebugLogStore.acceptsTag(tag) || message == null || message.isEmpty()) return;
        String severity = switch (level == null ? "" : level.toUpperCase(Locale.ROOT)) {
            case "DEBUG", "LOG" -> "DEBUG";
            case "WARN", "WARNING" -> "WARN";
            case "ERROR", "FATAL" -> "ERROR";
            case "STDERR" -> "STDERR"; // A stream is not a severity (logging.info can use stderr).
            default -> "INFO";
        };
        try {
            String line = withTrace(tag, "[" + severity + "] " + message);
            if (DebugLogStore.isVerbose()) DebugLogStore.addRaw(tag, line, severity.equals("ERROR"));
            else DebugLogStore.add(tag, line, severity.equals("ERROR"));
        } catch (RuntimeException ignored) {
            DebugLogStore.collectorFailure();
        }
    }

    public static void log(Throwable th) {
        log(TAG, th);
    }

    public static void log(String tag, Throwable th) {
        if (th == null) return;
        if (!DebugLogStore.acceptsTag(tag)) return;
        if (DebugLogStore.isVerbose()) {
            java.io.StringWriter writer = new java.io.StringWriter();
            java.io.PrintWriter printer = new java.io.PrintWriter(writer);
            th.printStackTrace(printer);
            printer.flush();
            String message = withTrace(tag, writer.toString());
            DebugLogStore.addRaw(tag, message, true);
            Logger.t(safeTag(tag)).e(message);
            return;
        }
        String message = withTrace(tag, DiagnosticText.throwable(th));
        DebugLogStore.add(tag, message, true);
        Logger.t(safeTag(tag)).e(message);
    }

    public static void log(String msg) {
        if (TextUtils.isEmpty(msg)) return;
        if (!DebugLogStore.acceptsTag(TAG)) return;
        String line = withTrace(TAG, msg);
        if (DebugLogStore.isVerbose()) {
            DebugLogStore.addRaw(TAG, line);
            Logger.t(TAG).d(line);
            return;
        }
        DiagnosticText.Clean clean = DiagnosticText.clean(line);
        DebugLogStore.addCleaned(TAG, clean, line, false);
        Logger.t(TAG).d(clean.text());
    }

    public static void log(String tag, String msg, Object... args) {
        if (TextUtils.isEmpty(msg)) return;
        if (!DebugLogStore.acceptsTag(tag)) return;
        String message = withTrace(tag, format(msg, args));
        if (DebugLogStore.isVerbose()) {
            DebugLogStore.addRaw(tag, message);
            Logger.t(safeTag(tag)).d(message);
            return;
        }
        DiagnosticText.Clean clean = DiagnosticText.clean(message);
        DebugLogStore.addCleaned(tag, clean, message, false);
        Logger.t(safeTag(tag)).d(clean.text());
    }

    /** Inject the active loading trace into detail logs, but never into the trace lines themselves. */
    private static String withTrace(String tag, String message) {
        if ("load-trace".equals(tag)) return message;
        return LoadTraceContext.inject(message);
    }

    private static String safeTag(String tag) {
        return DiagnosticText.sanitizeTag(TextUtils.isEmpty(tag) ? TAG : tag);
    }

    private static String format(String msg, Object... args) {
        try {
            return args == null || args.length == 0 ? msg : String.format(Locale.US, msg, args);
        } catch (Throwable e) {
            return msg;
        }
    }
}
