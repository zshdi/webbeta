package com.fongmi.android.tv.api.loader;

import android.util.Base64;

import com.github.catvod.crawler.SpiderDebug;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 从"图种"图片中提取内嵌 jar：支持 PNG IEND / JPEG EOI / GIF 尾之后的 base64 或原始 jar 字节。 */
final class ImageJarExtractor {
    private static final String TAG = "jar-loader";
    private static final byte[] PNG_IEND = hex("0000000049454e44ae426082");
    private static final byte[] JPEG_EOI = hex("ffd9");
    private static final Pattern MARKER = Pattern.compile("[A-Za-z0-9]{8}[*][*]");

    private ImageJarExtractor() {}

    /** @return true 表示成功提取并写入一个有效的 jar/dex 文件 */
    static boolean extract(File image, File target) {
        byte[] data;
        try { data = readAll(image); }
        catch (Exception e) { SpiderDebug.log(TAG, "image-jar read failed error=%s", e.getMessage()); return false; }
        byte[] tail = imageTail(data);
        if (tail == null || tail.length == 0) { SpiderDebug.log(TAG, "image-jar no data after image end size=%s", data.length); return false; }
        byte[] jar = parsePayload(tail);
        if (jar == null || !looksLikeJar(jar)) { SpiderDebug.log(TAG, "image-jar payload invalid size=%s", jar == null ? -1 : jar.length); return false; }
        try {
            writeAll(target, jar);
            SpiderDebug.log(TAG, "image-jar extracted size=%s target=%s", jar.length, target.getName());
            return true;
        } catch (Exception e) {
            SpiderDebug.log(TAG, "image-jar write failed error=%s", e.getMessage());
            return false;
        }
    }

    /** 返回图片结束标记之后的字节；不是已知图片或没有尾部数据时返回 null。 */
    private static byte[] imageTail(byte[] data) {
        int end = indexOf(data, PNG_IEND);
        if (end >= 0) return copy(data, end + PNG_IEND.length);
        end = lastIndexOf(data, JPEG_EOI);
        if (end >= 0) return copy(data, end + JPEG_EOI.length);
        if (data.length > 6 && (startsWith(data, "GIF87a") || startsWith(data, "GIF89a")) && data[data.length - 1] == 0x3B)
            return copy(data, data.length - 1);
        return null;
    }

    /** 优先按 [8位]**base64 提取，其次按原始 zip/dex 字节提取。 */
    private static byte[] parsePayload(byte[] tail) {
        String text = new String(tail, java.nio.charset.StandardCharsets.ISO_8859_1);
        Matcher matcher = MARKER.matcher(text);
        if (matcher.find()) {
            String b64 = text.substring(matcher.end()).replaceAll("\\s+", "");
            try {
                byte[] decoded = Base64.decode(b64, Base64.DEFAULT);
                if (looksLikeJar(decoded)) return decoded;
            } catch (Exception ignored) {
                // base64 失败则回退原始字节
            }
        }
        int zip = indexOf(tail, hex("504b0304"));
        int dex = indexOf(tail, "dex\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        int start = firstNonNegative(zip, dex);
        return start < 0 ? null : copy(tail, start);
    }

    private static boolean looksLikeJar(byte[] data) {
        if (data == null || data.length < 4) return false;
        return data[0] == 0x50 && data[1] == 0x4B || data[0] == 0x64 && data[1] == 0x65 && data[2] == 0x78 && data[3] == 0x0A;
    }

    private static byte[] readAll(File file) throws Exception {
        try (FileInputStream in = new FileInputStream(file); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private static void writeAll(File file, byte[] data) throws Exception {
        File parent = file.getParentFile();
        if (parent != null) parent.mkdirs();
        try (FileOutputStream out = new FileOutputStream(file)) { out.write(data); }
    }

    private static byte[] copy(byte[] src, int from) {
        byte[] out = new byte[src.length - from];
        System.arraycopy(src, from, out, 0, out.length);
        return out;
    }

    private static int firstNonNegative(int a, int b) {
        if (a < 0) return b;
        if (b < 0) return a;
        return Math.min(a, b);
    }

    private static int indexOf(byte[] data, byte[] needle) {
        outer:
        for (int i = 0; i <= data.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) if (data[i + j] != needle[j]) continue outer;
            return i;
        }
        return -1;
    }

    private static int lastIndexOf(byte[] data, byte[] needle) {
        outer:
        for (int i = data.length - needle.length; i >= 0; i--) {
            for (int j = 0; j < needle.length; j++) if (data[i + j] != needle[j]) continue outer;
            return i;
        }
        return -1;
    }

    private static boolean startsWith(byte[] data, String s) {
        byte[] b = s.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        if (data.length < b.length) return false;
        for (int i = 0; i < b.length; i++) if (data[i] != b[i]) return false;
        return true;
    }

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return out;
    }
}
