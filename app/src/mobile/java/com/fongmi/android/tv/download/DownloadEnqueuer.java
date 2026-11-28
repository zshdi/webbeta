package com.fongmi.android.tv.download;

import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.Task;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 批量选集下载：串行逐集解析真实播放地址后入队，不干扰当前播放的 playerContent。 */
public final class DownloadEnqueuer {

    private DownloadEnqueuer() {
    }

    public static void enqueueEpisodes(String key, String flag, int playerType,
                                       String vodName, String vodPic, List<Episode> episodes) {
        if (episodes == null || episodes.isEmpty()) return;
        List<Episode> items = new ArrayList<>(episodes);
        String base = TextUtils.isEmpty(vodName) ? "WebHTV" : vodName;
        String pic = vodPic == null ? "" : vodPic;
        // 同一部剧的稳定归组 id：来源 key + 线路 flag + 片名；不同站点/线路的同名剧不会混组。
        String seriesKey = (key == null ? "" : key) + "|" + (flag == null ? "" : flag) + "|" + base;
        Task.submit(() -> {
            int added = 0;
            int skipped = 0;
            for (Episode episode : items) {
                if (episode == null || TextUtils.isEmpty(episode.getUrl())) {
                    skipped++;
                    continue;
                }
                Result result;
                try {
                    result = SiteApi.playerContentIsolated(key, flag, episode.getUrl(), playerType);
                } catch (Throwable e) {
                    skipped++;
                    continue;
                }
                String url = result == null ? "" : result.getRealUrl();
                Map<String, String> header = result == null ? null : result.getHeader();
                if (TextUtils.isEmpty(url) || !DownloadManager.downloadable(url)) {
                    skipped++;
                    continue;
                }
                String epName = TextUtils.isEmpty(episode.getName()) ? "第" + added + "集" : episode.getName();
                String name = base + "-" + epName;
                String drmKey = result != null && result.getDrm() != null ? result.getDrm().getKey() : "";
                DownloadTask task = DownloadManager.get().enqueue(name, pic, url, header, seriesKey, epName, drmKey);
                if (task == null) skipped++;
                else added++;
            }
            final int ok = added;
            final int fail = skipped;
            App.post(() -> Notify.show(App.get().getString(R.string.download_batch_added, ok, fail)));
        });
    }
}