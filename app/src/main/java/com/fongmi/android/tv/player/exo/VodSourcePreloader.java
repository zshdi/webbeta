package com.fongmi.android.tv.player.exo;

import androidx.media3.common.MediaItem;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.cache.Cache;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.preload.DefaultPreloadManager;
import androidx.media3.exoplayer.source.preload.MediaSourceFactorySupplier;

import com.fongmi.android.tv.App;

/**
 * media3's official preload layer for the next VOD episode.
 *
 * <p>It warms the next item's bytes into the same shared cache the foreground player reads from,
 * using our customized {@link MediaSourceFactory} so headers, prepared transport and cache keys
 * match exactly. The foreground source is created independently via
 * {@link ExoUtil#createQueuedVodSource(MediaItem, ExoAssSession)} and attached with
 * {@code addMediaSource}; the manager only fills the cache, so releasing/resetting it can never
 * tear down a source that is already on the player timeline. This is the safe subset of the
 * upstream "same-player preload" architecture for a media3 build that has no
 * {@code seekToPreloadedMediaItem}/{@code DefaultPositionMediaSource} hooks.</p>
 */
public final class VodSourcePreloader {

    private static final long PRELOAD_DURATION_MS = 10_000L;

    private final DefaultPreloadManager manager;
    private volatile long startPositionMs;

    public VodSourcePreloader() {
        // Our MediaSourceFactory already binds the shared playback cache and the header-aware
        // cache-key factory internally, so the supplier ignores the manager's setCache/setDataSource
        // hints and always returns the exact factory the foreground player uses.
        MediaSourceFactorySupplier factorySupplier = new MediaSourceFactorySupplier() {
            @Override public MediaSource.Factory get() {
                return ExoUtil.buildMediaSourceFactory(new ExoDolbyVisionPlaybackState());
            }
            @Override public MediaSourceFactorySupplier setCache(Cache cache) { return this; }
            @Override public MediaSourceFactorySupplier setDataSourceFactory(DataSource.Factory f) { return this; }
        };
        this.manager = new DefaultPreloadManager.Builder(App.get(),
                ignored -> DefaultPreloadManager.PreloadStatus.specifiedRangeLoaded(startPositionMs, PRELOAD_DURATION_MS))
                .setMediaSourceFactorySupplier(factorySupplier)
                .build();
    }

    /** Warm {@code item} (starting at {@code positionMs}) into the shared cache. */
    public void preload(MediaItem item, long positionMs) {
        manager.reset();
        startPositionMs = Math.max(0L, positionMs);
        manager.add(item, 0);
        manager.invalidate();
    }

    public void clear() {
        manager.reset();
    }

    public void release() {
        manager.release();
    }
}
