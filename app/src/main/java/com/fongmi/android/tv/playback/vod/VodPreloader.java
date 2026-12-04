package com.fongmi.android.tv.playback.vod;

/** Tracks the single upstream-style next-episode candidate on the application thread. */
public final class VodPreloader {
    private static final long PRELOAD_DELAY_MS = 15_000;
    private static final long MAX_SAMPLE_GAP_MS = 1_500;

    public record Target(String content, String site, String flag, String current, String next) {}

    public static final class Candidate {
        private final Target target;

        private Candidate(Target target) { this.target = target; }

        public Target target() { return target; }
    }

    private Target target;
    private Candidate candidate;
    private long previous = -1;
    private long elapsed;

    public Candidate update(Target target, long now, boolean playing, boolean eligible) {
        return update(target, now, playing, eligible, false);
    }

    /**
     * @param urgent 已真实播放且进入片尾预载窗口。此时到切集点可能只剩几秒（例如用户拖到片尾附近
     *              续播），15 秒的稳定播放门槛永远走不完；urgent 时跳过该门槛，立即产生候选，
     *               避免 waiting_actual_playback → fallback_no_result → 下一集重建。
     */
    public Candidate update(Target target, long now, boolean playing, boolean eligible, boolean urgent) {
        if (!java.util.Objects.equals(this.target, target)) {
            reset();
            this.target = target;
        }
        if (target == null) return null;
        long interval = now - previous;
        if (playing && previous != -1 && interval > 0 && interval <= MAX_SAMPLE_GAP_MS) {
            elapsed = Math.min(PRELOAD_DELAY_MS, elapsed + interval);
        }
        previous = playing ? now : -1;
        if (!playing || !eligible || (!urgent && elapsed < PRELOAD_DELAY_MS) || candidate != null) return null;
        return candidate = new Candidate(target);
    }

    public boolean accepts(Candidate candidate) {
        return candidate != null && this.candidate == candidate;
    }

    public void reset() {
        target = null;
        candidate = null;
        previous = -1;
        elapsed = 0;
    }
}
