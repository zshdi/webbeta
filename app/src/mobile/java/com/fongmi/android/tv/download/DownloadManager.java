package com.fongmi.android.tv.download;

import android.content.Intent;
import android.text.TextUtils;

import androidx.annotation.Nullable;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.utils.Task;
import com.github.catvod.net.OkHttp;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import okhttp3.Call;
import okhttp3.Headers;
import okhttp3.Request;
import okhttp3.Response;

/**
 * 手机端内置下载引擎（单例）。
 *
 * <p>实现范围刻意与 OK影视 5.1.6 的「内置下载」语义一致但更保守：单流 HTTP(S)
 * 下载 + Range 断点续传 + 暂停/继续/删除 + 进度回调，只处理解析出的单文件直链；
 * m3u8/HLS、磁力、thunder/ed2k 等由播放解析链负责，不在这里假装能下载。</p>
 *
 * <p>状态以 JSON 清单为准（{@link DownloadStore}），运行中的 {@link Call} 只保存在内存，
 * 进程被杀后清单里残留的 RUNNING 会在下次打开列表时归零为 PAUSED，用户可继续。</p>
 */
public final class DownloadManager {

    public interface Listener {
        void onChanged();
    }

    private static final int NOTIFY_INTERVAL_MS = 700;
    private static final int BUFFER_SIZE = 16 * 1024;

    private static final DownloadManager INSTANCE = new DownloadManager();

    private final Map<String, Call> running = new ConcurrentHashMap<>();
    private final List<Listener> listeners = new ArrayList<>();
    private List<DownloadTask> tasks = new ArrayList<>();

    private DownloadManager() {
    }

    public static DownloadManager get() {
        return INSTANCE;
    }

    public synchronized List<DownloadTask> tasks() {
        if (tasks.isEmpty()) tasks = normalize(DownloadStore.load());
        return new ArrayList<>(tasks);
    }

    public synchronized void addListener(Listener listener) {
        if (listener != null && !listeners.contains(listener)) listeners.add(listener);
    }

    public synchronized void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    /**
     * 加入一条下载任务。同名文件或同一 url 已存在时返回已有任务，避免重复下载相互覆盖。
     * 返回 null 表示 url 不是可下载的单文件直链。
     */
    @Nullable
    public synchronized DownloadTask enqueue(String displayName, String vodPic, String url,
                                             Map<String, String> header) {
        if (!downloadable(url)) return null;
        tasks();
        String fileName = DownloadStore.fileName(displayName, url);
        for (DownloadTask item : tasks) {
            if (item.fileName.equals(fileName) || item.url.equals(url)) return item;
        }
        DownloadTask task = DownloadTask.of(DownloadStore.md5(url), displayName, vodPic, url, header, fileName);
        tasks.add(0, task);
        persist();
        notifyChanged();
        start(task.id);
        return task;
    }

    public static boolean downloadable(String url) {
        if (TextUtils.isEmpty(url) || !url.startsWith("http")) return false;
        String lower = url.toLowerCase();
        return !lower.contains(".m3u8") && !lower.contains("/hls/");
    }

    public synchronized void start(String id) {
        DownloadTask task = find(id);
        if (task == null || task.finished() || running.containsKey(id)) return;
        if (!downloadable(task.url)) {
            failLocked(task, "不支持的下载地址");
            persist();
            notifyChanged();
            return;
        }
        task.state = DownloadTask.STATE_RUNNING;
        task.error = "";
        persist();
        notifyChanged();
        App.get().startService(new Intent(App.get(), DownloadService.class));
        Task.submitLarge(() -> run(task));
    }

    public synchronized void pause(String id) {
        Call call = running.remove(id);
        if (call != null) call.cancel();
        DownloadTask task = find(id);
        if (task == null || task.finished()) return;
        task.state = DownloadTask.STATE_PAUSED;
        persist();
        notifyChanged();
        DownloadService.refresh(App.get());
    }

    public synchronized void delete(String id) {
        Call call = running.remove(id);
        if (call != null) call.cancel();
        DownloadTask task = find(id);
        if (task == null) return;
        DownloadStore.deleteFiles(task);
        tasks.remove(task);
        persist();
        notifyChanged();
        DownloadService.refresh(App.get());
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
        File part = DownloadStore.part(task);
        if (part.exists()) part.delete();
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

    private void run(DownloadTask task) {
        Call call = null;
        try {
            File part = DownloadStore.part(task);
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
                    // 服务端忽略 Range 时不能续写到旧文件尾部，否则文件是坏的。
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
                    task.state = DownloadTask.STATE_DONE;
                    task.downloaded = target.length();
                    task.total = task.downloaded;
                    persist();
                }
                notifyChanged();
                DownloadService.refresh(App.get());
                App.post(() -> com.fongmi.android.tv.utils.Notify.show(task.vodName + " 下载完成"));
            }
        } catch (Throwable e) {
            boolean cancelled = call != null && call.isCanceled();
            synchronized (DownloadManager.this) {
                if (cancelled) {
                    // 暂停/删除会自己落盘；这里只同步内存里的字节数，不把已删任务写回清单。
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
            // 循环里已从 done 起累加，这里用文件真实长度兜底（append/重写都成立）。
            task.downloaded = part.length();
            persist();
        }
        notifyChanged();
    }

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

    /** 删除后的迟到回调不能再把该任务写回清单。 */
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

    private static List<DownloadTask> normalize(List<DownloadTask> items) {
        List<DownloadTask> result = new ArrayList<>();
        for (DownloadTask task : items) {
            if (task == null || TextUtils.isEmpty(task.id) || TextUtils.isEmpty(task.url)) continue;
            if (task.header == null) task.header = new HashMap<>();
            if (TextUtils.isEmpty(task.fileName)) task.fileName = DownloadStore.fileName(task.vodName, task.url);
            if (task.state == DownloadTask.STATE_RUNNING) task.state = DownloadTask.STATE_PAUSED;
            File target = DownloadStore.target(task);
            if (task.state == DownloadTask.STATE_DONE && (!target.isFile() || target.length() <= 0)) {
                task.state = DownloadTask.STATE_PAUSED;
                task.downloaded = 0;
            }
            result.add(task);
        }
        return DownloadStore.sort(result);
    }
}