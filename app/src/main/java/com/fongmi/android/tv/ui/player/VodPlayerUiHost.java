package com.fongmi.android.tv.ui.player;

import android.view.MotionEvent;
import android.view.View;

import com.fongmi.android.tv.player.PlayerManager;

public interface VodPlayerUiHost {

    PlayerManager player();

    String osdTitle();

    default boolean suppressPersistentOsd() {
        return false;
    }

    /**
     * 当前是否全屏播放。由各宿主按自身状态覆写（例如详情页内嵌小窗只有在用户点了
     * 小窗全屏之后才算全屏）；未显式覆盖的宿主默认 false。
     */
    default boolean isFullscreen() {
        return false;
    }

    default boolean restoreDiagnosticsOnStart() {
        return true;
    }

    default void showDanmakuDialog() {
    }

    default void showPlayerInfoDialog() {
    }

    default void onDanmakuStateChanged(boolean show) {
    }

    default void playPrevious() {
    }

    default void playNext() {
    }

    default void showQuality() {
    }

    default void cycleParse() {
    }

    default void changeSpeed() {
    }

    default boolean resetSpeed() {
        return false;
    }

    default void cycleScale() {
    }

    default void showLut() {
    }

    default void refreshPlayback() {
    }

    default void changeSource() {
    }

    default boolean openSourceSearch() {
        return false;
    }

    default void toggleRepeat() {
    }

    default void showDisplay() {
    }

    default void toggleDecode() {
    }

    default void togglePlayParams() {
    }

    default void showCodecCapability() {
    }

    default void showTrack(View view) {
    }

    default boolean showSubtitle() {
        return false;
    }

    default void setOpeningFromPosition() {
    }

    default boolean resetOpening() {
        return false;
    }

    default void setEndingFromPosition() {
    }

    default boolean resetEnding() {
        return false;
    }

    default void toggleDanmaku() {
    }

    default boolean onDanmakuLongClick() {
        return false;
    }

    default void showChapter() {
    }

    default boolean showPlayerChoice() {
        return false;
    }

    default void showEpisodes() {
    }

    default void toggleFullscreen() {
    }

    default void cast() {
    }

    default void showMediaInfo() {
    }

    default boolean onControlsTouch(View view, MotionEvent event) {
        return false;
    }
}
