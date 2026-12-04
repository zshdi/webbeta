package com.fongmi.android.tv.playback.vod;

import android.net.Uri;

import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.Player;

import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.player.PlayerManager;
import com.fongmi.android.tv.player.engine.PlaySpec;
import com.fongmi.android.tv.player.exo.NextEpisodePreload;
import com.fongmi.android.tv.setting.PlayerSetting;
import com.fongmi.android.tv.ui.player.ShortDramaQueueCoordinator;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** Owns the single native successor of the current VOD page. Main-thread only. */
public final class VodEpisodeQueue implements Player.Listener {
    public record Cutover(NextEpisodePreload.Target target, NextEpisodePreload.PlaylistDraft draft,
                          long predecessorPosition, long predecessorDuration, SourceHandoff handoff) {
        private Cutover committed() {
            return new Cutover(target, draft, predecessorPosition, predecessorDuration,
                    new SourceHandoff(draft.prepared(), draft.mpv()));
        }
    }

    public static final class SourceHandoff {
        private final SiteApi.PreparedVodPlayer prepared;
        private final boolean mpv;

        private SourceHandoff(SiteApi.PreparedVodPlayer prepared, boolean mpv) {
            this.prepared = prepared;
            this.mpv = mpv;
        }

        public SiteApi.PreparedVodPlayer prepared() { return prepared; }
        public boolean mpv() { return mpv; }
    }

    private record Pending(PlayerManager owner, Player player, MediaItem previous, NextEpisodePreload.Target target,
                           NextEpisodePreload.PlaylistDraft draft, String mediaId, PlaySpec spec, Runnable releaseTraffic) {}

    private final ShortDramaQueueCoordinator state = new ShortDramaQueueCoordinator();
    private final Predicate<NextEpisodePreload.Target> stillSelected;
    private final Consumer<Cutover> beforeCommit;
    private final Consumer<Cutover> onCommit;
    private final BiConsumer<Cutover, Boolean> onFallback;
    private Pending pending;
    private Result applying;
    private NextEpisodePreload.Target refused;
    private long predecessorPosition;
    private long predecessorDuration;
    private NextEpisodePreload.Target tracedTarget;
    /** 片尾到点由业务主动触发的提前切集 target；非 null 时把紧随的 seek/transition 当作 EARLY_CUT。 */
    private NextEpisodePreload.Target earlyCutTarget;
    private String queuePhase;

    public VodEpisodeQueue(Predicate<NextEpisodePreload.Target> stillSelected, Consumer<Cutover> beforeCommit,
                           Consumer<Cutover> onCommit, BiConsumer<Cutover, Boolean> onFallback) {
        this.stillSelected = stillSelected;
        this.beforeCommit = beforeCommit;
        this.onCommit = onCommit;
        this.onFallback = onFallback;
    }

    public void offer(PlayerManager owner, NextEpisodePreload.Target target, NextEpisodePreload.PlaylistDraft draft,
                      MediaMetadata metadata, long resumePositionMs) {
        if (isRefused(target)) { trace(target, "fallback_previously_refused"); return; }
        if (pending != null) {
            boolean nativeHandoff = pending.player() instanceof androidx.media3.mpvplayer.MpvPlayer mpv
                    && mpv.isProtectedVodTransitioning(pending.mediaId());
            boolean sameTarget = owner == pending.owner() && owner.getPlayer() == pending.player()
                    && pending.target().equals(target);
            if (sameTarget && !pending.draft().isMpvAdPolicyCurrent()) {
                trace(pending.target(), "mpv_hls_ad_policy_changed");
                if (nativeHandoff) failQueuedItem(true);
                else cancel();
                return;
            }
            boolean same = sameTarget && pending.draft().isQueuedScopeCurrent();
            if (!same || !nativeHandoff && pending.player().getCurrentMediaItem() != pending.previous()) {
                trace(pending.target(), "detached_scope_changed");
                cancel();
            } else if (!nativeHandoff && pending.player() instanceof androidx.media3.mpvplayer.MpvPlayer mpv) {
                var block = pending.draft().mpvForegroundQueueBlock(mpv);
                if (block == null) {
                    samplePredecessor(pending.player());
                } else if (block.retainQueuedSuccessor()) {
                    trace(pending.target(), "waiting_foreground_tail");
                    samplePredecessor(pending.player());
                } else {
                    mpv.logVodForegroundBlock(pending.mediaId(), "foreground_blocked", block.reason(), block.sample());
                    detachWaitingForeground(pending);
                }
            } else if (!nativeHandoff && !pending.draft().foregroundAllowsQueue(pending.player())) {
                detachWaitingForeground(pending);
            } else samplePredecessor(pending.player());
            return;
        }
        if (owner == null || target == null || !stillSelected.test(target)) return;
        if (draft == null || !draft.isCurrent()) {
            trace(target, "waiting_valid_draft");
            return;
        }
        Player nativePlayer = owner.getPlayer();
        if (nativePlayer == null || nativePlayer.getCurrentMediaItem() == null || target.current().equals(target.next())) return;
        if (draft.mpv() && nativePlayer instanceof androidx.media3.mpvplayer.MpvPlayer mpv
                && !mpv.canYieldVodQueueEndEvents()) {
            trace(target, "waiting_mpv_ad_boundary");
            return;
        }
        MediaItem previous = nativePlayer.getCurrentMediaItem();
        Result result = draft.result();
        String path = Uri.parse(result.getRealUrl()).getPath();
        if (path == null) return;
        boolean hls = androidx.media3.common.MimeTypes.APPLICATION_M3U8.equals(result.getFormat())
                || draft.mpv() && path.toLowerCase(Locale.ROOT).endsWith(".m3u8");
        var kind = hls ? ShortDramaQueueCoordinator.MediaKind.HLS : ShortDramaQueueCoordinator.MediaKind.PROGRESSIVE_HTTP;
        var current = new ShortDramaQueueCoordinator.Episode(target.current(), "", 0);
        var next = new ShortDramaQueueCoordinator.Episode(target.next(), "", 1);
        var generation = state.begin(new ShortDramaQueueCoordinator.Session(target.content(), target.site(), target.line(),
                target.flag(), List.of(current, next), 0, false)).generation();
        String queueUri = okhttp3.HttpUrl.get(result.getRealUrl()).uri().toASCIIString();
        var slot = state.acceptResolved(generation, next,
                new ShortDramaQueueCoordinator.ResolvedItem(queueUri, result.getHeader(), result.getFormat(), kind));
        if (slot == null) { trace(target, "candidate_not_eligible"); return; }
        Runnable releaseTraffic = draft.takeTrafficLease(nativePlayer);
        if (releaseTraffic == null) {
            trace(target, "waiting_foreground_or_traffic");
            state.invalidate();
            return;
        }
        var transport = draft.mpv() ? draft.takeTransport() : null;
        var mpvListener = draft.mpv() ? new androidx.media3.mpvplayer.MpvPlayer.VodQueueListener() {
            @Override public boolean canTransition(String mediaId) {
                return pending != null && pending.mediaId().equals(mediaId) && pending.draft().isMpvAdPolicyCurrent();
            }
            @Override public void onTransition(String mediaId, long position, long duration) {
                if (pending == null || !pending.mediaId().equals(mediaId)) return;
                predecessorPosition = position;
                predecessorDuration = duration;
                var item = nativePlayer.getCurrentMediaItem();
                if (item != null && mediaId.equals(item.mediaId)) advance(item, Player.MEDIA_ITEM_TRANSITION_REASON_AUTO, true);
            }
            @Override public void onPredecessorFailed(String mediaId) {
                if (pending != null && pending.mediaId().equals(mediaId)) {
                    refused = pending.target();
                    cancel();
                }
            }
            @Override public void onRefused(String mediaId, boolean predecessorEnded) {
                if (pending == null || !pending.mediaId().equals(mediaId)) return;
                failQueuedItem(predecessorEnded);
            }
        } : null;
        PlaySpec spec = owner.appendPreparedVod(result, slot.mediaId(), metadata, transport, mpvListener, resumePositionMs);
        if (spec == null) {
            trace(target, "engine_declined_queue");
            if (transport != null) com.fongmi.android.tv.utils.Task.execute(transport::close);
            releaseTraffic.run();
            state.invalidate();
            return;
        }
        pending = new Pending(owner, nativePlayer, previous, target, draft, slot.mediaId(), spec, releaseTraffic);
        samplePredecessor(nativePlayer);
        nativePlayer.addListener(this);
        trace(target, "queued");
    }

    private void detachWaitingForeground(Pending entry) {
        trace(entry.target(), "detached_waiting_foreground");
        var yielded = entry.draft();
        cancel();
        yielded.markForegroundYielded();
    }

    private void trace(NextEpisodePreload.Target target, String phase) {
        if (java.util.Objects.equals(tracedTarget, target) && phase.equals(queuePhase)) return;
        tracedTarget = target;
        queuePhase = phase;
        com.fongmi.android.tv.player.exo.NextEpisodeProbe.queuePhase(phase);
        if ("queued".equals(phase)) com.fongmi.android.tv.player.exo.NextEpisodeProbe.incQueued();
        com.github.catvod.crawler.SpiderDebug.log("exo-next-episode", "actor=queue phase=%s", phase);
        if (com.fongmi.android.tv.BuildConfig.DEBUG) android.util.Log.i("E-SP8-QUEUE", "phase=" + phase);
    }

    private void samplePredecessor(Player player) {
        predecessorPosition = PlayerManager.getProgressPosition(player);
        predecessorDuration = player.getDuration();
    }

    public boolean isRefused(NextEpisodePreload.Target target) {
        if (target == null || refused == null) return false;
        if (refused.equals(target)) return true;
        refused = null;
        return false;
    }

    public boolean isApplying(Result result) { return result != null && result == applying; }

    /**
     * 片尾到点：直接跨 item seek 到已 append 的下一集的续播点，一步完成「切集 + 落位」。
     * 诊断实机日志证实此定制 ExoPlayer 的 seekTo(index, positionUs) 能正确切换 current item，
     * 之前"退化成 seek 到 0"的判断有误；真正导致重建的是切集后 tracks 未就绪触发的 fallback。
     * 因此这里主动切集，并在 advance() 的 EARLY_CUT 分支跳过 tracks 就绪检查，走无缝 commit。
     * 返回 true 表示已接管，调用方不要再 checkEnded 重建。
     */
    public boolean beginEarlyCut(NextEpisodePreload.Target target, long resumePositionMs) {
        if (earlyCutTarget != null && Objects.equals(earlyCutTarget, target)) return true;
        Pending entry = pending;
        if (entry == null || !Objects.equals(entry.target(), target) || entry.draft().mpv()) return false;
        Player player = entry.player();
        if (player == null || player.getMediaItemCount() < 2 || !player.hasNextMediaItem()) return false;
        MediaItem current = player.getCurrentMediaItem();
        if (current == null || entry.mediaId().equals(current.mediaId)) return false;
        int nextIndex = player.getCurrentMediaItemIndex() + 1;
        if (nextIndex >= player.getMediaItemCount()) return false;
        earlyCutTarget = target;
        trace(target, "early_cut_begin");
        try {
            long resume = Math.max(0, resumePositionMs);
            player.seekTo(nextIndex, resume);
            return true;
        } catch (RuntimeException e) {
            earlyCutTarget = null;
            return false;
        }
    }

    public void cancel() {
        Pending entry = take();
        state.invalidate();
        if (entry != null) entry.owner().cancelPreparedVod(entry.player());
    }

    public boolean failQueuedItem() {
        return failQueuedItem(false);
    }

    private boolean failQueuedItem(boolean predecessorEnded) {
        Pending entry = take();
        state.invalidate();
        if (entry == null) return false;
        if (entry.owner().getPlayer() != entry.player()) return true;
        MediaItem active = entry.player().getCurrentMediaItem();
        boolean moved = active != null && entry.mediaId().equals(active.mediaId);
        boolean ended = entry.player().getPlaybackState() == Player.STATE_ENDED;
        boolean atEnd = predecessorDuration > 0 && entry.player().getCurrentPosition() >= predecessorDuration - 250;
        entry.owner().cancelPreparedVod(entry.player());
        refused = entry.target();
        if (!entry.draft().mpv() || predecessorEnded || moved || ended || atEnd || !entry.player().isPlaying()) {
            onFallback.accept(cutover(entry), predecessorEnded || moved || ended || atEnd);
        }
        return true;
    }

    private Pending take() {
        Pending entry = pending;
        pending = null;
        earlyCutTarget = null;
        if (entry != null) {
            entry.player().removeListener(this);
            entry.releaseTraffic().run();
        }
        return entry;
    }

    @Override
    public void onPositionDiscontinuity(Player.PositionInfo oldPosition, Player.PositionInfo newPosition, int reason) {
        Pending entry = pending;
        if (entry == null || !Objects.equals(oldPosition.mediaItem, entry.previous())) return;
        if (newPosition.mediaItem != null && entry.mediaId().equals(newPosition.mediaItem.mediaId)) {
            predecessorPosition = predecessorDuration >= 0
                    ? Math.max(0, Math.min(oldPosition.positionMs, predecessorDuration)) : Math.max(0, oldPosition.positionMs);
        } else if (earlyCutTarget != null && Objects.equals(earlyCutTarget, entry.target())) {
            // 片尾点跳片尾的 seek（当前 item 内推到结尾）是预期行为，不能当用户拖动取消队列。
        } else if (reason == Player.DISCONTINUITY_REASON_SEEK
                || !entry.draft().mpv() && reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) {
            trace(entry.target(), "detached_by_seek");
            cancel();
        }
    }

    @Override
    public void onMediaItemTransition(MediaItem item, int reason) {
        if (pending == null || pending.draft().mpv()) return;
        advance(item, reason, false);
    }

    private void advance(MediaItem item, int reason, boolean mpv) {
        Pending entry = pending;
        if (entry == null || item == null || !entry.mediaId().equals(item.mediaId)) return;
        boolean earlyCut = earlyCutTarget != null && Objects.equals(earlyCutTarget, entry.target());
        take();
        ShortDramaQueueCoordinator.TransitionReason transitionReason = earlyCut
                ? ShortDramaQueueCoordinator.TransitionReason.EARLY_CUT
                : reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
                        ? ShortDramaQueueCoordinator.TransitionReason.AUTO
                        : ShortDramaQueueCoordinator.TransitionReason.MANUAL;
        var transition = state.onMediaItemTransition(state.snapshot().generation(), item.mediaId, transitionReason);
        state.invalidate();
        if (entry.owner().getPlayer() != entry.player()) return;
        Cutover cutover = cutover(entry);
        // EARLY_CUT 是业务主动跨 item seek 触发的切换：此刻新集刚成为 current，tracks 往往尚未就绪，
        // 不能用 getCurrentTracks() 判定格式支持（自然 AUTO 过渡时新集早已 prepared，才需要该检查）。
        // append 阶段（ExoPlayerEngine.appendVodPlaylistItem）与 NextEpisodePreload.eligible 已拦截 DRM、
        // 杜比视界、live、解析源、多 URL 等不支持 append 的场景，故此处跳过 tracks 检查是安全的；
        // 若格式确实不被支持，内核 prepare 会失败并走 claimVodQueueRefusal 的正常降级链路。
        boolean successorReady = mpv || earlyCut || hasSupportedSuccessorVideo(entry.player().getCurrentTracks());
        if (transition == null || !entry.draft().isQueuedScopeCurrent() || !PlayerSetting.isAutoPlay() || !stillSelected.test(entry.target())
                || !mpv && (entry.player().isCurrentMediaItemLive() || !successorReady)) {
            entry.owner().cancelPreparedVod(entry.player());
            refused = entry.target();
            onFallback.accept(cutover, true);
            return;
        }
        beforeCommit.accept(cutover);
        if (!entry.owner().commitPreparedVod(entry.spec(), entry.mediaId())) {
            entry.owner().cancelPreparedVod(entry.player());
            refused = entry.target();
            trace(entry.target(), "fallback_commit_rejected");
            onFallback.accept(cutover, true);
            return;
        }
        com.fongmi.android.tv.player.exo.NextEpisodeProbe.incCutover();
        applying = entry.draft().result();
        try {
            onCommit.accept(cutover.committed());
            com.github.catvod.crawler.SpiderDebug.log("exo-next-episode", "actor=queue phase=native_transition engine=%s",
                    entry.draft().mpv() ? "mpv" : "exo");
        } finally { applying = null; }
    }

    private static boolean hasSupportedSuccessorVideo(androidx.media3.common.Tracks tracks) {
        boolean video = false;
        for (var group : tracks.getGroups()) {
            if (group.getType() != androidx.media3.common.C.TRACK_TYPE_VIDEO) continue;
            for (int i = 0; i < group.length; i++) {
                if (!group.isTrackSelected(i)) continue;
                var format = group.getTrackFormat(i);
                String codec = format.codecs == null ? "" : format.codecs.toLowerCase(Locale.ROOT);
                if (!java.util.Set.of("video/avc", "video/hevc", "video/av01", "video/x-vnd.on2.vp9")
                        .contains(java.util.Objects.toString(format.sampleMimeType, ""))
                        || codec.contains("dvhe") || codec.contains("dvh1") || codec.contains("dva1") || codec.contains("dvav")) return false;
                video = true;
            }
        }
        return video;
    }

    private Cutover cutover(Pending entry) {
        return new Cutover(entry.target(), entry.draft(), predecessorPosition, predecessorDuration, null);
    }
}
