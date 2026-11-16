package com.fongmi.android.tv.api;

import android.text.TextUtils;
import android.util.Base64;

import androidx.annotation.NonNull;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.Flag;
import com.fongmi.android.tv.bean.Vod;
import com.google.gson.annotations.SerializedName;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 本地剧集连播的详情 id 编解码（方案乙）。
 *
 * <p>背景：把多集编码进 PUSH 的 "|标题" 串时，集名里的 '$' 会被 PushParser.isStructured 误判，
 * 且 Flag.setEpisodes 只能用 01/02 自动编号，导致「从第10集下载后播放却显示第01集」。
 * 这里改用独立前缀 + URL-safe Base64(JSON)：不经过 PushParser，由 {@code detailContent} 直接识别，
 * 手工构造带真实集名的 Vod/Flag/Episode。播放阶段仍是单集 file:// url，走原有 pushPlayer。</p>
 */
public final class LocalSeries {

    public static final String SCHEME = "local-series://";
    private static final String FLAG = "本地";

    private LocalSeries() {
    }

    public static boolean isId(String id) {
        return !TextUtils.isEmpty(id) && id.startsWith(SCHEME);
    }

    /** 编码成可放进 Intent "id" extra 的字符串。 */
    @NonNull
    public static String encode(String name, List<String> episodeNames, List<String> paths) {
        Payload payload = new Payload();
        payload.name = TextUtils.isEmpty(name) ? "WebHTV" : name;
        payload.episodes = new ArrayList<>();
        int count = Math.min(episodeNames == null ? 0 : episodeNames.size(), paths == null ? 0 : paths.size());
        for (int i = 0; i < count; i++) {
            Item item = new Item();
            item.name = TextUtils.isEmpty(episodeNames.get(i)) ? String.format(java.util.Locale.getDefault(), "%02d", i + 1) : episodeNames.get(i);
            item.url = "file://" + paths.get(i);
            payload.episodes.add(item);
        }
        String json = App.gson().toJson(payload);
        String encoded = Base64.encodeToString(json.getBytes(StandardCharsets.UTF_8),
                Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        return SCHEME + encoded;
    }

    /** 构造本地详情 Vod；解析失败返回 null，交给调用方回退。 */
    public static Vod decodeVod(String id) {
        if (!isId(id)) return null;
        try {
            byte[] data = Base64.decode(id.substring(SCHEME.length()), Base64.URL_SAFE);
            Payload payload = App.gson().fromJson(new String(data, StandardCharsets.UTF_8), Payload.class);
            if (payload == null || payload.episodes == null || payload.episodes.isEmpty()) return null;
            Vod vod = new Vod();
            vod.setId(id);
            vod.setName(TextUtils.isEmpty(payload.name) ? "WebHTV" : payload.name);
            vod.setPlayFrom(FLAG);
            Flag flag = Flag.create(FLAG);
            for (Item item : payload.episodes) {
                if (item == null || TextUtils.isEmpty(item.url)) continue;
                flag.getEpisodes().add(Episode.create(item.name, item.url));
            }
            if (flag.getEpisodes().isEmpty()) return null;
            vod.setFlags(java.util.Collections.singletonList(flag));
            return vod;
        } catch (Throwable e) {
            return null;
        }
    }

    private static final class Payload {
        @SerializedName("name")
        String name;
        @SerializedName("episodes")
        List<Item> episodes;
    }

    private static final class Item {
        @SerializedName("name")
        String name;
        @SerializedName("url")
        String url;
    }
}