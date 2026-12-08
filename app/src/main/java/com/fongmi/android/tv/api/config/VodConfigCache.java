package com.fongmi.android.tv.api.config;

import android.text.TextUtils;

import com.github.catvod.utils.Path;
import com.github.catvod.utils.Util;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * VOD 配置 JSON 的磁盘缓存。
 *
 * <p>缓存的是 {@code Decoder.getJson()} 解密之后、parse 之前的原文，按配置 url 的 md5 命名，
 * 存在应用私有目录。缓存文件第一行是写入时间戳（毫秒），其后是配置 JSON。
 *
 * <p>写入采用「临时文件 + 原子 rename」，避免进程被杀时留下半截文件；读取后发现格式损坏会
 * 删除缓存并返回 null，让调用方回退到网络。
 */
final class VodConfigCache {

    /** 档位：0=关闭，1=1天，7=7天，-1=永久。 */
    static final int OFF = 0;
    static final int ONE_DAY = 1;
    static final int SEVEN_DAYS = 7;
    static final int FOREVER = -1;

    private static final long DAY = 24L * 60 * 60 * 1000;
    private static final String DIR = "vod-config-cache";

    private VodConfigCache() {
    }

    /** 档位 -> TTL 毫秒；永久返回 Long.MAX_VALUE，关闭返回 0。 */
    static long ttlMillis(int mode) {
        switch (mode) {
            case ONE_DAY:
                return DAY;
            case SEVEN_DAYS:
                return 7L * DAY;
            case FOREVER:
                return Long.MAX_VALUE;
            case OFF:
            default:
                return 0L;
        }
    }

    /** 缓存是否仍有效：关闭档不可用；永久档只要文件在即可；其余按写入时间 + TTL 判断。 */
    static boolean isFresh(int mode, long writtenAt) {
        if (mode == OFF) return false;
        if (mode == FOREVER) return true;
        long ttl = ttlMillis(mode);
        if (ttl <= 0) return false;
        long age = System.currentTimeMillis() - writtenAt;
        return age >= 0 && age < ttl;
    }

    /** 读取缓存；返回 null 表示无缓存或缓存损坏（损坏文件会被删除）。 */
    static String read(String url) {
        File file = fileOf(url);
        if (file == null || !file.isFile()) return null;
        try {
            String raw = com.github.catvod.utils.Path.read(file);
            if (raw == null || raw.length() < 2) return delete(file);
            int line = raw.indexOf('\n');
            if (line <= 0) return delete(file);
            try {
                Long.parseLong(raw.substring(0, line).trim());
            } catch (NumberFormatException e) {
                return delete(file);
            }
            return raw.substring(line + 1);
        } catch (Throwable e) {
            return delete(file);
        }
    }

    /** 读取缓存写入时间；无缓存或损坏返回 -1。 */
    static long readTime(String url) {
        File file = fileOf(url);
        if (file == null || !file.isFile()) return -1L;
        try {
            String raw = com.github.catvod.utils.Path.read(file);
            if (raw == null) return -1L;
            int line = raw.indexOf('\n');
            if (line <= 0) return -1L;
            return Long.parseLong(raw.substring(0, line).trim());
        } catch (Throwable e) {
            return -1L;
        }
    }

    /** 写入缓存（原子替换）；json 为空则不写。 */
    static void write(String url, String json) {
        if (TextUtils.isEmpty(url) || TextUtils.isEmpty(json)) return;
        File file = fileOf(url);
        if (file == null) return;
        File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
        try {
            File dir = file.getParentFile();
            if (dir != null && !dir.exists() && !dir.mkdirs()) return;
            String content = System.currentTimeMillis() + "\n" + json;
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(content.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            if (tmp.renameTo(file)) return;
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(content.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        } catch (Throwable e) {
            // 缓存失败不影响主流程
        } finally {
            if (tmp.exists()) tmp.delete();
        }
    }

    /** 清除某个 url 的缓存；url 为空则清全部。 */
    static void clear(String url) {
        File dir = dir();
        if (dir == null || !dir.isDirectory()) return;
        if (!TextUtils.isEmpty(url)) {
            File file = fileOf(url);
            if (file != null && file.exists()) file.delete();
            return;
        }
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File file : files) if (file.isFile()) file.delete();
    }

    private static File fileOf(String url) {
        if (TextUtils.isEmpty(url)) return null;
        File dir = dir();
        return dir == null ? null : new File(dir, Util.md5(url) + ".json");
    }

    private static File dir() {
        return Path.files(DIR);
    }

    private static String delete(File file) {
        if (file.exists()) file.delete();
        return null;
    }
}
