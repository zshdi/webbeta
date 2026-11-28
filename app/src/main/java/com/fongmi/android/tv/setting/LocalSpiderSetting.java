package com.fongmi.android.tv.setting;

import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.bean.Site;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.Prefers;
import com.github.catvod.utils.Util;
import com.google.gson.annotations.SerializedName;

import java.io.File;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/**
 * 本地脚本站点设置。
 *
 * <p>只保存脚本路径，不保存脚本文本；站点 api 在运行时以 {@code file://绝对路径} 形式生成，
 * py/js 加载器分别读取文件内容执行。默认临时加载，不写入订阅配置；只有用户显式加入常驻时才
 * 写入本类的注册表，并在配置初始化时注入站点列表。
 */
public final class LocalSpiderSetting {

    public static final String KEY_PREFIX = "__local_spider_";
    private static final String REGISTRY = "local_spider_sites.json";
    private static final String KEY_DIR = "local_spider_dir";
    private static final String KEY_PERSIST = "local_spider_persist";

    private LocalSpiderSetting() {
    }

    public static String getDirectory() {
        // 仅当从未设置过目录时预填默认目录；用户显式选过（含选空）则尊重其选择。
        return Prefers.contains(KEY_DIR) ? Prefers.getString(KEY_DIR, "") : defaultDirectory();
    }

    /** 本地脚本默认目录：与 FileChooser.saveSharedScript 的落地目录一致。 */
    private static String defaultDirectory() {
        return Path.root("WebHTV", "tmp").getAbsolutePath();
    }

    public static void setDirectory(String directory) {
        Prefers.put(KEY_DIR, directory == null ? "" : directory);
    }

    public static boolean isPersistentEnabled() {
        return Prefers.getBoolean(KEY_PERSIST, false);
    }

    public static void setPersistentEnabled(boolean enabled) {
        Prefers.put(KEY_PERSIST, enabled);
    }

    /** 构造一个本地脚本站点；api 用 file:// 路径，避免把脚本文本塞进配置。 */
    public static Site buildSite(String path) {
        File file = scriptFile(path);
        if (file == null) return new Site();
        String lower = file.getName().toLowerCase(Locale.ROOT);
        Site site = Site.get(key(path), displayName(file.getName()));
        site.setType(3);
        site.setApi("file://" + file.getAbsolutePath());
        site.setSearchable(1);
        site.setQuickSearch(1);
        site.setChangeable(0);
        site.setExt("");
        // 让 BaseLoader 的 .py/.js 子串路由生效，同时 file:// 前缀让加载器读取文件内容。
        if (!site.getApi().contains(lower.endsWith(".py") ? ".py" : ".js")) {
            site.setApi(site.getApi() + (lower.endsWith(".py") ? "#.py" : "#.js"));
        }
        return site;
    }

    /** 从本地站点 api 中还原脚本绝对路径；非本地站点返回空。 */
    public static String pathOf(Site site) {
        if (site == null || site.isEmpty()) return "";
        String api = site.getApi();
        if (TextUtils.isEmpty(api) || !api.startsWith("file://")) return "";
        String path = api.substring("file://".length());
        int index = path.lastIndexOf('#');
        if (index > 0) path = path.substring(0, index);
        File file = scriptFile(path);
        return file == null ? "" : file.getAbsolutePath();
    }

    public static String key(String path) {
        String absolute = absolutePath(path);
        if (TextUtils.isEmpty(absolute)) return KEY_PREFIX + "empty";
        return KEY_PREFIX + Util.md5(absolute);
    }

    public static boolean isLocalSite(Site site) {
        return site != null && site.getKey().startsWith(KEY_PREFIX);
    }

    public static boolean isScriptFile(File file) {
        if (file == null || !file.isFile()) return false;
        String name = file.getName().toLowerCase(Locale.ROOT);
        return name.endsWith(".py") || name.endsWith(".js");
    }

    public static boolean isSupported(String path) {
        return isScriptFile(scriptFile(path));
    }

    /** 常驻注册项：只存路径和显示名，脚本内容永远以磁盘当前版本为准。 */
    public static List<Entry> entries() {
        try {
            String text = Path.read(registryFile());
            if (TextUtils.isEmpty(text)) return new ArrayList<>();
            Entry[] array = App.gson().fromJson(text, Entry[].class);
            if (array == null) return new ArrayList<>();
            List<Entry> result = new ArrayList<>();
            for (Entry entry : array) if (entry != null && !TextUtils.isEmpty(entry.path)) result.add(entry);
            return result;
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    public static synchronized void add(String path) {
        File file = scriptFile(path);
        if (file == null) return;
        String absolute = file.getAbsolutePath();
        List<Entry> list = entries();
        Iterator<Entry> iterator = list.iterator();
        while (iterator.hasNext()) if (absolute.equals(iterator.next().path)) iterator.remove();
        Entry entry = new Entry();
        entry.path = absolute;
        entry.name = displayName(file.getName());
        list.add(0, entry);
        save(list);
    }

    public static synchronized void remove(String path) {
        String absolute = absolutePath(path);
        if (TextUtils.isEmpty(absolute)) return;
        List<Entry> list = entries();
        Iterator<Entry> iterator = list.iterator();
        while (iterator.hasNext()) if (absolute.equals(iterator.next().path)) iterator.remove();
        save(list);
    }

    public static synchronized void rename(String oldPath, String newPath) {
        File newFile = scriptFile(newPath);
        if (TextUtils.isEmpty(oldPath) || newFile == null) return;
        String absoluteOld = absolutePath(oldPath);
        String absoluteNew = newFile.getAbsolutePath();
        List<Entry> list = entries();
        for (Entry entry : list) {
            if (absoluteOld.equals(entry.getPath())) {
                entry.path = absoluteNew;
                entry.name = displayName(newFile.getName());
            }
        }
        save(list);
    }

    public static synchronized boolean contains(String path) {
        File file = scriptFile(path);
        if (file == null) return false;
        String absolute = file.getAbsolutePath();
        for (Entry entry : entries()) if (absolute.equals(entry.path)) return true;
        return false;
    }

    /** 在配置站点列表里注入常驻本地脚本，重复调用可安全覆盖旧实例。 */
    public static void inject(List<Site> sites) {
        if (sites == null) return;
        List<Site> local = new ArrayList<>();
        for (Entry entry : entries()) {
            if (!isSupported(entry.path)) continue;
            Site site = buildSite(entry.path);
            if (!site.isEmpty()) local.add(site);
        }
        sites.removeIf(site -> isLocalSite(site));
        sites.addAll(0, local);
    }

    private static void save(List<Entry> list) {
        try {
            File file = registryFile();
            File parent = file.getParentFile();
            if (parent != null) parent.mkdirs();
            Path.write(file, App.gson().toJson(list).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    private static File registryFile() {
        return Path.files(REGISTRY);
    }

    private static String absolutePath(String path) {
        if (TextUtils.isEmpty(path)) return "";
        String value = path.startsWith("file://") ? path.substring("file://".length()) : path;
        int index = value.lastIndexOf('#');
        if (index > 0) value = value.substring(0, index);
        return value.isEmpty() ? "" : new File(value).getAbsolutePath();
    }

    private static File scriptFile(String path) {
        if (TextUtils.isEmpty(path)) return null;
        File file = new File(path.startsWith("file://") ? path.substring("file://".length()) : path);
        return file.isFile() ? file : null;
    }

    private static String displayName(String fileName) {
        return fileName;
    }

    public static class Entry {
        @SerializedName("path")
        String path;
        @SerializedName("name")
        String name;

        public String getPath() {
            return path == null ? "" : path;
        }

        public String getName() {
            return TextUtils.isEmpty(name) ? new File(getPath()).getName() : name;
        }
    }
}
