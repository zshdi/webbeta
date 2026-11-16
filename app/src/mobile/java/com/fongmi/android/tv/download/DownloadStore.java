package com.fongmi.android.tv.download;

import android.os.Environment;

import androidx.annotation.NonNull;

import com.fongmi.android.tv.App;
import com.github.catvod.utils.Path;
import com.google.gson.reflect.TypeToken;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** 下载清单与落盘目录。所有读写都在调用方线程完成，用同一把锁串行化。 */
public final class DownloadStore {

    private static final String TASKS_FILE = "downloads.json";
    private static final String DIR = "Download" + File.separator + "WebHTV";
    private static final Object LOCK = new Object();
    private static final Type LIST_TYPE = new TypeToken<List<DownloadTask>>() {
    }.getType();

    private DownloadStore() {
    }

    @NonNull
    public static List<DownloadTask> load() {
        synchronized (LOCK) {
            File file = tasksFile();
            if (!file.isFile()) return new ArrayList<>();
            try {
                String json = new String(readAll(file), StandardCharsets.UTF_8);
                List<DownloadTask> items = App.gson().fromJson(json, LIST_TYPE);
                return items == null ? new ArrayList<>() : new ArrayList<>(items);
            } catch (Exception e) {
                // 坏清单不能让整个功能打不开：当作空清单，下一次保存会覆盖重建。
                return new ArrayList<>();
            }
        }
    }

    public static void save(@NonNull List<DownloadTask> tasks) {
        synchronized (LOCK) {
            File file = tasksFile();
            File temp = new File(file.getParentFile(), TASKS_FILE + ".tmp");
            try {
                File parent = file.getParentFile();
                if (parent != null) parent.mkdirs();
                byte[] data = App.gson().toJson(tasks).getBytes(StandardCharsets.UTF_8);
                try (FileOutputStream output = new FileOutputStream(temp, false)) {
                    output.write(data);
                    output.flush();
                }
                if (temp.renameTo(file)) return;
                if (file.exists() && !file.delete()) throw new IOException("Unable to replace download tasks");
                if (!temp.renameTo(file)) throw new IOException("Unable to publish download tasks");
            } catch (Exception ignored) {
                // 保存失败只影响持久化，内存状态仍然可用；下次状态变化会重试。
            } finally {
                if (temp.exists()) temp.delete();
            }
        }
    }

    public static File directory() {
        File dir = new File(Path.root(), DIR);
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public static File part(@NonNull DownloadTask task) {
        return new File(directory(), task.fileName + ".part");
    }

    /** 写入下载产物前确保其父目录存在；剧集文件的 fileName 带 <剧名>/ 前缀。 */
    public static void ensureParent(@NonNull File file) {
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
    }

    public static File target(@NonNull DownloadTask task) {
        return new File(directory(), task.fileName);
    }

    /** MP4 转封装失败时的回退文件：内容仍是 MPEG-TS，因此必须用 .ts 扩展名。 */
    public static File hlsFallbackTarget(@NonNull DownloadTask task) {
        return hlsTarget(task, ".ts");
    }

    /** MP4 转封装的目标文件：无论任务当前扩展名是什么（含此前回退成 .ts 的旧任务），都用 .mp4。 */
    public static File hlsMp4Target(@NonNull DownloadTask task) {
        return hlsTarget(task, ".mp4");
    }

    private static File hlsTarget(@NonNull DownloadTask task, String extension) {
        String name = task.fileName == null ? "" : task.fileName;
        int dot = name.lastIndexOf('.');
        if (dot > 0) name = name.substring(0, dot);
        if (name.isEmpty()) name = "webhtv";
        return new File(directory(), name + extension);
    }

    /**
     * 实际存在的产物：HLS 任务可能因转封装失败而改名成 .ts，或旧任务记录里仍是 .mp4，
     * 因此逐个探测后再退回 {@link #target(DownloadTask)}。
     */
    @NonNull
    public static File resolveTarget(@NonNull DownloadTask task) {
        File direct = target(task);
        if (direct.isFile() && direct.length() > 0) return direct;
        if (task.hls) {
            File mp4 = hlsMp4Target(task);
            if (mp4.isFile() && mp4.length() > 0) return mp4;
            File ts = hlsFallbackTarget(task);
            if (ts.isFile() && ts.length() > 0) return ts;
        }
        return direct;
    }

    /**
     * m3u8 任务的分片目录：放在清单同级的 <task.id>/ 子目录。
     * 本地清单里的相对前缀也是 <task.id>/，播放器按清单所在目录解析，天然对齐。
     */
    public static File segmentDir(@NonNull DownloadTask task) {
        File parent = target(task).getParentFile();
        File dir = parent == null ? new File(directory(), task.id) : new File(parent, task.id);
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    /** HLS 本地清单里的分片相对前缀；与 segmentDir() 的目录名保持一致。 */
    public static String segmentPrefix(@NonNull DownloadTask task) {
        return task.id == null || task.id.isEmpty() ? "" : task.id + "/";
    }

    public static String segmentName(int index, String url) {
        String ext = extension(url);
        if (ext.isEmpty() || ext.length() > 6) ext = ".ts";
        return String.format(Locale.US, "%05d%s", index, ext);
    }

    public static void deleteFiles(@NonNull DownloadTask task) {
        try {
            File part = part(task);
            File target = target(task);
            if (part.exists()) part.delete();
            if (target.exists()) target.delete();
            if (task.hls) {
                File mp4 = hlsMp4Target(task);
                File ts = hlsFallbackTarget(task);
                if (mp4.exists()) mp4.delete();
                if (!ts.equals(mp4) && ts.exists()) ts.delete();
            }
            File segment = segmentDir(task);
            if (segment.exists()) Path.clear(segment);
            if (segment.exists()) segment.delete();
            File parent = segment.getParentFile();
            if (parent != null && parent.exists()) {
                String[] left = parent.list();
                if (left == null || left.length == 0) parent.delete();
            }
        } catch (Exception ignored) {
        }
    }

    private static File tasksFile() {
        return new File(Path.files(), TASKS_FILE);
    }

    private static byte[] readAll(File file) throws IOException {
        byte[] buffer = new byte[(int) file.length()];
        try (java.io.FileInputStream input = new java.io.FileInputStream(file)) {
            int offset = 0;
            while (offset < buffer.length) {
                int read = input.read(buffer, offset, buffer.length - offset);
                if (read < 0) break;
                offset += read;
            }
            return offset == buffer.length ? buffer : java.util.Arrays.copyOf(buffer, offset);
        }
    }

    /** 供离线播放前修复旧 HLS 清单使用；只读取已知的小文本文件。 */
    public static String readAllText(File file) throws IOException {
        return new String(readAll(file), StandardCharsets.UTF_8);
    }

    public static String md5(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            byte[] bytes = digest.digest((value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder();
            for (byte item : bytes) builder.append(String.format(Locale.US, "%02x", item & 0xff));
            return builder.toString();
        } catch (Exception e) {
            return Integer.toHexString((value == null ? "" : value).hashCode());
        }
    }

    /** 生成安全的文件名：保留可读的片名，去掉路径分隔与控制字符，补上扩展名。 */
    public static String fileName(String displayName, String url) {
        String base = sanitize(displayName);
        if (isHls(url)) {
            // m3u8 的产物是「本地 m3u8 清单 + 分片目录」：先去掉片名里遗留的视频扩展名。
            String lower = base.toLowerCase(Locale.US);
            for (String ext : new String[]{".m3u8", ".ts", ".mp4", ".mkv", ".flv", ".avi", ".mov", ".webm"}) {
                if (lower.endsWith(ext)) {
                    base = base.substring(0, base.length() - ext.length());
                    break;
                }
            }
            if (base.isEmpty()) base = "webhtv";
            return base + ".m3u8";
        }
        String ext = extension(url);
        if (base.isEmpty()) base = "webhtv";
        if (ext.isEmpty()) ext = ".mp4";
        if (!base.toLowerCase(Locale.US).endsWith(ext)) base = base + ext;
        return base;
    }

    /** 批量剧集下载：文件名带剧目录前缀，文件落到 Download/WebHTV/<剧名>/<集名>.ext。 */
    public static String fileName(String displayName, String url, String seriesKey) {
        String dir = seriesDirectory(displayName, seriesKey);
        String leafName = displayName;
        String base = seriesBase(seriesKey, displayName);
        if (!dir.isEmpty() && !base.isEmpty() && leafName != null && leafName.startsWith(base + "-")) {
            leafName = leafName.substring(base.length() + 1);
        }
        String leaf = fileName(leafName, url);
        return dir.isEmpty() ? leaf : dir + "/" + leaf;
    }

    private static String seriesBase(String seriesKey, String displayName) {
        if (seriesKey != null && !seriesKey.isEmpty()) {
            int last = seriesKey.lastIndexOf('|');
            return last >= 0 ? seriesKey.substring(last + 1) : seriesKey;
        }
        if (displayName == null) return "";
        int dash = displayName.lastIndexOf('-');
        return dash > 0 ? displayName.substring(0, dash) : "";
    }

    private static String seriesDirectory(String displayName, String seriesKey) {
        String name = "";
        if (seriesKey != null && !seriesKey.isEmpty()) {
            int last = seriesKey.lastIndexOf('|');
            name = last >= 0 ? seriesKey.substring(last + 1) : seriesKey;
        } else if (displayName != null) {
            int dash = displayName.lastIndexOf('-');
            if (dash > 0) name = displayName.substring(0, dash);
        }
        String safe = sanitize(name);
        if (safe.isEmpty()) return "";
        return safe.length() > 60 ? safe.substring(0, 60) : safe;
    }

    private static String sanitize(String value) {
        if (value == null) return "";
        StringBuilder builder = new StringBuilder();
        for (char c : value.toCharArray()) {
            if (c == '\\' || c == '/' || c == ':' || c == '*' || c == '?' || c == '"'
                    || c == '<' || c == '>' || c == '|' || c == '#' || c == '$'
                    || c == '\r' || c == '\n' || c == '\t') {
                builder.append('_');
            } else if (c >= ' ') {
                builder.append(c);
            }
        }
        String text = builder.toString().trim();
        while (text.contains("__")) text = text.replace("__", "_");
        return text.length() > 80 ? text.substring(0, 80) : text;
    }

    public static boolean isHls(String url) {
        if (url == null) return false;
        String lower = url.toLowerCase(Locale.US);
        int query = lower.indexOf('?');
        String path = query < 0 ? lower : lower.substring(0, query);
        return path.endsWith(".m3u8") || lower.contains(".m3u8?") || lower.contains("/hls/");
    }

    private static String extension(String url) {
        try {
            String path = url.substring(0, url.indexOf('?') < 0 ? url.length() : url.indexOf('?'));
            int slash = path.lastIndexOf('/');
            String name = slash < 0 ? path : path.substring(slash + 1);
            int dot = name.lastIndexOf('.');
            if (dot < 0 || name.length() - dot > 6) return "";
            String ext = name.substring(dot).toLowerCase(Locale.US);
            return ext.matches("\\.[a-z0-9]{1,5}") ? ext : "";
        } catch (Exception e) {
            return "";
        }
    }

    /** 与设备公共下载目录保持一致的展示路径，仅用于提示。 */
    public static String publicHint() {
        return new File(Environment.getExternalStorageDirectory(), DIR).getAbsolutePath();
    }

    /** 供测试与 UI 使用：按创建时间倒序。 */
    public static List<DownloadTask> sort(List<DownloadTask> tasks) {
        List<DownloadTask> items = new ArrayList<>(tasks);
        Collections.sort(items, (a, b) -> Long.compare(b.createTime, a.createTime));
        return items;
    }
}