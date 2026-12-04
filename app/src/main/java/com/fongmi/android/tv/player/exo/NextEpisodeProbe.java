package com.fongmi.android.tv.player.exo;

import android.os.Environment;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Always-on, near-zero-cost probe for the next-episode preload decision chain.
 *
 * <p>The main thread only performs a handful of volatile primitive writes (no I/O, no formatting,
 * no locks, no allocation), so enabling this probe does not perturb the timing-sensitive heisenbug
 * where turning on SpiderDebug logging makes the bug disappear. A daemon thread samples the
 * committed snapshot every 200ms and appends one line to an app-private external file which can be
 * pulled with MT Manager / adb without root. This class is deliberately independent of
 * {@code SpiderDebug.isEnabled()} so it also records while debug logging is off.
 *
 * <p>Counters are cumulative for the process, which makes it possible to tell which gate starved
 * the queue: tick count vs. candidate count vs. resolve count vs. queued count vs. cutover count.
 */
public final class NextEpisodeProbe {
    public static final int F_ADMITTED = 1;
    public static final int F_WITHIN_WINDOW = 1 << 1;
    public static final int F_MEDIA3 = 1 << 2;
    public static final int F_PLAYING = 1 << 3;
    public static final int F_ROUTE_OK = 1 << 4;
    public static final int F_DRAFT = 1 << 5;
    public static final int F_RETRY = 1 << 6;
    public static final int F_MPV = 1 << 7;

    // commit marker: written LAST by every mutator, read FIRST by the reporter.
    private static volatile long seq;
    private static volatile String pPhase = "-";
    private static volatile String qPhase = "-";
    private static volatile int flags;
    private static volatile long pos;
    private static volatile long dur;
    private static volatile long lead;
    private static volatile int media3;
    private static volatile int targetId;
    private static volatile long tickCount;
    private static volatile long candidateCount;
    private static volatile long resolveCount;
    private static volatile long queuedCount;
    private static volatile long cutoverCount;

    private static final Object LOCK = new Object();
    private static volatile boolean started;

    private NextEpisodeProbe() {}

    /** Hot path: primitive volatile writes only. */
    public static void tick(int flags, long pos, long dur, long lead, int media3, int targetId) {
        NextEpisodeProbe.flags = flags;
        NextEpisodeProbe.pos = pos;
        NextEpisodeProbe.dur = dur;
        NextEpisodeProbe.lead = lead;
        NextEpisodeProbe.media3 = media3;
        NextEpisodeProbe.targetId = targetId;
        tickCount++;
        pPhase = "tick";
        seq++;
        start();
    }

    public static void phase(String phase) {
        pPhase = phase;
        seq++;
        start();
    }

    public static void queuePhase(String phase) {
        qPhase = phase;
        seq++;
        start();
    }

    public static void incCandidate() { candidateCount++; seq++; start(); }
    public static void incResolve() { resolveCount++; seq++; start(); }
    public static void incQueued() { queuedCount++; seq++; start(); }
    public static void incCutover() { cutoverCount++; seq++; start(); }

    private static void start() {
        if (started) return;
        synchronized (LOCK) {
            if (started) return;
            started = true;
            Thread thread = new Thread(NextEpisodeProbe::loop, "next-episode-probe");
            thread.setDaemon(true);
            thread.start();
        }
    }

    private static void loop() {
        long lastSeq = -1;
        int lines = 0;
        FileWriter writer = null;
        SimpleDateFormat fmt = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
        while (true) {
            try {
                long current = seq;
                if (current != lastSeq) {
                    lastSeq = current;
                    if (writer == null || lines >= 3000) {
                        close(writer);
                        writer = null;
                        File file = file();
                        writer = new FileWriter(file, false);
                        writer.write("path=" + file.getAbsolutePath() + "\n");
                        writer.write("flags A=admitted W=window M=media3 P=playing R=routeOK D=draft T=retry X=mpv\n");
                        writer.flush();
                        lines = 2;
                    }
                    writer.write(fmt.format(new Date())
                            + " seq=" + current
                            + " tick=" + tickCount + " cand=" + candidateCount + " resolve=" + resolveCount
                            + " queued=" + queuedCount + " cutover=" + cutoverCount
                            + " P=" + pPhase + " Q=" + qPhase
                            + " f=" + flagText(flags)
                            + " pos=" + pos + " dur=" + dur + " lead=" + lead + " m3=" + media3
                            + " tgt=" + Integer.toHexString(targetId) + "\n");
                    writer.flush();
                    lines++;
                }
            } catch (Throwable ignored) {
                // Probe must never affect playback; drop the writer and retry next tick.
                close(writer);
                writer = null;
                lastSeq = -1;
            }
            try { Thread.sleep(200); } catch (InterruptedException ignored) { }
        }
    }

    private static File file() {
        // Public Download dir: visible in MT Manager / file manager without root. The app already
        // declares MANAGE_EXTERNAL_STORAGE + requestLegacyExternalStorage (targetSdk 28), so this
        // write is allowed on all supported devices.
        File external = Environment.getExternalStorageDirectory();
        File dir = new File(external, "Download");
        if (!dir.exists() && !dir.mkdirs()) dir = external;
        return new File(dir, "next-episode-probe.log");
    }

    private static void close(FileWriter writer) {
        if (writer == null) return;
        try { writer.close(); } catch (IOException ignored) { }
    }

    private static String flagText(int value) {
        StringBuilder text = new StringBuilder(8);
        if ((value & F_ADMITTED) != 0) text.append('A');
        if ((value & F_WITHIN_WINDOW) != 0) text.append('W');
        if ((value & F_MEDIA3) != 0) text.append('M');
        if ((value & F_PLAYING) != 0) text.append('P');
        if ((value & F_ROUTE_OK) != 0) text.append('R');
        if ((value & F_DRAFT) != 0) text.append('D');
        if ((value & F_RETRY) != 0) text.append('T');
        if ((value & F_MPV) != 0) text.append('X');
        return text.length() == 0 ? "-" : text.toString();
    }
}
