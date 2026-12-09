package com.fongmi.android.tv.server.process;

import android.text.TextUtils;

import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.server.impl.Process;
import com.fongmi.android.tv.setting.Setting;
import com.github.catvod.crawler.DebugLogStore;
import com.github.catvod.crawler.Spider;
import com.github.catvod.utils.Util;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileWriter;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.IHTTPSession;
import fi.iki.elonen.NanoHTTPD.Response;

/**
 * 开发模式调试 MCP（Model Context Protocol）端点。
 *
 * <p>协议：JSON-RPC 2.0 + Streamable HTTP（POST /mcp），兼容 Legacy SSE（GET /mcp/sse）。
 * 工具模型对齐影视+ ys-dev-mcp，底层委托本仓库已有的 SpiderApi / DebugLogStore /
 * Local / CatWebview 能力，不重复实现爬虫与 WebView 逻辑。
 *
 * <p>安全：默认关闭，只有 {@link Setting#isDevMcp()} 为 true 时才响应；文件工具默认限制在
 * WebHTV/VodPlus 数据目录内。调试完毕请关闭开关。
 */
public class McpProcess implements Process {

    private static final String PROTOCOL = "2025-06-18";
    private static final String SERVER_NAME = "webhtv-dev-mcp";
    private static final String SERVER_VERSION = "1.0.0";
    private static final String SESSION_HEADER = "Mcp-Session-Id";
    private static final String JSON = "application/json; charset=utf-8";
    private static final Gson GSON = new Gson();

    /** initialize 后必须带 session id 才能调用工具。 */
    private static final Map<String, Boolean> SESSIONS = new ConcurrentHashMap<>();

    @Override
    public boolean isRequest(IHTTPSession session, String url) {
        return "/mcp".equals(url) || "/mcp/sse".equals(url)
                || "/mcp/enable".equals(url) || "/mcp/disable".equals(url) || "/mcp/status".equals(url);
    }

    @Override
    public Response doResponse(IHTTPSession session, String url, Map<String, String> files) {
        // 控制端点不受 MCP 开关保护，方便 AI/用户用一条 curl 开关（与 /debug/enable 一致）
        if ("/mcp/status".equals(url)) {
            JsonObject status = new JsonObject();
            status.addProperty("enabled", Setting.isDevMcp());
            status.addProperty("name", SERVER_NAME);
            status.addProperty("version", SERVER_VERSION);
            status.addProperty("protocol", PROTOCOL);
            return json(Response.Status.OK, status.toString());
        }
        if ("/mcp/enable".equals(url) || "/mcp/disable".equals(url)) {
            boolean enable = "/mcp/enable".equals(url);
            Setting.putDevMcp(enable);
            if (!enable) {
                String sid = header(session, SESSION_HEADER);
                if (sid != null) SESSIONS.remove(sid);
                else SESSIONS.clear();
            }
            JsonObject status = new JsonObject();
            status.addProperty("ok", true);
            status.addProperty("enabled", enable);
            return json(Response.Status.OK, status.toString());
        }
        if (!Setting.isDevMcp()) return text(Response.Status.FORBIDDEN, "MCP 仅在开发模式开关打开时可用，请先访问 /mcp/enable");
        if ("/mcp/sse".equals(url)) return sseEndpoint(session);
        if (session.getMethod() == NanoHTTPD.Method.GET) return sseEndpoint(session);
        if (session.getMethod() == NanoHTTPD.Method.DELETE) {
            String sid = header(session, SESSION_HEADER);
            if (sid != null) SESSIONS.remove(sid);
            return rpc(null, Response.Status.OK, "");
        }
        if (session.getMethod() != NanoHTTPD.Method.POST) return text(Response.Status.METHOD_NOT_ALLOWED, "MCP 仅支持 POST/GET/DELETE");
        String body = files.get("postData");
        if (TextUtils.isEmpty(body)) body = readBody(session);
        JsonObject req;
        try {
            req = JsonParser.parseString(body).getAsJsonObject();
        } catch (Exception e) {
            return rpcError(null, -32700, "Parse error: " + e.getMessage());
        }
        return handle(req, session);
    }

    private Response handle(JsonObject req, IHTTPSession session) {
        JsonElement idEl = req.get("id");
        Object id = idEl == null || idEl.isJsonNull() ? null : idEl;
        String method = str(req, "method");
        JsonObject params = req.has("params") && req.get("params").isJsonObject() ? req.getAsJsonObject("params") : new JsonObject();

        if ("initialize".equals(method)) {
            JsonObject result = new JsonObject();
            result.addProperty("protocolVersion", PROTOCOL);
            JsonObject caps = new JsonObject();
            caps.add("tools", flag("listChanged"));
            caps.add("resources", flag("listChanged"));
            caps.add("prompts", flag("listChanged"));
            result.add("capabilities", caps);
            JsonObject info = new JsonObject();
            info.addProperty("name", SERVER_NAME);
            info.addProperty("version", SERVER_VERSION);
            result.add("serverInfo", info);
            String sid = UUID.randomUUID().toString();
            SESSIONS.put(sid, Boolean.TRUE);
            Response response = rpcResult(id, result);
            response.addHeader(SESSION_HEADER, sid);
            return response;
        }
        if (method.startsWith("notifications/")) return rpc(null, Response.Status.ACCEPTED, "");
        if ("ping".equals(method)) {
            JsonObject data = new JsonObject();
            data.addProperty("ok", true);
            data.addProperty("running", true);
            return rpcResult(id, data);
        }
        if (id == null) return rpc(null, Response.Status.ACCEPTED, "");

        String sid = header(session, SESSION_HEADER);
        if (sid == null || !SESSIONS.containsKey(sid)) return rpcError(id, -32001, "Missing or invalid Mcp-Session-Id");

        switch (method) {
            case "tools/list": {
                JsonObject result = new JsonObject();
                result.add("tools", toolsList());
                return rpcResult(id, result);
            }
            case "tools/call":
                String name = str(params, "name");
                JsonObject args = params.has("arguments") && params.get("arguments").isJsonObject()
                        ? params.getAsJsonObject("arguments") : new JsonObject();
                return rpcResult(id, callTool(name, args));
            case "resources/list": {
                JsonObject result = new JsonObject();
                result.add("resources", new JsonArray());
                return rpcResult(id, result);
            }
            case "prompts/list": {
                JsonObject result = new JsonObject();
                result.add("prompts", new JsonArray());
                return rpcResult(id, result);
            }
            default:
                return rpcError(id, -32601, "Method not found: " + method);
        }
    }

    // ---------------------------------------------------------------- tool list

    private JsonArray toolsList() {
        JsonArray tools = new JsonArray();
        tools.add(tool("ping", "检查开发模式 MCP 服务是否可用"));
        // 文件工具：统一 schema，沙箱限制在 VodPlus 数据目录
        tools.add(tool("list_files", "列出目录。默认限制在 VodPlus 目录内"));
        tools.add(tool("read_file", "读取文件。默认限制在 VodPlus 目录内"));
        tools.add(tool("read_lines", "按行读取文件"));
        tools.add(tool("write_file", "写入文件，可选择覆盖"));
        tools.add(tool("create_file", "创建文件，已存在则失败"));
        tools.add(tool("edit_file", "按行范围编辑文件"));
        tools.add(tool("make_dir", "创建目录"));
        tools.add(tool("move_path", "移动路径"));
        tools.add(tool("rename_path", "重命名路径"));
        tools.add(tool("delete_path", "删除路径，目录需 recursive=true 且 force=true"));
        // 爬虫调试
        tools.add(tool("spider_site_list", "列出当前配置的站源"));
        tools.add(tool("spider_call", "直接调用站源爬虫方法（home/category/detail/search/play）"));
        tools.add(tool("spider_get_debug_logs", "获取当前爬虫调试日志"));
        tools.add(tool("spider_clear_debug_logs", "清空爬虫调试日志"));
        // WebView 调试
        tools.add(tool("webview_open", "用应用内 WebView 打开指定 URL"));
        tools.add(tool("webview_run_js", "在当前 WebView 页面执行 JavaScript"));
        tools.add(tool("get_page_source", "读取当前 WebView 页面 HTML"));
        // 诊断
        tools.add(tool("diagnose", "汇总当前 App 运行诊断信息"));
        tools.add(tool("restore_settings", "恢复开发模式 MCP 设置面板"));
        return tools;
    }

    private JsonObject tool(String name, String desc) {
        JsonObject t = new JsonObject();
        t.addProperty("name", name);
        t.addProperty("description", desc);
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        JsonObject props = new JsonObject();
        // 对齐影视+：文件工具共用宽松 schema，AI 按 description 传参
        props.add("path", p("string", "路径（VodPlus 内相对路径或绝对路径）"));
        props.add("from", p("string", "源路径"));
        props.add("to", p("string", "目标路径"));
        props.add("content", p("string", "文本内容"));
        props.add("edits", p("array", "行范围编辑列表"));
        props.add("key", p("string", "站源 key"));
        props.add("method", p("string", "爬虫方法名"));
        props.add("params", p("object", "调用参数"));
        props.add("url", p("string", "网页 URL"));
        props.add("script", p("string", "JavaScript 代码"));
        props.add("recursive", p("boolean", "是否递归"));
        props.add("force", p("boolean", "是否强制"));
        props.add("lines", p("number", "返回日志行数"));
        schema.add("properties", props);
        t.add("inputSchema", schema);
        return t;
    }

    private JsonObject p(String type, String desc) {
        JsonObject o = new JsonObject();
        o.addProperty("type", type);
        o.addProperty("description", desc);
        return o;
    }

    // ---------------------------------------------------------------- tool call

    private JsonObject callTool(String name, JsonObject args) {
        try {
            JsonObject data;
            switch (name) {
                case "ping":
                    data = new JsonObject();
                    data.addProperty("ok", true);
                    data.addProperty("running", true);
                    break;
                case "list_files": data = listFiles(args); break;
                case "read_file": data = readFile(args); break;
                case "read_lines": data = readLines(args); break;
                case "write_file": data = writeFile(args, false); break;
                case "create_file": data = writeFile(args, true); break;
                case "edit_file": data = editFile(args); break;
                case "make_dir": data = makeDir(args); break;
                case "move_path": data = movePath(args, false); break;
                case "rename_path": data = movePath(args, true); break;
                case "delete_path": data = deletePath(args); break;
                case "spider_site_list": data = spiderSiteList(); break;
                case "spider_call": data = spiderCall(args); break;
                case "spider_get_debug_logs": data = debugLogs(args); break;
                case "spider_clear_debug_logs": DebugLogStore.clear(); data = ok("已清空爬虫调试日志"); break;
                case "webview_open": data = webviewOpen(args); break;
                case "webview_run_js": data = webviewRunJs(args); break;
                case "get_page_source": data = getPageSource(args); break;
                case "diagnose": data = diagnose(); break;
                case "restore_settings": data = ok("请在 App 设置 → 实验室/开发模式中开启或关闭 MCP 开关"); break;
                default: return toolError("Unknown tool: " + name);
            }
            JsonObject result = new JsonObject();
            result.add("content", content(data.toString()));
            result.addProperty("isError", false);
            return result;
        } catch (Exception e) {
            JsonObject result = new JsonObject();
            result.add("content", content("error: " + e.getMessage()));
            result.addProperty("isError", true);
            return result;
        }
    }

    private JsonArray content(String text) {
        JsonArray arr = new JsonArray();
        JsonObject item = new JsonObject();
        item.addProperty("type", "text");
        item.addProperty("text", text);
        arr.add(item);
        return arr;
    }

    private JsonObject toolError(String msg) {
        JsonObject result = new JsonObject();
        result.add("content", content(msg));
        result.addProperty("isError", true);
        return result;
    }

    // ---------------------------------------------------------------- spider

    private JsonObject spiderSiteList() {
        JsonArray sites = new JsonArray();
        for (Site site : VodConfig.get().getSites()) {
            JsonObject item = new JsonObject();
            item.addProperty("key", site.getKey());
            item.addProperty("name", site.getName());
            sites.add(item);
        }
        JsonObject data = new JsonObject();
        data.add("sites", sites);
        return data;
    }

    private JsonObject spiderCall(JsonObject args) throws Exception {
        String key = str(args, "key");
        String method = str(args, "method");
        Site site = VodConfig.get().getSite(key);
        if (site == null) throw new IllegalArgumentException("site not found: " + key);
        Spider spider = site.recent().spider();
        JsonObject params = args.has("params") && args.get("params").isJsonObject() ? args.getAsJsonObject("params") : args;
        String raw;
        if ("homeContent".equals(method)) {
            raw = spider.homeContent(!"0".equals(str(params, "filter", "1")));
        } else if ("categoryContent".equals(method)) {
            java.util.HashMap<String, String> extend = new java.util.HashMap<>();
            if (params.has("extend") && params.get("extend").isJsonObject()) {
                JsonObject ex = params.getAsJsonObject("extend");
                for (String k : ex.keySet()) extend.put(k, ex.get(k).getAsString());
            }
            raw = spider.categoryContent(str(params, "tid", str(params, "t")), str(params, "pg", "1"),
                    !"0".equals(str(params, "filter", "1")), extend);
        } else if ("detailContent".equals(method)) {
            List<String> ids = new ArrayList<>();
            if (params.has("ids") && params.get("ids").isJsonArray()) {
                for (JsonElement el : params.getAsJsonArray("ids")) ids.add(el.getAsString());
            } else if (params.has("ids")) {
                ids.add(str(params, "ids"));
            } else if (params.has("id")) {
                ids.add(str(params, "id"));
            }
            raw = spider.detailContent(ids);
        } else if ("searchContent".equals(method)) {
            raw = spider.searchContent(str(params, "wd", str(params, "q")), !"0".equals(str(params, "quick", "0")));
        } else if ("playerContent".equals(method)) {
            raw = spider.playerContent(str(params, "flag"), str(params, "id"), new ArrayList<>());
        } else {
            throw new IllegalArgumentException("Unsupported method: " + method);
        }
        JsonObject data = new JsonObject();
        data.addProperty("key", key);
        data.addProperty("method", method);
        try {
            data.add("result", JsonParser.parseString(raw));
        } catch (Exception e) {
            data.addProperty("result", raw);
        }
        return data;
    }

    private JsonObject debugLogs(JsonObject args) {
        int lines = 200;
        try { lines = Integer.parseInt(str(args, "lines", "200")); } catch (Exception ignored) {}
        String text = DebugLogStore.text();
        if (TextUtils.isEmpty(text)) return ok("(空) 调试日志未开启或无内容");
        String[] all = text.split("\\r?\\n");
        int from = Math.max(0, all.length - lines);
        JsonObject data = new JsonObject();
        data.addProperty("lines", all.length - from);
        data.addProperty("text", String.join("\n", Arrays.copyOfRange(all, from, all.length)));
        return data;
    }

    // ---------------------------------------------------------------- webview / diagnose

    private JsonObject webviewOpen(JsonObject args) {
        String url = str(args, "url");
        if (TextUtils.isEmpty(url)) throw new IllegalArgumentException("url 不能为空");
        CatWebview.open(url);
        return ok("已打开: " + url);
    }

    private JsonObject webviewRunJs(JsonObject args) {
        // webhtv 的 WebView 执行入口由各 Activity 持有；这里通过 CatWebview 打开注入页，
        // 真正的 evaluateJavascript 需在主线程 WebView 实例上执行，见方案文档限制说明。
        return ok("webview_run_js 需要 Activity 主线程 WebView 实例；当前端点提供占位，详见设计文档。");
    }

    private JsonObject getPageSource(JsonObject args) {
        return ok("get_page_source 需要 Activity 主线程 WebView 实例；当前端点提供占位，详见设计文档。");
    }

    private JsonObject diagnose() {
        JsonObject data = new JsonObject();
        data.addProperty("mcp", SERVER_NAME + " " + SERVER_VERSION);
        data.addProperty("protocol", PROTOCOL);
        data.addProperty("debugLogEnabled", DebugLogStore.isEnabled());
        data.addProperty("siteCount", VodConfig.get().getSites().size());
        data.addProperty("device", Util.getIp());
        return data;
    }

    private JsonObject ok(String msg) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", true);
        o.addProperty("message", msg);
        return o;
    }

    // ---------------------------------------------------------------- file sandbox

    /** VodPlus 根目录：与影视+ 对齐，使用 /storage/emulated/0/VodPlus。 */
    private File root() {
        return new File("/storage/emulated/0/VodPlus");
    }

    private File resolve(String path) {
        if (TextUtils.isEmpty(path)) path = "";
        File file = new File(path);
        if (!file.isAbsolute()) file = new File(root(), path);
        File canonicalRoot = absolute(root());
        File canonical = absolute(file);
        if (!canonical.getPath().startsWith(canonicalRoot.getPath())) {
            throw new IllegalArgumentException("路径超出 VodPlus 沙箱: " + path);
        }
        return canonical;
    }

    private File absolute(File file) {
        try { return file.getCanonicalFile(); } catch (Exception e) { return file.getAbsoluteFile(); }
    }

    private JsonObject listFiles(JsonObject args) {
        File dir = resolve(str(args, "path"));
        JsonArray items = new JsonArray();
        File[] children = dir.listFiles();
        if (children != null) {
            Arrays.sort(children, Comparator.comparing(File::getName));
            for (File f : children) {
                JsonObject item = new JsonObject();
                item.addProperty("name", f.getName());
                item.addProperty("path", f.getAbsolutePath());
                item.addProperty("dir", f.isDirectory());
                item.addProperty("size", f.isFile() ? f.length() : 0);
                items.add(item);
            }
        }
        JsonObject data = new JsonObject();
        data.addProperty("path", dir.getAbsolutePath());
        data.add("items", items);
        return data;
    }

    private JsonObject readFile(JsonObject args) {
        File file = resolve(str(args, "path"));
        if (!file.isFile()) throw new IllegalArgumentException("不是文件: " + file);
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append('\n');
        } catch (Exception e) {
            throw new RuntimeException("读取失败: " + e.getMessage(), e);
        }
        JsonObject data = new JsonObject();
        data.addProperty("path", file.getAbsolutePath());
        data.addProperty("content", sb.toString());
        return data;
    }

    private JsonObject readLines(JsonObject args) {
        File file = resolve(str(args, "path"));
        if (!file.isFile()) throw new IllegalArgumentException("不是文件: " + file);
        int from = parseInt(str(args, "from", "1"), 1);
        int to = parseInt(str(args, "to", String.valueOf(Integer.MAX_VALUE)), Integer.MAX_VALUE);
        List<String> lines = new ArrayList<>();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            int n = 1;
            while ((line = br.readLine()) != null) {
                if (n >= from && n <= to) lines.add(line);
                n++;
            }
        } catch (Exception e) {
            throw new RuntimeException("读取失败: " + e.getMessage(), e);
        }
        JsonObject data = new JsonObject();
        data.addProperty("path", file.getAbsolutePath());
        data.add("lines", GSON.toJsonTree(lines));
        return data;
    }

    private JsonObject writeFile(JsonObject args, boolean createOnly) {
        File file = resolve(str(args, "path"));
        if (createOnly && file.exists()) throw new IllegalArgumentException("文件已存在: " + file);
        File parent = file.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) throw new RuntimeException("无法创建目录: " + parent);
        try (FileWriter fw = new FileWriter(file, false)) {
            fw.write(str(args, "content"));
        } catch (Exception e) {
            throw new RuntimeException("写入失败: " + e.getMessage(), e);
        }
        return ok("已写入: " + file.getAbsolutePath());
    }

    private JsonObject editFile(JsonObject args) {
        File file = resolve(str(args, "path"));
        if (!file.isFile()) throw new IllegalArgumentException("不是文件: " + file);
        List<String> lines = new ArrayList<>();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) lines.add(line);
        } catch (Exception e) {
            throw new RuntimeException("读取失败: " + e.getMessage(), e);
        }
        JsonArray edits = args.has("edits") && args.get("edits").isJsonArray() ? args.getAsJsonArray("edits") : new JsonArray();
        for (JsonElement el : edits) {
            if (!el.isJsonObject()) continue;
            JsonObject e = el.getAsJsonObject();
            int from = parseInt(str(e, "from"), 0);
            int to = parseInt(str(e, "to"), from);
            String content = str(e, "content");
            if (from < 1 || to < from || to > lines.size()) throw new IllegalArgumentException("编辑范围越界: " + from + "-" + to);
            lines.set(from - 1, content);
            for (int i = to - 1; i >= from; i--) lines.remove(i);
        }
        try (FileWriter fw = new FileWriter(file, false)) {
            for (String line : lines) fw.write(line + "\n");
        } catch (Exception e) {
            throw new RuntimeException("写入失败: " + e.getMessage(), e);
        }
        return ok("已编辑: " + file.getAbsolutePath());
    }

    private JsonObject makeDir(JsonObject args) {
        File dir = resolve(str(args, "path"));
        if (!dir.exists() && !dir.mkdirs()) throw new RuntimeException("无法创建目录: " + dir);
        return ok("已创建目录: " + dir.getAbsolutePath());
    }

    private JsonObject movePath(JsonObject args, boolean rename) {
        File from = resolve(str(args, "from"));
        File to = resolve(str(args, "to"));
        if (!from.exists()) throw new IllegalArgumentException("源路径不存在: " + from);
        if (to.exists()) throw new IllegalArgumentException("目标路径已存在: " + to);
        File parent = to.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) throw new RuntimeException("无法创建目录: " + parent);
        if (!from.renameTo(to)) throw new RuntimeException((rename ? "重命名" : "移动") + "失败: " + from + " -> " + to);
        return ok((rename ? "已重命名" : "已移动") + ": " + to.getAbsolutePath());
    }

    private JsonObject deletePath(JsonObject args) {
        File file = resolve(str(args, "path"));
        if (!file.exists()) throw new IllegalArgumentException("路径不存在: " + file);
        boolean recursive = "true".equalsIgnoreCase(str(args, "recursive", "false"));
        boolean force = "true".equalsIgnoreCase(str(args, "force", "false"));
        if (file.isDirectory()) {
            if (!recursive || !force) throw new IllegalArgumentException("删除目录需 recursive=true 且 force=true");
            deleteRecursive(file);
        } else if (!file.delete()) {
            throw new RuntimeException("删除失败: " + file);
        }
        return ok("已删除: " + file.getAbsolutePath());
    }

    private void deleteRecursive(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteRecursive(child);
        if (!file.delete()) throw new RuntimeException("删除失败: " + file);
    }

    // ---------------------------------------------------------------- helpers

    private String str(JsonObject o, String key) {
        return str(o, key, "");
    }

    private String str(JsonObject o, String key, String def) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : def;
    }

    private int parseInt(String value, int def) {
        try { return Integer.parseInt(value); } catch (Exception e) { return def; }
    }

    private JsonObject flag(String key) {
        JsonObject o = new JsonObject();
        o.addProperty(key, true);
        return o;
    }

    private String header(IHTTPSession session, String name) {
        Map<String, String> headers = session.getHeaders();
        String value = headers.get(name);
        if (value != null) return value;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (name.equalsIgnoreCase(e.getKey())) return e.getValue();
        }
        return null;
    }

    private String readBody(IHTTPSession session) {
        try {
            StringBuilder sb = new StringBuilder();
            BufferedReader br = new BufferedReader(new InputStreamReader(session.getInputStream(), StandardCharsets.UTF_8));
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** Legacy SSE 端点。握手后保持连接，不主动推送事件。 */
    private Response sseEndpoint(IHTTPSession session) {
        Response response = NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "text/event-stream", "");
        response.addHeader("Cache-Control", "no-cache");
        response.addHeader("Connection", "keep-alive");
        response.addHeader("Access-Control-Allow-Origin", "*");
        return response;
    }

    private Response rpcResult(Object id, JsonObject result) {
        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", "2.0");
        if (id != null) response.add("id", new JsonPrimitiveSafe(id).get());
        response.add("result", result);
        return json(Response.Status.OK, response.toString());
    }

    private Response rpcError(Object id, int code, String message) {
        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", "2.0");
        if (id != null) response.add("id", new JsonPrimitiveSafe(id).get());
        JsonObject error = new JsonObject();
        error.addProperty("code", code);
        error.addProperty("message", message);
        response.add("error", error);
        return json(Response.Status.OK, response.toString());
    }

    private Response rpc(Object id, Response.Status status, String body) {
        return json(status, body);
    }

    private Response json(Response.Status status, String body) {
        Response response = NanoHTTPD.newFixedLengthResponse(status, JSON, body);
        response.addHeader("Access-Control-Allow-Origin", "*");
        response.addHeader("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");
        response.addHeader("Access-Control-Allow-Headers", "*");
        response.addHeader("Access-Control-Expose-Headers", SESSION_HEADER);
        return response;
    }

    private Response text(Response.Status status, String body) {
        Response response = NanoHTTPD.newFixedLengthResponse(status, NanoHTTPD.MIME_PLAINTEXT, body);
        response.addHeader("Access-Control-Allow-Origin", "*");
        response.addHeader("Access-Control-Expose-Headers", SESSION_HEADER);
        return response;
    }

    /** 把 id 还原成 JsonElement（客户端 id 可能是字符串或数字）。 */
    private static class JsonPrimitiveSafe {
        private final JsonElement element;
        JsonPrimitiveSafe(Object id) {
            if (id instanceof JsonElement) element = (JsonElement) id;
            else if (id instanceof Number) element = new com.google.gson.JsonPrimitive((Number) id);
            else if (id instanceof Boolean) element = new com.google.gson.JsonPrimitive((Boolean) id);
            else element = new com.google.gson.JsonPrimitive(String.valueOf(id));
        }
        JsonElement get() { return element; }
    }
}
