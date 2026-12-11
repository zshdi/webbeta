package com.fongmi.android.tv.ui.activity;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 拖拽进度时「大概率看不到加载中/网速」的回归契约。
 *
 * <p>现象：拖动进度条后，加载圈（转圈 + 网速）基本不出现，或者一闪就没。
 *
 * <p>根因：{@code onSeekStarted()} 会在 seek 命令发出前先亮圈，随后 {@code showProgress()}
 * 立刻投递每秒一跳的网速 ticker（{@code App.post(mR2/mR3, 0)}）。那个 ticker 的兜底收口
 * {@code hidePlaybackProgressIfStale()} 读到引擎尚未开始 seek 的旧 READY，就在同一帧把圈
 * 收掉——圈因此连最小可见时长都活不到，第二跳网速采样（需要 1000ms 间隔）更没机会发生。
 *
 * <p>修法：seek 期间打开一个「必须确实可收」的窗口。窗口未关时任何收圈路径
 * （网速 ticker 兜底、READY 回调、控制器晚绑定补发）都受同一道闸门约束；窗口由显式收圈关闭。
 * 转圈显隐只跟随真实缓冲状态（STATE_READY + 非阻塞加载），不设固定最小可见时长，
 * 以免引入"开日志快、关日志慢"的跨线程首帧标志竞态。
 *
 * <p>还有两条 0ms 重判（onSeekStarted 的兜底回调、showProgress 投递的网速 ticker 首跳）都会踩进
 * seek 命令生效前那几毫秒，读到旧 READY；窗口开着时二者都延后 SEEK_PROGRESS_RECHECK_DELAY_MS，
 * 非 seek 场景仍保持 0ms 立即采样。
 */
public class C47SeekLoadingProgressSourceTest {

    private static final String MOBILE =
            "app/src/mobile/java/com/fongmi/android/tv/ui/activity/VideoActivity.java";
    private static final String LEANBACK =
            "app/src/leanback/java/com/fongmi/android/tv/ui/activity/VideoActivity.java";
    private static final String[] SOURCES = {MOBILE, LEANBACK};

    @Test
    public void seekOpensTheWindowBeforeShowingProgress() throws Exception {
        for (String path : SOURCES) {
            String source = read(path);
            String body = bodyToBrace(source, "protected void onSeekStarted()");

            int pending = body.indexOf("mSeekProgressPending = true;");
            int show = body.indexOf("App.post(mSeekProgressShow, SEEK_PROGRESS_RECHECK_DELAY_MS);");
            int arm = body.indexOf("App.post(mSeekProgressFallback, SEEK_PROGRESS_RECHECK_DELAY_MS);");

            assertTrue(path + " must open the seek window", pending >= 0);
            // 不再立即 showProgress()：延迟决策回调在 seek 落地后才判，快 seek 全程不亮圈，消除闪半圈。
            assertFalse(path + " must not show progress synchronously in onSeekStarted",
                    body.contains("\n        showProgress();"));
            // 窗口先开，再投递延迟亮圈与收口回调；show 先于 fallback 入队，同一延时下先执行。
            assertTrue(path + " must open the window before arming the delayed show", show > pending);
            assertTrue(path + " must arm the delayed re-check after the delayed show", arm > show);

            // 延迟亮圈决策：仅在仍在真实缓冲且圈未显示时补亮，已恢复则保持不亮。
            String decision = bodyToBrace(source, "private void showSeekProgressIfStillBuffering()");
            assertTrue(path + " must skip the delayed show once the seek already recovered",
                    decision.contains("if (player().getPlaybackState() == Player.STATE_READY && canHideSeekProgress()) return;"));
            assertTrue(path + " must not double-post the traffic ticker when the spinner is already up",
                    decision.contains("getVisibility() == View.VISIBLE"));
        }
    }

    @Test
    public void theRealBufferingGateIsTheOnlyWayToCloseTheSeekWindow() throws Exception {
        for (String path : SOURCES) {
            String source = read(path);
            String gate = bodyToBrace(source, "private boolean canHideSeekProgress()");
            String fallback = bodyToBrace(source, "private void hideSeekProgressIfReady()");
            String stale = bodyToBrace(source, "private void hidePlaybackProgressIfStale()");

            // 不再设最小可见时长：转圈显隐完全跟随真实缓冲状态，避免开/关日志的时序竞态。
            assertFalse(path + " must not gate seek spinner behind a minimum visible duration",
                    gate.contains("SEEK_PROGRESS_MIN_VISIBLE_MS"));
            assertFalse(path + " must not read the cross-thread first-frame flag",
                    gate.contains("isSeekFirstVideoFrameRendered"));
            assertTrue(path + " must keep the readout ticker period at one second",
                    bodyToBrace(source, "private void setTraffic()").contains("App.post(mR2, 1000);")
                            || bodyToBrace(source, "private void setTraffic()").contains("App.post(mR3, 1000);"));
            assertTrue(path + " must not treat an unopened window as blocking",
                    gate.contains("if (!mSeekProgressPending) return true;"));
            // 已 READY 但仍在真实加载（且没在播）时不能收圈，那正是「卡画面」的那一帧。
            assertTrue(path + " must keep the spinner while the player is still loading",
                    gate.contains("player().getPlaybackState() == Player.STATE_READY")
                            && gate.contains("!player().isLoading() || player().isPlaying()"));

            assertTrue(path + " must close the window when the gate opens",
                    fallback.contains("if (!canHideSeekProgress()) return;")
                            && fallback.contains("mSeekProgressPending = false;"));

            // 网速 ticker 的兜底收口是本次症状的直接执行者，必须受同一道闸门约束。
            assertTrue(path + " must not let the traffic ticker hide a pending seek",
                    stale.contains("if (!canHideSeekProgress()) return;"));
            assertTrue(path + " must keep the stale-spinner fallback owner-scoped",
                    stale.contains("if (!isOwner()) return;"));
            assertTrue(path + " must only act while the spinner is up",
                    stale.contains("getVisibility() != View.VISIBLE"));

            // 控制器晚绑定补发收口同样不能越过闸门。
            String reconcile = bodyToBrace(source, "protected void onControllerReadyReconciled()");
            assertTrue(path + " must gate the late-controller reconciliation",
                    reconcile.contains("if (canHideSeekProgress()) showPlaybackContent();"));

            // seek 不会再次触发一次性 onFirstFrameRendered，收圈不能挂在它上面。
            String firstFrame = bodyToBrace(source, "protected void onFirstFrameRendered()");
            assertTrue(path + " must not hook seek reveal into the one-shot first-frame callback",
                    !firstFrame.contains("hideSeekProgressOnFirstFrame"));
        }
    }

    @Test
    public void aStaleReadyReadingCannotCloseTheSeekWindow() throws Exception {
        for (String path : SOURCES) {
            String source = read(path);
            int state = source.indexOf("protected void onStateChanged(int state)");
            int ready = source.indexOf("case Player.STATE_READY:", state);
            int ended = source.indexOf("case Player.STATE_ENDED:", ready);
            assertTrue(path + " must find the READY branch", state >= 0 && ready > state && ended > ready);

            String readyBody = source.substring(ready, ended);
            assertTrue(path + " must route the READY reveal through the seek gate",
                    readyBody.contains("if (canHideSeekProgress()) showPlaybackContent();"));
            // 未通过闸门时绝不能无条件收圈：那是把圈收在冻结画面上的原始缺陷。
            assertFalse(path + " must not reveal playback content unconditionally on READY",
                    readyBody.contains("\n                showPlaybackContent();"));
        }
    }

    @Test
    public void anyExplicitHideAlsoClosesTheWindow() throws Exception {
        for (String path : SOURCES) {
            String hide = bodyToBrace(read(path), "private void hideProgress()");
            assertTrue(path + " must clear the pending seek window whenever progress is hidden",
                    hide.contains("mSeekProgressPending = false;"));
            // 顺序：先关窗口再摘回调，避免关窗后仍有缓存计时器把状态又推回去（含延迟亮圈回调）。
            assertTrue(path + " must close the window before dropping its callbacks",
                    hide.indexOf("mSeekProgressPending = false;") < hide.indexOf("App.removeCallbacks(mSeekProgressFallback, mSeekProgressShow);"));
        }
    }

    @Test
    public void showingProgressKeepsAnOpenSeekWindowArmed() throws Exception {
        for (String path : SOURCES) {
            String show = bodyToBrace(read(path), "private void showProgress()");
            // seek 窗口开着时那次 showProgress 属于 seek 自身（BUFFERING 分支），
            // 不能顺手把关窗用的即时重判回调摘掉。
            assertTrue(path + " must not cancel an open seek window's timers while showing progress",
                    show.contains("if (!mSeekProgressPending) App.removeCallbacks(mSeekProgressFallback, mSeekProgressShow);"));
            // 网速 ticker 首跳同样会读闸门；seek 窗口开着时必须延后，否则 loading=false 时秒关圈。
            assertTrue(path + " must delay the traffic ticker first post while the seek window is open",
                    show.contains("mSeekProgressPending ? SEEK_PROGRESS_RECHECK_DELAY_MS : 0"));
        }
    }

    /** 取一个方法体：从签名到紧随其后的第一个方法级闭合花括号。 */
    private static String bodyToBrace(String source, String marker) {
        int start = source.indexOf(marker);
        assertTrue("cannot locate " + marker, start >= 0);
        int end = source.indexOf("\n    }", start + marker.length());
        assertTrue("cannot locate the end of " + marker, end > start);
        return source.substring(start, end);
    }

    private static String read(String path) throws Exception {
        Path direct = Path.of(path);
        if (Files.exists(direct)) return Files.readString(direct, StandardCharsets.UTF_8);
        return Files.readString(Path.of(path.substring("app/".length())), StandardCharsets.UTF_8);
    }
}
