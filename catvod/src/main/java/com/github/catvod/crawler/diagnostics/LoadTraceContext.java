package com.github.catvod.crawler.diagnostics;

/**
 * Thread-local context that tags detail logs with the active loading trace.
 *
 * <p>The app-side {@code LoadTrace} begins a context when a loading stage starts and ends it when
 * the stage finishes. While the context is active, detail logs get a
 * {@code trace=... stage=...} prefix so the web debug page can group them into one loading story.
 * Kept in the catvod module because SpiderDebug lives here and app depends on catvod (not vice
 * versa).
 */
public final class LoadTraceContext {
    private static final ThreadLocal<Context> CURRENT = new ThreadLocal<>();

    private record Context(String trace, String stage) {}

    private LoadTraceContext() {}

    /** Begin (or replace) the trace context for the current thread. No-op for an empty trace. */
    public static void begin(String trace, String stage) {
        if (trace == null || trace.isEmpty()) return;
        CURRENT.set(new Context(trace, stage == null ? "" : stage));
    }

    /** Clear the trace context for the current thread. Safe to call when none is active. */
    public static void end() {
        CURRENT.remove();
    }

    /**
     * Prefix a detail log line with its active trace. Returns the message unchanged when no context
     * is active (e.g. the detail log came from an unrelated thread such as a Python bridge).
     */
    public static String inject(String message) {
        if (message == null || message.isEmpty()) return message;
        Context context = CURRENT.get();
        if (context == null) return message;
        return "trace=" + context.trace + " stage=" + context.stage + " " + message;
    }
}
