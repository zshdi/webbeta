package com.github.catvod.crawler;

import android.os.SystemClock;

import com.github.catvod.Init;
import com.github.catvod.crawler.diagnostics.DiagnosticEvent;
import com.github.catvod.crawler.diagnostics.DiagnosticLogBuffer;
import com.github.catvod.crawler.diagnostics.RollingDiagnosticFile;
import com.github.catvod.crawler.diagnostics.JournaledDiagnosticFile;
import com.github.catvod.crawler.diagnostics.InMemoryDiagnosticFile;
import com.github.catvod.crawler.diagnostics.DiagnosticCategories;
import com.github.catvod.crawler.diagnostics.DiagnosticText;
import com.github.catvod.utils.Prefers;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

public class DebugLogStore {
    private static volatile boolean enabled;
    private static volatile DiagnosticLogBuffer buffer;
    private static final String PREF_CATEGORIES = "debug_log_categories";
    /** 默认分类：全选但不含实验室。实验室需用户显式勾选，避免高频输出冲淡播放诊断。 */
    private static final int DEFAULT_CATEGORIES = DiagnosticCategories.ALL & ~DiagnosticCategories.Category.LAB.bit;
    private static final String PREF_DIAG_SESSION = "debug_diag_session";
    /** diag.* 会话/控制事件默认关闭：平时日志更干净，排查播放问题时再手动开启。 */
    private static final boolean DEFAULT_DIAG_SESSION = false;
    // 一次性续开标记：用户请求"下次启动仍开启"时写入，启动时消费并清除，只延续一次。
    private static final String PREF_ENABLE_ONCE = "debug_log_enable_once";
    // 实验室分类默认关闭：ALL 含 LAB 位，这里显式清掉，只有用户勾选后才开启。
    private static volatile int categories = DEFAULT_CATEGORIES;
    /** Controls collection of {@code diag.*} session/control events shown under the diagnostic tab. */
    private static volatile boolean diagSession = DEFAULT_DIAG_SESSION;
    /** While debug logging is on, detail logs keep raw (unredacted) text and use a larger buffer. */
    private static volatile boolean verbose;
    private static boolean crashHandlerInstalled;
    private static volatile boolean crashSession;
    private static volatile boolean crashSessionTemporary;

    public static boolean isEnabled() { return enabled; }
    public static boolean isVerbose() { return enabled && verbose; }
    public static int categories() { return categories; }
    public static boolean isDiagSessionEnabled() { return diagSession; }
    public static synchronized void setDiagSessionEnabled(boolean value) {
        diagSession = value;
        Prefers.put(PREF_DIAG_SESSION, value);
    }
    public static boolean categoryEnabled(DiagnosticCategories.Category category) {
        return enabled && (crashSession || DiagnosticCategories.accepts(categories, category));
    }
    public static boolean acceptsEvent(String name) {
        return enabled && (crashSession || categories == DiagnosticCategories.ALL || name.startsWith("mpv.")
                || DiagnosticCategories.accepts(categories, DiagnosticCategories.event(name)));
    }
    public static boolean acceptsTag(String tag) {
        return enabled && (crashSession || categories == DiagnosticCategories.ALL || DiagnosticCategories.accepts(categories, DiagnosticCategories.text(tag)));
    }
    public static synchronized void setCategory(DiagnosticCategories.Category category, boolean value) {
        categories = value ? categories | category.bit : categories & ~category.bit;
        Prefers.put(PREF_CATEGORIES, categories);
        logCategories("category-changed");
    }
    private static void logCategories(String reason) {
        event(new DiagnosticEvent("diag.session.begin", "none", "process", 0, 0)
                .observed("reason", reason).observed("config", DiagnosticCategories.summary(categories))
                .observed("mode", "full-selected-categories").pin("diagnostic-categories"));
    }

    private static synchronized DiagnosticLogBuffer create() {
        if (buffer == null) {
            DiagnosticLogBuffer.Limits limits = verbose ? DiagnosticLogBuffer.Limits.verbose() : DiagnosticLogBuffer.Limits.standard();
            buffer = new DiagnosticLogBuffer(limits, new com.github.catvod.crawler.diagnostics.IncidentDiagnosticFile(new JournaledDiagnosticFile(
                    new RollingDiagnosticFile(Init.context().getCacheDir(), limits), Init.context().getFilesDir()), Init.context().getCacheDir()),
                    clock());
            installCrashHandler();
        }
        return buffer;
    }

    private static DiagnosticLogBuffer.Clock clock() {
        return new DiagnosticLogBuffer.Clock() {
            @Override public long wallMillis() { return System.currentTimeMillis(); }
            @Override public long monotonicNanos() { return SystemClock.elapsedRealtimeNanos(); }
            @Override public int processId() { return android.os.Process.myPid(); }
        };
    }

    private static void installCrashHandler() {
        if (crashHandlerInstalled) return;
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        if (previous == null) return;
        try {
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try {
                if (enabled) {
                    event(new DiagnosticEvent("process.recovery", "none", "process", 0, 0).severity("error")
                            .observed("reason", "java-uncaught").observed("javaClass", error.getClass().getName())
                            .message(error.getMessage()).pin("process-crash"));
                    add("process-crash", com.github.catvod.crawler.diagnostics.DiagnosticText.throwable(error), true);
                    DiagnosticLogBuffer current = buffer;
                    if (current != null) current.flushBestEffort(150);
                }
            } catch (Throwable ignored) {
                // The original crash handler always retains ownership of termination/reporting.
            } finally { previous.uncaughtException(thread, error); }
        });
        crashHandlerInstalled = true;
        } catch (RuntimeException ignored) { collectorFailure(); }
    }

    public static synchronized void setEnabled(boolean value) {
        categories = Prefers.getInt(PREF_CATEGORIES, DEFAULT_CATEGORIES) & DiagnosticCategories.ALL;
        diagSession = Prefers.getBoolean(PREF_DIAG_SESSION, DEFAULT_DIAG_SESSION);
        verbose = value;
        if (!value) com.github.catvod.crawler.diagnostics.DiagnosticCapture.stop("diagnostics-disabled");
        if (value) create().start(false);
        enabled = value;
        // 调试日志只在本次进程有效：绝不持久化开关，避免用户忘记关闭后一直记录。
        if (value) beginCollection("enable");
        else if (buffer != null) buffer.disable();
    }

    /** 请求"下次启动仍开启"：写入一次性标记并立即开启当前进程日志。 */
    public static synchronized void requestEnableOnce() {
        Prefers.put(PREF_ENABLE_ONCE, true);
        if (!enabled) setEnabled(true);
    }
    /** 取消尚未消费的"下次启动仍开启"请求。 */
    public static synchronized void cancelEnableOnce() {
        Prefers.put(PREF_ENABLE_ONCE, false);
    }
    public static boolean isEnableOnceRequested() {
        return Prefers.getBoolean(PREF_ENABLE_ONCE, false);
    }
    public static synchronized void restoreEnabled() {
        categories = Prefers.getInt(PREF_CATEGORIES, DEFAULT_CATEGORIES) & DiagnosticCategories.ALL;
        diagSession = Prefers.getBoolean(PREF_DIAG_SESSION, DEFAULT_DIAG_SESSION);
        // 每次启动默认关闭；仅当用户请求过"下次启动仍开启"时续开一次，随即清除标记避免一直记录。
        boolean once = Prefers.getBoolean(PREF_ENABLE_ONCE, false);
        if (once) Prefers.put(PREF_ENABLE_ONCE, false);
        enabled = false;
        verbose = false;
        if (once) setEnabled(true);
    }

    public static boolean isCrashSession() { return crashSession; }

    public static boolean isCrashSessionTemporary() { return crashSessionTemporary; }

    /**
     * Serves crash evidence through the existing debug log page. When the user has not enabled the
     * debug log in this process, the session is memory-only, so the crash screen can auto-enable logs
     * without leaving a persistent setting behind.
     *
     * @return true when this session had to enable logging temporarily
     */
    public static synchronized boolean beginCrashSession() {
        crashSession = true;
        categories = Prefers.getInt(PREF_CATEGORIES, DEFAULT_CATEGORIES) & DiagnosticCategories.ALL;
        boolean temporary = !enabled;
        crashSessionTemporary = temporary;
        verbose = true;
        if (!enabled) {
            if (buffer == null) {
                if (temporary) {
                    buffer = new DiagnosticLogBuffer(DiagnosticLogBuffer.Limits.standard(), new InMemoryDiagnosticFile(), clock());
                    installCrashHandler();
                } else {
                    create();
                }
            }
            buffer.start(!temporary);
            enabled = true;
        }
        return temporary;
    }

    /** Crash evidence bypasses category filters; it must be present whenever the session is served. */
    public static void appendCrashContext(String text) {
        DiagnosticLogBuffer current = buffer;
        if (enabled && current != null && text != null && !text.isEmpty()) current.add("crash", text, true);
    }

    private static void beginCollection(String reason) {
        logCategories(reason);
        event(new DiagnosticEvent("diag.session.begin", "none", "process", 0, 0)
                .observed("mode", "standard").observed("reason", reason)
                .unknown("captureStartedLate", DiagnosticEvent.Status.UNKNOWN)
                .coverage("session", DiagnosticEvent.Status.KNOWN)
                .coverage("health", DiagnosticEvent.Status.KNOWN)
                .coverage("decoder", DiagnosticEvent.Status.NOT_COLLECTED)
                .coverage("surface", DiagnosticEvent.Status.NOT_COLLECTED)
                .coverage("audioOutput", DiagnosticEvent.Status.NOT_COLLECTED)
                .pin("process-session"));
    }

    public static void add(String tag, String message) { add(tag, message, false); }

    /** Debug-only raw capture: keeps URLs, headers and payloads readable for troubleshooting. */
    public static void addRaw(String tag, String message) { addRaw(tag, message, false); }

    static void add(String tag, String message, boolean critical) {
        DiagnosticLogBuffer current = buffer;
        if (!acceptsTag(tag) || current == null) return;
        current.add(tag, message, critical);
    }

    static void addRaw(String tag, String message, boolean critical) {
        DiagnosticLogBuffer current = buffer;
        if (!acceptsTag(tag) || current == null || message == null || message.isEmpty()) return;
        current.addCleaned(tag, com.github.catvod.crawler.diagnostics.DiagnosticText.cleanRaw(message), message, critical);
    }

    /** Capture entry for callers that already cleaned {@code message} for their own log sink. */
    static void addCleaned(String tag, DiagnosticText.Clean clean, String raw, boolean critical) {
        DiagnosticLogBuffer current = buffer;
        if (clean == null || !acceptsTag(tag) || current == null) return;
        current.addCleaned(tag, clean, raw, critical);
    }

    public static void event(DiagnosticEvent event) {
        DiagnosticLogBuffer current = buffer;
        if (event == null || !enabled || current == null) return;
        // diag.* session/control events are category-less and were previously always recorded.
        // The "audio/video diagnostics" switch can now suppress them; crash evidence still bypasses it.
        if (!crashSession && !diagSession && event.name().startsWith("diag.")) return;
        if (DiagnosticCategories.accepts(categories, event.category())) current.event(event);
    }

    public static void collectorFailure() {
        DiagnosticLogBuffer current = buffer;
        if (enabled && current != null) current.collectorFailure();
    }

    /** Producer-published immutable cache; export never calls back into a player. */
    public static void collectorHealth(String id, DiagnosticEvent event, boolean partial, long generation) {
        DiagnosticLogBuffer current = buffer;
        if (enabled && current != null) current.collectorHealth(id, event, partial, generation);
    }

    public static String text() {
        if (!enabled) return "调试日志未开启";
        DiagnosticLogBuffer.Snapshot snapshot = incremental(-1, "", -1);
        if (snapshot == null) return "暂无调试日志";
        return DiagnosticLogBuffer.header(snapshot.health()) + snapshot.text();
    }

    public static List<String> snapshot() {
        DiagnosticLogBuffer.Snapshot snapshot = incremental(-1, "", -1);
        return snapshot == null ? List.of() : snapshot.lines();
    }

    public static List<String> observedOrigins() {
        DiagnosticLogBuffer current = buffer;
        return !enabled || current == null ? List.of() : current.origins();
    }

    public static DiagnosticLogBuffer.Snapshot incremental(long afterSeq, String runId, long generation) {
        DiagnosticLogBuffer current = buffer;
        return current == null ? null : current.snapshot(afterSeq, runId, generation);
    }

    public static DiagnosticLogBuffer.Export export() {
        DiagnosticLogBuffer current = buffer;
        if (enabled && current != null) return current.export(750);
        byte[] bytes = "调试日志未开启".getBytes(StandardCharsets.UTF_8);
        return new DiagnosticLogBuffer.Export(new ByteArrayInputStream(bytes), bytes.length, true, () -> new ByteArrayInputStream(bytes));
    }

    public static int size() {
        DiagnosticLogBuffer.Snapshot snapshot = incremental(-1, "", -1);
        return snapshot == null ? 0 : snapshot.lines().size();
    }

    public static long bytes() {
        DiagnosticLogBuffer current = buffer;
        return current == null ? 0 : current.health().get("diskBytes").getAsLong();
    }

    public static long version() { return buffer == null ? 0 : buffer.version(); }
    public static long captureGeneration() { return buffer == null ? 0 : buffer.generation(); }

    public static synchronized void clear() {
        com.github.catvod.crawler.diagnostics.DiagnosticCapture.stop("diagnostics-cleared");
        DiagnosticLogBuffer current = buffer;
        if (current == null) return;
        current.clear();
        if (enabled) beginCollection("clear");
    }
}
