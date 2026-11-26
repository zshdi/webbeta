package com.github.catvod.crawler;

import android.content.Context;

import com.github.catvod.net.OkHttp;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

import okhttp3.Dns;
import okhttp3.OkHttpClient;

public abstract class Spider {

    public String siteKey;

    public static Dns safeDns() {
        return OkHttp.dns();
    }

    public static OkHttpClient client() {
        return OkHttp.client();
    }

    private static final int LOG_VALUE_LIMIT = 4000;

    /**
     * Wrap a spider API call so every invocation leaves one detail line in the debug log.
     *
     * <p>The app-level {@code LoadTrace} already records the {@code stage=*.ok items=N} skeleton;
     * this records what that skeleton cannot see: which concrete method ran, its full arguments and
     * return value, elapsed time and the exact failure. Values are written verbatim (only bounded in
     * length) — while 调试日志 is on, {@link SpiderDebug} uses its raw channel, which keeps URLs/ids/
     * headers readable. The call is still gated on 调试日志 via {@code acceptsTag}.</p>
     */
    protected <T> T callLogged(String tag, String method, String args, Callable<T> callable) throws Exception {
        long start = System.nanoTime();
        try {
            T result = callable.call();
            SpiderDebug.log(tag, "%s done site=%s args=%s result=%s cost=%dms", method, siteKey, bound(args), bound(result), (System.nanoTime() - start) / 1_000_000L);
            return result;
        } catch (Exception e) {
            SpiderDebug.log(tag, "%s failed site=%s args=%s error=%s:%s cost=%dms", method, siteKey, bound(args),
                    e.getClass().getSimpleName(), bound(e.getMessage() == null ? "" : e.getMessage()), (System.nanoTime() - start) / 1_000_000L);
            throw e;
        }
    }

    /**
     * Keep values readable but bound their size: a playerContent result can be a whole series of
     * URLs and would otherwise flush every other line out of the retained window. This is a length
     * cap, not redaction — the kept prefix is verbatim and the total length is reported.
     */
    private static String bound(Object value) {
        if (value == null) return "null";
        String text = value.toString();
        return text.length() <= LOG_VALUE_LIMIT ? text : text.substring(0, LOG_VALUE_LIMIT) + " ...[len=" + text.length() + "]";
    }

    /**
     * Same logging as {@link #callLogged} but rethrows without a checked exception, for overrides
     * (e.g. Chaquopy's Spider) whose bridge calls only ever raise runtime exceptions and whose
     * method signatures must stay unchanged.
     */
    protected <T> T callLoggedUnchecked(String tag, String method, String args, Callable<T> callable) {
        try {
            return callLogged(tag, method, args, callable);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public void init(Context context) throws Exception {
    }

    public void init(Context context, String extend) throws Exception {
        init(context);
    }

    public String homeContent(boolean filter) throws Exception {
        return "";
    }

    public String homeVideoContent() throws Exception {
        return "";
    }

    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) throws Exception {
        return "";
    }

    public String detailContent(List<String> ids) throws Exception {
        return "";
    }

    public String searchContent(String key, boolean quick) throws Exception {
        return "";
    }

    public String searchContent(String key, boolean quick, String pg) throws Exception {
        return "";
    }

    public String playerContent(String flag, String id, List<String> vipFlags) throws Exception {
        return "";
    }

    public String liveContent(String url) throws Exception {
        return "";
    }

    public boolean manualVideoCheck() throws Exception {
        return false;
    }

    public boolean isVideoFormat(String url) throws Exception {
        return false;
    }

    public Object[] proxy(Map<String, String> params) throws Exception {
        return null;
    }

    public String action(String action) throws Exception {
        return null;
    }

    public void destroy() {
    }
}
