package com.fongmi.quickjs.crawler;

import android.content.Context;

import com.fongmi.quickjs.method.Console;
import com.fongmi.quickjs.method.Global;
import com.fongmi.quickjs.method.Local;
import com.fongmi.quickjs.utils.Async;
import com.fongmi.quickjs.utils.JSUtil;
import com.fongmi.quickjs.utils.Module;
import com.fongmi.quickjs.utils.ProxyResponse;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.utils.Asset;
import com.github.catvod.utils.Json;
import com.github.catvod.utils.UriUtil;
import com.github.catvod.utils.Util;
import com.whl.quickjs.wrapper.JSArray;
import com.whl.quickjs.wrapper.JSObject;
import com.whl.quickjs.wrapper.QuickJSContext;

import org.json.JSONArray;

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
        // QuickJS 对象操作必须在 QuickJSContext.create 所在的 executor 线程执行，
        // 否则 whl wrapper 抛 "Must be call same thread"；一次性在该线程提取为纯 Java 数据再返回。
        return submit(() -> extractProxy(proxy)).get();
    }

    private Object[] extractProxy(JSArray proxy) throws Exception {
        // 直取元素，避免 stringify 把整张图片序列化成巨型 JSON 字符串再回解析（图片加载慢的第二个瓶颈）。
        // whl wrapper 对纯 ArrayBuffer 直接导出 byte[]；对 Uint8Array 取其 buffer 属性（同为 ArrayBuffer）。
        int len = proxy.length();
        Object code = len > 0 ? proxy.get(0) : null;
        Object mime = len > 1 ? proxy.get(1) : null;
        Object body = len > 2 ? proxy.get(2) : null;
        Object headersObj = len > 3 ? proxy.get(3) : null;
        Object flag = len > 4 ? proxy.get(4) : null;
        boolean base64 = flag instanceof Number n && n.intValue() == 1;
        byte[] bytes = proxyBytes(body, base64);
        SpiderDebug.log("qiyou-proxy", "proxy1 body=%s fastBytes=%d", body == null ? "null" : body.getClass().getName(), bytes == null ? -1 : bytes.length);
        if (bytes == null || bytes.length == 0) {
            // 兜底：直取未拿到有效字节（个别 wrapper 行为差异），回退 stringify 已验证路径。
            String json = proxy.stringify();
            JSONArray array = new JSONArray(json);
            return new Object[]{array.optInt(0), array.optString(1),
                    getStream(array.opt(2), array.length() > 4 && array.optInt(4) == 1),
                    array.length() > 3 ? Json.toMap(array.optString(3)) : null};
        }
        return new Object[]{code instanceof Number n ? n.intValue() : 0,
                mime == null ? "" : mime.toString(), new ByteArrayInputStream(bytes), toHeaders(headersObj)};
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

    /** 直取 body 字节：ArrayBuffer→byte[]，Uint8Array→其 buffer(ArrayBuffer)→byte[]，数字数组→逐字节。 */
    private byte[] proxyBytes(Object o, boolean base64) {
        if (o instanceof byte[] bytes) return bytes;
        if (o instanceof int[] ints) {
            byte[] bytes = new byte[ints.length];
            for (int i = 0; i < ints.length; i++) bytes[i] = (byte) ints[i];
            return bytes;
        }
        if (o instanceof JSObject jsObject) {
            try {
                Object buffer = jsObject.getProperty("buffer");
                if (buffer instanceof byte[] bytes && bytes.length > 0) return bytes;
            } catch (Throwable ignored) {
            }
        }
        if (o instanceof CharSequence) {
            String content = o.toString();
            if (base64 && content.contains("base64,")) content = content.split("base64,")[1];
            return base64 ? Util.decode(content) : content.getBytes();
        }
        return null;
    }

    private ByteArrayInputStream getStream(Object o, boolean base64) {
        byte[] bytes = proxyBytes(o, base64);
        if (bytes != null) return new ByteArrayInputStream(bytes);
        String content = o == null ? "" : o.toString();
        if (base64 && content.contains("base64,")) content = content.split("base64,")[1];
        return new ByteArrayInputStream(base64 ? Util.decode(content) : content.getBytes());
    }
}
