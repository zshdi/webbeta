package com.fongmi.quickjs.crawler;

import android.content.Context;

import com.fongmi.quickjs.method.Console;
import com.fongmi.quickjs.method.Global;
import com.fongmi.quickjs.method.Local;
import com.fongmi.quickjs.utils.Async;
import com.fongmi.quickjs.utils.JSUtil;
import com.fongmi.quickjs.utils.Module;
import com.fongmi.quickjs.utils.ProxyResponse;
import com.github.catvod.utils.Asset;
import com.github.catvod.utils.Json;
import com.github.catvod.utils.UriUtil;
import com.github.catvod.utils.Util;
import com.fongmi.quickjs.JSArray;
import com.fongmi.quickjs.JSObject;
import com.fongmi.quickjs.QuickJSContext;

import java.io.ByteArrayInputStream;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import dalvik.system.DexClassLoader;

public class Spider extends com.github.catvod.crawler.Spider {

    private final ExecutorService executor;
    private final DexClassLoader dex;
    private final String api;

    private QuickJSContext ctx;
    private JSObject jsObject;
    private Global global;
    private boolean cat;
    private boolean classSpider;

    public Spider(String api, DexClassLoader dex) {
        this.executor = Executors.newSingleThreadExecutor();
        this.api = api;
        this.dex = dex;
    }

    private <T> Future<T> submit(Callable<T> callable) {
        return executor.submit(callable);
    }

    private Object call(String func, Object... args) throws Exception {
        return submit(() -> Async.run(jsObject, func, args)).get().get();
    }

    @Override
    public void init(Context context, String extend) throws Exception {
        initializeJS();
        call("init", submit(() -> getExt(extend)).get());
    }

    @Override
    public String homeContent(boolean filter) throws Exception {
        return (String) call("home", filter);
    }

    @Override
    public String homeVideoContent() throws Exception {
        return (String) call("homeVod");
    }

    @Override
    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) throws Exception {
        JSObject obj = submit(() -> JSUtil.toObject(ctx, extend)).get();
        return (String) call("category", tid, pg, filter, obj);
    }

    @Override
    public String detailContent(List<String> ids) throws Exception {
        return (String) call("detail", ids.get(0));
    }

    @Override
    public String searchContent(String key, boolean quick) throws Exception {
        return (String) call("search", key, quick);
    }

    @Override
    public String searchContent(String key, boolean quick, String pg) throws Exception {
        return (String) call("search", key, quick, pg);
    }

    @Override
    public String playerContent(String flag, String id, List<String> vipFlags) throws Exception {
        JSArray array = submit(() -> JSUtil.toArray(ctx, vipFlags)).get();
        return (String) call("play", flag, id, array);
    }

    @Override
    public String liveContent(String url) throws Exception {
        return (String) call("live", url);
    }

    @Override
    public boolean manualVideoCheck() throws Exception {
        return (Boolean) call("sniffer");
    }

    @Override
    public boolean isVideoFormat(String url) throws Exception {
        return (Boolean) call("isVideo", url);
    }

    @Override
    public Object[] proxy(Map<String, String> params) throws Exception {
        return "catvod".equals(params.get("from")) ? proxy2(params) : proxy1(params);
    }

    @Override
    public String action(String action) throws Exception {
        return (String) call("action", action);
    }

    @Override
    public void destroy() {
        if (jsObject != null) {
            // init 早期失败时 jsObject 为空，跳过 destroy 以免 Async 的 NPE 噪声盖住真正的初始化错误
            try {
                call("destroy");
            } catch (Throwable e) {
                e.printStackTrace();
            }
        }
        try {
            releaseJS();
        } catch (Throwable e) {
            e.printStackTrace();
        } finally {
            executor.shutdownNow();
        }
    }

    private void releaseJS() throws Exception {
        submit(() -> {
            if (global != null) global.destroy();
            if (jsObject != null) jsObject.release();
            if (ctx != null) ctx.destroy();
            return null;
        }).get();
    }

    private void initializeJS() throws Exception {
        submit(() -> {
            createCtx();
            createFun();
            createObj();
            return null;
        }).get();
    }

    private void createCtx() {
        ctx = QuickJSContext.create();
        ctx.setConsole(new Console());
        ctx.evaluate(Asset.read("js/lib/http.js"));
        ctx.getGlobalObject().setProperty("local", Local.class);
        // v2 compatibility: new-style scripts do `import {Spider} from "catvod"`.
        // Resolve that bare specifier to the bundled SDK; everything else keeps the
        // existing relative resolution so legacy modules are unaffected.
        ctx.getGlobalObject().setProperty("__catvodSiteKey", siteKey == null ? "" : siteKey);
        ctx.setModuleLoader(new QuickJSContext.BytecodeModuleLoader() {
            @Override
            public String moduleNormalizeName(String baseModuleName, String moduleName) {
                if ("catvod".equals(moduleName)) return "assets://js/lib/catvod.js";
                String resolved = UriUtil.resolve(baseModuleName, moduleName);
                // v2 scripts import bundled libs from assets://js/vendor/, but this
                // build keeps them under js/lib/. Map vendor -> lib so both new-style
                // and legacy paths resolve to the same files without duplication.
                if (resolved.startsWith("assets://js/vendor/")) return "assets://js/lib/" + resolved.substring("assets://js/vendor/".length());
                return resolved;
            }

            @Override
            public byte[] getModuleBytecode(String moduleName) {
                return ctx.compileModule(Module.get().fetch(moduleName), moduleName);
            }
        });
    }

    private void createFun() {
        try {
            global = Global.create(ctx, executor);
            Class<?> clz = dex.loadClass("com.github.catvod.js.Function");
            clz.getDeclaredConstructor(QuickJSContext.class).newInstance(ctx);
        } catch (Throwable ignored) {
        }
    }

    private void createObj() {
        String spider = "__JS_SPIDER__";
        String global = "globalThis." + spider;
        String content = Module.get().fetch(api);
        cat = content.contains("__jsEvalReturn");
        ctx.evaluateModule(content.replace(spider, global), api);
        ctx.evaluateModule(String.format(Asset.read("js/lib/spider.js"), api));
        jsObject = (JSObject) ctx.getProperty(ctx.getGlobalObject(), spider);
        // New-style class spiders expect the raw extend string in init(); unlike
        // legacy cat spiders their config must not be pre-parsed into a JSObject.
        Object marker = ctx.getProperty(ctx.getGlobalObject(), "__catvodClassSpider");
        classSpider = marker != null && "true".equalsIgnoreCase(String.valueOf(marker));
    }

    private Object getExt(String ext) {
        if (classSpider) return ext;
        if (!cat) return Json.isObj(ext) ? ctx.parse(ext) : ext;
        JSObject obj = ctx.createNewJSObject();
        obj.setProperty("stype", 3);
        obj.setProperty("skey", siteKey);
        if (!Json.isObj(ext)) obj.setProperty("ext", ext);
        else obj.setProperty("ext", (JSObject) ctx.parse(ext));
        return obj;
    }

    private Object[] proxy1(Map<String, String> params) throws Exception {
        JSObject obj = submit(() -> JSUtil.toObject(ctx, params)).get();
        JSArray proxy = (JSArray) call("proxy", obj);
        // 直取元素，消除 stringify：图片字节原本被序列化成巨型 JSON 字符串再回解析（瓶颈2）。
        // native 层对 JS Uint8Array 直接导出 byte[]，一次跨界即得原始字节，无字符串往返。
        int len = proxy.length();
        Object code = len > 0 ? proxy.get(0) : null;
        Object mime = len > 1 ? proxy.get(1) : null;
        Object body = len > 2 ? proxy.get(2) : null;
        Object headersObj = len > 3 ? proxy.get(3) : null;
        Object flag = len > 4 ? proxy.get(4) : null;
        boolean base64 = toInt(flag) == 1;
        Map<String, String> headers = toHeaders(headersObj);
        Object[] result = new Object[4];
        result[0] = toInt(code);
        result[1] = mime == null ? "" : mime.toString();
        result[2] = getStream(body, base64);
        result[3] = headers;
        return result;
    }

    private int toInt(Object o) {
        return o instanceof Number number ? number.intValue() : 0;
    }

    private Map<String, String> toHeaders(Object o) {
        if (o == null) return null;
        if (o instanceof JSObject jsObject) return Json.toMap(jsObject.stringify());
        return Json.toMap(o.toString());
    }

    private Object[] proxy2(Map<String, String> params) throws Exception {
        return ProxyResponse.fromJson(callProxy2(params));
    }

    protected String callProxy2(Map<String, String> params) throws Exception {
        String url = params.get("url");
        String header = params.get("header");
        JSArray array = submit(() -> JSUtil.toArray(ctx, Arrays.asList(url.split("/")))).get();
        Object object = submit(() -> ctx.parse(header)).get();
        return (String) call("proxy", array, object);
    }

    private ByteArrayInputStream getStream(Object o, boolean base64) {
        android.util.Log.e("qiyou-proxy", "body type=" + (o == null ? "null" : o.getClass().getName())
                + " len=" + (o instanceof byte[] ? ((byte[]) o).length
                    : o instanceof int[] ? ((int[]) o).length
                    : o instanceof Object[] ? ((Object[]) o).length
                    : o instanceof CharSequence ? o.toString().length() : -1)
                + " preview=" + (o instanceof CharSequence ? o.toString().substring(0, Math.min(40, o.toString().length())) : "(non-string)"));
        if (o instanceof byte[] bytes) {
            return new ByteArrayInputStream(bytes);
        }
        byte[] bytes = proxyBytes(o);
        if (bytes != null) return new ByteArrayInputStream(bytes);
        String content = o.toString();
        if (base64 && content.contains("base64,")) content = content.split("base64,")[1];
        return new ByteArrayInputStream(base64 ? Util.decode(content) : content.getBytes());
    }

    // wrapper 对 JS Uint8Array 元素不一定导出 byte[]，可能给 int[] 或装箱的 Object[]/Integer[]。
    // 原壳 proxyBody 的 proxyBytes 正是处理这些数字数组；此处对齐，避免走 toString 把字节变垃圾文本。
    private byte[] proxyBytes(Object o) {
        if (o instanceof int[] ints) {
            byte[] bytes = new byte[ints.length];
            for (int i = 0; i < ints.length; i++) bytes[i] = (byte) ints[i];
            return bytes;
        }
        if (o instanceof Object[] arr) {
            byte[] bytes = new byte[arr.length];
            for (int i = 0; i < arr.length; i++) {
                Object v = arr[i];
                if (!(v instanceof Number n)) return null;
                bytes[i] = (byte) n.intValue();
            }
            return bytes;
        }
        return null;
    }
}
