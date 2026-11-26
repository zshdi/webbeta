package com.fongmi.android.tv.lab;

import android.app.Activity;
import android.text.TextUtils;
import android.webkit.JavascriptInterface;

import com.fongmi.android.tv.App;
import com.google.gson.JsonObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * LAB 编辑器的原生 JS 桥。
 *
 * <p>前端 assets/labeditor 通过 window.LabEditorBridge 调用，替代原 APK 里的
 * NanoHTTPD /lab/editor/* HTTP 接口。所有方法同步返回 JSON 字符串，前端解析。
 *
 * <p>终端（/lab/terminal/*）不接 TV 端 shell，统一返回「不可用」提示。
 */
public final class LabEditorBridge {
    private final Activity activity;
    private volatile CountDownLatch pickerLatch;

    public LabEditorBridge(Activity activity) {
        this.activity = activity;
    }

    private static String ok(JsonObject object) {
        object.addProperty("ok", true);
        return object.toString();
    }

    private static String error(String message) {
        JsonObject object = new JsonObject();
        object.addProperty("ok", false);
        object.addProperty("message", TextUtils.isEmpty(message) ? "未知错误" : message);
        return object.toString();
    }

    /** GET /lab/editor/config：返回当前 lab.json 文本。 */
    @JavascriptInterface
    public String getConfig() {
        try {
            LabConfig config = LabConfig.get();
            JsonObject result = new JsonObject();
            int source = config.getSource();
            String path = source == LabConfig.SOURCE_URL ? config.getUrl()
                    : new File(config.getRoot(), "lab.json").getAbsolutePath();
            result.addProperty("source", source == LabConfig.SOURCE_URL ? "url" : "local");
            result.addProperty("path", path == null ? "" : path);
            String text = readCurrentText(config, source);
            boolean loaded = !TextUtils.isEmpty(text);
            result.addProperty("loaded", loaded);
            if (loaded) result.addProperty("text", text);
            return ok(result);
        } catch (Exception e) {
            return error("读取配置失败: " + e.getMessage());
        }
    }

    private static String readCurrentText(LabConfig config, int source) throws Exception {
        if (source == LabConfig.SOURCE_URL) {
            String url = config.getUrl();
            if (TextUtils.isEmpty(url)) return "";
            java.net.HttpURLConnection conn = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            try (InputStream in = conn.getInputStream()) {
                return readAll(in);
            } finally {
                conn.disconnect();
            }
        }
        String local = config.getLocalPath();
        java.util.List<String> candidates = new java.util.ArrayList<>();
        if (!TextUtils.isEmpty(local)) candidates.add(local);
        candidates.add(new File(config.getRoot(), "lab.json").getAbsolutePath());
        for (String candidate : candidates) {
            File file = new File(candidate);
            if (file.exists() && file.isFile()) {
                try (InputStream in = new FileInputStream(file)) {
                    return readAll(in);
                }
            }
        }
        return "";
    }

    private static String readAll(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int len;
        while ((len = in.read(buf)) != -1) out.write(buf, 0, len);
        return out.toString(StandardCharsets.UTF_8.name());
    }

    /** POST /lab/editor/config：保存配置到 root/lab.json 并 reload。 */
    @JavascriptInterface
    public String saveConfig(String postData) {
        if (TextUtils.isEmpty(postData)) return error("保存内容为空");
        try {
            File target = new File(LabConfig.get().getRoot(), "lab.json");
            File parent = target.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            try (FileOutputStream out = new FileOutputStream(target)) {
                out.write(postData.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            LabConfig.get().setSource(LabConfig.SOURCE_LOCAL);
            LabConfig.get().setLocalPath(target.getAbsolutePath());
            LabConfig.get().reload(null);
            JsonObject result = new JsonObject();
            result.addProperty("path", target.getAbsolutePath());
            return ok(result);
        } catch (Exception e) {
            return error("保存失败: " + e.getMessage());
        }
    }

    /** GET /lab/editor/import：弹原生文件选择器读取一个 JSON 文件。 */
    @JavascriptInterface
    public String importConfig() {
        return withPicker(false, null);
    }

    /** POST /lab/editor/export：弹原生目录选择器，把 postData 写成 lab.json。 */
    @JavascriptInterface
    public String exportConfig(String postData) {
        if (TextUtils.isEmpty(postData)) return error("导出内容为空");
        return withPicker(true, dir -> {
            if (TextUtils.isEmpty(dir)) return;
            try {
                File target = new File(dir, "lab.json");
                File parent = target.getParentFile();
                if (parent != null && !parent.exists()) parent.mkdirs();
                try (FileOutputStream out = new FileOutputStream(target)) {
                    out.write(postData.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            } catch (Exception ignored) {
            }
        });
    }

    /**
     * 在 UI 线程弹选择器，HTTP/JS 线程等待回调。
     * onPicked 只在写文件场景使用；读取场景由调用方解析 path。
     */
    private String withPicker(boolean directory, Consumer<String> onPicked) {
        if (activity == null) return error("编辑器不在前台");
        CountDownLatch latch = new CountDownLatch(1);
        pickerLatch = latch;
        final String[] result = new String[1];
        App.post(() -> LabFilePicker.pick(activity, directory, null, path -> {
            String value = path == null ? "" : path;
            result[0] = value;
            if (onPicked != null) onPicked.accept(value);
            latch.countDown();
        }));
        try {
            if (!latch.await(120, TimeUnit.SECONDS)) return error("选择超时");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return error("选择被中断");
        } finally {
            if (pickerLatch == latch) pickerLatch = null;
        }
        String path = result[0];
        if (TextUtils.isEmpty(path)) {
            JsonObject canceled = new JsonObject();
            canceled.addProperty("canceled", true);
            return ok(canceled);
        }
        JsonObject object = new JsonObject();
        object.addProperty("canceled", false);
        object.addProperty("path", path);
        object.addProperty("name", new File(path).getName());
        if (!directory) {
            try (InputStream in = new FileInputStream(path)) {
                object.addProperty("text", readAll(in));
            } catch (Exception e) {
                return error("读取失败: " + e.getMessage());
            }
        }
        return ok(object);
    }

    /** 终端未接 TV shell，返回不可用。 */
    @JavascriptInterface
    public String terminalUnavailable() {
        return error("当前版本编辑器终端不可用，请使用实验室内的终端入口");
    }

    public void onDestroy() {
        CountDownLatch latch = pickerLatch;
        if (latch != null) latch.countDown();
    }
}
