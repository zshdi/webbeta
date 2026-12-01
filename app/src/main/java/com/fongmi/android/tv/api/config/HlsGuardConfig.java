package com.fongmi.android.tv.api.config;

/**
 * HLS 去广告防误杀全局阈值：规则未单独设置时使用这里的默认值。
 * 默认 35% 分片比例 / 90 秒，与历史行为一致。
 */
public final class HlsGuardConfig {

    private static final String KEY_RATIO = "hls_guard_removal_ratio";
    private static final String KEY_SECONDS = "hls_guard_removal_seconds";
    private static final double DEFAULT_RATIO = 0.35;
    private static final double DEFAULT_SECONDS = 90;

    private HlsGuardConfig() {}

    /** 返回 0~1 的比例；-1 表示不按比例限制。 */
    public static double getRemovalRatio() {
        try {
            return read(KEY_RATIO, DEFAULT_RATIO);
        } catch (Throwable e) {
            return DEFAULT_RATIO;
        }
    }

    /** 返回总秒数上限；-1 表示不按秒数限制。 */
    public static double getRemovalSeconds() {
        try {
            return read(KEY_SECONDS, DEFAULT_SECONDS);
        } catch (Throwable e) {
            return DEFAULT_SECONDS;
        }
    }

    public static void setRemovalRatio(double value) {
        write(KEY_RATIO, value);
    }

    public static void setRemovalSeconds(double value) {
        write(KEY_SECONDS, value);
    }

    public static double defaultRatio() { return DEFAULT_RATIO; }

    public static double defaultSeconds() { return DEFAULT_SECONDS; }

    private static double read(String key, double fallback) {
        String raw = com.github.catvod.utils.Prefers.getString(key, "");
        if (raw == null || raw.trim().isEmpty()) return fallback;
        double value = Double.parseDouble(raw.trim());
        return valid(value, key) ? value : fallback;
    }

    private static void write(String key, double value) {
        if (!valid(value, key)) return;
        com.github.catvod.utils.Prefers.put(key, String.valueOf(value));
    }

    private static boolean valid(double value, String key) {
        if (Double.isNaN(value) || Double.isInfinite(value)) return false;
        if (KEY_RATIO.equals(key)) return value > 0 && value <= 1;
        return value > 0;
    }
}
