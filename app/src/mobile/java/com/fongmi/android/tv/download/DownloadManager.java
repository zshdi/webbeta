package com.fongmi.android.tv.download;

import android.content.Intent;
import android.text.TextUtils;

import androidx.annotation.Nullable;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.utils.Task;
import com.github.catvod.net.OkHttp;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import okhttp3.Call;
import okhttp3.Headers;
import okhttp3.Request;
import okhttp3.Response;

/**
 * 手机端内置下载引擎（单例）。
 *
 * <p>两类任务：单文件直链走 OkHttp + Range 断点续传；m3u8 走
 * 「解析清单 → 6 线程并行下载 TS 分片 → AES-128 解密 → 按序拼接为单个 TS」。
 * 早期版本曾尝试转封装为 MP4，但 MediaMuxer 在部分流上会写出无 SPS/PPS、
 * 时长错误的坏文件，现已固定发布单个 TS。</p>
 */
public final class DownloadManager {

    public interface Listener {
        void onChanged();
    }

    private static final int NOTIFY_INTERVAL_MS = 700;
    private static final int BUFFER_SIZE = 16 * 1024;
    private static final int HLS_THREADS = 6;
    /** 与手机.apk 的 U4/d 一致：同时最多 3 个下载任务。 */
    private static final int MAX_RUNNING = 3;

    private static final DownloadManager INSTANCE = new DownloadManager();

    private final Map<String, Call> running = new ConcurrentHashMap<>();
    private final Map<String, AtomicBoolean> hlsCancelled = new ConcurrentHashMap<>();
    private final List<Listener> listeners = new ArrayList<>();
    private List<DownloadTask> tasks = new ArrayList<>();
    private boolean loaded;

    private DownloadManager() {
    }

    public static DownloadManager get() {
        return INSTANCE;
    }

    public synchronized List<DownloadTask> tasks() {
        if (!loaded) {
            loaded = true;
            tasks = normalize(DownloadStore.load());
            pumpQueueAsync();
        }
        return new ArrayList<>(tasks);
    }

    public synchronized void addListener(Listener listener) {
        if (listener != null && !listeners.contains(listener)) listeners.add(listener);
    }

    public synchronized void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    /** 同名文件或同一 url 已存在时返回已有任务，避免重复下载相互覆盖。 */
    @Nullable
    public synchronized DownloadTask enqueue(String displayName, String vodPic, String url,
                                              Map<String, String> header) {
        return enqueue(displayName, vodPic, url, header, "", "");
    }

    /** 批量下载剧集时带上归组信息：seriesKey 区分同一部剧，episodeName 标识本集。 */
    public synchronized DownloadTask enqueue(String displayName, String vodPic, String url,
                                               Map<String, String> header, String seriesKey, String episodeName) {
        return enqueue(displayName, vodPic, url, header, seriesKey, episodeName, "");
    }

    /** drmKey 为 ClearKey JWK 原文，加密 MP4 本地播放时用于解密，必须在首次 persist 前写入。 */
    public synchronized DownloadTask enqueue(String displayName, String vodPic, String url,
                                               Map<String, String> header, String seriesKey, String episodeName,
                                               String drmKey) {
        if (!downloadable(url)) return null;
        tasks();
        String fileName = DownloadStore.fileName(displayName, url, seriesKey);
        for (DownloadTask item : tasks) {
            if (item.fileName.equals(fileName) || item.url.equals(url)) return item;
        }
        DownloadTask task = DownloadTask.of(DownloadStore.md5(url), displayName, vodPic, url, header, fileName);
        task.hls = DownloadStore.isHls(url);
        task.seriesKey = seriesKey == null ? "" : seriesKey;
        task.episodeName = episodeName == null ? "" : episodeName;
        task.drmKey = drmKey == null ? "" : drmKey;
        task.state = DownloadTask.STATE_PENDING;
        tasks.add(0, task);
        persist();
        notifyChanged();
        pumpQueue();
        return task;
    }

    /** http(s) 单文件与 m3u8 都支持；磁力/thunder/ed2k/本地文件不归内置下载处理。 */
    public static boolean downloadable(String url) {
        if (TextUtils.isEmpty(url) || !url.startsWith("http")) return false;
        return true;
    }

    /** 用户点「继续/重试」：回到等待队列，由 pumpQueue() 按并发上限调度。 */
    public synchronized void start(String id) {
        DownloadTask task = find(id);
        if (task == null || task.finished() || running.containsKey(id)) return;
        if (!downloadable(task.url)) {
            failLocked(task, "不支持的下载地址");
            persist();
            notifyChanged();
            pumpQueue();
            return;
        }
        task.state = DownloadTask.STATE_PENDING;
        task.error = "";
        persist();
        notifyChanged();
        pumpQueue();
    }

    /** 与 U4/d.e() 一致：活跃数不足 3 时按队列顺序补足等待任务。 */
    public synchronized void pumpQueue() {
        int active = 0;
        for (DownloadTask task : tasks) if (task.state == DownloadTask.STATE_RUNNING) active++;
        if (active >= MAX_RUNNING) return;
        boolean changed = false;
        List<DownloadTask> pending = new ArrayList<>();
        for (DownloadTask task : tasks) if (task.state == DownloadTask.STATE_PENDING) pending.add(task);
        pending.sort((a, b) -> Long.compare(a.createTime, b.createTime));
        for (DownloadTask task : pending) {
            if (active >= MAX_RUNNING) break;
            launchLocked(task);
            active++;
            changed = true;
        }
        if (changed) {
            persist();
            notifyChanged();
            DownloadService.refresh(App.get());
        }
    }

    /** 后台任务结束后的统一补位入口：可能由下载线程调用，必须自行同步。 */
    private void pumpQueueAsync() {
        App.post(() -> {
            synchronized (DownloadManager.this) {
                pumpQueue();
            }
        });
    }

    /** 真正启动一条已通过调度选中的任务。 */
    private void launchLocked(DownloadTask task) {
        if (task == null || task.finished() || running.containsKey(task.id)) return;
        if (!downloadable(task.url)) {
            failLocked(task, "不支持的下载地址");
            return;
        }
        task.state = DownloadTask.STATE_RUNNING;
        task.error = "";
        App.get().startService(new Intent(App.get(), DownloadService.class));
        if (task.hls || DownloadStore.isHls(task.url)) {
            task.hls = true;
            AtomicBoolean cancel = new AtomicBoolean(false);
            hlsCancelled.put(task.id, cancel);
            Task.submitLarge(() -> runHls(task, cancel));
        } else {
            Task.submitLarge(() -> run(task));
        }
    }

    public synchronized void pause(String id) {
        AtomicBoolean cancel = hlsCancelled.remove(id);
        if (cancel != null) cancel.set(true);
        Call call = running.remove(id);
        if (call != null) call.cancel();
        DownloadTask task = find(id);
        if (task == null || task.finished()) return;
        task.state = DownloadTask.STATE_PAUSED;
        persist();
        notifyChanged();
        DownloadService.refresh(App.get());
        pumpQueue();
    }

    public synchronized void delete(String id) {
        delete(Collections.singletonList(id));
    }

    /** 批量删除：一次落盘、一次通知刷新，避免列表在逐条删除期间反复重绘。 */
    public synchronized void delete(Collection<String> ids) {
        if (ids == null || ids.isEmpty()) return;
        tasks();
        boolean changed = false;
        for (String id : new HashSet<>(ids)) {
            if (TextUtils.isEmpty(id)) continue;
            AtomicBoolean cancel = hlsCancelled.remove(id);
            if (cancel != null) cancel.set(true);
            Call call = running.remove(id);
            if (call != null) call.cancel();
            DownloadTask task = find(id);
            if (task == null) continue;
            DownloadStore.deleteFiles(task);
            tasks.remove(task);
            changed = true;
        }
        if (!changed) return;
        persist();
        notifyChanged();
        DownloadService.refresh(App.get());
        pumpQueue();
    }

    public synchronized void clearFinished() {
        List<DownloadTask> keep = new ArrayList<>();
        for (DownloadTask task : tasks) {
            if (!task.finished()) keep.add(task);
        }
        tasks = keep;
        persist();
        notifyChanged();
    }

    public synchronized void retry(String id) {
        DownloadTask task = find(id);
        if (task == null || task.finished()) return;
        task.downloaded = 0;
        task.total = 0;
        task.error = "";
        task.segmentDone = 0;
        File part = DownloadStore.part(task);
        if (part.exists()) part.delete();
        if (task.hls) com.github.catvod.utils.Path.clear(DownloadStore.segmentDir(task));
        start(id);
    }

    @Nullable
    public synchronized DownloadTask find(String id) {
        tasks();
        for (DownloadTask task : tasks) if (task.id.equals(id)) return task;
        return null;
    }

    public synchronized int runningCount() {
        int count = 0;
        for (DownloadTask task : tasks) if (task.state == DownloadTask.STATE_RUNNING) count++;
        return count;
    }

    @Nullable
    public synchronized DownloadTask activeTask() {
        tasks();
        for (DownloadTask task : tasks) if (task.state == DownloadTask.STATE_RUNNING) return task;
        return null;
    }

    // ------------------------------------------------------------------
    // 单文件直链
    // ------------------------------------------------------------------

    private void run(DownloadTask task) {
        Call call = null;
        try {
            File part = DownloadStore.part(task);
            DownloadStore.ensureParent(part);
            long done = part.isFile() ? part.length() : 0;
            if (task.total > 0 && done > task.total) done = 0;
            Map<String, String> headers = new HashMap<>(task.header);
            headers.remove("Range");
            headers.put("Range", "bytes=" + done + "-");
            Request request = new Request.Builder()
                    .url(task.url)
                    .headers(Headers.of(safeHeaders(headers)))
                    .tag(task.id)
                    .build();
            call = OkHttp.client().newCall(request);
            running.put(task.id, call);
            try (Response response = call.execute()) {
                if (!response.isSuccessful() || response.body() == null) throw new IOException("HTTP " + response.code());
                if (response.code() == 200 && done > 0) {
                    done = 0;
                    if (part.exists() && !part.delete()) throw new IOException("Unable to reset partial file");
                }
                long length = response.body().contentLength();
                synchronized (DownloadManager.this) {
                    task.total = response.code() == 206 && length > 0 ? done + length : (length > 0 ? length : -1);
                    task.downloaded = done;
                }
                write(task, response.body().byteStream(), part, done, call);
                File target = DownloadStore.target(task);
                if (target.exists() && !target.delete()) throw new IOException("Unable to replace existing download");
                if (!part.renameTo(target)) throw new IOException("Unable to publish download");
                synchronized (DownloadManager.this) {
                    // 不能把 fileName 改成 target.getName()：剧集文件的 fileName 带 <剧名>/ 前缀，
                    // 抹掉后播放时 resolveTarget() 会去根目录找裸文件名而报「文件不存在」。
                    task.state = DownloadTask.STATE_DONE;
                    task.downloaded = target.length();
                    task.total = task.downloaded;
                    persist();
                }
                finish(task);
            }
        } catch (Throwable e) {
            boolean cancelled = call != null && call.isCanceled();
            synchronized (DownloadManager.this) {
                if (cancelled) {
                    File part = DownloadStore.part(task);
                    task.downloaded = part.isFile() ? part.length() : 0;
                    if (find(task.id) != null && !task.finished()) task.state = DownloadTask.STATE_PAUSED;
                } else {
                    failLocked(task, message(e));
                }
                persistIfPresent(task);
            }
            notifyChanged();
            DownloadService.refresh(App.get());
            pumpQueueAsync();
        } finally {
            running.remove(task.id);
        }
    }

    private void write(DownloadTask task, InputStream input, File part, long done, Call call) throws IOException {
        byte[] buffer = new byte[BUFFER_SIZE];
        long lastNotify = System.currentTimeMillis();
        try (InputStream in = input; OutputStream out = new FileOutputStream(part, done > 0)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (call.isCanceled()) throw new IOException("cancelled");
                out.write(buffer, 0, read);
                long now = System.currentTimeMillis();
                boolean tick = now - lastNotify >= NOTIFY_INTERVAL_MS;
                synchronized (DownloadManager.this) {
                    task.downloaded += read;
                    if (tick) persist();
                }
                if (tick) {
                    lastNotify = now;
                    notifyChanged();
                    DownloadService.refresh(App.get());
                }
            }
            out.flush();
        }
        synchronized (DownloadManager.this) {
            task.downloaded = part.length();
            persist();
        }
        notifyChanged();
    }

    // ------------------------------------------------------------------
    // HLS / m3u8
    // ------------------------------------------------------------------

    private void runHls(DownloadTask task, AtomicBoolean cancel) {
        ExecutorService pool = null;
        try {
            HlsPlaylist playlist = fetchPlaylist(task.url, task.header, 0);
            if (playlist.isMaster()) {
                // 与 APK 一致：master 取第一条 variant（用户没有选清晰度入口）。
                playlist = fetchPlaylist(playlist.variants().get(0), task.header, 0);
            }
            if (!playlist.isMedia() || playlist.unsupported()) {
                throw new IOException("m3u8 清单不支持或为空");
            }
            if (!playlist.ended()) {
                // 与 APK 的 onLiveM3U8Callback 一致：直播流没有 ENDLIST，不能离线缓存。
                throw new IOException("直播 m3u8 不支持下载");
            }
            final HlsPlaylist media = playlist;
            int size = media.segments().size();
            synchronized (DownloadManager.this) {
                task.segments = size;
                task.segmentDone = 0;
                task.total = 0;
                task.downloaded = 0;
                persist();
            }
            File dir = DownloadStore.segmentDir(task);
            List<String> names = new ArrayList<>();
            for (int i = 0; i < size; i++) names.add(DownloadStore.segmentName(i, media.segments().get(i).url));
            Map<String, byte[]> keys = new HashMap<>();
            AtomicInteger done = new AtomicInteger(0);
            AtomicInteger bytes = new AtomicInteger(0);
            AtomicReference<String> failure = new AtomicReference<>("");
            pool = Executors.newFixedThreadPool(HLS_THREADS);
            final ExecutorService executor = pool;
            for (int i = 0; i < size; i++) {
                final int index = i;
                executor.execute(() -> {
                    if (cancel.get()) return;
                    try {
                        File file = new File(dir, names.get(index));
                        if (!file.isFile() || file.length() <= 0) {
                            HlsPlaylist.Segment segment = media.segments().get(index);
                            byte[] data = fetchBytes(segment.url, task.header, cancel);
                            if (!segment.keyUri.isEmpty()) {
                                byte[] key = key(keys, segment.keyUri, task.header, cancel);
                                data = decrypt(data, key, iv(segment.keyIv, index));
                            }
                            try (FileOutputStream out = new FileOutputStream(file, false)) {
                                out.write(data);
                                out.flush();
                            }
                        }
                        int completed = done.incrementAndGet();
                        bytes.addAndGet((int) file.length());
                        synchronized (DownloadManager.this) {
                            task.segmentDone = completed;
                            task.downloaded = bytes.get();
                            persist();
                        }
                        notifyChanged();
                        DownloadService.refresh(App.get());
                    } catch (Throwable e) {
                        cancel.set(true);
                        synchronized (DownloadManager.this) {
                            DownloadTask current = find(task.id);
                            if (current != null && current.state == DownloadTask.STATE_RUNNING) {
                                failLocked(task, message(e));
                                failure.compareAndSet("", message(e));
                            }
                        }
                    }
                });
            }
            executor.shutdown();
            while (!executor.isTerminated()) {
                if (cancel.get()) break;
                Thread.sleep(100);
            }
            if (cancel.get()) {
                executor.shutdownNow();
                synchronized (DownloadManager.this) {
                    DownloadTask current = find(task.id);
                    if (current != null && !current.finished()) {
                        // 有分片真实失败 → 保留 ERROR；否则是用户主动 pause()，统一回到 PAUSED。
                        String reason = failure.get();
                        if (reason.isEmpty()) {
                            current.state = DownloadTask.STATE_PAUSED;
                            current.error = "";
                        } else {
                            current.state = DownloadTask.STATE_ERROR;
                            current.error = reason;
                        }
                        current.segmentDone = countExisting(dir, names);
                    }
                    persistIfPresent(task);
                }
                notifyChanged();
                DownloadService.refresh(App.get());
                pumpQueueAsync();
                return;
            }
            if (done.get() < size) throw new IOException("m3u8 分片未全部下载完成");
            if (cancel.get()) throw new IOException("cancelled");
            // 分片 + 本地 m3u8 清单模式：保留已下载的分片目录，发布一份指向相对分片路径的清单。
            // 相比拼接成单个 TS，HLS 清单让播放器按分片 seek（分片从关键帧开始），拖进度不再整片扫描卡顿。
            // 分片在下载阶段已解密，本地清单不含 #EXT-X-KEY，避免二次解密。
            for (String name : names) {
                File file = new File(dir, name);
                if (!file.isFile() || file.length() <= 0) throw new IOException("m3u8 分片缺失");
            }
            String localManifest = HlsPlaylist.localPlaylist(media, names, DownloadStore.segmentPrefix(task));
            File target = DownloadStore.target(task);
            DownloadStore.ensureParent(target);
            if (target.exists() && !target.delete()) throw new IOException("Unable to replace existing download");
            try (OutputStream out = new FileOutputStream(target, false)) {
                out.write(localManifest.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                out.flush();
            }
            long totalBytes = 0;
            for (String name : names) totalBytes += new File(dir, name).length();
            synchronized (DownloadManager.this) {
                task.state = DownloadTask.STATE_DONE;
                task.segmentDone = size;
                task.downloaded = totalBytes;
                task.total = totalBytes;
                persist();
            }
            finish(task);
        } catch (Throwable e) {
            if (pool != null) pool.shutdownNow();
            synchronized (DownloadManager.this) {
                if (find(task.id) != null) failLocked(task, message(e));
                persistIfPresent(task);
            }
            notifyChanged();
            DownloadService.refresh(App.get());
            pumpQueueAsync();
        } finally {
            hlsCancelled.remove(task.id, cancel);
        }
    }

    private HlsPlaylist fetchPlaylist(String url, Map<String, String> headers, int depth) throws IOException {
        if (depth > 4) throw new IOException("m3u8 嵌套层数过多");
        Request request = new Request.Builder().url(url).headers(Headers.of(safeHeaders(headers))).build();
        try (Response response = OkHttp.client().newCall(request).execute()) {
            if (!response.isSuccessful() || response.body() == null) throw new IOException("HTTP " + response.code());
            return HlsPlaylist.parse(response.body().string(), url);
        }
    }

    private byte[] fetchBytes(String url, Map<String, String> headers, AtomicBoolean cancel) throws IOException {
        Request request = new Request.Builder().url(url).headers(Headers.of(safeHeaders(headers))).build();
        Call call = OkHttp.client().newCall(request);
        try (Response response = call.execute()) {
            if (!response.isSuccessful() || response.body() == null) throw new IOException("HTTP " + response.code());
            try (InputStream in = response.body().byteStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[BUFFER_SIZE];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    if (cancel.get()) throw new IOException("cancelled");
                    out.write(buffer, 0, read);
                }
                return out.toByteArray();
            }
        }
    }

    private byte[] key(Map<String, byte[]> cache, String url, Map<String, String> headers, AtomicBoolean cancel) throws IOException {
        synchronized (cache) {
            byte[] existing = cache.get(url);
            if (existing != null) return existing;
            byte[] value = fetchBytes(url, headers, cancel);
            if (value.length != 16) throw new IOException("HLS 密钥长度无效");
            cache.put(url, value);
            return value;
        }
    }

    private static byte[] iv(String explicit, int index) {
        byte[] iv = new byte[16];
        String hex = explicit == null ? "" : explicit.trim();
        if (hex.startsWith("0x") || hex.startsWith("0X")) hex = hex.substring(2);
        if (hex.length() == 32) {
            for (int i = 0; i < 16; i++) iv[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
            return iv;
        }
        for (int i = 8; i < 16; i++) iv[i] = (byte) (index >>> ((15 - i) * 8));
        return iv;
    }

    private static byte[] decrypt(byte[] data, byte[] key, byte[] iv) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        return cipher.doFinal(data);
    }

    private static int countExisting(File dir, List<String> names) {
        int count = 0;
        for (String name : names) {
            File file = new File(dir, name);
            if (file.isFile() && file.length() > 0) count++;
        }
        return count;
    }

    private void finish(DownloadTask task) {
        notifyChanged();
        DownloadService.refresh(App.get());
        App.post(() -> com.fongmi.android.tv.utils.Notify.show(task.vodName + " 下载完成"));
        pumpQueueAsync();
    }

    // ------------------------------------------------------------------
    // 公共尾部
    // ------------------------------------------------------------------

    private static Map<String, String> safeHeaders(Map<String, String> headers) {
        Map<String, String> result = new HashMap<>();
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) continue;
            result.put(entry.getKey(), entry.getValue());
        }
        return result;
    }

    private static String message(Throwable e) {
        String text = e.getMessage();
        return TextUtils.isEmpty(text) ? "下载失败" : text;
    }

    private synchronized void failLocked(DownloadTask task, String reason) {
        task.state = DownloadTask.STATE_ERROR;
        task.error = reason;
    }

    private synchronized void persist() {
        DownloadStore.save(tasks);
    }

    private synchronized void persistIfPresent(DownloadTask task) {
        if (tasks.contains(task)) DownloadStore.save(tasks);
    }

    private synchronized void notifyChanged() {
        for (Listener listener : new ArrayList<>(listeners)) {
            try {
                listener.onChanged();
            } catch (RuntimeException ignored) {
            }
        }
    }

    /**
     * 修复旧版本写坏的任务：单文件下载完成时会把 fileName 回写成裸文件名，丢掉剧集目录前缀，
     * 导致播放时到根目录找不到文件。这里按入队信息重新推导带前缀的路径，
     * 只有当新路径下文件真实存在、且旧路径不存在时才回写，避免误伤正常任务。
     */
    private static void repairSeriesFileName(DownloadTask task) {
        if (TextUtils.isEmpty(task.fileName) || task.fileName.contains("/")) return;
        String expected = DownloadStore.fileName(task.vodName, task.url, task.seriesKey);
        if (TextUtils.isEmpty(expected) || !expected.contains("/") || expected.equals(task.fileName)) return;
        if (DownloadStore.target(task).isFile()) return;
        File recovered = new File(DownloadStore.directory(), expected);
        if (recovered.isFile() && recovered.length() > 0) task.fileName = expected;
    }

    private static List<DownloadTask> normalize(List<DownloadTask> items) {
        List<DownloadTask> result = new ArrayList<>();
        for (DownloadTask task : items) {
            if (task == null || TextUtils.isEmpty(task.id) || TextUtils.isEmpty(task.url)) continue;
            if (task.header == null) task.header = new HashMap<>();
            if (TextUtils.isEmpty(task.fileName)) task.fileName = DownloadStore.fileName(task.vodName, task.url, task.seriesKey);
            repairSeriesFileName(task);
            if (DownloadStore.isHls(task.url)) task.hls = true;
            if (task.state == DownloadTask.STATE_RUNNING) task.state = DownloadTask.STATE_PENDING;
            if (task.state == DownloadTask.STATE_DONE && (!DownloadStore.resolveTarget(task).isFile() || DownloadStore.resolveTarget(task).length() <= 0)) {
                task.state = DownloadTask.STATE_PAUSED;
                task.downloaded = 0;
                task.segmentDone = 0;
            }
            result.add(task);
        }
        return DownloadStore.sort(result);
    }
}