package com.github.catvod.crawler.diagnostics;

import java.util.Locale;

/** Stable persisted bits. A missing preference enables every category. */
public final class DiagnosticCategories {
    public enum Category {
        PLAYBACK(1, "播放流程"), NETWORK(2, "网络请求"), VIDEO(4, "视频画面"),
        AUDIO(8, "音频输出"), SUBTITLE(16, "字幕脚本"), SYSTEM(32, "内核设备"),
        LAB(64, "实验室");
        public final int bit;
        public final String title;
        Category(int bit, String title) { this.bit = bit; this.title = title; }
    }
    // 实验室分类默认关闭：ALL 供“全选”用，但内存初值与偏好恢复时都额外清掉 LAB 位。
    public static final int ALL = 127;
    private DiagnosticCategories() {}

    public static Category event(String name) {
        if (name.startsWith("diag.")) return null; // Collection controls and completeness must remain visible.
        if (name.startsWith("audio.") || name.equals("mpv.audio.path")) return Category.AUDIO;
        if (name.startsWith("video.") || name.startsWith("surface.") || name.contains("display") || name.equals("mpv.video.path")) return Category.VIDEO;
        if (name.startsWith("input.") || name.equals("resolve.result")) return Category.NETWORK;
        if (name.startsWith("env.") || name.startsWith("process.") || name.startsWith("mpv.") || name.equals("play.resources")) return Category.SYSTEM;
        return Category.PLAYBACK;
    }

    public static Category nativePrefix(String prefix) {
        String value = prefix == null ? "" : prefix.toLowerCase(Locale.ROOT);
        if (value.equals("ad") || value.startsWith("ao") || value.startsWith("af") || value.startsWith("ffmpeg/audio")) return Category.AUDIO;
        if (value.equals("vd") || value.startsWith("vo") || value.startsWith("vf") || value.startsWith("ffmpeg/video")) return Category.VIDEO;
        if (value.startsWith("sub") || value.startsWith("osd") || value.startsWith("lua")) return Category.SUBTITLE;
        if (value.startsWith("demux") || value.contains("http") || value.startsWith("stream")) return Category.NETWORK;
        return Category.SYSTEM;
    }

    public static Category text(String tag) {
        String value = tag == null ? "" : tag.toLowerCase(Locale.ROOT);
        if (value.equals("lab")) return Category.LAB;
        if (value.equals("quickjs") || value.equals("python-spider")) return Category.NETWORK;
        if (value.contains("subtitle") || value.contains("libass") || value.contains("script") || value.equals("ass")) return Category.SUBTITLE;
        if (value.contains("audio") || value.contains("audiotrack")) return Category.AUDIO;
        if (value.contains("surface") || value.contains("video") || value.contains("render") || value.contains("codec")) return Category.VIDEO;
        // ExoPlayer 链路日志（含 HLS 广告过滤 exo-hls-adblock）属于播放流程；原先无关键词落到
        // SYSTEM(内核设备)，导致只在“内核设备”下可见，网页“播放”tab 也看不到。audio/video
        // 专用 tag 已在上方能命中，不受影响；放在 NETWORK 判断前让播放器缓存也归播放。
        if (value.startsWith("exo-")) return Category.PLAYBACK;
        if (value.contains("http") || value.contains("proxy") || value.contains("network") || value.contains("okhttp") || value.contains("spider") || value.contains("resolve") || value.contains("cache") || value.contains("request")) return Category.NETWORK;
        if (value.contains("playback") || value.contains("player") || value.contains("trace") || value.contains("track")) return Category.PLAYBACK;
        // 站源分类/详情/搜索/播放等明细日志属于加载链路的一环，必须与 load-trace 同组（PLAYBACK）。
        // 之前它们落到默认 SYSTEM，导致只关“内核设备”时明细被写前过滤，加载链路只剩 start/ok 骨架。
        if (value.equals("home") || value.equals("homevideo") || value.equals("category")
                || value.equals("detail") || value.equals("search")
                || value.equals("action") || value.equals("vod") || value.equals("play")) return Category.PLAYBACK;
        return Category.SYSTEM;
    }

    public static boolean accepts(int mask, Category category) { return category == null || (mask & category.bit) != 0; }
    public static String summary(int mask) {
        StringBuilder result = new StringBuilder();
        for (Category category : Category.values()) {
            if (result.length() > 0) result.append(',');
            result.append(category.name().toLowerCase(Locale.ROOT)).append('=').append(accepts(mask, category) ? "on" : "off");
        }
        return result.toString();
    }
}
