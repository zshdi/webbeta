package com.fongmi.android.tv.api;

import android.util.Base64;

import com.fongmi.android.tv.utils.UrlUtil;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Json;
import com.github.catvod.utils.Util;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import okhttp3.HttpUrl;
import okhttp3.Response;

public class Decoder {

    private static final Pattern JS_URI = Pattern.compile("\"(\\.|\\.\\.)/(.?|.+?)\\.js\\?(.?|.+?)\"");
    private static final Pattern PK_SUFFIX = Pattern.compile(";pk;([^;]+)$");
    private static final byte[] PK_MAGIC = {'W', 'H', 'P', 'K', '1', 0};
    private static final String PK_SALT = "webhtv-pk-config-v1";

    /** 剥离 URL 末尾的 ;pk;密钥，返回剥离后的真实 URL；无后缀时原样返回。 */
    public static String stripPk(String url) {
        Matcher matcher = PK_SUFFIX.matcher(url);
        return matcher.find() ? url.substring(0, matcher.start()) : url;
    }

    /** 提取 URL 末尾 ;pk; 后的密钥；无后缀时返回 null。 */
    public static String getPk(String url) {
        Matcher matcher = PK_SUFFIX.matcher(url);
        return matcher.find() ? matcher.group(1) : null;
    }

    public static String getJson(String url, String tag) throws Exception {
        String pk = getPk(url);
        url = stripPk(url);
        try (Response res = OkHttp.newCall(url, tag).execute()) {
            HttpUrl httpUrl = res.request().url();
            int size = HttpUrl.parse(url).querySize();
            if (httpUrl.querySize() == size) url = httpUrl.toString();
            String data = res.body().string();
            return verify(url, data, pk);
        }
    }

    private static String verify(String url, String data, String pk) throws Exception {
        if (data.isEmpty()) throw new Exception();
        if (Json.isObj(data)) return fix(url, data);
        return fix(url, decode(data, pk));
    }

    /**
     * 纯解密链：base64 -> cbc -> pk，不做 URL 路径 fix。
     * 供直播源订阅（m3u/txt）复用，避免把频道地址里的 ./ ../ 当成配置相对路径改写。
     */
    public static String decode(String data, String pk) throws Exception {
        if (data.isEmpty()) throw new Exception();
        if (data.contains("**")) data = base64(data);
        if (data.startsWith("2423")) data = cbc(data.replaceAll("\\s+", ""));
        if (pk != null) data = pkDecrypt(data, pk);
        return data;
    }

    private static String fix(String url, String data) {
        Matcher matcher = JS_URI.matcher(data);
        while (matcher.find()) data = replace(url, data, matcher.group());
        if (data.contains("../")) data = data.replace("../", UrlUtil.resolve(url, "../"));
        if (data.contains("./")) data = data.replace("./", UrlUtil.resolve(url, "./"));
        if (data.contains("__JS1__")) data = data.replace("__JS1__", "./");
        if (data.contains("__JS2__")) data = data.replace("__JS2__", "../");
        return data;
    }

    private static String replace(String url, String data, String ext) {
        String t = ext.replace("\"./", "\"" + UrlUtil.resolve(url, "./"));
        t = t.replace("\"../", "\"" + UrlUtil.resolve(url, "../"));
        t = t.replace("./", "__JS1__").replace("../", "__JS2__");
        return data.replace(ext, t);
    }

    private static String cbc(String data) throws Exception {
        String decode = new String(Util.hex2byte(data)).toLowerCase();
        String key = padEnd(decode.substring(decode.indexOf("$#") + 2, decode.indexOf("#$")));
        String iv = padEnd(decode.substring(decode.length() - 13));
        SecretKeySpec keySpec = new SecretKeySpec(key.getBytes(), "AES");
        IvParameterSpec ivSpec = new IvParameterSpec(iv.getBytes());
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.DECRYPT_MODE, keySpec, ivSpec);
        data = data.substring(data.indexOf("2324") + 4, data.length() - 26);
        byte[] decryptData = cipher.doFinal(Util.hex2byte(data));
        return new String(decryptData, StandardCharsets.UTF_8);
    }

    private static String base64(String data) {
        String extract = extract(data);
        if (extract.isEmpty()) return data;
        return new String(Base64.decode(extract, Base64.DEFAULT));
    }

    private static String extract(String data) {
        Matcher matcher = Pattern.compile("[A-Za-z0-9]{8}\\*\\*").matcher(data);
        return matcher.find() ? data.substring(data.indexOf(matcher.group()) + 10) : "";
    }

    private static String padEnd(String key) {
        return key + "0000000000000000".substring(key.length());
    }

    private static String pkDecrypt(String data, String pk) throws Exception {
        byte[] raw = Base64.decode(data.trim(), Base64.DEFAULT);
        if (raw.length < PK_MAGIC.length + 16 || !Arrays.equals(Arrays.copyOfRange(raw, 0, PK_MAGIC.length), PK_MAGIC))
            throw new IllegalArgumentException("pk: bad magic or truncated");
        byte[] iv = Arrays.copyOfRange(raw, PK_MAGIC.length, PK_MAGIC.length + 16);
        byte[] body = Arrays.copyOfRange(raw, PK_MAGIC.length + 16, raw.length);
        byte[] key = pkDerive(pk);
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        return new String(cipher.doFinal(body), StandardCharsets.UTF_8);
    }

    private static byte[] pkDerive(String pk) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        return md.digest((PK_SALT + ":" + pk).getBytes(StandardCharsets.UTF_8));
    }
}
