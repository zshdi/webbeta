package com.fongmi.android.tv.player.exo;

import android.app.ActivityManager;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.PowerManager;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.Player;
import androidx.media3.mpvplayer.VodMpvQueueTransport;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.player.PlaybackAutoContext;
import com.fongmi.android.tv.player.PlaybackAutoContextStore;
import com.fongmi.android.tv.player.PlaybackResourceClassifier;
import com.fongmi.android.tv.player.engine.PlaySpec;
import com.fongmi.android.tv.playback.vod.VodPreloader;
import com.fongmi.android.tv.playback.vod.NextEpisodeResolution;
import com.fongmi.android.tv.playback.vod.isolation.VodResolveClient;
import com.fongmi.android.tv.setting.PlayerSetting;
import com.fongmi.android.tv.setting.PreloadSetting;
import com.fongmi.android.tv.web.WebHomeInlineVodStore;

import java.io.IOException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

import okhttp3.HttpUrl;

/** Main-thread owner of a single speculative next-episode task. */
public final class NextEpisodePreload {
    /**
     * Foreground runway required before a speculative next-episode resolve may run. It must stay
     * below this player's steady-state buffer ceiling: a 48-minute HLS episode was measured at
     * 11.0-11.7s buffered while playing READY, so a 12s gate could never be met and every attempt
     * was interrupted. Six seconds is still well above the rebuffer watermark, and
     * interruptForBuffer still cancels the job if the runway really collapses.
     */
    private static final long BUFFER_MS = 6_000;
    private static final long TYPE_FOUR_WINDOW_MS = 25_000;
    private static final Executor WORKER = Executors.newSingleThreadExecutor();
    private static Job active;

    public record Target(String content, String site, String line, String current, String flag, String next) {}

    private final VodPreloader playback = new VodPreloader();
    private final NextEpisodeResolution.Recovery recovery = new NextEpisodeResolution.Recovery();
    private record Resolved(PlaybackAutoContext.SessionToken session, MediaItem current, SiteApi.PreparedVodPlayer payload, PlaylistDraft playlistResult) {}

    private final NextEpisodeResolution<Resolved> resolved = new NextEpisodeResolution<>();
    private Target candidate;
    private Player player;
    private MediaItem current;
    private PlaybackAutoContext.SessionToken currentSession;
    private String lastPhase;
    private String lastMpvForegroundReason;
    private boolean attempted;
    private PlaylistDraft lastDraft;
    private boolean mpvForegroundRetryUsed;

    /** 兼容旧调用点（含单测）：无片尾提前切集时 earlyCutMs 为 0。 */
    public void tick(Player exo, Target target, long now, boolean queueAllowed, boolean mpv) {
        tick(exo, target, now, queueAllowed, mpv, 0);
    }

    public void tick(Player exo, Target target, long now, boolean queueAllowed, boolean mpv, long earlyCutMs) {
        MediaItem item = exo == null ? null : exo.getCurrentMediaItem();
        // Inline WebHome resolution uses the foreground Source even via SiteApi's isolated entry.
        if (item == null || target == null || WebHomeInlineVodStore.KEY.equals(target.site())
                || !PreloadSetting.isNextEpisodePreload()) {
            reset();
            return;
        }
        if (mpv && !queueAllowed) {
            rejectMpvQueue(com.fongmi.android.tv.setting.PlayerSetting.isAutoPlay()
                    ? "mpv_ending_skip" : "mpv_auto_advance_disabled");
            return;
        }
        boolean mpvPython = mpv && SiteApi.supportsPythonPreload(target.site());
        boolean mpvTypeFour = mpv && !mpvPython && SiteApi.supportsTypeFourPreload(target.site());
        if (mpv && !mpvPython && !mpvTypeFour) {
            rejectMpvQueue("mpv_source_unsupported");
            return;
        }
        var session = PlaybackAutoContextStore.process().snapshot().session();
        if (exo != player || item != current || !target.equals(candidate) || !mpv && !session.equals(currentSession)) {
            if (active != null && active.owner == this) active.traceCancel("tick_owner_changed");
            reset();
            player = exo;
            current = item;
            candidate = target;
            currentSession = session;
        }
        var mpvSample = exo instanceof androidx.media3.mpvplayer.MpvPlayer nativeMpv ? nativeMpv.vodForegroundSample() : null;
        boolean playing = mpvSample == null ? exo.isPlaying() && !exo.isPlayingAd()
                : mpvSample.playing() && !mpvSample.playingAd();
        String bufferBlock = mpvSample == null ? null : mpvBufferBlockReason(mpvSample);
        boolean normalBuffer = mpvSample == null ? safeBuffer(exo) : bufferBlock == null;
        if (!normalBuffer && (active == null || active.owner != this || !active.canFinishInBufferedTail())) {
            playback.update(toTarget(target), now, playing, false);
            Job job = active;
            boolean owned = job != null && job.owner == this;
            traceBufferGate(exo, mpvSample, bufferBlock, owned && !job.cancelled);
            if (owned) job.interruptForBuffer("tick_buffer_gate");
            return;
        }
        Job inFlight = active;
        if (inFlight != null) {
            if (inFlight.owner == this) {
                String systemDenial = systemBlock(inFlight.session);
                if (systemDenial != null) {
                    if (mpvSample != null && !inFlight.cancelled)
                        ((androidx.media3.mpvplayer.MpvPlayer) exo).logVodForegroundBlock(null,
                                "prepare_interrupted", systemDenial, mpvSample);
                    inFlight.traceCancel("system");
                    cancelOwned();
                } else {
                    if (!queueAllowed) inFlight.stopPlaylistProbe();
                    if (!normalBuffer) trace("continuing_buffered_tail");
                }
            }
            return;
        }
        var traffic = ExoPreloadTrafficCoordinator.process();
        boolean python = mpv ? mpvPython : SiteApi.supportsPythonPreload(target.site());
        boolean typeFour = mpv ? mpvTypeFour : SiteApi.supportsTypeFourPreload(target.site());
        boolean spider = !mpv && SiteApi.supportsSpiderPreload(target.site());
        boolean preparedSource = python || typeFour || spider;
        var currentMedia = item.localConfiguration;
        String currentUri = currentMedia == null ? "" : currentMedia.uri.toString();
        boolean currentRouteAllowed = !preparedSource || currentMedia != null
                && currentMedia.drmConfiguration == null && !exo.isCurrentMediaItemLive()
                && (queueAllowed ? SiteApi.isRemotePreparedHttpShape(currentUri) : SiteApi.isRemoteDirectUrlShape(currentUri));
        long currentDuration = exo.getDuration();
        // 片尾值异常（接近整集时长）时限制 lead，保证切集点后至少留 5 秒，避免窗口恒真导致一直预载。
        long leadMs = currentDuration > 0 ? Math.min(Math.max(0, earlyCutMs), Math.max(0, currentDuration - 5_000)) : 0;
        boolean withinWindow = !preparedSource || NextEpisodeResolution.withinWindow(exo.getCurrentPosition(), exo.getDuration(),
                exo.getPlaybackParameters().speed, leadMs)
                && (!typeFour && !spider || exo.getDuration() - exo.getCurrentPosition() - leadMs
                        <= TYPE_FOUR_WINDOW_MS * exo.getPlaybackParameters().speed);
        // Only yield to Media3's own forward preload (which competes on the same readahead
        // bandwidth). The foreground PreCache also holds a CUSTOM traffic lease for 30+s at a
        // time; counting it here starved the next-episode resolution until the very end of the
        // episode, leaving no time to prepare the queued item before the early cut. The CUSTOM
        // source is already guarded here by `attempted`/`active`, so it needs no extra gate.
        int media3Count = !mpv ? traffic.snapshot(session).media3Count() : 0;
        boolean media3Preloading = media3Count > 0;
        boolean routeReady = currentRouteAllowed && withinWindow && !media3Preloading;
        String systemDenial = routeReady ? systemBlock(session) : null;
        boolean admitted = routeReady && systemDenial == null;
        com.github.catvod.crawler.SpiderDebug.log("exo-next-episode",
                "actor=prepare phase=diag_tick queueAllowed=%s mpv=%s preparedSource=%s currentRouteAllowed=%s withinWindow=%s media3Preloading=%s routeReady=%s systemDenial=%s admitted=%s pos=%d dur=%d lead=%d",
                queueAllowed, mpv, preparedSource, currentRouteAllowed, withinWindow, media3Preloading, routeReady,
                systemDenial, admitted, exo.getCurrentPosition(), currentDuration, leadMs);
        int probeFlags = 0;
        if (admitted) probeFlags |= NextEpisodeProbe.F_ADMITTED;
        if (withinWindow) probeFlags |= NextEpisodeProbe.F_WITHIN_WINDOW;
        if (media3Preloading) probeFlags |= NextEpisodeProbe.F_MEDIA3;
        if (playing) probeFlags |= NextEpisodeProbe.F_PLAYING;
        if (currentRouteAllowed) probeFlags |= NextEpisodeProbe.F_ROUTE_OK;
        NextEpisodeProbe.tick(probeFlags, exo.getCurrentPosition(), currentDuration, leadMs, media3Count, target.hashCode());
        var saved = resolved.peek(key(target), now);
        boolean usable = saved != null && SiteApi.canReuseExoPlaylistResult(saved.payload());
        var draft = usable ? saved.playlistResult() : null;
        boolean mpvRetry = mpv && preparedSource && queueAllowed && claimMpvForegroundRetry(draft,
                normalBuffer && admitted && saved != null && saved.current() == current);
        boolean retry = mpv ? mpvRetry : attempted && preparedSource && queueAllowed && recovery.pending()
                && admitted && (draft == null || !draft.isCurrent());
        var preloadCandidate = playback.update(toTarget(target), now, playing, admitted && !attempted,
                admitted && playing && withinWindow);
        if (preloadCandidate != null) NextEpisodeProbe.incCandidate();
        if (preloadCandidate == null && !retry) {
            if (!currentRouteAllowed) trace("unsupported_current_route");
            else if (!withinWindow) trace("outside_preload_window");
            else if (!admitted && draft == null) {
                if (mpvSample != null && systemDenial != null && (!"waiting_system_or_traffic".equals(lastPhase)
                        || !java.util.Objects.equals(lastMpvForegroundReason, systemDenial))) {
                    ((androidx.media3.mpvplayer.MpvPlayer) exo).logVodForegroundBlock(null,
                            "prepare_wait", systemDenial, mpvSample);
                    lastMpvForegroundReason = systemDenial;
                }
                trace("waiting_system_or_traffic");
            }
            else if (!attempted) trace("waiting_actual_playback");
            return;
        }
        var registration = mpv ? null : traffic.acquire(session, ExoPreloadTrafficCoordinator.Source.CUSTOM);
        if (!mpv && !registration.active()) {
            trace("waiting_system_or_traffic");
            return;
        }
        if (retry && !mpv) recovery.claim();
        attempted = true;
        var reuse = retry && usable ? saved.payload() : null;
        trace(mpvRetry ? "mpv_retrying_after_foreground_yield"
                : reuse != null ? "recovering_queue_draft" : retry ? "retrying_interrupted_resolution" : "resolving");
        if (exo.getTotalBufferedDuration() < BUFFER_MS) trace("resolving_on_buffered_tail");
        Job job = new Job(this, exo, target, session, registration, python, typeFour, spider, queueAllowed, mpv, reuse);
        active = job;
        NextEpisodeProbe.incResolve();
        exo.addListener(job);
        WORKER.execute(job);
    }

    private void rejectMpvQueue(String reason) {
        String previous = lastPhase;
        reset();
        lastPhase = previous;
        trace(reason);
    }

    private static NextEpisodeResolution.Key key(Target target) {
        return new NextEpisodeResolution.Key(target.content(), target.site(), target.line(), target.flag(), target.next());
    }

    private boolean claimMpvForegroundRetry(PlaylistDraft draft, boolean ready) {
        if (!ready || !attempted || mpvForegroundRetryUsed || draft == null
                || !draft.mpvForegroundYielded || !draft.isQueuedScopeCurrent()) return false;
        mpvForegroundRetryUsed = true;
        return true;
    }

    private void traceBufferGate(Player gate, androidx.media3.mpvplayer.MpvPlayer.VodForegroundSample sample,
                                 String reason, boolean interrupting) {
        boolean repeat = "waiting_foreground_buffer".equals(lastPhase)
                && (sample == null || java.util.Objects.equals(lastMpvForegroundReason, reason));
        if (sample != null && (interrupting || !repeat)) {
            ((androidx.media3.mpvplayer.MpvPlayer) gate).logVodForegroundBlock(null,
                    interrupting ? "prepare_interrupted" : "prepare_wait", reason, sample);
        }
        if (repeat) return;
        lastPhase = "waiting_foreground_buffer";
        lastMpvForegroundReason = reason;
        long duration = sample == null ? gate.getDuration() : sample.durationMs();
        long buffered = sample == null ? gate.getTotalBufferedDuration() : sample.bufferedMs();
        boolean tail = NextEpisodeResolution.bufferedToEnd(duration,
                sample == null ? gate.getBufferedPosition() : sample.bufferedPositionMs());
        com.github.catvod.crawler.SpiderDebug.log("exo-next-episode",
                "actor=prepare phase=waiting_foreground_buffer playing=%s state=%d bufferedMs=%d positionMs=%d durationMs=%d tail=%s",
                sample == null ? gate.isPlaying() : sample.playing(), sample == null ? gate.getPlaybackState() : sample.state(),
                buffered, sample == null ? gate.getCurrentPosition() : sample.positionMs(), duration, tail);
        if (com.fongmi.android.tv.BuildConfig.DEBUG) android.util.Log.i("E-SP14-RESOLVE",
                "phase=waiting_foreground_buffer bufferedMs=" + buffered + " tail=" + tail);
    }

    private void trace(String phase) {
        if (phase.equals(lastPhase)) return;
        String previous = lastPhase;
        lastPhase = phase;
        NextEpisodeProbe.phase(phase);
        com.github.catvod.crawler.SpiderDebug.log("exo-next-episode", "actor=prepare phase=%s previous=%s",
                phase, previous == null ? "unobserved" : previous);
        if (com.fongmi.android.tv.BuildConfig.DEBUG) android.util.Log.i("E-SP14-RESOLVE", "phase=" + phase);
    }

    private static VodPreloader.Target toTarget(Target target) {
        return new VodPreloader.Target(target.content(), target.site(), target.flag(), target.current(), target.next());
    }

    public static final class PlaylistDraft {
        private final Result result;
        private final SiteApi.PreparedVodPlayer prepared;
        private final PlaybackAutoContext.SessionToken session;
        private final boolean mpv;
        private final com.fongmi.android.tv.setting.Setting.AdblockPolicy hlsAdPolicy;
        private VodMpvQueueTransport transport;
        private boolean mpvForegroundYielded;

        private PlaylistDraft(Result result, SiteApi.PreparedVodPlayer prepared, PlaybackAutoContext.SessionToken session,
                              boolean mpv, VodMpvQueueTransport transport) {
            this.result = result;
            this.prepared = prepared;
            this.session = session;
            this.mpv = mpv;
            this.hlsAdPolicy = transport == null || transport.hlsAdblockAtPrepare() == null ? null
                    : com.fongmi.android.tv.setting.Setting.adblockPolicy();
            this.transport = transport;
        }

        public Result result() { return result; }
        public SiteApi.PreparedVodPlayer prepared() { return prepared; }
        public boolean mpv() { return mpv; }
        public void markForegroundYielded() {
            if (mpv && transport == null) mpvForegroundYielded = true;
        }
        public VodMpvQueueTransport takeTransport() {
            var old = transport;
            transport = null;
            return old;
        }
        public void closeUnused() {
            var unused = takeTransport();
            if (unused != null) com.fongmi.android.tv.utils.Task.execute(unused::close);
        }
        public boolean isCurrent() {
            return session.equals(PlaybackAutoContextStore.process().snapshot().session())
                    && SiteApi.canReuseExoPlaylistResult(prepared) && isMpvAdPolicyCurrent();
        }

        public boolean isMpvAdPolicyCurrent() {
            return hlsAdPolicy == null || hlsAdPolicy.equals(com.fongmi.android.tv.setting.Setting.adblockPolicy());
        }

        public boolean isQueuedScopeCurrent() {
            return session.equals(PlaybackAutoContextStore.process().snapshot().session())
                    && SiteApi.matchesQueuedExoVodScope(prepared) && (!mpv || isMpvAdPolicyCurrent());
        }

        public MpvForegroundBlock mpvForegroundQueueBlock(androidx.media3.mpvplayer.MpvPlayer player) {
            String reason = systemBlock(session);
            if (reason == null && !com.fongmi.android.tv.setting.PlayerSetting.isAutoPlay()) reason = "autoplay_disabled";
            var sample = player.vodForegroundSample();
            if (reason == null) reason = mpvBufferBlockReason(sample);
            return reason == null ? null : new MpvForegroundBlock(reason, sample);
        }

        public boolean foregroundAllowsQueue(Player player) {
            if (!systemAllows(session) || !com.fongmi.android.tv.setting.PlayerSetting.isAutoPlay()
                    || !player.isPlaying() || player.isPlayingAd() || player.getPlaybackState() != Player.STATE_READY) return false;
            return safeBuffer(player) || NextEpisodeResolution.bufferedToEnd(player.getDuration(), player.getBufferedPosition());
        }

        public Runnable takeTrafficLease(Player player) {
            if (!isCurrent() || !foregroundAllowsQueue(player)) return null;
            if (mpv) return transport == null ? null : () -> { };
            var coordinator = ExoPreloadTrafficCoordinator.process();
            // 与 tick 的解析入口保持同一口径：只有 Media3 自身的前向预载才争抢同一条 readahead 带宽。
            // 前台 PreCache 持有的 CUSTOM lease 是当前正在播放内容的缓存（可达 30+s），不是下一集入队的
            // 带宽竞争；tick 已因此只用 media3Count 放行解析。若这里仍按 isActive()（含 CUSTOM）判断，
            // 就会出现 draft 已就绪却长时间卡在 waiting_foreground_or_traffic，错过片尾提前切集窗口后
            // 走 fallback 重建 / 重播。
            if (coordinator.snapshot(session).media3Count() > 0) return null;
            var lease = coordinator.acquire(session, ExoPreloadTrafficCoordinator.Source.MEDIA3);
            return lease.active() ? lease::close : null;
        }
    }

    public PlaylistDraft peekPlaylistResult(Player activePlayer, Target target, long now) {
        if (activePlayer == null || activePlayer != player || target == null || !target.equals(candidate)
                || activePlayer.getCurrentMediaItem() != current || !PreloadSetting.isNextEpisodePreload()) return null;
        var entry = resolved.peek(new NextEpisodeResolution.Key(target.content(), target.site(), target.line(), target.flag(), target.next()), now);
        if (entry == null || entry.current() != current
                || !entry.session().equals(PlaybackAutoContextStore.process().snapshot().session())) return null;
        var draft = entry.playlistResult();
        if (draft != null && !draft.isMpvAdPolicyCurrent()) {
            draft.closeUnused();
            if (lastDraft == draft) lastDraft = null;
            resolved.clear();
            attempted = false;
            trace("mpv_hls_ad_policy_changed");
            return null;
        }
        return draft != null && draft.mpvForegroundYielded ? null : draft;
    }

    public SiteApi.PreparedVodPlayer takePrepared(Player activePlayer, String content, String site,
                                                      String line, String flag, String id) {
        if (activePlayer != player || !PreloadSetting.isNextEpisodePreload()) {
            trace("fallback_scope_or_disabled");
            clearDraft();
            resolved.clear();
            return null;
        }
        var prepared = resolved.take(new NextEpisodeResolution.Key(content, site, line, flag, id),
                android.os.SystemClock.elapsedRealtime());
        cancelOwned();
        clearDraft();
        if (prepared == null || prepared.current() != activePlayer.getCurrentMediaItem()
                || !prepared.session().equals(PlaybackAutoContextStore.process().snapshot().session())) {
            trace("fallback_no_result");
            return null;
        }
        if (activePlayer instanceof androidx.media3.mpvplayer.MpvPlayer) {
            trace("fallback_mpv_requires_ordinary_resolution");
            return null;
        }
        if (prepared.payload().queueOnly()) {
            trace("fallback_requires_ordinary_resolution");
            return null;
        }
        trace("fallback_reuse_result");
        return prepared.payload();
    }

    private void clearDraft() {
        if (lastDraft != null) lastDraft.closeUnused();
        lastDraft = null;
    }

    public void reset() {
        cancelOwned();
        clearDraft();
        resolved.clear();
        playback.reset();
        candidate = null;
        current = null;
        player = null;
        currentSession = null;
        lastPhase = null;
        lastMpvForegroundReason = null;
        attempted = false;
        mpvForegroundRetryUsed = false;
        recovery.reset();
    }

    private void cancelOwned() {
        if (active != null && active.owner == this) active.cancel();
    }

    static boolean yieldToCurrentEpisode() {
        if (active == null) return false;
        active.cancel();
        return active.mediaBusy;
    }

    public record MpvForegroundBlock(String reason, androidx.media3.mpvplayer.MpvPlayer.VodForegroundSample sample) {
        public boolean retainQueuedSuccessor() {
            if (sample == null || sample.state() != Player.STATE_READY || !sample.playing() || sample.playingAd()
                    || sample.seekTargetPending() || sample.nativeFullyBuffered() || sample.durationMs() <= 0
                    || sample.positionMs() < 0 || sample.bufferedPositionMs() < 0
                    || NextEpisodeResolution.bufferedToEnd(sample.durationMs(), sample.bufferedPositionMs())) return false;
            long duration = sample.durationMs();
            if ("at_end_without_full_tail".equals(reason)) return sample.positionMs() >= duration;
            if (!"tail_not_confirmed".equals(reason) || sample.positionMs() >= duration) return false;
            return sample.bufferedMs() >= 0 && sample.bufferedMs() < duration - sample.positionMs();
        }
    }

    private static String mpvBufferBlockReason(androidx.media3.mpvplayer.MpvPlayer.VodForegroundSample sample) {
        if (sample.state() != Player.STATE_READY) return "player_not_ready";
        if (sample.playingAd()) return "playing_ad";
        if (!sample.playing()) return "not_playing";
        long duration = sample.durationMs();
        if (duration <= 0) return "duration_unavailable";
        if (sample.nativeFullyBuffered() || NextEpisodeResolution.bufferedToEnd(duration, sample.bufferedPositionMs()))
            return null;
        long position = sample.positionMs();
        if (position >= duration) return "at_end_without_full_tail";
        return sample.bufferedMs() >= duration - position ? null : "tail_not_confirmed";
    }

    private static boolean safeBuffer(Player player) {
        if (player instanceof androidx.media3.mpvplayer.MpvPlayer mpv)
            return mpvBufferBlockReason(mpv.vodForegroundSample()) == null;
        long duration = player.getDuration();
        return player.isPlaying() && player.getPlaybackState() == Player.STATE_READY
                && !player.isPlayingAd() && duration > 0
                && enoughRunway(duration, player.getBufferedPosition(), player.getTotalBufferedDuration());
    }

    /**
     * Twelve seconds of runway is the ordinary rule, but it can never be met inside the last
     * twelve seconds of an episode even when the whole tail is already downloaded. In that case a
     * fully buffered tail is just as safe: playback cannot starve, so the inline resolve may start.
     */
    private static boolean enoughRunway(long duration, long bufferedPosition, long totalBufferedMs) {
        return duration > 0 && (totalBufferedMs >= BUFFER_MS
                || NextEpisodeResolution.bufferedToEnd(duration, bufferedPosition));
    }

    private static boolean systemAllows(PlaybackAutoContext.SessionToken session) {
        return systemBlock(session) == null;
    }

    private static String systemBlock(PlaybackAutoContext.SessionToken session) {
        App app = App.get();
        ConnectivityManager connectivity = app.getSystemService(ConnectivityManager.class);
        NetworkCapabilities network = connectivity == null ? null : connectivity.getNetworkCapabilities(connectivity.getActiveNetwork());
        if (network == null) return "network_unavailable";
        if (!network.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return "network_unvalidated";
        if (!network.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) return "metered_network";
        PowerManager power = app.getSystemService(PowerManager.class);
        if (power == null) return "power_status_unavailable";
        if (power.isPowerSaveMode()) return "power_save";
        if (android.os.Build.VERSION.SDK_INT >= 29 && power.getCurrentThermalStatus() >= PowerManager.THERMAL_STATUS_SEVERE)
            return "thermal_limit";
        var memory = ExoMemoryPressureCoordinator.process().currentDecision(session);
        if (memory != null && memory.preloadPaused()) return "memory_policy_paused";
        ActivityManager manager = app.getSystemService(ActivityManager.class);
        if (manager == null) return "memory_status_unavailable";
        var info = new ActivityManager.MemoryInfo();
        manager.getMemoryInfo(info);
        return info.lowMemory ? "device_low_memory" : null;
    }

    private static final class Job implements Runnable, Player.Listener {
        private final NextEpisodePreload owner;
        private final Player player;
        private final Target target;
        private final PlaybackAutoContext.SessionToken session;
        private final boolean python;
        private final boolean typeFour;
        private final boolean spider;
        private final boolean mpv;
        private final VodResolveClient resolver;
        private final SiteApi.PreparedVodPlayer reuse;
        private final ExoPreloadTrafficCoordinator.Registration registration;
        private final int configuration = VodConfig.getCid();
        private volatile boolean mediaBusy;
        private volatile boolean cancelled;
        private volatile boolean rawResolveStarted;
        private boolean interrupted;
        private volatile boolean playlistAllowed;
        /** Immutable snapshot of the autoplay/queue permission captured when this job started. */
        private final boolean queueAllowed;
        private volatile okhttp3.Call playlistProbe;
        private volatile okhttp3.Call typeFourProbe;
        private volatile VodMpvQueueTransport mpvProbe;
        private boolean detached;

        Job(NextEpisodePreload owner, Player player, Target target, PlaybackAutoContext.SessionToken session,
            ExoPreloadTrafficCoordinator.Registration registration, boolean python, boolean typeFour, boolean spider, boolean playlistAllowed, boolean mpv,
            SiteApi.PreparedVodPlayer reuse) {
            this.owner = owner;
            this.player = player;
            this.target = target;
            this.session = session;
            this.registration = registration;
            this.python = python;
            this.typeFour = typeFour;
            this.spider = spider;
            this.mpv = mpv;
            this.playlistAllowed = playlistAllowed;
            this.queueAllowed = playlistAllowed;
            this.reuse = reuse;
            this.resolver = python && reuse == null ? new VodResolveClient(App.get()) : null;
        }

        @Override public void onEvents(Player player, Player.Events events) {
            if (player.getCurrentMediaItem() != owner.current) {
                traceCancel("event_media_identity");
                cancel();
            } else if (!safeBuffer(player) && !canFinishInBufferedTail()) interruptForBuffer("event_buffer_gate");
        }

        @Override public void onPositionDiscontinuity(Player.PositionInfo from, Player.PositionInfo to, int reason) {
            if (reason != Player.DISCONTINUITY_REASON_SEEK && reason != Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) return;
            if (java.util.Objects.equals(from.mediaItem, owner.current) && java.util.Objects.equals(to.mediaItem, owner.current))
                requestRecovery("interrupted_by_seek");
            if (mpv && playlistAllowed && !cancelled && active == this
                    && player instanceof androidx.media3.mpvplayer.MpvPlayer nativeMpv) {
                nativeMpv.logVodForegroundBlock(null, "prepare_probe_disabled", "seek_discontinuity",
                        nativeMpv.vodForegroundSample());
            }
            stopPlaylistProbe();
        }

        void interruptForBuffer(String reason) {
            int state = player.getPlaybackState();
            if (player.getPlayWhenReady() && (state == Player.STATE_READY || state == Player.STATE_BUFFERING))
                requestRecovery("interrupted_by_foreground_buffer");
            traceCancel(reason);
            cancel();
        }

        private void requestRecovery(String reason) {
            if (!mpv && (python || typeFour || spider) && active == this && sameScope()) {
                interrupted = true;
                owner.recovery.request();
                owner.trace(reason);
            }
        }

        void traceCancel(String reason) {
            if (mpv && !cancelled && com.fongmi.android.tv.BuildConfig.DEBUG) android.util.Log.d("P12-MPV-QUEUE",
                    "cancel_reason=" + reason + " state=" + player.getPlaybackState() + " playing=" + player.isPlaying()
                            + " bufferMs=" + player.getTotalBufferedDuration() + " pos=" + player.getCurrentPosition());
        }

        private void ownPlaylistProbe(okhttp3.Call call) {
            playlistProbe = call;
            if (!playlistAllowed || !prepareScopeValid()) call.cancel();
        }

        void stopPlaylistProbe() {
            playlistAllowed = false;
            okhttp3.Call call = playlistProbe;
            if (call != null) call.cancel();
            VodMpvQueueTransport lease = mpvProbe;
            if (lease != null) com.fongmi.android.tv.utils.Task.execute(lease::close);
        }

        void cancel() {
            synchronized (this) { cancelled = true; }
            var resolve = typeFourProbe;
            if (resolve != null) resolve.cancel();
            stopPlaylistProbe();
            if (resolver != null) resolver.close();
            if (!detached) {
                detached = true;
                player.removeListener(this);
            }
        }

        @Override public void run() {
            SiteApi.PreparedVodPlayer preparedResult = null;
            PlaylistDraft playlistResult = null;
            try {
                if (!available()) return;
                if (python || typeFour || spider) {
                    if (reuse == null) {
                        rawResolveStarted = true;
                        if (com.fongmi.android.tv.BuildConfig.DEBUG) android.util.Log.i("E-SP14-RESOLVE", "candidate_start");
                        java.util.function.Consumer<okhttp3.Call> ownMediaProbe = !mpv && playlistAllowed ? this::ownPlaylistProbe : null;
                        preparedResult = typeFour ? SiteApi.preloadTypeFourPlayer(target.site(), target.flag(), target.next(), call -> {
                            typeFourProbe = call;
                            if (cancelled) call.cancel();
                        }, ownMediaProbe, mpv)
                                : spider ? SiteApi.preloadSpiderPlayer(target.site(), target.flag(), target.next(), ownMediaProbe)
                                : SiteApi.preloadPythonPlayer(target.site(), target.flag(), target.next(), resolver, ownMediaProbe, mpv);
                    } else {
                        preparedResult = reuse;
                    }
                    com.github.catvod.crawler.SpiderDebug.log("exo-next-episode",
                            "actor=prepare phase=diag_resolved prepared=%s queueAllowed=%s scopeOk=%s cancelled=%s mpv=%s",
                            preparedResult != null, queueAllowed, prepareScopeValid(), cancelled, mpv);
                    if (preparedResult != null) {
                        var raw = preparedResult;
                        if (reuse == null) App.post(() -> publishPrepared(raw, null));
                        boolean gateAllowed = projectionAuthorized();
                        com.github.catvod.crawler.SpiderDebug.log("exo-next-episode",
                                "actor=prepare phase=diag_projection_gate allowed=%s queueAllowed=%s scopeOk=%s",
                                gateAllowed, queueAllowed, projectionAuthorized());
                        if (gateAllowed) {
                            Result queueResult = mpv ? SiteApi.prepareMpvPlaylistResult(raw)
                                    : SiteApi.previewPlaylistResult(raw, target.flag());
                            com.github.catvod.crawler.SpiderDebug.log("exo-next-episode",
                                    "actor=prepare phase=diag_projection_result queueResultNull=%s", queueResult == null);
                            if (mpv && queueResult == null) {
                                com.github.catvod.crawler.SpiderDebug.log("exo-next-episode", "actor=prepare phase=mpv_result_not_direct");
                            }
                            if (queueResult != null && projectionAuthorized()) {
                                VodMpvQueueTransport proxy = null;
                                var adPolicy = mpv ? com.fongmi.android.tv.setting.Setting.adblockPolicy() : null;
                                if (mpv) {
                                    var spec = PlaySpec.from(queueResult, target.content(), androidx.media3.common.MediaMetadata.EMPTY);
                                    spec.setHeaders(new java.util.HashMap<>(spec.getHeaders()));
                                    try {
                                        long selectedHlsBitrate = player instanceof androidx.media3.mpvplayer.MpvPlayer nativePlayer
                                                ? nativePlayer.selectedHlsBitrateForPreload() : 0;
                                        proxy = VodMpvQueueTransport.openBound(queueResult.getRealUrl(), spec.checkUa().getHeaders(),
                                                adPolicy.enabled(), selectedHlsBitrate, lease -> {
                                            mpvProbe = lease;
                                            if (!playlistAllowed || cancelled) lease.close();
                                        });
                                    } catch (java.io.IOException refused) {
                                        com.github.catvod.crawler.SpiderDebug.log("exo-next-episode",
                                                "actor=prepare phase=mpv_transport_refused reason=%s destination=%s",
                                                VodMpvQueueTransport.refusalReason(refused),
                                                VodMpvQueueTransport.refusalDestination(refused));
                                        return;
                                    } finally { mpvProbe = null; }
                                    String manifestMime = proxy.manifestMimeType();
                                    if (manifestMime != null) queueResult.setFormat(manifestMime.contains("mpegurl")
                                            ? MimeTypes.APPLICATION_M3U8 : manifestMime);
                                    if (manifestMime != null && manifestMime.contains("mpegurl")) {
                                        com.github.catvod.crawler.SpiderDebug.log("exo-next-episode",
                                                "actor=prepare phase=hls_media_warm status=%s", proxy.hlsWarmStatus());
                                    }
                                }
                                var draft = new PlaylistDraft(queueResult, raw, session, mpv, proxy);
                                if (draft.hlsAdPolicy != null && !draft.hlsAdPolicy.equals(adPolicy)) {
                                    draft.closeUnused();
                                    return;
                                }
                                playlistResult = draft;
                                if (mpv && com.fongmi.android.tv.BuildConfig.DEBUG) android.util.Log.d("P12-MPV-QUEUE", "lease_ready");
                            }
                        }
                    }
                    return;
                }
                // Unified same-player path: every direct URL is wrapped into the same
                // PreparedVodPlayer envelope and projected by URL shape only — no probe,
                // no manifest fetch, no header equality gate.
                preparedResult = SiteApi.preloadDirectUrl(target.site(), target.flag(), target.next());
                if (preparedResult == null || !prepareScopeValid()) return;
                var directRaw = preparedResult;
                if (reuse == null) App.post(() -> publishPrepared(directRaw, null));
                if (projectionAuthorized()) {
                    Result directQueueResult = SiteApi.previewPlaylistResult(directRaw, target.flag());
                    if (directQueueResult != null && projectionAuthorized()) {
                        PlaySpec directSpec = PlaySpec.from(directQueueResult, "", null).checkUa();
                        var classification = PlaybackResourceClassifier.classifyRequest(
                                directSpec.getUrl(), null, directSpec.getFormat());
                        boolean liveStream = classification.streamKind() == PlaybackAutoContext.StreamKind.LIVE
                                || classification.streamKind() == PlaybackAutoContext.StreamKind.LOW_LATENCY_LIVE;
                        if (!liveStream) {
                            playlistResult = new PlaylistDraft(directQueueResult, directRaw, session, false, null);
                        }
                    }
                }
                return;
            } catch (Exception blocked) {
                if (mpv && !cancelled && com.fongmi.android.tv.BuildConfig.DEBUG)
                    android.util.Log.d("P12-MPV-QUEUE", "queue_preparation_declined " + blocked.getClass().getSimpleName());
            } finally {
                SiteApi.PreparedVodPlayer prepared = preparedResult;
                PlaylistDraft nextPlaylistResult = playlistResult;
                App.post(() -> {
                    if (prepared != null && nextPlaylistResult != null) {
                        if (queueAllowed) publishPrepared(prepared, nextPlaylistResult);
                        else nextPlaylistResult.closeUnused();
                    } else if ((python || typeFour || spider) && active == this && sameScope() && !interrupted) {
                        com.github.catvod.crawler.SpiderDebug.log("exo-next-episode",
                                "actor=prepare phase=diag_finally prepared=%s draft=%s playlistAllowed=%s queueAllowed=%s auth=%s cancelled=%s sameScope=%s interrupted=%s",
                                prepared != null, nextPlaylistResult != null, playlistAllowed, queueAllowed,
                                projectionAuthorized(), cancelled, true, interrupted);
                        owner.trace(prepared == null ? "resolver_no_usable_result" : "queue_projection_unavailable");
                    }
                    cancel();
                    if (registration != null) registration.close();
                    if (active == this) active = null;
                });
            }
        }

        private void publishPrepared(SiteApi.PreparedVodPlayer prepared, PlaylistDraft next) {
            if (!sameScope() || !SiteApi.canReuseExoPlaylistResult(prepared)
                    || !(next == null && interrupted) && (!projectionAuthorized() || !safeBuffer(player) && !canFinishInBufferedTail())) {
                if (mpv && com.fongmi.android.tv.BuildConfig.DEBUG) android.util.Log.d("P12-MPV-QUEUE",
                        "publication_declined active=" + (active == this) + " valid=" + prepareScopeValid()
                                + " bufferMs=" + player.getTotalBufferedDuration() + " cancelled=" + cancelled
                                + " sameItem=" + (player.getCurrentMediaItem() == owner.current));
                if (next != null) next.closeUnused();
                return;
            }
            if (next != null && !next.isMpvAdPolicyCurrent()) {
                next.closeUnused();
                owner.attempted = false;
                owner.trace("mpv_hls_ad_policy_changed");
                return;
            }
            owner.trace(next == null ? "prepared_result_ready" : "queue_draft_ready");
            if (next != null) {
                if (owner.lastDraft != null) owner.lastDraft.closeUnused();
                owner.lastDraft = next;
            }
            owner.resolved.publish(new NextEpisodeResolution.Key(target.content(), target.site(), target.line(),
                    target.flag(), target.next()), new Resolved(session, owner.current, prepared, next), prepared.created());
            if (next == null && com.fongmi.android.tv.BuildConfig.DEBUG)
                android.util.Log.i("E-SP14-RESOLVE", "candidate_ready");
        }

        private boolean canFinishInBufferedTail() {
            if (!rawResolveStarted || cancelled || mpv || !(player instanceof androidx.media3.exoplayer.ExoPlayer)
                    || !sameScope() || !player.isPlaying() || player.getPlaybackState() != Player.STATE_READY
                    || player.isPlayingAd() || player.isCurrentMediaItemLive()) return false;
            long duration = player.getDuration();
            long position = player.getCurrentPosition();
            long buffered = player.getBufferedPosition();
            return position >= 0 && position < duration && buffered > position
                    && NextEpisodeResolution.bufferedToEnd(duration, buffered);
        }

        private boolean sameScope() {
            return active == this && owner.player == player && target.equals(owner.candidate)
                    && player.getCurrentMediaItem() == owner.current && configuration == VodConfig.getCid()
                    && PreloadSetting.isNextEpisodePreload()
                    && session.equals(PlaybackAutoContextStore.process().snapshot().session());
        }

        private boolean available() {
            return !cancelled && configuration == VodConfig.getCid() && PreloadSetting.isNextEpisodePreload() && systemAllows(session)
                    && session.equals(PlaybackAutoContextStore.process().snapshot().session());
        }

        /**
         * Stable scope check for the tail of a prepare that tick() already admitted.
         * Unlike available() this deliberately does NOT re-sample instantaneous system policy
         * (network validation / power save / thermal / memory / foreground traffic). The resolve
         * runs asynchronously for seconds; re-checking volatile policy at completion is a TOCTOU
         * race where a transient flip discards an otherwise valid draft. That is exactly the
         * logging-sensitive heisenbug: opening the debug log shifts resolve timing so the flip is
         * missed. Only stable facts are read here; media/target identity stays guarded by
         * sameScope() on the main thread where those owner fields belong.
         */
        private boolean prepareScopeValid() {
            return !cancelled && configuration == VodConfig.getCid()
                    && PreloadSetting.isNextEpisodePreload()
                    && session.equals(PlaybackAutoContextStore.process().snapshot().session());
        }

        /**
         * Stable authorization to project an already-resolved result into the native queue.
         * Reads ONLY stable facts captured at job start plus the live session identity that
         * sameScope() also checks on the main thread. Deliberately does NOT read cancelled /
         * playlistAllowed / systemAllows: those are transient and can be flipped by a seek
         * (stopPlaylistProbe) or a system-policy rescan (tick -> cancelOwned) in the middle of
         * an async resolve. That is the timing-sensitive race which discarded an otherwise
         * valid draft and forced a rebuild. Real episode switches / resets are still rejected
         * by sameScope() (player==null) or interrupted at the finally gate.
         */
        private boolean projectionAuthorized() {
            return queueAllowed && configuration == VodConfig.getCid()
                    && PreloadSetting.isNextEpisodePreload()
                    && session.equals(PlaybackAutoContextStore.process().snapshot().session());
        }
    }

    static okhttp3.Response checkResponse(okhttp3.Interceptor.Chain chain) throws IOException {
        var request = chain.request();
        if (request.url().queryParameter("auth") != null) throw new IOException("stateful auth query");
        var response = chain.proceed(request);
        String range = request.header("Range");
        if (!response.isSuccessful() || !response.cacheControl().isPublic() || response.cacheControl().noStore()
                || response.cacheControl().isPrivate() || response.header("Vary") != null
                || response.header("Set-Cookie") != null || response.header("Content-Encoding") != null
                || response.header("Icy-MetaInt") != null
                || !validRange(range, response)) {
            response.close();
            throw new IOException("response not eligible for next episode cache");
        }
        return response;
    }

    static boolean validRange(String range, okhttp3.Response response) {
        if (range == null) return response.code() == 200 && response.header("Content-Range") == null;
        if (response.code() != 206 || !range.startsWith("bytes=")
                || response.headers("Content-Range").size() != 1) return false;
        String value = response.header("Content-Range", "");
        var requested = range.substring(6).split("-", -1);
        var actual = value.startsWith("bytes ") ? value.substring(6).split("[-/]", -1) : new String[0];
        if (requested.length != 2 || actual.length != 3) return false;
        try {
            long first = Long.parseLong(actual[0]);
            long last = Long.parseLong(actual[1]);
            long size = Long.parseLong(actual[2]);
            if (first < 0 || last < first || last >= size || first != Long.parseLong(requested[0])) return false;
            long expectedEnd = requested[1].isEmpty() ? size - 1 : Math.min(size - 1, Long.parseLong(requested[1]));
            return last == expectedEnd && response.body().contentLength() == last - first + 1;
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    public static final String STARTUP_CACHE_EXTRA = "com.fongmi.android.tv.extra.NEXT_EPISODE_CACHE";

    static boolean canReadStartupCache(MediaItem item) {
        if (item.localConfiguration == null || item.requestMetadata.extras == null
                || !item.requestMetadata.extras.getBoolean(STARTUP_CACHE_EXTRA)) return false;
        String identity = NextEpisodeCache.identity(item.mediaId, item.localConfiguration.uri.toString(),
                item.localConfiguration.mimeType);
        return NextEpisodeCache.readyKey(identity, android.os.SystemClock.elapsedRealtime()) != null;
    }

    public static void discardReady() {
        NextEpisodeCache.discardReady();
        if (active != null) active.cancel();
    }

    public static MediaItem enableStartupCache(MediaItem item, long position) {
        if (!PreloadSetting.isNextEpisodePreload() || position != C.TIME_UNSET && position != 0
                || item.localConfiguration == null || item.localConfiguration.drmConfiguration != null) return item;
        var original = item.requestMetadata;
        var extras = original.extras == null ? new android.os.Bundle() : new android.os.Bundle(original.extras);
        extras.putBoolean(STARTUP_CACHE_EXTRA, true);
        return item.buildUpon().setRequestMetadata(original.buildUpon().setExtras(extras).build()).build();
    }

    public static boolean eligible(Result result) {
        if (result == null || result.hasMsg() || result.getDrm() != null || result.needParse()
                || result.shouldUseParse() || result.getUrl().isMulti()) return false;
        String uri = result.getRealUrl();
        HttpUrl url = HttpUrl.parse(uri);
        return url != null && url.username().isEmpty() && url.password().isEmpty()
                && url.queryParameter("auth") == null && !UrlLocal.isLocal(url.host()) && !MediaSourceFactory.isConcatenatingUrl(uri);
    }

    private static final class UrlLocal {
        static boolean isLocal(String host) {
            return host.equals("localhost") || host.endsWith(".localhost") || host.equals("::1")
                    || host.startsWith("127.") || host.equals("0.0.0.0") || host.startsWith("::ffff:");
        }
    }
}
