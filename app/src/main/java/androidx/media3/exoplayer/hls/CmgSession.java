package androidx.media3.exoplayer.hls;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

final class CmgSession {

    private static final long MAX_CLOCK_SKEW = 86400000L;
    private static final int RECONFIGURE_AFTER = 150;

    private String location;
    private long clockOffset;
    private String playerTag;
    boolean decodeActive;
    private int nalCount;
    private volatile boolean released = true;
    private long generation;

    CmgSession() {
    }

    static boolean available() {
        return CmgNativeRuntime.isAvailable();
    }

    void bind(String loc) {
        synchronized (CmgSession.class) {
            location = loc;
            playerTag = null;
            clockOffset = 0;
            decodeActive = false;
            nalCount = 0;
            released = false;
            generation++;
            if (available()) {
                ensurePlayerTag();
                configure();
            }
        }
    }

    void markReleased() {
        released = true;
    }

    boolean isReleased() {
        return released;
    }

    long generation() {
        return generation;
    }

    void applyResponseDate(Map<String, List<String>> headers) {
        if (headers == null) return;
        String date = null;
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey() != null && "Date".equalsIgnoreCase(entry.getKey())) {
                List<String> values = entry.getValue();
                if (values != null && !values.isEmpty()) {
                    date = values.get(0);
                    break;
                }
            }
        }
        if (date == null) return;
        try {
            SimpleDateFormat format = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US);
            format.setLenient(false);
            format.setTimeZone(TimeZone.getTimeZone("GMT"));
            Date server = format.parse(date);
            if (server == null) return;
            long delta = server.getTime() - System.currentTimeMillis();
            if (Math.abs(delta) <= MAX_CLOCK_SKEW) clockOffset = delta;
        } catch (ParseException ignored) {
        }
    }

    private long now() {
        return System.currentTimeMillis() + clockOffset;
    }

    void ensurePlayerTag() {
        if (playerTag == null) playerTag = Long.toString(now());
    }

    void configure() {
        if (location == null) return;
        CmgNativeRuntime.setClock(now());
        CmgNativeRuntime.reset();
        CmgNativeRuntime.configureLocation(location);
        if (!CmgNativeRuntime.configure(playerTag)) return;
        if (!CmgNativeRuntime.initialize()) return;
        decodeActive = false;
        nalCount = 0;
    }

    boolean beforeNal(int nalType) {
        if (released) return false;
        if (!available()) return false;
        if (nalType == 7 && nalCount >= RECONFIGURE_AFTER) configure();
        CmgNativeRuntime.setPlayerTag(playerTag);
        CmgNativeRuntime.setClock(now());
        if (!CmgNativeRuntime.updateSession()) {
            decodeActive = false;
            nalCount = 0;
            return false;
        }
        return true;
    }

    void onVideoNal() {
        nalCount++;
    }

    void reject() {
        decodeActive = false;
        nalCount = 0;
    }
}