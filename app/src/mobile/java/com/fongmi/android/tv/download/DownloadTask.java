package com.fongmi.android.tv.download;

import android.text.TextUtils;

import androidx.annotation.NonNull;

import com.fongmi.android.tv.utils.Util;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 手机端内置下载的一条任务记录。
 *
 * <p>用 JSON 文件持久化而不是 Room：本仓库主库 {@code AppDatabase} 有严格的
 * identity-hash 校验与逐级 migration，新增实体需要注解处理器生成 schema；
 * 下载清单是独立功能，落一份私有 JSON 可以完全避开主库版本升级的风险。</p>
 *
 * <p>字段与 OK影视 5.1.6 的 {@code bean.Download} 对齐：按 url 的 MD5 作为 id，
 * 保存片名/封面/直链/请求头/创建时间，另外保存落盘文件名与进度状态。</p>
 */
public final class DownloadTask {

    /** 状态：等待/下载中/暂停/完成/失败。 */
    public static final int STATE_PENDING = 0;
    public static final int STATE_RUNNING = 1;
    public static final int STATE_PAUSED = 2;
    public static final int STATE_DONE = 3;
    public static final int STATE_ERROR = 4;

    @NonNull
    public String id = "";
    @NonNull
    public String vodName = "";
    public String vodPic = "";
    @NonNull
    public String url = "";
    @NonNull
    public Map<String, String> header = new HashMap<>();
    @NonNull
    public String fileName = "";
    /** 同一部剧的归组标识（来源 key + flag + 片名）。老任务为空，播放/展示时按片名兜底归组。 */
    public String seriesKey = "";
    /** 本集在剧组里的显示名（如「第01集」）。老任务为空，展示时回退 vodName。 */
    public String episodeName = "";
    public long createTime;
    public long downloaded;
    public long total;
    public int state = STATE_PENDING;
    public String error = "";
    /** m3u8 任务：分片总数与已完成分片数（单文件任务恒为 0）。 */
    public boolean hls;
    public int segments;
    public int segmentDone;
    /** 下载时的 ClearKey JWK 原文：加密 MP4 落盘后本地播放需要它解密。老任务为空。 */
    public String drmKey = "";

    public DownloadTask() {
    }

    public static DownloadTask of(String id, String vodName, String vodPic, String url,
                                  Map<String, String> header, String fileName) {
        DownloadTask task = new DownloadTask();
        task.id = id == null ? "" : id;
        task.vodName = vodName == null ? "" : vodName;
        task.vodPic = vodPic == null ? "" : vodPic;
        task.url = url == null ? "" : url;
        task.header = header == null ? new HashMap<>() : new HashMap<>(header);
        task.fileName = fileName == null ? "" : fileName;
        task.createTime = System.currentTimeMillis();
        return task;
    }

    public boolean finished() {
        return state == STATE_DONE;
    }

    /**
     * 归组 key：优先用入队时写入的 seriesKey；老任务为空时，按片名去掉「-第X集」之类的
     * 集数后缀推断，让同一部剧的老下载也能聚在一起（可能混入同名不同剧，属可接受的兜底）。
     */
    @NonNull
    public String seriesGroupKey() {
        if (!TextUtils.isEmpty(seriesKey)) return seriesKey;
        String base = TextUtils.isEmpty(vodName) ? fileName : vodName;
        int dash = base.lastIndexOf('-');
        if (dash > 0) base = base.substring(0, dash);
        return base.trim();
    }

    /** 列表/选集里本集的显示名；老任务没有 episodeName 时回退完整 vodName。 */
    @NonNull
    public String episodeLabel() {
        if (!TextUtils.isEmpty(episodeName)) return episodeName;
        String base = TextUtils.isEmpty(vodName) ? fileName : vodName;
        int dash = base.lastIndexOf('-');
        if (dash > 0 && dash < base.length() - 1) return base.substring(dash + 1).trim();
        return base;
    }

    /** 集数（用于数字排序，-1 表示无法识别）；复用播放器同一套解析规则。 */
    public int episodeNumber() {
        return Util.getEpisodeNumber(episodeLabel());
    }

    public int progress() {
        if (state == STATE_DONE) return 100;
        if (hls && segments > 0) return Math.min(99, segmentDone * 100 / segments);
        if (total <= 0 || downloaded <= 0) return 0;
        return (int) Math.min(99L, downloaded * 100L / total);
    }

    public String statusText() {
        switch (state) {
            case STATE_RUNNING:
                return progress() + "%";
            case STATE_PAUSED:
                return "已暂停";
            case STATE_DONE:
                return "已完成";
            case STATE_ERROR:
                return "失败";
            case STATE_PENDING:
                return "排队中";
            default:
                return "等待中";
        }
    }

    public String sizeText() {
        // 已完成的单文件不再展示「N/N 分片」，只显示体积。
        if (hls && state != STATE_DONE) return segmentDone + "/" + segments + " 分片";
        return String.format(Locale.getDefault(), "%.1f MB", downloaded / 1024f / 1024f);
    }
}
