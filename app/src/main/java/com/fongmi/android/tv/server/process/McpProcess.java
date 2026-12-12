package com.fongmi.android.tv.server.process;

import android.app.Activity;
import android.content.Context;
import android.os.Build;
import android.os.Looper;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.BuildConfig;
import com.fongmi.android.tv.api.config.LiveConfig;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.api.loader.BaseLoader;
import com.fongmi.android.tv.bean.Parse;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.lab.LabConfig;
import com.fongmi.android.tv.lab.LabModels;
import com.fongmi.android.tv.lab.LabRunner;
import com.fongmi.android.tv.server.impl.Process;
import com.fongmi.android.tv.setting.Setting;
import com.fongmi.android.tv.utils.AppVersion;
import com.fongmi.android.tv.utils.CrashReport;
import com.github.catvod.crawler.DebugLogStore;
import com.github.catvod.crawler.Spider;
import com.github.catvod.crawler.diagnostics.DiagnosticCategories;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Util;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.StringWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.IHTTPSession;
import fi.iki.elonen.NanoHTTPD.Response;
import okhttp3.Call;

/**
 * 开发模式调试 MCP（Model Context Protocol）端点 —— 面向「写源 / 调试源 / 定位软件问题」。
 *
 * <p>协议：JSON-RPC 2.0 + Streamable HTTP（POST /mcp），兼容 Legacy SSE（GET /mcp/sse）。
 * 工具分四类：爬虫/写源、软件诊断、文件沙箱、WebView。默认关闭，调试完请访问 /mcp/disable。
 */
public class McpProcess implements Process {

    private static final String PROTOCOL = "2025-06-18";
    private static final String SERVER_NAME = "webhtv-dev-mcp";
    private static final String SERVER_VERSION = "2.6.1";
    private static final String SESSION_HEADER = "Mcp-Session-Id";
    private static final String JSON = "application/json; charset=utf-8";
    private static final Gson GSON = new Gson();

    private static final Map<String, Boolean> SESSIONS = new ConcurrentHashMap<>();
    /** spider_call 外层超时用的共享线程池（spider 本身无 per-call timeout API）。 */
    private static final java.util.concurrent.ExecutorService SPIDER_TIMEOUT_POOL =
            java.util.concurrent.Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "mcp-spider-timeout");
                t.setDaemon(true);
                return t;
            });
    @Override
    public boolean isRequest(IHTTPSession session, String url) {
        return "/mcp".equals(url) || "/mcp/".equals(url) || "/mcp/sse".equals(url)
                || "/mcp/enable".equals(url) || "/mcp/disable".equals(url) || "/mcp/status".equals(url);
    }

    @Override
    public Response doResponse(IHTTPSession session, String url, Map<String, String> files) {
        // 历史文档/客户端常用 /mcp/（带斜杠），归一到 /mcp 避免静默返回空 200。
        if ("/mcp/".equals(url)) url = "/mcp";
        if ("/mcp/status".equals(url)) {
            JsonObject status = new JsonObject();
            status.addProperty("enabled", Setting.isDevMcp());
            status.addProperty("name", SERVER_NAME);
            status.addProperty("version", SERVER_VERSION);
            status.addProperty("protocol", PROTOCOL);
            status.addProperty("toolCount", toolsList().size());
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
            info.addProperty("description", "webhtv 写源/调试/排障 MCP，工具详见 tools/list");
            result.add("serverInfo", info);
            result.addProperty("instructions", "先 tools/list 查看工具及参数。完全接管链：site_list → site_add(本地.js/.py源) → site_test 测试播放 → 播放控制 playback_control / webview 壳 player_shell_control → site_remove 删除，全程 MCP 闭环。写源链：spider_site_list → spider_call → spider_get_debug_logs。点播换线：playback_switch_line(list/next/prev/index:N/flag:名)——基于当前源解析线路并起播。日志排障链：debug_set_enabled(true 开总开关) → debug_set_category(all=true 一次全开) → 复现问题 → spider_get_debug_logs(tag=标签子串大小写不敏感 / grep=关键词|关键词 多词OR / regex:正则 / context=N 带上下文) 服务端精准过滤，别抓整堆再找；先 source=memory 快查，找不到用 source=full 挖磁盘全历史；返回 reset=true 说明采集代际变了要重新全量拉，gap=true 说明增量丢行。通用排障：diagnose / config_dump / crash_logs / http_probe；webview:// 黑屏用 webview_video_info + screenshot_view + player_shell_control(reapply_fullscreen)。历史链：history_list 列出观看历史(可按关键词/cid过滤) → history_open 按 key/name 从原源续播。py/js 脚本源排障：有分类无内容+categoryContent 耗时<15ms 且 list=[] 时，多半是源内 try/except 吞了本运行时不支持的 API 异常(如 self.net.req)；spider_call 会带 warning 提示；在源 except 里 print(repr(e))+traceback.print_exc() 后可用 spider_get_debug_logs(grep=关键词) 抓到 python-spider:[INFO] 日志；未捕获异常则 spider_call 直接返回 ok=false+stack(含 python 文件行号)。");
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
            data.addProperty("server", SERVER_NAME + "/" + SERVER_VERSION);
            data.addProperty("uptimeMs", System.currentTimeMillis() - App.time());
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
        tools.add(tool("ping", "检查 MCP 服务是否可用，返回 uptime 和版本", new String[0]));

        tools.add(tool("spider_site_list",
                "列出当前订阅配置的所有站源，含 key/name/api/ext/jar/type/playerType/timeout/searchable/changeable/categories/header/homePage，用于确认站点配置是否正确、jar 是否加载。", new String[0]));
        tools.add(tool("site_list", "列出当前所有站点(key/name/api/type/是否本地脚本源)。MCP 接管源的第一步，确认当前有哪些源。", new String[0]));
        tools.add(tool("site_add", "添加一个本地 .js/.py 脚本源(path 为绝对路径或 file:// 开头)，默认立即生效。参数 path、refresh(默认true)、persistent(可选，是否常驻，默认跟随 App 当前『加入常驻列表』设置；false 为临时加载，重启失效)。返回 added=true 表示本次确实挂到站点/注册表；仅 .js/.py 有效脚本文件会被添加，其它文件即使存在也 added=false 且不会污染站点列表。ok=true 仅表示调用完成；registered 仅反映常驻注册表（临时源恒 false，非添加失败）。配合 site_test 测试、site_remove 删除，全程 MCP 闭环。", new String[]{"path"}));
        tools.add(tool("site_remove", "删除一个本地脚本源(path 与添加时一致)，默认立即刷新。参数 path、refresh(默认true)。", new String[]{"path"}));
        tools.add(tool("local_source_registry", "本地脚本源注册表：action=list 仅列出【常驻源】（persistent=true 写入配置的），临时源(persistent=false)只在当前内存生效、不入库故查不到。add/remove 同 site_add/site_remove。参数 action，path，refresh。", new String[0]));
        tools.add(tool("playback_control", "复用播放服务控制播放：action=play/pause/stop/prev/next/replay/repeat。对原生播放内核有效；webview:// 壳请用 player_shell_control。返回执行前后状态快照与是否生效。", new String[]{"action"}));
        tools.add(tool("playback_seek",
                "跳转到指定播放进度。参数 positionMs(绝对毫秒) 或 deltaMs(相对当前，可正负) 二选一；返回跳转前后位置。需已有活跃原生播放器；直播/未知时长可能被播放器夹取。",
                new String[0]));
        tools.add(tool("playback_start",
                "从零启播一个地址：url 必填。原生地址直接用播放内核装载数据(不依赖站点 spider/jar，稳定出画面)并打开播放页显示画面；webview:// 走官方推送入口自动全屏。可选 title(片名)、headers(UA/Cookie 等请求头)、startPositionMs(起播进度)、format(媒体格式 MIME，如 application/dash+xml 播 DASH/MPD、application/x-mpegurl 播 HLS；也接受 dash/mpd/hls 简写，不传则按 URL 后缀 .mpd/.m3u8 自动识别)。",
                new String[]{"url"}));
        tools.add(tool("player_service_init",
                "显式初始化/校验播放服务，幂等。冷启动第一调用可避免首次起播报错。返回 ready、serviceRunning、playerState。无参数。",
                new String[0]));
        tools.add(tool("play_vod",
                "一键播放：给 siteKey + 影片名(name)或 vodId，内部自动 searchContent(可选)→detailContent→选线路(flag)→选集(episode)→playerContent→起播，并把每步链路数据带回来便于定位。episode 数字=第N集(0起)，字符串=集名精确匹配；flag 可选线路名(默认第一条)。可选 keyword 覆盖搜索词。",
                new String[]{"siteKey"}));
        tools.add(tool("push_play_url",
                "推送一个 URL 到前台播放页起播（等同 /action?do=push）：url 必填。可选 title、headers(UA/Cookie/Referer 等)、format(媒体格式 MIME，如 application/dash+xml 播 DASH/MPD；也接受 dash/mpd/hls 简写，不传按 URL 后缀识别)，原生直链会把 header 与 format 透传到内核和播放页；webview:// 忽略。返回 accepted。",
                new String[]{"url"}));
        tools.add(tool("app_activity_launch",
                "App 内反射启动 Activity（绕过系统 am start 限制）：className 必填，支持完整类名或简写(如 VideoActivity/HomeActivity 自动补全 ui.activity 包)。可选 extras(对象，string/number/boolean)。需有前台 Activity。",
                new String[]{"className"}));
        tools.add(tool("playback_switch_line",
                "点播换线（复用当前源解析线路并起播，不走直播）：action=list 列出当前影片所有线路(flag)及当前线路；action=next/prev/index:N/flag:名称 切换线路——用当前源 siteKey 重新 detailContent 拿线路，选新 flag 后按当前集匹配 episode，playerContent 解析出真实地址并立即起播。全程基于当前正在播放的源，等同于『用源测试线路』。参数 action、index(0起)、flag(线路名)。",
                new String[]{"action"}));
        tools.add(tool("spider_call",
                "直接调用某站的爬虫方法并拿到原始返回+耗时+异常堆栈。method: homeContent/categoryContent/detailContent/searchContent/playerContent。params: homeContent 用 filter(0/1)；categoryContent 用 tid/t、pg、filter、extend(对象)；detailContent 用 ids(字符串或数组)；searchContent 用 wd、quick(0/1)；playerContent 用 flag、id、flags(数组)。可选 timeoutMs 外层超时防卡死。写源验证核心工具。",
                new String[]{"key", "method"}));
        tools.add(tool("spider_parse",
                "调用解析站解析播放地址。参数 url=待解析地址，name=解析站名(可选，默认当前选中)，flag=标识(可选)。返回解析结果或错误。",
                new String[]{"url"}));
        tools.add(tool("site_test",
                "一键冒烟测试某站：依次调用 homeContent / categoryContent(首页首分类) / searchContent，返回每步 ok/耗时/条目数/错误。可选 full=true 追加 detailContent+playerContent 全播放链测试(取搜索首条→详情→首线路首集→解析)，多线路源据此定位播放链断点。参数 key，可选 wd(默认『测试』)、full。",
                new String[]{"key"}));
        tools.add(tool("spider_get_debug_logs",
                "读取调试日志(DebugLogStore)。source=memory(默认，仅内存最近窗口，快) | source=full(磁盘保留窗口：pinned+incident+4分段+内存，突破1MB限制，排查久远/被挤出日志时用，返回 fullPartial 标明是否部分)。参数 lines=最近 N 行(默认200)，afterSeq=增量起始序号(仅 memory，配合 diagnose 的 logGeneration 轮询)，category=分类过滤(playback/network/video/audio/subtitle/system)。精准检索：grep=关键词过滤，多个词用 | 分隔(任一命中，大小写不敏感)，regex:前缀表示按正则匹配；tag=按日志标签子串过滤、大小写不敏感(如 exo-seek/spider/av-diag；只匹配标签不会误命中正文，tag=dedup 可命中 dedup-probe)；context=命中行的前后上下文行数(默认0)；invert=true 反向过滤。过滤在服务端完成，避免把整堆日志抓回来再找。返回 text/lines/matched/source/fullPartial/reset/gap/version/generation/oldestSeq/newestSeq/health；reset=true 表示采集代际变了需重新全量拉，gap=true 表示增量区间有丢行。建议：先用 source=memory+grep 快速定位，找不到再 source=full+grep 挖磁盘历史。",
                new String[0]));
        tools.add(tool("spider_clear_debug_logs", "清空调试日志缓冲区", new String[0]));
        tools.add(tool("debug_set_enabled",
                "开/关调试日志总开关(等同设置里的『调试日志』)。参数 enabled=true/false。注意：只开分类不够，总开关关闭时任何日志都不会记录——排障第一步先开这个。",
                new String[]{"enabled"}));
        tools.add(tool("debug_set_category",
                "开/关调试日志采集分类。三种用法(互斥)：category=单个(playback/network/video/audio/subtitle/system/lab)；categories=数组一次开多个(如 [\"playback\",\"video\",\"system\"])；all=true 一次开/关全部。enabled=true/false。排障建议先 debug_set_enabled 开总开关，再 all=true 全开抓完整链路，最后用 spider_get_debug_logs 的 tag/grep 精准过滤。总开关未开时日志不会记录。",
                new String[0]));
        tools.add(tool("debug_log_add",
                "手动写一条调试日志标记关键节点。参数 tag=标签，message=内容。",
                new String[]{"tag", "message"}));
        tools.add(tool("lab_run",
                "在实验室环境执行一条任意 shell 命令并同步返回输出。command=命令；可选 item=实验室条目名(如 node)，指定后复用该条目的 PATH/LD_LIBRARY_PATH/NODE_PATH 等环境(跑 node/python 强烈建议指定)；timeoutMs(默认15000,上限60000)、maxChars(默认12000)、killOnTimeout。常驻命令超时返回 stillRunning=true 且保留进程。这是开发模式下的命令执行能力。",
                new String[]{"command"}));
        tools.add(tool("lab_config_get",
                "读取实验室当前生效的 lab.json 全文(等同实验室铅笔编辑器的读取)。返回 text/path/source；大配置可用 maxChars 截断(默认全文)。改配置前先 get 备份。", new String[0]));
        tools.add(tool("lab_config_set",
                "用完整 JSON 文本覆盖写入 lab.json 并立即 reload(等同铅笔编辑器保存)。text=完整配置文本。危险：会整份替换，务必先用 lab_config_get 取全文再改，或优先用 lab_config_patch 做局部修改。写入前自动备份到 lab.json.mcp.bak。",
                new String[]{"text"}));
        tools.add(tool("lab_config_patch",
                "结构化局部修改 lab.json(免整份重写)：按 item 条目名定位，支持 action=set_field(改字段)/set_command(改指定命令的 command)/add_command/remove_command。item=条目名；字段类传 field+value；命令类传 commandId(可选)、command/name/description/commandJson。修改后自动写回并 reload，写入前备份。",
                new String[]{"item", "action"}));

        tools.add(tool("diagnose",
                "综合运行诊断：App版本/渠道、设备/Android版本、网络IP、前后台状态、当前Activity、配置状态(订阅URL/站点数/解析数/首页站)、调试日志开关与版本、代理端口、缓存路径、最近崩溃摘要。定位软件问题第一站。", new String[0]));
        tools.add(tool("config_dump",
                "导出配置摘要：VOD/Live/Wall 的 URL、描述、站点/直播源数量、首页站、当前解析、全部解析接口(name/type/url/flag)、flags、广告规则数。参数 type=vod/live/wall/all(默认 all)。", new String[0]));
        tools.add(tool("setting_get",
                "读取核心设置项当前值。参数 key=键名(debugLog/devMcp/language/siteMode/playerType/ua/doh/adblock/themeMode/syncMode 等，支持模糊匹配)。用于确认开关是否被误设。",
                new String[]{"key"}));
        tools.add(tool("setting_dump", "导出所有可安全读取的核心设置快照(调试/语言/播放/网络/主题/同步/广告等)", new String[0]));
        tools.add(tool("setting_set",
                "修改一个核心设置项并立即生效。key 白名单：debugLog/devMcp/adblock/incognito/cspWarmup/webHomeExtension/compactEpisodeTitle/playbackArtworkWall(布尔,value=true/false)；siteMode/syncMode/themeMode(整数,value=0/1/2...)；ua/doh(字符串)。返回变更前后值。用 setting_get/dump 查看当前值。",
                new String[]{"key", "value"}));
        tools.add(tool("app_state", "查看 App 运行状态：前台状态/当前Activity/启动耗时/内存使用/WebView 数量", new String[0]));
        tools.add(tool("playback_state", "查看当前播放器状态：内核/播放状态/缓冲/进度/时长/解码器/最后一次错误。播放不正常时先看这里。", new String[0]));
        tools.add(tool("startup_timeline", "冷启动排障：进程启动至今耗时、配置加载状态、当前 Activity、启动阶段调试日志。", new String[0]));
        tools.add(tool("thread_dump", "抓取所有线程栈，重点标记主线程状态，用于定位运行卡顿/ANR。", new String[]{"maxThreads"}));
        tools.add(tool("crash_logs", "读取最近崩溃日志(CrashReport)，结构化返回时间/线程/异常/堆栈，或调试日志中的崩溃片段。参数 lines=行数(默认120)", new String[0]));
        tools.add(tool("http_probe",
                "从 App 侧发起 HTTP GET 探测(走 OkHttp，与爬虫同网络栈)，验证接口连通性/状态码/响应头/前 N 字节。参数 url，可选 timeoutMs、maxBytes。判断是源站挂了还是本地解析问题。",
                new String[]{"url"}));

        tools.add(tool("list_files", "列出目录。相对路径以 WebHTV 为基准，绝对路径可访问设备任意可达目录。参数 path，recursive=true 可递归(深度≤8)"));
        tools.add(tool("read_file", "读取文本文件内容。参数 path"));
        tools.add(tool("read_lines", "按行范围读取文件。参数 path、from(默认1)、to"));
        tools.add(tool("write_file", "写入文本文件(覆盖)。参数 path、content"));
        tools.add(tool("create_file", "创建文本文件，已存在则失败。参数 path、content"));
        tools.add(tool("edit_file", "按行范围编辑文件。参数 path、edits=[{from,to,content}]"));
        tools.add(tool("make_dir", "创建目录。参数 path"));
        tools.add(tool("move_path", "移动路径。参数 from、to"));
        tools.add(tool("rename_path", "重命名路径。参数 from、to"));
        tools.add(tool("delete_path", "删除路径。参数 path；删目录需 recursive=true 且 force=true"));

        tools.add(tool("webview_open", "用应用内 CatWebActivity 打开指定 URL。参数 url"));
        tools.add(tool("webview_list", "列出当前屏幕所有 WebView 的 url/title/可见性，确认页面是否加载成功"));
        tools.add(tool("webview_run_js",
                "在当前活跃 WebView 执行 JavaScript 并返回结果(主线程 evaluateJavascript)。参数 script=JS 表达式，index=第几个 WebView(默认0)。写源时验证页面 DOM/变量。",
                new String[]{"script"}));
        tools.add(tool("get_page_source", "读取当前活跃 WebView 完整 HTML 源码。参数 index=第几个 WebView(默认0)"));
        tools.add(tool("webview_navigate", "让当前活跃 WebView 加载指定 URL。参数 url、index"));
        tools.add(tool("webview_video_info",
                "读取指定 WebView 内所有 video/iframe 的真实状态：src、readyState、networkState、paused、videoWidth/Height、CSS 尺寸与位置、error。专治 webview:// 播放壳『全屏黑屏』——区分是流没加载(readyState=0)还是容器尺寸为0。参数 index=第几个 WebView(默认0)。",
                new String[]{"index"}));
        tools.add(tool("player_shell_control",
                "接管 webview:// 播放壳(WebViewPlayer：整页 WebView 自动全屏)。action=list 列出当前壳状态；play/pause/toggle 播放控制；reload 重新加载当前 URL；reapply_fullscreen 重新注入全屏脚本(清 __wvpOn 幂等标记)；dismiss 关闭壳恢复底层播放器。参数 index 可选(默认自动定位播放壳)。",
                new String[]{"action"}));
        tools.add(tool("screenshot_view",
                "截取当前 Activity 界面(绕开被禁用的 screencap)：用 View.draw 绘制根视图并 PNG base64 返回。参数 index=只截某个 WebView(可选)，maxWidth=缩放宽度(默认720)，format=base64/path(默认 base64，path 存 WebHTV 目录返回路径)。注意：SurfaceView 视频画面可能为空，WebView 内容可正常截取。",
                new String[0]));
        tools.add(tool("capture_pixels",
                "抓取当前 Window 真实合成像素(含视频/SurfaceView 层)：用 PixelCopy 从 Activity 窗口拷贝，专治 screenshot_view 抓不到视频画面的场景。返回 base64 PNG + 像素统计(mean/std/非黑比例)，用于判定『有声音没画面』是真黑屏还是截图工具的局限。参数 maxWidth=缩放宽度(默认360)，sample=是否返回像素统计(默认true)，format=base64/path(默认 base64)。需要 Android 8.0+(API26)。",
                new String[0]));

        tools.add(tool("history_list",
                "列出观看历史：字段 key/vodName/episodeName/siteKey/siteName/vodId/cid/position/updateTime，用于核对历史 cid 同步是否正确。参数 limit(默认50,上限200)、keyword(按片名模糊过滤)、cid(只看某个配置的历史，缺省当前配置)。",
                new String[0]));
        tools.add(tool("history_open",
                "从观看历史续播：复用 App 历史点击的同一入口(HistoryResumeCoordinator.open)，按原源/全局历史设置续播。参数 key(历史 key，优先) 或 name(按片名匹配，多条时返回候选列表)。",
                new String[0]));

        tools.add(tool("restore_settings", "提示如何打开/关闭开发模式 MCP 设置面板", new String[0]));
        return tools;
    }

    private JsonObject tool(String name, String desc) {
        return tool(name, desc, new String[0]);
    }

    private JsonObject tool(String name, String desc, String[] required) {
        JsonObject t = new JsonObject();
        t.addProperty("name", name);
        t.addProperty("description", desc);
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        JsonObject props = new JsonObject();
        JsonArray req = new JsonArray();
        Set<String> requiredNames = new LinkedHashSet<>();
        for (String r : required) requiredNames.add(r);
        // 每个工具只暴露自己需要的参数，避免 AI 客户端照着全量字段误传无关参数。
        // def[3]="req" 表示该参数必填，让 required 与属性定义同源，避免两处漂移。
        for (String[] def : propDefs(name)) {
            props.add(def[0], p(def[1], def[2]));
            if (def.length > 3 && "req".equals(def[3])) requiredNames.add(def[0]);
        }
        schema.add("properties", props);
        if (!requiredNames.isEmpty()) {
            for (String r : requiredNames) req.add(new JsonPrimitive(r));
            schema.add("required", req);
        }
        t.add("inputSchema", schema);
        return t;
    }

    /** 各工具真实支持的参数：[名称, 类型, 说明]。 */
    private List<String[]> propDefs(String name) {
        List<String[]> a = new ArrayList<>();
        switch (name) {
            case "site_add":
                a.add(new String[]{"path", "string", "脚本绝对路径或 file:// 开头"});
                a.add(new String[]{"persistent", "boolean", "是否常驻（重启保留）。别名 persist 亦可。默认跟随 App 当前『加入常驻列表』设置"});
                a.add(new String[]{"refresh", "boolean", "是否立即刷新站点列表，默认true"});
                break;
            case "site_remove":
                a.add(new String[]{"path", "string", "脚本绝对路径或 file:// 开头"});
                a.add(new String[]{"refresh", "boolean", "是否立即刷新站点列表，默认true"});
                break;
            case "local_source_registry":
                a.add(new String[]{"action", "string", "list/add/remove，默认list"});
                a.add(new String[]{"path", "string", "脚本路径(add/remove 时必填)"});
                a.add(new String[]{"refresh", "boolean", "是否立即刷新，默认true"});
                break;
            case "playback_control":
                a.add(new String[]{"action", "string", "play/pause/stop/prev/next/replay/repeat"});
                break;
            case "playback_seek":
                a.add(new String[]{"positionMs", "number", "绝对进度(毫秒)，与 deltaMs 二选一"});
                a.add(new String[]{"deltaMs", "number", "相对当前进度(毫秒，可正负)，与 positionMs 二选一"});
                break;
            case "playback_start":
                a.add(new String[]{"url", "string", "必填。m3u8/mp4/直链或 webview:// 地址"});
                a.add(new String[]{"title", "string", "可选片名"});
                a.add(new String[]{"headers", "object", "可选请求头(UA/Cookie/Referer 等)，原生播放生效；webview:// 忽略"});
                a.add(new String[]{"startPositionMs", "number", "可选起播进度(毫秒)，原生播放生效；webview:// 忽略"});
                break;
            case "player_service_init":
                break;
            case "push_play_url":
                a.add(new String[]{"url", "string", "必填。要推送到前台播放页起播的 URL"});
                a.add(new String[]{"title", "string", "可选片名"});
                a.add(new String[]{"headers", "object", "可选请求头(UA/Cookie/Referer 等)，原生播放生效；webview:// 忽略"});
                break;
            case "app_activity_launch":
                a.add(new String[]{"className", "string", "完整类名或简写(如 VideoActivity)"});
                a.add(new String[]{"extras", "object", "可选 Intent extras：string/number/boolean"});
                break;
            case "play_vod":
                a.add(new String[]{"siteKey", "string", "必填。站点 key"});
                a.add(new String[]{"name", "string", "影片名（与 vodId 二选一，给出时先 searchContent）"});
                a.add(new String[]{"vodId", "string", "直接指定影片 id（给出时跳过搜索）"});
                a.add(new String[]{"episode", "string|number", "可选。数字=第N集(0起)，字符串=集名精确匹配"});
                a.add(new String[]{"flag", "string", "可选线路名，默认第一条"});
                a.add(new String[]{"keyword", "string", "可选搜索词，默认用 name"});
                break;
            case "playback_switch_line":
                a.add(new String[]{"action", "string", "list/next/prev/index:N/flag:线路名"});
                a.add(new String[]{"index", "number", "目标线路序号(0起)，action=index 时使用"});
                a.add(new String[]{"flag", "string", "目标线路名，action=flag 时使用"});
                break;
            case "spider_call":
                a.add(new String[]{"key", "string", "站源 key"});
                a.add(new String[]{"method", "string", "homeContent/categoryContent/detailContent/searchContent/playerContent"});
                a.add(new String[]{"params", "object", "方法参数：tid（categoryContent 用，优先于 t）、pg、filter、extend、ids、wd、quick、flag、flags"});
                a.add(new String[]{"timeoutMs", "number", "可选外层超时毫秒，站点慢时防止无限等待；0/省略=不限制"});
                a.add(new String[]{"fields", "string", "raw=只要原文 / result=只要解析JSON / both=都要(默认) / none=只要元信息；大响应建议 result"});
                a.add(new String[]{"maxChars", "number", "raw 截断长度，默认 20000，超长返回 rawTruncated=true"});
                break;
            case "spider_parse":
                a.add(new String[]{"url", "string", "待解析播放地址"});
                a.add(new String[]{"name", "string", "解析站名，默认当前选中"});
                a.add(new String[]{"flag", "string", "播放标识"});
                break;
            case "site_test":
                a.add(new String[]{"key", "string", "站源 key；keys 与 key 二选一"});
                a.add(new String[]{"keys", "array|string", "批量模式：站源 key 数组或逗号分隔串，如 [\"k1\",\"k2\"] 或 \"k1,k2\"；返回每站 summary/message"});
                a.add(new String[]{"wd", "string", "搜索关键词，默认『测试』"});
                a.add(new String[]{"full", "boolean", "true=追加 detailContent+playerContent 全链测试(默认false)"});
                break;
            case "spider_get_debug_logs":
                a.add(new String[]{"lines", "number", "返回行数，默认200"});
                a.add(new String[]{"afterSeq", "number", "增量起始序号"});
                a.add(new String[]{"category", "string", "分类过滤 playback/network/video/audio/subtitle/system"});
                break;
            case "debug_set_enabled":
                a.add(new String[]{"enabled", "boolean", "总开关状态 true/false"});
                break;
            case "debug_set_category":
                a.add(new String[]{"category", "string", "分类 playback/network/video/audio/subtitle/system/lab"});
                a.add(new String[]{"categories", "array", "一次开多个分类，如 [\"playback\",\"video\",\"system\"]"});
                a.add(new String[]{"all", "boolean", "true 表示一次开/关全部分类"});
                a.add(new String[]{"enabled", "boolean", "开关状态", "req"});
                break;
            case "debug_log_add":
                a.add(new String[]{"tag", "string", "日志标签"});
                a.add(new String[]{"message", "string", "日志内容"});
                break;
            case "lab_run":
                a.add(new String[]{"command", "string", "要执行的 shell 命令"});
                a.add(new String[]{"item", "string", "实验室条目名(如 node)，复用其环境；缺省用最小环境"});
                a.add(new String[]{"timeoutMs", "number", "等待毫秒，默认15000，上限60000；常驻命令超时返回 stillRunning"});
                a.add(new String[]{"maxChars", "number", "返回输出最大字符数，默认12000，超出截断尾部"});
                a.add(new String[]{"killOnTimeout", "boolean", "超时是否杀掉进程，默认 false（保留常驻进程）"});
                break;
            case "lab_config_get":
                a.add(new String[]{"maxChars", "number", "返回文本最大字符数，默认全量；仅用于快速预览"});
                break;
            case "lab_config_set":
                a.add(new String[]{"text", "string", "完整 lab.json 文本"});
                break;
            case "lab_config_patch":
                a.add(new String[]{"item", "string", "条目名(如 ocr/node)"});
                a.add(new String[]{"action", "string", "set_field/set_command/add_command/remove_command"});
                a.add(new String[]{"field", "string", "set_field 的字段名(如 info/version/binary_path)"});
                a.add(new String[]{"value", "string", "set_field 的新值(字符串；布尔/数字按字段类型解析)"});
                a.add(new String[]{"commandId", "string", "命令 id：set_command/remove_command 用"});
                a.add(new String[]{"command", "string", "set_command/add_command 的 shell 命令"});
                a.add(new String[]{"name", "string", "add_command 的命令显示名"});
                a.add(new String[]{"commandJson", "string", "add_command 的完整命令对象 JSON(优先于逐字段)"});
                break;
            case "config_dump":
                a.add(new String[]{"type", "string", "配置类型 vod/live/wall/all，默认 all"});
                break;
            case "setting_get":
                a.add(new String[]{"key", "string", "设置键名，支持模糊匹配"});
                break;
            case "setting_set":
                a.add(new String[]{"key", "string", "设置键名（白名单，见工具描述）"});
                a.add(new String[]{"value", "string|boolean|number", "新值；布尔传 true/false，枚举传整数，字符串传文本"});
                break;
            case "crash_logs":
                a.add(new String[]{"lines", "number", "行数，默认120"});
                break;
            case "thread_dump":
                a.add(new String[]{"maxThreads", "number", "最多返回线程数，默认40"});
                break;
            case "http_probe":
                a.add(new String[]{"url", "string", "探测地址"});
                a.add(new String[]{"timeoutMs", "number", "超时毫秒，默认8000"});
                a.add(new String[]{"maxBytes", "number", "最多返回字节数，默认2048"});
                break;
            case "list_files":
                a.add(new String[]{"path", "string", "目录，相对路径以 WebHTV 为基准，绝对路径可访问任意可达目录", "req"});
                a.add(new String[]{"recursive", "boolean", "是否递归（深度≤8）"});
                break;
            case "read_file":
            case "make_dir":
            case "delete_path":
                a.add(new String[]{"path", "string", "相对路径以 WebHTV 为基准，绝对路径可访问任意可达路径", "req"});
                if ("delete_path".equals(name)) {
                    a.add(new String[]{"recursive", "boolean", "是否删目录"});
                    a.add(new String[]{"force", "boolean", "删目录强制确认"});
                }
                break;
            case "read_lines":
                a.add(new String[]{"path", "string", "文件路径", "req"});
                a.add(new String[]{"from", "string", "起始行，默认1"});
                a.add(new String[]{"to", "string", "结束行"});
                break;
            case "write_file":
            case "create_file":
                a.add(new String[]{"path", "string", "文件路径", "req"});
                a.add(new String[]{"content", "string", "写入内容", "req"});
                break;
            case "edit_file":
                a.add(new String[]{"path", "string", "文件路径", "req"});
                a.add(new String[]{"edits", "array", "行编辑列表 [{from,to,content}]", "req"});
                break;
            case "move_path":
            case "rename_path":
                a.add(new String[]{"from", "string", "源路径", "req"});
                a.add(new String[]{"to", "string", "目标路径", "req"});
                break;
            case "webview_open":
                a.add(new String[]{"url", "string", "要打开的 URL", "req"});
                break;
            case "webview_run_js":
                a.add(new String[]{"script", "string", "JS 表达式"});
                a.add(new String[]{"index", "number", "WebView 序号，默认0"});
                a.add(new String[]{"timeoutMs", "number", "超时毫秒，默认5000"});
                break;
            case "get_page_source":
                a.add(new String[]{"index", "number", "WebView 序号，默认0"});
                a.add(new String[]{"timeoutMs", "number", "超时毫秒，默认5000"});
                break;
            case "webview_navigate":
                a.add(new String[]{"url", "string", "导航 URL", "req"});
                a.add(new String[]{"index", "number", "WebView 序号，默认0"});
                break;
            case "webview_video_info":
                a.add(new String[]{"index", "number", "WebView 序号，默认0"});
                break;
            case "player_shell_control":
                a.add(new String[]{"action", "string", "list/play/pause/toggle/reload/reapply_fullscreen/dismiss"});
                a.add(new String[]{"index", "number", "WebView 序号，可选，默认自动定位播放壳"});
                break;
            case "screenshot_view":
                a.add(new String[]{"index", "number", "只截某个 WebView 的序号，可选"});
                a.add(new String[]{"maxWidth", "number", "缩放宽度，默认720"});
                a.add(new String[]{"format", "string", "base64/path，默认 base64"});
                break;
            case "capture_pixels":
                a.add(new String[]{"maxWidth", "number", "缩放宽度，默认360"});
                a.add(new String[]{"sample", "boolean", "是否返回像素统计，默认true"});
                a.add(new String[]{"format", "string", "base64/path，默认 base64"});
                break;
            case "history_list":
                a.add(new String[]{"limit", "number", "最多返回条数，默认50，上限200"});
                a.add(new String[]{"keyword", "string", "按片名模糊过滤，可选"});
                a.add(new String[]{"cid", "number", "只看某个配置的 History.cid，缺省当前配置"});
                break;
            case "history_open":
                a.add(new String[]{"key", "string", "历史 key，优先匹配"});
                a.add(new String[]{"name", "string", "按片名匹配，多条时返回候选列表"});
                break;
            default:
                break;
        }
        return a;
    }

    private JsonObject p(String type, String desc) {
        JsonObject o = new JsonObject();
        // 联合类型声明为 "a|b"（如 array|string），转成 JSON Schema 合法 anyOf；避免 "array/string"
        // 这种非标准 type 让严格 MCP 客户端拒绝整个 tools/list。
        if (type != null && type.contains("|")) {
            com.google.gson.JsonArray anyOf = new com.google.gson.JsonArray();
            for (String one : type.split("\\|")) {
                JsonObject branch = new JsonObject();
                branch.addProperty("type", one.trim());
                anyOf.add(branch);
            }
            o.add("anyOf", anyOf);
        } else {
            o.addProperty("type", type);
        }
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
                    data.addProperty("server", SERVER_NAME + "/" + SERVER_VERSION);
                    data.addProperty("uptimeMs", System.currentTimeMillis() - App.time());
                    break;
                case "site_list": data = siteListMcp(args); break;
                case "site_add": data = siteAdd(args); break;
                case "site_remove": data = siteRemove(args); break;
                case "local_source_registry": data = localSourceRegistry(args); break;
                case "playback_control": data = playbackControl(args); break;
                case "playback_seek": data = playbackSeek(args); break;
                case "playback_start": data = playbackStart(args); break;
                case "player_service_init": data = playerServiceInit(); break;
                case "play_vod": data = playVod(args); break;
                case "push_play_url": data = pushPlayUrl(args); break;
                case "app_activity_launch": data = appActivityLaunch(args); break;
                case "playback_switch_line": data = playbackSwitchLine(args); break;
                case "spider_site_list": data = spiderSiteList(); break;
                case "spider_call": data = spiderCall(args); break;
                case "spider_parse": data = spiderParse(args); break;
                case "site_test": data = siteTest(args); break;
                case "spider_get_debug_logs": data = debugLogs(args); break;
                case "spider_clear_debug_logs": DebugLogStore.clear(); data = ok("已清空调试日志"); break;
                case "debug_set_enabled": data = debugSetEnabled(args); break;
                case "debug_set_category": data = debugSetCategory(args); break;
                case "debug_log_add": data = debugLogAdd(args); break;
                case "lab_run": data = labRun(args); break;
                case "lab_config_get": data = labConfigGet(args); break;
                case "lab_config_set": data = labConfigSet(args); break;
                case "lab_config_patch": data = labConfigPatch(args); break;
                case "diagnose": data = diagnose(); break;
                case "config_dump": data = configDump(args); break;
                case "setting_get": data = settingGet(args); break;
                case "setting_dump": data = settingDump(); break;
                case "setting_set": data = settingSet(args); break;
                case "app_state": data = appState(); break;
                case "playback_state": data = playbackState(); break;
                case "startup_timeline": data = startupTimeline(); break;
                case "thread_dump": data = threadDump(args); break;
                case "crash_logs": data = crashLogs(args); break;
                case "http_probe": data = httpProbe(args); break;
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
                case "webview_open": data = webviewOpen(args); break;
                case "webview_list": data = webviewList(args); break;
                case "webview_run_js": data = webviewRunJs(args); break;
                case "get_page_source": data = getPageSource(args); break;
                case "webview_navigate": data = webviewNavigate(args); break;
                case "webview_video_info": data = webviewVideoInfo(args); break;
                case "player_shell_control": data = playerShellControl(args); break;
                case "screenshot_view": data = screenshotView(args); break;
                case "capture_pixels": data = capturePixels(args); break;
                case "history_list": data = historyList(args); break;
                case "history_open": data = historyOpen(args); break;
                case "restore_settings": data = ok("请在 App 设置 → 关于 → 长按版本号，打开“开发调试 MCP”面板开启或关闭 MCP 开关"); break;
                default: return toolError("Unknown tool: " + name + "（先调用 tools/list 查看可用工具）");
            }
            JsonObject result = new JsonObject();
            result.add("content", content(data.toString()));
            result.addProperty("isError", false);
            return result;
        } catch (Throwable e) {
            JsonObject result = new JsonObject();
            // 主文本只回简短错误，避免把整段 Java 堆栈塞给 AI 客户端；堆栈放结构化字段按需取。
            result.add("content", content("error: " + String.valueOf(e.getMessage())));
            result.addProperty("isError", true);
            JsonObject structured = new JsonObject();
            structured.addProperty("error", String.valueOf(e.getMessage()));
            structured.addProperty("errorType", e.getClass().getSimpleName());
            structured.addProperty("errorStack", stackTrace(e));
            result.add("structuredContent", structured);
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

    /** 简单的成功结果 {ok:true, message:...}。 */
    private JsonObject ok(String msg) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", true);
        o.addProperty("message", msg);
        return o;
    }

    // ================================================================ 爬虫 / 写源

    private JsonObject spiderSiteList() {
        JsonArray sites = new JsonArray();
        for (Site site : VodConfig.get().getSites()) {
            JsonObject item = new JsonObject();
            item.addProperty("key", site.getKey());
            item.addProperty("name", site.getName());
            item.addProperty("displayName", site.getDisplayName());
            item.addProperty("api", site.getApi());
            item.addProperty("ext", site.getExt());
            item.addProperty("jar", site.getJar());
            item.addProperty("type", site.getType());
            item.addProperty("playerType", site.getPlayerTypeOrNull());
            item.addProperty("timeoutMs", site.getTimeout());
            item.addProperty("searchable", site.getSearchable());
            item.addProperty("changeable", site.getChangeable());
            item.addProperty("quickSearch", site.getQuickSearch());
            item.addProperty("hide", site.getHide());
            item.addProperty("homePage", site.getHomePage());
            item.addProperty("chromeMode", site.getChromeMode());
            item.add("categories", GSON.toJsonTree(site.getCategories()));
            item.add("header", GSON.toJsonTree(site.getHeader()));
            item.addProperty("isHome", site.equals(VodConfig.get().getHome()));
            sites.add(item);
        }
        JsonObject data = new JsonObject();
        data.addProperty("count", sites.size());
        data.addProperty("homeKey", VodConfig.get().getHome().getKey());
        data.addProperty("configUrl", VodConfig.getUrl());
        data.add("sites", sites);
        return data;
    }

    private JsonObject spiderCall(JsonObject args) throws Exception {
        String key = str(args, "key");
        String method = str(args, "method");
        Site site = requireSite(key);
        Spider spider = site.recent().spider();
        JsonObject params = args.has("params") && args.get("params").isJsonObject() ? args.getAsJsonObject("params") : args;
        JsonObject data = new JsonObject();
        data.addProperty("key", key);
        data.addProperty("siteName", site.getName());
        data.addProperty("method", method);
        long timeoutMs = parseLong(str(args, "timeoutMs", "0"), 0L);
        long start = System.currentTimeMillis();
        String raw = null;
        Throwable error = null;
        try {
            raw = timeoutMs > 0
                    ? invokeSpiderWithTimeout(spider, method, params, timeoutMs)
                    : invokeSpider(spider, method, params);
        } catch (Throwable t) {
            error = t;
        }
        long cost = System.currentTimeMillis() - start;
        data.addProperty("timeoutMs", timeoutMs);
        data.addProperty("costMs", cost);
        if (error != null) {
            data.addProperty("ok", false);
            data.addProperty("error", String.valueOf(error));
            data.addProperty("stack", stackTrace(error));
            return data;
        }
        // raw/result 双份返回会把大响应膨胀两倍挤占上下文；fields 控制输出，maxChars 截断 raw。
        // fields=raw 只给原文，result 只给解析后的 JSON，both（默认）两者都给，none 都不给只看元信息。
        String fields = str(args, "fields", "both").toLowerCase();
        boolean wantRaw = "raw".equals(fields) || "both".equals(fields);
        boolean wantResult = "result".equals(fields) || "both".equals(fields);
        int maxChars = (int) parseLong(str(args, "maxChars", "20000"), 20000L);
        if (maxChars <= 0) maxChars = 20000;
        data.addProperty("ok", true);
        data.addProperty("rawLength", raw == null ? 0 : raw.length());
        if (wantRaw) {
            if (raw != null && raw.length() > maxChars) {
                data.addProperty("raw", raw.substring(0, maxChars));
                data.addProperty("rawTruncated", true);
            } else {
                data.addProperty("raw", raw == null ? "" : raw);
                data.addProperty("rawTruncated", false);
            }
        }
        if (wantResult) {
            try {
                data.add("result", JsonParser.parseString(raw));
                data.addProperty("jsonValid", true);
            } catch (Exception e) {
                data.addProperty("result", raw);
                data.addProperty("jsonValid", false);
                data.addProperty("jsonError", e.getMessage());
            }
        }
        // 脚本源空结果预警：本地 py/js 源若返回空 list 且耗时极短，通常是源内 try/except 吞掉了
        // 本运行时不支持的 API 异常（如 self.net.req 不存在），返回值看似成功实则无内容。
        if (com.fongmi.android.tv.setting.LocalSpiderSetting.isLocalSite(site)
                && ("categoryContent".equals(method) || "searchContent".equals(method))
                && cost < 15) {
            try {
                JsonObject parsed = JsonParser.parseString(raw).getAsJsonObject();
                if (parsed.has("list") && parsed.get("list").isJsonArray() && parsed.getAsJsonArray("list").size() == 0)
                    data.addProperty("warning", "空结果且耗时极短（" + cost + "ms）：脚本源可能用了本运行时不支持的 API（如 self.net.req）并被自身 try/except 吞掉。建议检查 _fetch 改用 requests.get，或在 except 中 print(repr(e)) 后用 spider_get_debug_logs 查；也可参考 homeContent 分类是否为硬编码。");
            } catch (Exception ignored) {
            }
        }
        return data;
    }

    private String invokeSpider(Spider spider, String method, JsonObject params) throws Exception {
        if ("homeContent".equals(method)) {
            return spider.homeContent(!"0".equals(str(params, "filter", "1")));
        } else if ("categoryContent".equals(method)) {
            java.util.HashMap<String, String> extend = new java.util.HashMap<>();
            if (params.has("extend") && params.get("extend").isJsonObject()) {
                JsonObject ex = params.getAsJsonObject("extend");
                for (String k : ex.keySet()) extend.put(k, ex.get(k).getAsString());
            }
            return spider.categoryContent(str(params, "tid", str(params, "t")), str(params, "pg", "1"),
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
            return spider.detailContent(ids);
        } else if ("searchContent".equals(method)) {
            return spider.searchContent(str(params, "wd", str(params, "q")), !"0".equals(str(params, "quick", "0")));
        } else if ("playerContent".equals(method)) {
            List<String> flags = new ArrayList<>();
            if (params.has("flags") && params.get("flags").isJsonArray()) {
                for (JsonElement el : params.getAsJsonArray("flags")) flags.add(el.getAsString());
            } else if (!TextUtils.isEmpty(str(params, "flag"))) {
                flags.add(str(params, "flag"));
            }
            return spider.playerContent(str(params, "flag"), str(params, "id"), flags);
        }
        throw new IllegalArgumentException("Unsupported method: " + method + "（支持 homeContent/categoryContent/detailContent/searchContent/playerContent）");
    }

    /** 给 spider 调用加外层超时：spider 无 per-call timeout API，Future 超时即返回错误。 */
    private String invokeSpiderWithTimeout(Spider spider, String method, JsonObject params, long timeoutMs) throws Exception {
        java.util.concurrent.FutureTask<String> task = new java.util.concurrent.FutureTask<>(
                () -> invokeSpider(spider, method, params));
        SPIDER_TIMEOUT_POOL.execute(task);
        try {
            return task.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            task.cancel(true);
            throw new java.util.concurrent.TimeoutException("spider." + method + " 超时（" + timeoutMs + "ms）");
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw e;
        }
    }

    private JsonObject spiderParse(JsonObject args) throws Exception {
        String url = str(args, "url");
        if (TextUtils.isEmpty(url)) throw new IllegalArgumentException("url 不能为空");
        String name = str(args, "name");
        Parse parse = TextUtils.isEmpty(name) ? VodConfig.get().getParse() : VodConfig.get().getParse(name);
        if (parse == null || parse.isEmpty()) throw new IllegalArgumentException("未找到解析站: " + name);
        long start = System.currentTimeMillis();
        String result = null;
        Throwable error = null;
        try {
            result = parseUrl(parse, url);
        } catch (Throwable t) {
            error = t;
        }
        JsonObject data = new JsonObject();
        data.addProperty("parseName", parse.getName());
        data.addProperty("parseType", parse.getType());
        data.addProperty("url", url);
        data.addProperty("costMs", System.currentTimeMillis() - start);
        if (error != null) {
            data.addProperty("ok", false);
            data.addProperty("error", String.valueOf(error));
            data.addProperty("stack", stackTrace(error));
        } else {
            data.addProperty("ok", true);
            data.addProperty("result", result);
        }
        return data;
    }

    /** 通过解析站的 spider.playerContent 解析地址。 */
    private String parseUrl(Parse parse, String url) throws Exception {
        java.util.HashMap<String, String> mix = parse.mixMap();
        String flag = mix.get("flag");
        Spider spider = BaseLoader.get().getSpider("", parse.getName(), parse.getUrl(), GSON.toJson(mix), parse.getUrl());
        String raw = spider.playerContent(flag == null ? "" : flag, url, new ArrayList<>());
        try {
            JsonObject obj = JsonParser.parseString(raw).getAsJsonObject();
            if (obj.has("url")) return obj.get("url").getAsString();
        } catch (Exception ignored) {
        }
        return raw;
    }

    private JsonObject siteTest(JsonObject args) {
        // keys（数组或逗号分隔）= 批量冒烟；单个 key 走原有单站逻辑，兼容不变。
        java.util.List<String> keys = new java.util.ArrayList<>();
        if (args.has("keys") && args.get("keys").isJsonArray()) {
            for (JsonElement el : args.getAsJsonArray("keys")) {
                String k = el == null || el.isJsonNull() ? "" : el.getAsString();
                if (!TextUtils.isEmpty(k)) keys.add(k);
            }
        } else if (!TextUtils.isEmpty(str(args, "keys", ""))) {
            for (String k : str(args, "keys", "").split(",")) {
                if (!TextUtils.isEmpty(k.trim())) keys.add(k.trim());
            }
        }
        if (!keys.isEmpty()) {
            boolean full = "true".equalsIgnoreCase(str(args, "full", "false"));
            String wd = str(args, "wd", "测试");
            JsonArray results = new JsonArray();
            int passCount = 0;
            for (String k : keys) {
                JsonObject one;
                try {
                    one = siteTestOne(k, wd, full);
                } catch (Throwable e) {
                    one = new JsonObject();
                    one.addProperty("key", k);
                    one.addProperty("error", String.valueOf(e));
                }
                results.add(one);
                if (one.get("summary") != null && one.get("summary").getAsBoolean()) passCount++;
            }
            JsonObject data = new JsonObject();
            data.addProperty("batch", true);
            data.addProperty("passed", passCount);
            data.addProperty("total", keys.size());
            data.add("results", results);
            return data;
        }
        String key = str(args, "key");
        return siteTestOne(key, str(args, "wd", "测试"), "true".equalsIgnoreCase(str(args, "full", "false")));
    }

    /** 单站冒烟/全链测试。summary=true 表示首页+搜索均通过（全链时还要求播放链通过）。 */
    private JsonObject siteTestOne(String key, String wd, boolean full) {
        if (TextUtils.isEmpty(key)) throw new IllegalArgumentException("key 不能为空（用 spider_site_list 查看可用 key）");
        Site site = requireSite(key);
        Spider spider = site.recent().spider();
        JsonArray steps = new JsonArray();
        JsonObject homeStep = step(spider, "homeContent", kv("filter", "1"));
        steps.add(homeStep);
        // 复用 homeContent 返回取首个分类 id，不重复请求。
        String tid = "";
        try {
            String homeRaw = homeStep.has("raw") ? homeStep.get("raw").getAsString() : "";
            JsonObject obj = JsonParser.parseString(homeRaw).getAsJsonObject();
            if (obj.has("class") && obj.getAsJsonArray("class").size() > 0) {
                JsonObject first = obj.getAsJsonArray("class").get(0).getAsJsonObject();
                if (first.has("type_id")) tid = first.get("type_id").getAsString();
            }
        } catch (Exception ignored) {
        }
        if (!TextUtils.isEmpty(tid)) steps.add(step(spider, "categoryContent", kv("tid", tid), kv("pg", "1"), kv("filter", "1")));
        JsonObject searchStep = step(spider, "searchContent", kv("wd", wd));
        steps.add(searchStep);
        if (full) {
            // 用搜索首条走完整播放链：search → detailContent → 首线路首集 → playerContent。
            // 中间 id/flag/episode 都从原始返回解析，并记进 steps 便于定位断点。
            String firstId = firstSearchId(site, wd);
            JsonObject detailStep = new JsonObject();
            detailStep.addProperty("method", "detailContent");
            detailStep.addProperty("id", firstId == null ? "" : firstId);
            steps.add(detailStep);
            String flag = "";
            String episodeUrl = "";
            if (!TextUtils.isEmpty(firstId)) {
                long t = System.currentTimeMillis();
                try {
                    String raw = spider.detailContent(java.util.Collections.singletonList(firstId));
                    detailStep.addProperty("costMs", System.currentTimeMillis() - t);
                    detailStep.addProperty("rawLength", raw == null ? 0 : raw.length());
                    com.fongmi.android.tv.bean.Result detail = com.fongmi.android.tv.bean.Result.fromJson(raw);
                    com.fongmi.android.tv.bean.Vod vod = detail != null && !detail.getList().isEmpty()
                            ? detail.getList().get(0) : (detail == null ? null : detail.getVod());
                    if (vod != null && vod.getFlags() != null && !vod.getFlags().isEmpty()) {
                        com.fongmi.android.tv.bean.Flag f = vod.getFlags().get(0);
                        flag = f == null ? "" : f.getFlag();
                        java.util.List<com.fongmi.android.tv.bean.Episode> eps = f == null ? null : f.getEpisodes();
                        if (eps != null && !eps.isEmpty()) episodeUrl = eps.get(0).getUrl();
                    }
                    detailStep.addProperty("flag", flag);
                    detailStep.addProperty("episodeCount", vod == null || vod.getFlags().isEmpty()
                            ? 0 : (vod.getFlags().get(0) == null ? 0
                            : (vod.getFlags().get(0).getEpisodes() == null ? 0 : vod.getFlags().get(0).getEpisodes().size())));
                    detailStep.addProperty("ok", !TextUtils.isEmpty(flag) && !TextUtils.isEmpty(episodeUrl));
                    if (!detailStep.get("ok").getAsBoolean()) detailStep.addProperty("error", "详情未解析出线路或剧集");
                } catch (Throwable e) {
                    detailStep.addProperty("ok", false);
                    detailStep.addProperty("costMs", System.currentTimeMillis() - t);
                    detailStep.addProperty("error", String.valueOf(e));
                }
            } else {
                detailStep.addProperty("ok", false);
                detailStep.addProperty("error", "搜索无结果，无法测详情/播放链");
            }
            JsonObject playerStep = new JsonObject();
            playerStep.addProperty("method", "playerContent");
            playerStep.addProperty("flag", flag);
            playerStep.addProperty("id", episodeUrl);
            steps.add(playerStep);
            if (!TextUtils.isEmpty(flag) && !TextUtils.isEmpty(episodeUrl)) {
                long t = System.currentTimeMillis();
                try {
                    String raw = spider.playerContent(flag, episodeUrl, java.util.Collections.singletonList(flag));
                    playerStep.addProperty("costMs", System.currentTimeMillis() - t);
                    playerStep.addProperty("rawLength", raw == null ? 0 : raw.length());
                    if (TextUtils.isEmpty(raw)) {
                        playerStep.addProperty("ok", false);
                        playerStep.addProperty("error", "playerContent 空返回");
                    } else {
                        JsonObject obj = JsonParser.parseString(raw).getAsJsonObject();
                        playerStep.addProperty("ok", obj.has("url"));
                        playerStep.addProperty("hasUrl", obj.has("url"));
                        if (obj.has("parse")) playerStep.add("parse", obj.get("parse"));
                        if (!obj.has("url")) playerStep.addProperty("error", "playerContent 未返回 url");
                    }
                } catch (Throwable e) {
                    playerStep.addProperty("ok", false);
                    playerStep.addProperty("costMs", System.currentTimeMillis() - t);
                    playerStep.addProperty("error", String.valueOf(e));
                }
            } else {
                playerStep.addProperty("ok", false);
                playerStep.addProperty("error", "缺少 flag/episodeUrl，跳过 playerContent");
            }
        }

        JsonObject data = new JsonObject();
        data.addProperty("key", key);
        data.addProperty("siteName", site.getName());
        data.addProperty("full", full);
        data.add("steps", steps);
        int okCount = 0;
        for (JsonElement el : steps) if (el.getAsJsonObject().get("ok").getAsBoolean()) okCount++;
        data.addProperty("passed", okCount);
        data.addProperty("total", steps.size());
        // summary：机器可读布尔（批量模式判定通过），message：一句话结论（含失败原因定位）。
        boolean passed = okCount == steps.size();
        data.addProperty("summary", passed);
        StringBuilder msg = new StringBuilder();
        for (JsonElement el : steps) {
            JsonObject s = el.getAsJsonObject();
            if (s.get("ok").getAsBoolean()) continue;
            if (msg.length() > 0) msg.append("; ");
            msg.append(s.get("method").getAsString()).append(" 失败");
            if (s.has("error")) msg.append(": ").append(s.get("error").getAsString());
        }
        data.addProperty("message", passed ? "全部 " + steps.size() + " 步通过"
                : (msg.length() == 0 ? okCount + "/" + steps.size() + " 步通过" : msg.toString()));
        return data;
    }

    /** full 模式取搜索首条的 id，供 detailContent 使用。复用 play_vod 一致的 SiteApi 解析路径。 */
    private String firstSearchId(Site site, String wd) {
        try {
            com.fongmi.android.tv.bean.Result result =
                    com.fongmi.android.tv.api.SiteApi.searchContent(site, wd, false, "1");
            if (result != null && result.getList() != null && !result.getList().isEmpty()) {
                com.fongmi.android.tv.bean.Vod first = result.getList().get(0);
                return first == null ? "" : first.getId();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private JsonObject step(Spider spider, String method, JsonObject... params) {
        JsonObject merged = new JsonObject();
        for (JsonObject one : params) for (String k : one.keySet()) merged.add(k, one.get(k));
        long start = System.currentTimeMillis();
        JsonObject r = new JsonObject();
        r.addProperty("method", method);
        try {
            String raw = invokeSpider(spider, method, merged);
            r.addProperty("costMs", System.currentTimeMillis() - start);
            r.addProperty("rawLength", raw == null ? 0 : raw.length());
            if (TextUtils.isEmpty(raw)) {
                r.addProperty("ok", false);
                r.addProperty("error", "空返回（站点不可用或爬虫实现异常）");
                return r;
            }
            try {
                JsonObject obj = JsonParser.parseString(raw).getAsJsonObject();
                if (obj.has("list") && obj.get("list").isJsonArray()) r.addProperty("itemCount", obj.getAsJsonArray("list").size());
                else if (obj.has("class") && obj.get("class").isJsonArray()) r.addProperty("classCount", obj.getAsJsonArray("class").size());
                else if (!obj.has("url") && obj.entrySet().isEmpty()) {
                    r.addProperty("ok", false);
                    r.addProperty("error", "返回空 JSON 对象");
                    return r;
                }
            } catch (Exception e) {
                r.addProperty("ok", false);
                r.addProperty("error", "返回不是合法 JSON: " + e.getMessage());
                return r;
            }
            r.addProperty("ok", true);
        } catch (Throwable t) {
            r.addProperty("ok", false);
            r.addProperty("costMs", System.currentTimeMillis() - start);
            r.addProperty("error", String.valueOf(t));
        }
        return r;
    }

    private JsonObject kv(String key, String value) {
        JsonObject o = new JsonObject();
        o.addProperty(key, value);
        return o;
    }

    private JsonObject debugLogs(JsonObject args) {
        int lines = Math.max(0, parseInt(str(args, "lines", "200"), 200));
        long afterSeq = parseLong(str(args, "afterSeq", "-1"), -1);
        String category = str(args, "category");
        String grep = str(args, "grep", "").trim();
        String tag = str(args, "tag", "").trim();
        int context = Math.max(0, Math.min(50, parseInt(str(args, "context", "0"), 0)));
        boolean invert = "true".equalsIgnoreCase(str(args, "invert", "false"));
        boolean full = "full".equalsIgnoreCase(str(args, "source", "memory"));

        JsonObject data = new JsonObject();
        data.addProperty("enabled", DebugLogStore.isEnabled());
        data.addProperty("logVersion", DebugLogStore.version());
        data.addProperty("logGeneration", DebugLogStore.captureGeneration());
        data.addProperty("bytes", DebugLogStore.bytes());
        data.addProperty("size", DebugLogStore.size());
        data.addProperty("categories", DiagnosticCategories.summary(DebugLogStore.categories()));
        data.add("observedOrigins", GSON.toJsonTree(DebugLogStore.observedOrigins()));
        data.addProperty("grep", grep);
        data.addProperty("tag", tag);
        data.addProperty("context", context);
        data.addProperty("source", full ? "full" : "memory");

        List<String> all;
        if (full) {
            // 全量：读磁盘保留窗口(pinned + incident + 4 分段) + 内存窗口，突破 1MB 内存窗口限制。
            com.github.catvod.crawler.diagnostics.DiagnosticLogBuffer.Export export = DebugLogStore.export();
            try {
                all = dedupLogLines(readExportLines(export));
            } catch (Exception e) {
                throw new RuntimeException("读取全量日志失败: " + e.getMessage(), e);
            } finally {
                try { export.close(); } catch (Exception ignored) {}
            }
            data.addProperty("reset", false);
            data.addProperty("gap", false);
            data.addProperty("fullPartial", export.partial);
            // full 模式 seq 覆盖内存窗口仅供参考，主体来自磁盘分段/incident，无连续 seq。
            com.github.catvod.crawler.diagnostics.DiagnosticLogBuffer.Snapshot ref = DebugLogStore.incremental(-1, "", -1);
            data.addProperty("oldestSeq", ref == null ? -1 : ref.oldestSeq());
            data.addProperty("newestSeq", ref == null ? -1 : ref.newestSeq());
            if (ref != null) data.add("health", ref.health());
        } else {
            com.github.catvod.crawler.diagnostics.DiagnosticLogBuffer.Snapshot snapshot =
                    DebugLogStore.incremental(afterSeq, "", DebugLogStore.captureGeneration());
            if (snapshot == null) {
                data.addProperty("text", DebugLogStore.text());
                data.addProperty("lines", 0);
                data.addProperty("matched", 0);
                data.addProperty("reset", false);
                data.addProperty("gap", false);
                return data;
            }
            // 增量连续性：reset=采集代际变了/generation 不匹配，gap=中间有丢行，调用方据此决定是否重新全量拉。
            data.addProperty("reset", snapshot.reset());
            data.addProperty("gap", snapshot.gap());
            all = snapshot.lines();
            data.addProperty("oldestSeq", snapshot.oldestSeq());
            data.addProperty("newestSeq", snapshot.newestSeq());
            data.add("health", snapshot.health());
        }

        List<String> picked = new ArrayList<>();
        DiagnosticCategories.Category c = categoryCategory(category);
        String tagLower = tag.isEmpty() ? "" : tag.toLowerCase(Locale.ROOT);
        for (String line : all) {
            if (line.isEmpty()) continue;
            if (line.startsWith("# WebHTV AV diagnostics") || line.startsWith("# av-diag-health ")
                    || line.startsWith("# Pinned snapshots") || line.startsWith("# Retained timeline")
                    || line.startsWith("# av-diag-manifest ") || line.startsWith("# incident-")) continue; // export 头部/清单不参与过滤
            if (c != null) {
                String low = line.toLowerCase(Locale.ROOT);
                if (!low.contains(c.name().toLowerCase(Locale.ROOT)) && !low.contains(c.title)) continue;
            }
            if (!tagLower.isEmpty()) {
                String lineTag = logLineTag(line).toLowerCase(Locale.ROOT);
                if (!lineTag.contains(tagLower)) continue;
            }
            picked.add(line);
        }

        // grep：服务端过滤，避免把整堆日志抓回调用方再找
        List<String> result;
        int matched = picked.size();
        if (!grep.isEmpty()) {
            final java.util.regex.Pattern pattern = compileLogPattern(grep);
            boolean[] hit = new boolean[picked.size()];
            matched = 0;
            for (int i = 0; i < picked.size(); i++) {
                boolean m = pattern == null
                        ? picked.get(i).toLowerCase(Locale.ROOT).contains(grep.toLowerCase(Locale.ROOT))
                        : pattern.matcher(picked.get(i)).find();
                if (invert) m = !m;
                hit[i] = m;
                if (m) matched++;
            }
            result = new ArrayList<>();
            if (matched > 0) {
                boolean[] included = new boolean[picked.size()];
                for (int i = 0; i < picked.size(); i++) {
                    if (!hit[i]) continue;
                    int from = Math.max(0, i - context);
                    int to = Math.min(picked.size() - 1, i + context);
                    for (int j = from; j <= to; j++) included[j] = true;
                }
                for (int i = 0; i < picked.size(); i++) if (included[i]) result.add(picked.get(i));
            }
        } else {
            result = picked;
        }

        int from = Math.max(0, result.size() - lines);
        List<String> tail = result.subList(from, result.size());
        data.addProperty("text", String.join("\n", tail));
        data.addProperty("lines", tail.size());
        data.addProperty("matched", matched);
        return data;
    }

    /** 读取 export 流全部文本为行列表，限 16MB 防止异常文件撑爆内存。 */
    private static List<String> readExportLines(com.github.catvod.crawler.diagnostics.DiagnosticLogBuffer.Export export) throws java.io.IOException {
        java.io.InputStream in = export.input;
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0, read;
        while ((read = in.read(buf)) > 0) {
            total += read;
            if (total > 16 << 20) break;
            out.write(buf, 0, read);
        }
        String text = new String(out.toByteArray(), StandardCharsets.UTF_8);
        return Arrays.asList(text.split("\\R"));
    }

    /** export 同时含 pinned/memory 快照与磁盘 timeline，同一行会出现两次；按唯一 seq 去重保留首次。 */
    private static final java.util.regex.Pattern LOG_SEQ = java.util.regex.Pattern.compile("\\[logSeq=(\\d+)\\]");
    private static final java.util.regex.Pattern STRUCT_SEQ = java.util.regex.Pattern.compile("\\x22seq\\x22:(\\d+)");

    private static List<String> dedupLogLines(List<String> lines) {
        java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
        List<String> out = new ArrayList<>(lines.size());
        for (String line : lines) {
            String k = logSeqKey(line);
            if (k != null && !seen.add(k)) continue;
            out.add(line);
        }
        return out;
    }

    private static String logSeqKey(String line) {
        java.util.regex.Matcher m = LOG_SEQ.matcher(line);
        if (m.find()) return "n" + m.group(1);
        m = STRUCT_SEQ.matcher(line);
        if (m.find()) return "s" + m.group(1);
        return null;
    }

    /** 从日志行 "yyyy-MM-dd ... [thread] tag: message [logSeq=N]" 中提取 tag（": " 之前、"[thread] " 之后）。 */
    static String logLineTag(String line) {
        if (line == null) return "";
        int bracket = line.indexOf(']');
        int colon = line.indexOf(": ", bracket < 0 ? 0 : bracket);
        if (bracket < 0 || colon < 0) return "";
        return line.substring(bracket + 1, colon).trim();
    }

    /** grep 表达式编译：regex:前缀走正则；否则按 | 拆成多个字面量(任一命中)。非法正则回退为 null 走字面量匹配。 */
    static java.util.regex.Pattern compileLogPattern(String grep) {
        if (grep.startsWith("regex:")) {
            String re = grep.substring("regex:".length());
            if (re.isEmpty()) return null;
            try {
                return java.util.regex.Pattern.compile(re, java.util.regex.Pattern.CASE_INSENSITIVE);
            } catch (Exception e) {
                return java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(re), java.util.regex.Pattern.CASE_INSENSITIVE);
            }
        }
        String[] words = grep.split("\\|");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < words.length; i++) {
            String w = words[i].trim();
            if (w.isEmpty()) continue;
            if (sb.length() > 0) sb.append('|');
            sb.append(java.util.regex.Pattern.quote(w));
        }
        if (sb.length() == 0) return null;
        return java.util.regex.Pattern.compile(sb.toString(), java.util.regex.Pattern.CASE_INSENSITIVE);
    }

    private JsonObject debugSetCategory(JsonObject args) {
        boolean enabled = "true".equalsIgnoreCase(str(args, "enabled", "true"));
        List<DiagnosticCategories.Category> targets = new ArrayList<>();
        if ("true".equalsIgnoreCase(str(args, "all", "false"))) {
            targets.addAll(Arrays.asList(DiagnosticCategories.Category.values()));
        } else if (args.has("categories") && args.get("categories").isJsonArray()) {
            JsonArray arr = args.getAsJsonArray("categories");
            for (JsonElement el : arr) {
                DiagnosticCategories.Category c = categoryCategory(el.getAsString());
                if (c == null) throw new IllegalArgumentException("未知分类: " + el.getAsString() + "（playback/network/video/audio/subtitle/system/lab）");
                if (!targets.contains(c)) targets.add(c);
            }
        } else {
            String category = str(args, "category");
            DiagnosticCategories.Category c = categoryCategory(category);
            if (c == null) throw new IllegalArgumentException("未知分类: " + category + "（playback/network/video/audio/subtitle/system/lab；或传 categories 数组 / all=true）");
            targets.add(c);
        }
        if (targets.isEmpty()) throw new IllegalArgumentException("未指定要修改的分类");
        List<String> names = new ArrayList<>();
        for (DiagnosticCategories.Category c : targets) {
            DebugLogStore.setCategory(c, enabled);
            names.add(c.name());
        }
        JsonObject data = new JsonObject();
        data.addProperty("ok", true);
        data.addProperty("enabled", enabled);
        data.add("categoriesChanged", GSON.toJsonTree(names));
        data.addProperty("summary", DiagnosticCategories.summary(DebugLogStore.categories()));
        data.addProperty("message", "分类 " + String.join(",", names) + " 已" + (enabled ? "开启" : "关闭"));
        return data;
    }

    private JsonObject debugLogAdd(JsonObject args) {
        String tag = str(args, "tag", "mcp");
        String message = str(args, "message");
        DebugLogStore.addRaw(tag, message);
        return ok("已写入调试日志 [" + tag + "] " + message);
    }

    /** 在实验室环境执行任意命令并同步等待输出；常驻命令超时返回 stillRunning，不杀进程。 */
    private JsonObject labRun(JsonObject args) {
        String command = str(args, "command");
        if (TextUtils.isEmpty(command)) throw new IllegalArgumentException("command 不能为空");
        int timeoutMs = Math.max(1, Math.min(60000, parseInt(str(args, "timeoutMs", "15000"), 15000)));
        int maxChars = Math.max(512, Math.min(120000, parseInt(str(args, "maxChars", "12000"), 12000)));
        boolean killOnTimeout = "true".equalsIgnoreCase(str(args, "killOnTimeout", "false"));

        String itemName = str(args, "item");
        LabModels.Item item = findLabItem(itemName);
        boolean usingConfiguredItem = item != null;
        if (item == null) {
            item = new LabModels.Item();
            item.name = "mcp";
            item.runtime = "android";
        }
        String key = "mcp/" + UUID.randomUUID().toString();
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicReference<Integer> exitCode = new AtomicReference<>(null);
        LabRunner.OutputListener listener = new LabRunner.OutputListener() {
            @Override public void onOutput(String text) { /* 非阻塞：输出统一事后从 getLog 读 */ }
            @Override public void onExit(int code) { exitCode.set(code); done.countDown(); }
        };

        if (LabRunner.runCustom(App.get(), item, command, null, key, listener) == null)
            throw new IllegalStateException("实验室命令启动失败（见实验室日志）");

        boolean stillRunning = false;
        Integer code = null;
        try {
            stillRunning = !done.await(timeoutMs, TimeUnit.MILLISECONDS);
            code = exitCode.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            stillRunning = true;
        }
        if (stillRunning && killOnTimeout) LabRunner.stop(key);

        String fullOutput = LabRunner.getLog(key);
        boolean truncated = fullOutput.length() > maxChars;
        String output = truncated ? fullOutput.substring(fullOutput.length() - maxChars) : fullOutput;

        JsonObject data = new JsonObject();
        data.addProperty("ok", true);
        data.addProperty("command", command);
        data.addProperty("key", key);
        data.addProperty("item", item.name);
        data.addProperty("itemMatched", usingConfiguredItem);
        data.addProperty("stillRunning", stillRunning);
        if (stillRunning && code == null) data.add("exitCode", JsonNull.INSTANCE);
        else data.addProperty("exitCode", code == null ? -1 : code);
        data.addProperty("output", output);
        data.addProperty("truncated", truncated);
        return data;
    }

    /** 按条目名从当前生效的实验室配置里找 Item，找不到返回 null（由调用方回退最小环境）。 */
    private LabModels.Item findLabItem(String name) {
        if (TextUtils.isEmpty(name)) return null;
        java.util.List<LabModels.Item> pools = new ArrayList<>();
        LabModels.LabRoot root = LabConfig.get().getLabRoot();
        if (root != null && root.lists != null) pools.addAll(root.lists);
        try {
            java.util.List<LabModels.Item> imported = LabConfig.get().loadImported();
            if (imported != null) pools.addAll(imported);
        } catch (Exception ignored) {
        }
        for (LabModels.Item item : pools) {
            if (item == null || item.name == null) continue;
            if (item.name.equals(name) || item.name.equalsIgnoreCase(name)) return item;
        }
        return null;
    }

    // ---------------------------------------------------------------- 实验室配置编辑（等同铅笔编辑器）
    /** MCP 视角的 lab.json 固定位置：沙箱 root()/lab.json，与 readFile/writeFile 工具一致。 */
    private File labConfigFile() {
        return new File(root(), "lab.json");
    }

    /** 读取沙箱 root()/lab.json 文本。 */
    private String labConfigText() {
        File file = labConfigFile();
        if (!file.isFile()) throw new IllegalStateException("未找到 lab.json: " + file);
        try {
            return new String(java.nio.file.Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new RuntimeException("读取 lab.json 失败: " + e.getMessage(), e);
        }
    }

    private JsonObject labConfigGet(JsonObject args) {
        File file = labConfigFile();
        String text = labConfigText();
        int maxChars = parseInt(str(args, "maxChars", "0"), 0);
        boolean truncated = maxChars > 0 && text.length() > maxChars;
        JsonObject data = new JsonObject();
        data.addProperty("path", file.getAbsolutePath());
        data.addProperty("length", text.length());
        data.addProperty("truncated", truncated);
        data.addProperty("text", truncated ? text.substring(0, maxChars) : text);
        return data;
    }

    /** 写入 lab.json（本地化）并 reload；写入前备份原文件。 */
    private JsonObject labConfigWrite(String text) {
        if (TextUtils.isEmpty(text)) throw new IllegalArgumentException("配置内容为空");
        // 先验证 JSON 合法，避免写坏配置
        try {
            JsonParser.parseString(text).getAsJsonObject();
        } catch (Exception e) {
            throw new IllegalArgumentException("JSON 非法，拒绝写入: " + e.getMessage());
        }
        File target = labConfigFile();
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) throw new RuntimeException("无法创建目录: " + parent);
        if (target.isFile()) {
            try {
                java.nio.file.Files.copy(target.toPath(), new File(target.getAbsolutePath() + ".mcp.bak").toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception ignored) {
            }
        }
        try (java.io.OutputStreamWriter out = new java.io.OutputStreamWriter(new java.io.FileOutputStream(target), StandardCharsets.UTF_8)) {
            out.write(text);
            out.flush();
        } catch (Exception e) {
            throw new RuntimeException("写入 lab.json 失败: " + e.getMessage(), e);
        }
        LabConfig.get().setSource(LabConfig.SOURCE_LOCAL);
        LabConfig.get().setLocalPath(target.getAbsolutePath());
        LabConfig.get().reload(null);
        JsonObject data = new JsonObject();
        data.addProperty("ok", true);
        data.addProperty("path", target.getAbsolutePath());
        data.addProperty("backup", target.getAbsolutePath() + ".mcp.bak");
        data.addProperty("length", text.length());
        return data;
    }

    private JsonObject labConfigSet(JsonObject args) {
        return labConfigWrite(str(args, "text"));
    }

    /** 结构化局部修改：按 item 名定位，改字段或命令，避免整份重写。 */
    private JsonObject labConfigPatch(JsonObject args) {
        String itemName = str(args, "item");
        String action = str(args, "action", "").trim();
        if (TextUtils.isEmpty(itemName)) throw new IllegalArgumentException("item 不能为空");

        String text = labConfigText();
        JsonObject root;
        try {
            root = JsonParser.parseString(text).getAsJsonObject();
        } catch (Exception e) {
            throw new IllegalStateException("当前 lab.json 非法，无法 patch: " + e.getMessage());
        }
        com.google.gson.JsonArray lists = root.getAsJsonArray("lists");
        if (lists == null) throw new IllegalStateException("lab.json 缺少 lists 数组");

        JsonObject target = null;
        for (com.google.gson.JsonElement el : lists) {
            if (!el.isJsonObject()) continue;
            JsonObject obj = el.getAsJsonObject();
            com.google.gson.JsonElement n = obj.get("name");
            if (n != null && n.isJsonPrimitive() && itemName.equals(n.getAsString())) { target = obj; break; }
        }
        if (target == null) throw new IllegalArgumentException("未找到条目: " + itemName + "（可用 lab_config_get 查看条目名）");

        StringBuilder change = new StringBuilder();
        switch (action) {
            case "set_field": {
                String field = str(args, "field");
                String value = str(args, "value");
                if (TextUtils.isEmpty(field)) throw new IllegalArgumentException("set_field 需要 field");
                com.google.gson.JsonElement old = target.get(field);
                // 保持原字段类型：布尔/数字按原类型解析，其它一律字符串
                if (old != null && old.isJsonPrimitive()) {
                    com.google.gson.JsonPrimitive p = old.getAsJsonPrimitive();
                    if (p.isBoolean()) target.addProperty(field, "true".equalsIgnoreCase(value));
                    else if (p.isNumber()) target.addProperty(field, parseDouble(value, 0));
                    else target.addProperty(field, value);
                } else {
                    target.addProperty(field, value);
                }
                change.append("字段 ").append(field).append("=").append(value);
                break;
            }
            case "set_command": {
                String cid = str(args, "commandId");
                String cmd = str(args, "command");
                String name = str(args, "name");
                String desc = str(args, "description");
                if (TextUtils.isEmpty(cmd) && TextUtils.isEmpty(name) && TextUtils.isEmpty(desc))
                    throw new IllegalArgumentException("set_command 需要 command/name/description 至少一项");
                JsonObject command = findLabCommand(target, cid);
                if (command == null) throw new IllegalArgumentException("未找到命令 id=" + cid + "（可用 lab_config_get 查看）");
                if (!TextUtils.isEmpty(cmd)) command.addProperty("command", cmd);
                if (!TextUtils.isEmpty(name)) command.addProperty("name", name);
                if (!TextUtils.isEmpty(desc)) command.addProperty("description", desc);
                change.append("命令 ").append(cid).append(" 已更新");
                break;
            }
            case "add_command": {
                String commandJson = str(args, "commandJson");
                JsonObject command;
                if (!TextUtils.isEmpty(commandJson)) {
                    try { command = JsonParser.parseString(commandJson).getAsJsonObject(); }
                    catch (Exception e) { throw new IllegalArgumentException("commandJson 非法: " + e.getMessage()); }
                } else {
                    String cmd = str(args, "command");
                    String name = str(args, "name");
                    if (TextUtils.isEmpty(cmd) || TextUtils.isEmpty(name))
                        throw new IllegalArgumentException("add_command 需要 name 和 command（或 commandJson）");
                    command = new JsonObject();
                    command.addProperty("id", str(args, "commandId", "mcp_" + System.currentTimeMillis()));
                    command.addProperty("name", name);
                    command.addProperty("command", cmd);
                    String desc = str(args, "description");
                    if (!TextUtils.isEmpty(desc)) command.addProperty("description", desc);
                }
                com.google.gson.JsonArray commands = target.getAsJsonArray("commands");
                if (commands == null) { commands = new com.google.gson.JsonArray(); target.add("commands", commands); }
                commands.add(command);
                change.append("新增命令 ").append(command.get("id"));
                break;
            }
            case "remove_command": {
                String cid = str(args, "commandId");
                if (TextUtils.isEmpty(cid)) throw new IllegalArgumentException("remove_command 需要 commandId");
                com.google.gson.JsonArray commands = target.getAsJsonArray("commands");
                if (commands == null) throw new IllegalArgumentException("条目无 commands");
                boolean removed = false;
                for (int i = commands.size() - 1; i >= 0; i--) {
                    com.google.gson.JsonElement el = commands.get(i);
                    if (el.isJsonObject() && el.getAsJsonObject().get("id") != null
                            && cid.equals(el.getAsJsonObject().get("id").getAsString())) {
                        commands.remove(i);
                        removed = true;
                    }
                }
                if (!removed) throw new IllegalArgumentException("未找到命令 id=" + cid);
                change.append("删除命令 ").append(cid);
                break;
            }
            default:
                throw new IllegalArgumentException("未知 action: " + action + "（set_field/set_command/add_command/remove_command）");
        }

        JsonObject result = labConfigWrite(GSON.toJson(root));
        result.addProperty("item", itemName);
        result.addProperty("action", action);
        result.addProperty("change", change.toString());
        return result;
    }

    /** 在条目的 commands 数组里按 id 找命令对象。 */
    private JsonObject findLabCommand(JsonObject item, String cid) {
        com.google.gson.JsonArray commands = item.getAsJsonArray("commands");
        if (commands == null || TextUtils.isEmpty(cid)) return null;
        for (com.google.gson.JsonElement el : commands) {
            if (!el.isJsonObject()) continue;
            JsonObject obj = el.getAsJsonObject();
            com.google.gson.JsonElement id = obj.get("id");
            if (id != null && id.isJsonPrimitive() && cid.equals(id.getAsString())) return obj;
        }
        return null;
    }

    private double parseDouble(String value, double def) {
        try { return Double.parseDouble(value); } catch (Exception e) { return def; }
    }

    private DiagnosticCategories.Category categoryCategory(String name) {
        if (TextUtils.isEmpty(name)) return null;
        for (DiagnosticCategories.Category c : DiagnosticCategories.Category.values()) {
            if (c.name().equalsIgnoreCase(name) || c.title.equals(name)) return c;
        }
        return null;
    }

    // ================================================================ 软件诊断

    private JsonObject diagnose() {
        JsonObject data = new JsonObject();
        data.addProperty("appName", SERVER_NAME);
        data.addProperty("mcpVersion", SERVER_VERSION);
        data.addProperty("protocol", PROTOCOL);
        try { data.addProperty("appVersion", AppVersion.fullName()); } catch (Throwable e) { data.addProperty("appVersion", "unknown"); }
        try { data.addProperty("versionCode", BuildConfig.VERSION_CODE); } catch (Throwable ignored) {}
        try { data.addProperty("flavor", BuildConfig.FLAVOR); } catch (Throwable ignored) {}
        data.addProperty("device", Build.MANUFACTURER + " " + Build.MODEL);
        data.addProperty("android", "Android " + Build.VERSION.RELEASE + " (sdk " + Build.VERSION.SDK_INT + ")");
        data.addProperty("ip", Util.getIp());
        data.addProperty("foreground", App.isForeground());
        data.addProperty("currentActivity", App.activity() == null ? "" : App.activity().getClass().getName());
        // 主线程响应延迟：卡顿/ANR 的第一手证据
        try {
            final long[] latency = new long[1];
            final CountDownLatch latch = new CountDownLatch(1);
            long t = System.currentTimeMillis();
            App.post(() -> { latency[0] = System.currentTimeMillis() - t; latch.countDown(); });
            latch.await(2, TimeUnit.SECONDS);
            data.addProperty("mainThreadLatencyMs", latency[0] == 0 && latch.getCount() > 0 ? -1 : latency[0]);
        } catch (Throwable e) {
            data.addProperty("mainThreadLatencyMs", -1);
        }
        try {
            File fd = new File("/proc/self/fd");
            String[] list = fd.list();
            data.addProperty("openFdCount", list == null ? -1 : list.length);
        } catch (Throwable e) {
            data.addProperty("openFdCount", -1);
        }
        try {
            File cache = App.get().getCacheDir();
            data.addProperty("cacheFreeMb", cache.getFreeSpace() / 1024 / 1024);
        } catch (Throwable e) {
            data.addProperty("cacheFreeMb", -1);
        }

        VodConfig vod = VodConfig.get();
        JsonObject config = new JsonObject();
        config.addProperty("vodUrl", VodConfig.getUrl());
        config.addProperty("vodDesc", VodConfig.getDesc());
        config.addProperty("siteCount", vod.getSites().size());
        config.addProperty("parseCount", vod.getParses().size());
        config.addProperty("homeKey", vod.getHome().getKey());
        config.addProperty("homeName", vod.getHome().getName());
        config.addProperty("currentParse", vod.getParse().getName());
        config.add("flags", GSON.toJsonTree(vod.getFlags()));
        config.addProperty("proxyPort", vod.getProxyPort());
        config.addProperty("homeReady", vod.isHomeReady());
        data.add("config", config);

        try {
            JsonObject live = new JsonObject();
            live.addProperty("url", LiveConfig.getUrl());
            live.addProperty("desc", LiveConfig.getDesc());
            live.addProperty("loaded", LiveConfig.hasLoadedLives());
            live.addProperty("liveCount", LiveConfig.get().getLives().size());
            data.add("live", live);
        } catch (Throwable ignored) {}

        JsonObject debug = new JsonObject();
        debug.addProperty("enabled", DebugLogStore.isEnabled());
        debug.addProperty("verbose", DebugLogStore.isVerbose());
        debug.addProperty("logVersion", DebugLogStore.version());
        debug.addProperty("logGeneration", DebugLogStore.captureGeneration());
        debug.addProperty("bytes", DebugLogStore.bytes());
        debug.addProperty("categories", DiagnosticCategories.summary(DebugLogStore.categories()));
        data.add("debug", debug);

        try {
            Context ctx = App.get();
            data.addProperty("filesDir", ctx.getFilesDir().getAbsolutePath());
            data.addProperty("cacheDir", ctx.getCacheDir().getAbsolutePath());
        } catch (Throwable ignored) {}
        data.addProperty("sandboxRoot", root().getAbsolutePath());

        try {
            String crash = CrashReport.readRecent(App.get());
            data.addProperty("recentCrash", TextUtils.isEmpty(crash) ? "" : crash.substring(0, Math.min(crash.length(), 500)));
        } catch (Throwable ignored) {
            data.addProperty("recentCrash", "");
        }
        return data;
    }

    private JsonObject configDump(JsonObject args) {
        String type = str(args, "type", str(args, "name", "all")).toLowerCase(Locale.ROOT);
        JsonObject data = new JsonObject();
        if ("all".equals(type) || "vod".equals(type)) {
            VodConfig vod = VodConfig.get();
            JsonObject v = new JsonObject();
            v.addProperty("url", VodConfig.getUrl());
            v.addProperty("desc", VodConfig.getDesc());
            v.addProperty("cid", VodConfig.getCid());
            v.addProperty("proxyPort", vod.getProxyPort());
            v.add("sites", GSON.toJsonTree(siteSummary(vod.getSites())));
            v.add("parses", GSON.toJsonTree(parseSummary(vod.getParses())));
            v.addProperty("currentParse", vod.getParse().getName());
            v.add("flags", GSON.toJsonTree(vod.getFlags()));
            v.add("ads", GSON.toJsonTree(vod.getAds()));
            v.addProperty("ruleCount", vod.getRules().size());
            v.addProperty("hlsRuleCount", vod.getHlsRules().size());
            data.add("vod", v);
        }
        if ("all".equals(type) || "live".equals(type)) {
            try {
                JsonObject l = new JsonObject();
                l.addProperty("url", LiveConfig.getUrl());
                l.addProperty("desc", LiveConfig.getDesc());
                l.addProperty("loaded", LiveConfig.hasLoadedLives());
                l.addProperty("liveCount", LiveConfig.get().getLives().size());
                l.addProperty("home", LiveConfig.get().getHome() == null ? "" : LiveConfig.get().getHome().getName());
                data.add("live", l);
            } catch (Throwable e) { data.addProperty("liveError", String.valueOf(e)); }
        }
        if ("all".equals(type) || "wall".equals(type)) {
            try { data.addProperty("wall", VodConfig.get().getWall()); } catch (Throwable e) {}
        }
        return data;
    }

    private List<JsonObject> siteSummary(List<Site> sites) {
        List<JsonObject> list = new ArrayList<>();
        for (Site s : sites) {
            JsonObject o = new JsonObject();
            o.addProperty("key", s.getKey());
            o.addProperty("name", s.getName());
            o.addProperty("api", s.getApi());
            o.addProperty("type", s.getType());
            o.addProperty("jar", s.getJar());
            o.addProperty("searchable", s.getSearchable());
            list.add(o);
        }
        return list;
    }

    private List<JsonObject> parseSummary(List<Parse> parses) {
        List<JsonObject> list = new ArrayList<>();
        for (Parse p : parses) {
            JsonObject o = new JsonObject();
            o.addProperty("name", p.getName());
            o.addProperty("type", p.getType());
            o.addProperty("url", p.getUrl());
            o.add("flag", GSON.toJsonTree(p.getExt() == null ? new ArrayList<>() : p.getExt().getFlag()));
            list.add(o);
        }
        return list;
    }

    private JsonObject settingGet(JsonObject args) {
        String key = str(args, "key", str(args, "name"));
        if (TextUtils.isEmpty(key)) throw new IllegalArgumentException("key 不能为空");
        JsonObject all = settingValues();
        String lower = key.toLowerCase(Locale.ROOT);
        JsonObject matched = new JsonObject();
        for (String k : all.keySet()) {
            if (k.toLowerCase(Locale.ROOT).contains(lower) || lower.contains(k.toLowerCase(Locale.ROOT))) {
                matched.add(k, all.get(k));
            }
        }
        if (matched.size() == 0) throw new IllegalArgumentException("未找到设置项: " + key + "（用 setting_dump 查看全部）");
        return matched;
    }

    private JsonObject settingDump() {
        return settingValues();
    }

    /** 修改一个白名单设置项并立即生效，返回变更前后值。 */
    private JsonObject settingSet(JsonObject args) {
        String key = str(args, "key", str(args, "name")).trim();
        if (TextUtils.isEmpty(key)) throw new IllegalArgumentException("key 不能为空");
        if (!args.has("value") || args.get("value").isJsonNull()) throw new IllegalArgumentException("value 不能为空");
        JsonElement value = args.get("value");
        JsonObject before = settingValues();
        if (!before.has(key)) throw new IllegalArgumentException("不支持的设置项: " + key + "（可写的键见 setting_set 工具描述）");
        String raw = value.isJsonPrimitive() ? value.getAsString() : "";
        switch (key) {
            case "debugLog": Setting.putDebugLog(boolArg(raw)); break;
            case "devMcp": Setting.putDevMcp(boolArg(raw)); break;
            case "adblock": Setting.putAdblock(boolArg(raw)); break;
            case "incognito": Setting.putIncognito(boolArg(raw)); break;
            case "cspWarmup": Setting.putCspWarmup(boolArg(raw)); break;
            case "webHomeExtension": Setting.putWebHomeExtension(boolArg(raw)); break;
            case "compactEpisodeTitle": Setting.putCompactEpisodeTitle(boolArg(raw)); break;
            case "playbackArtworkWall": Setting.putPlaybackArtworkWall(boolArg(raw)); break;
            case "siteMode": Setting.putSiteMode(intArg(raw)); break;
            case "syncMode": Setting.putSyncMode(intArg(raw)); break;
            case "themeMode": Setting.putThemeMode(intArg(raw)); break;
            case "ua": Setting.putUa(raw); break;
            case "doh": Setting.putDoh(raw); break;
            default: throw new IllegalArgumentException("不支持的设置项: " + key + "（可写的键见 setting_set 工具描述）");
        }
        JsonObject afterAll = settingValues();
        JsonObject data = new JsonObject();
        data.addProperty("ok", true);
        data.addProperty("key", key);
        data.add("before", before.get(key));
        data.add("after", afterAll.get(key));
        if ("devMcp".equals(key) && !boolArg(raw)) data.addProperty("note", "已关闭 MCP 开关，后续 MCP 请求将返回 403；可用 /mcp/enable 或本工具重新开启");
        return data;
    }

    private boolean boolArg(String raw) {
        String v = raw == null ? "" : raw.trim();
        if ("true".equalsIgnoreCase(v) || "1".equals(v)) return true;
        if ("false".equalsIgnoreCase(v) || "0".equals(v)) return false;
        // 严格校验：非法值（如 "xyz"）若静默当 false，会把原本 true 的设置悄悄改掉。
        throw new IllegalArgumentException("value 需要布尔值（true/false 或 1/0），实际=" + raw);
    }

    private int intArg(String raw) {
        try { return Integer.parseInt(raw.trim()); }
        catch (Exception e) { throw new IllegalArgumentException("value 需要整数，实际=" + raw); }
    }

    private JsonObject settingValues() {
        JsonObject o = new JsonObject();
        put(o, "debugLog", () -> Setting.isDebugLog());
        put(o, "devMcp", () -> Setting.isDevMcp());
        put(o, "language", () -> Setting.getLanguage());
        put(o, "uiScale", () -> Setting.getUiScale());
        put(o, "siteMode", () -> Setting.getSiteMode());
        put(o, "syncMode", () -> Setting.getSyncMode());
        put(o, "incognito", () -> Setting.isIncognito());
        put(o, "adblock", () -> Setting.isAdblock());
        put(o, "themeMode", () -> Setting.getThemeMode());
        put(o, "themeColor", () -> Setting.getThemeColor());
        put(o, "dynamicColor", () -> Setting.getDynamicColor());
        put(o, "wall", () -> Setting.getWall());
        put(o, "wallType", () -> Setting.getWallType());
        put(o, "ua", () -> Setting.getUa());
        put(o, "doh", () -> Setting.getDoh());
        put(o, "reset", () -> Setting.getReset());
        put(o, "cspWarmup", () -> Setting.isCspWarmup());
        put(o, "webHomeExtension", () -> Setting.isWebHomeExtension());
        put(o, "compactEpisodeTitle", () -> Setting.isCompactEpisodeTitle());
        put(o, "playbackArtworkWall", () -> Setting.isPlaybackArtworkWall());
        put(o, "tmdbReady", () -> Setting.isTmdbReady());
        put(o, "aiConfigReady", () -> Setting.isAiConfigReady());
        return o;
    }

    private interface ValueSupplier { Object get(); }

    private void put(JsonObject o, String key, ValueSupplier supplier) {
        try {
            Object v = supplier.get();
            if (v == null) o.add(key, com.google.gson.JsonNull.INSTANCE);
            else if (v instanceof Number) o.addProperty(key, (Number) v);
            else if (v instanceof Boolean) o.addProperty(key, (Boolean) v);
            else o.addProperty(key, String.valueOf(v));
        } catch (Throwable e) {
            o.addProperty(key, "<error:" + e.getMessage() + ">");
        }
    }

    private JsonObject appState() {
        JsonObject data = new JsonObject();
        data.addProperty("foreground", App.isForeground());
        data.addProperty("currentActivity", App.activity() == null ? "" : App.activity().getClass().getName());
        data.addProperty("uptimeMs", System.currentTimeMillis() - App.time());
        try {
            Activity a = App.activity();
            data.addProperty("activityFinishing", a != null && a.isFinishing());
            data.addProperty("activityDestroyed", a != null && a.isDestroyed());
        } catch (Throwable ignored) {}
        Runtime rt = Runtime.getRuntime();
        data.addProperty("heapUsedMb", (rt.totalMemory() - rt.freeMemory()) / 1024 / 1024);
        data.addProperty("heapMaxMb", rt.maxMemory() / 1024 / 1024);
        data.addProperty("webViewCount", findWebViews().size());
        return data;
    }

    private JsonObject playbackState() {
        JsonObject data = new JsonObject();
        return onMain(() -> {
            com.fongmi.android.tv.player.PlayerManager pm = com.fongmi.android.tv.playback.PlaybackRuntime.currentPlayer();
            if (pm == null) {
                data.addProperty("active", false);
                data.addProperty("message", "当前没有活跃播放器（未在播放或未创建播放服务）");
                return data;
            }
            data.addProperty("active", true);
            data.addProperty("kernel", safeGet(pm::getPlayerText));
            data.addProperty("traceId", safeGet(pm::getPlaybackTraceId));
            // key 是播放会话归属令牌（PlaybackActivity.isOwner 比较的就是它）。playback_start 直接用内核
            // 起播后，需对比此 key 与播放页 getHistoryKey，确认页面是否认领（否则无画面、进度不落库）。
            data.addProperty("key", safeGet(pm::getKey));
            data.addProperty("url", safeGet(pm::getUrl));
            int state = pm.getPlaybackState();
            data.addProperty("state", state);
            data.addProperty("stateText", playbackStateText(state));
            data.addProperty("playing", pm.isPlaying());
            data.addProperty("positionMs", pm.getPosition());
            data.addProperty("durationMs", pm.getDuration());
            data.addProperty("bufferedPercent", pm.getBufferedPercentage());
            data.addProperty("videoWidth", pm.getVideoWidth());
            data.addProperty("videoHeight", pm.getVideoHeight());
            data.addProperty("decode", safeGet(pm::getDecodeText));
            data.addProperty("startupSummary", safeGet(pm::getStartupSummary));
            data.addProperty("slowestStartupStage", safeGet(pm::getSlowestStartupStage));
            data.addProperty("firstFrameMs", pm.getFirstFrameMs());
            data.addProperty("firstFrameReached", pm.getFirstFrameMs() >= 0);
            data.addProperty("droppedFrames", pm.getDroppedFrames());
            data.addProperty("rebufferCount", pm.getRebufferCount());
            data.addProperty("rebufferTotalMs", pm.getRebufferTotalMs());
            data.addProperty("renderDiagnostics", safeGet(pm::getRenderDiagnostics));
            try {
                // 不同 media3 版本 API 不一致，用反射只读获取最后一次播放错误。
                androidx.media3.common.Player player = pm.getPlayer();
                if (player != null) {
                    java.lang.reflect.Method m = player.getClass().getMethod("getPlaybackException");
                    Object err = m.invoke(player);
                    data.addProperty("hasError", err != null);
                    if (err != null) {
                        data.addProperty("lastError", String.valueOf(err));
                        // errorCount 无稳定公开字段：有错误记 1，无错误记 0，避免臆造累计值。
                        data.addProperty("errorCount", 1);
                    } else {
                        data.addProperty("errorCount", 0);
                    }
                } else {
                    data.addProperty("hasError", false);
                    data.addProperty("errorCount", 0);
                }
            } catch (Throwable ignored) {
                data.addProperty("hasError", false);
                data.addProperty("errorCount", 0);
            }
            return data;
        });
    }

    private String playbackStateText(int state) {
        switch (state) {
            case 1: return "IDLE";
            case 2: return "BUFFERING";
            case 3: return "READY";
            case 4: return "ENDED";
            default: return "UNKNOWN(" + state + ")";
        }
    }

    private String safeGet(java.util.function.Supplier<String> supplier) {
        try {
            String v = supplier.get();
            return v == null ? "" : v;
        } catch (Throwable t) {
            return "";
        }
    }

    private JsonObject startupTimeline() {
        JsonObject data = new JsonObject();
        long uptime = System.currentTimeMillis() - App.time();
        data.addProperty("processUptimeMs", uptime);
        data.addProperty("appVersion", BuildConfig.VERSION_NAME);
        data.addProperty("versionCode", BuildConfig.VERSION_CODE);
        data.addProperty("foreground", App.isForeground());
        data.addProperty("currentActivity", App.activity() == null ? "" : App.activity().getClass().getName());
        data.addProperty("configReady", VodConfig.get().isHomeReady());
        data.addProperty("siteCount", VodConfig.get().getSites().size());
        data.addProperty("debugLogEnabled", DebugLogStore.isEnabled());
        // 从 debug 日志里摘出启动阶段记录，作为冷启动里程碑的证据
        try {
            List<String> startup = new ArrayList<>();
            for (String line : DebugLogStore.snapshot()) {
                if (line.contains("startup") || line.contains("playback-flow")) startup.add(line);
            }
            int from = Math.max(0, startup.size() - 60);
            data.addProperty("startupLog", String.join("\n", startup.subList(from, startup.size())));
            data.addProperty("startupLogLines", startup.size() - from);
        } catch (Throwable e) {
            data.addProperty("startupLogError", String.valueOf(e));
        }
        return data;
    }

    private JsonObject threadDump(JsonObject args) {
        int max = parseInt(str(args, "maxThreads", "40"), 40);
        if (max <= 0) max = 40;
        JsonObject data = new JsonObject();
        Map<Thread, StackTraceElement[]> all = Thread.getAllStackTraces();
        data.addProperty("totalThreads", all.size());
        JsonArray arr = new JsonArray();
        Thread main = null;
        for (Thread t : all.keySet()) if (t != null && "main".equals(t.getName())) { main = t; break; }
        if (main != null) {
            JsonObject o = threadInfo(main, all.get(main), max);
            o.addProperty("main", true);
            arr.add(o);
        }
        for (Map.Entry<Thread, StackTraceElement[]> e : all.entrySet()) {
            if (arr.size() >= max) break;
            Thread t = e.getKey();
            if (t == null || (main != null && t == main)) continue;
            arr.add(threadInfo(t, e.getValue(), 12));
        }
        data.add("threads", arr);
        data.addProperty("truncated", all.size() + 1 > max + 1);
        return data;
    }

    private JsonObject threadInfo(Thread t, StackTraceElement[] stack, int maxFrames) {
        JsonObject o = new JsonObject();
        o.addProperty("name", t.getName());
        o.addProperty("id", t.getId());
        o.addProperty("priority", t.getPriority());
        o.addProperty("state", t.getState().name());
        o.addProperty("daemon", t.isDaemon());
        StringBuilder sb = new StringBuilder();
        if (stack != null) {
            int n = Math.min(maxFrames, stack.length);
            for (int i = 0; i < n; i++) sb.append("  at ").append(stack[i]).append('\n');
            if (n < stack.length) sb.append("  ... ").append(stack.length - n).append(" more");
        }
        o.addProperty("stack", sb.toString());
        return o;
    }

    private JsonObject crashLogs(JsonObject args) {
        int lines = Math.max(0, parseInt(str(args, "lines", "120"), 120));
        JsonObject data = new JsonObject();
        String crash = null;
        try { crash = CrashReport.readRecent(App.get()); } catch (Throwable e) { data.addProperty("readError", String.valueOf(e)); }
        if (TextUtils.isEmpty(crash)) {
            data.addProperty("found", false);
            data.addProperty("message", "没有最近的崩溃日志");
            return data;
        }
        data.addProperty("found", true);
        String[] all = crash.split("\\r?\\n");
        // 结构化解析 CrashLogText 的 key=value 头
        for (String line : all) {
            int eq = line.indexOf('=');
            if (eq <= 0 || line.startsWith("---")) continue;
            String key = line.substring(0, eq);
            String value = line.substring(eq + 1);
            if ("appVersion".equals(key) || "wallTime".equals(key) || "elapsedMs".equals(key)
                    || "process".equals(key) || "pid".equals(key) || "thread".equals(key)
                    || "javaClass".equals(key) || "message".equals(key) || "device".equals(key)
                    || "system".equals(key)) {
                data.addProperty(key, value);
            }
        }
        int from = Math.max(0, all.length - lines);
        data.addProperty("lines", all.length - from);
        data.addProperty("text", String.join("\n", Arrays.copyOfRange(all, from, all.length)));
        return data;
    }

    private JsonObject httpProbe(JsonObject args) {
        String url = str(args, "url");
        if (TextUtils.isEmpty(url)) throw new IllegalArgumentException("url 不能为空");
        int timeout = parseInt(str(args, "timeoutMs", "8000"), 8000);
        int maxBytes = parseInt(str(args, "maxBytes", "2048"), 2048);
        JsonObject data = new JsonObject();
        data.addProperty("url", url);
        long start = System.currentTimeMillis();
        Call call = OkHttp.newCall(OkHttp.client(timeout), url);
        try (okhttp3.Response response = call.execute()) {
            data.addProperty("costMs", System.currentTimeMillis() - start);
            data.addProperty("code", response.code());
            data.addProperty("ok", response.isSuccessful());
            JsonObject headers = new JsonObject();
            for (String name : response.headers().names()) headers.addProperty(name, response.header(name));
            data.add("headers", headers);
            String body = "";
            if (response.body() != null) {
                // 只读 maxBytes 字节：maxBytes 是「最多下载多少」，不只是「返回多少」。
                // 用 body().string() 会把大文件/无限流整个读进内存造成 OOM。
                okio.BufferedSource src = response.body().source();
                try {
                    body = src.readUtf8((long) Math.max(0, maxBytes));
                } catch (Exception ignored) {
                    body = "";
                }
                data.addProperty("bodyTruncated", response.body().contentLength() > maxBytes);
            }
            data.addProperty("bodySample", body);
        } catch (Throwable t) {
            data.addProperty("ok", false);
            data.addProperty("costMs", System.currentTimeMillis() - start);
            data.addProperty("error", String.valueOf(t));
            data.addProperty("stack", stackTrace(t));
        }
        return data;
    }

    // ================================================================ WebView

    private JsonObject webviewOpen(JsonObject args) {
        String url = str(args, "url");
        if (TextUtils.isEmpty(url)) throw new IllegalArgumentException("url 不能为空");
        CatWebview.open(url);
        return ok("已打开: " + url);
    }
    /**
     * WebView 及其所在 View 树只能在主线程访问。MCP 请求跑在 NanoHttpd 工作线程，
     * 这里统一 post 到主线程执行并等待结果，避免 "A WebView method was called on thread ..." 崩溃。
     */
    private <T> T onMain(java.util.concurrent.Callable<T> task) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                return task.call();
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
        final AtomicReference<T> value = new AtomicReference<>();
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final CountDownLatch latch = new CountDownLatch(1);
        App.post(() -> {
            try {
                value.set(task.call());
            } catch (Throwable t) {
                error.set(t);
            } finally {
                latch.countDown();
            }
        });
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new RuntimeException("等待主线程 WebView 操作超时");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("等待主线程 WebView 操作被中断", e);
        }
        if (error.get() != null) {
            if (error.get() instanceof RuntimeException) throw (RuntimeException) error.get();
            throw new RuntimeException(error.get());
        }
        return value.get();
    }

    private List<WebView> findWebViews() {
        return onMain(() -> {
            List<WebView> result = new ArrayList<>();
            Activity a = App.activity();
            if (a == null) return result;
            View root = a.getWindow().getDecorView().getRootView();
            collectWebViews(root, result);
            return result;
        });
    }

    private void collectWebViews(View view, List<WebView> out) {
        if (view instanceof WebView) out.add((WebView) view);
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) collectWebViews(group.getChildAt(i), out);
        }
    }

    private WebView pickWebView(int index) {
        List<WebView> views = findWebViews();
        if (views.isEmpty()) throw new IllegalStateException("当前 Activity 没有 WebView（可先 webview_open 打开一个页面）");
        if (index < 0 || index >= views.size()) throw new IllegalArgumentException("index 越界: " + index + "，当前 WebView 数=" + views.size());
        return views.get(index);
    }

    private JsonObject webviewList(JsonObject args) {
        return onMain(() -> {
            List<WebView> views = findWebViews();
            JsonArray arr = new JsonArray();
            for (int i = 0; i < views.size(); i++) {
                WebView w = views.get(i);
                JsonObject o = new JsonObject();
                o.addProperty("index", i);
                o.addProperty("url", w.getUrl() == null ? "" : w.getUrl());
                o.addProperty("title", w.getTitle() == null ? "" : w.getTitle());
                o.addProperty("visible", w.getVisibility() == View.VISIBLE);
                o.addProperty("canGoBack", w.canGoBack());
                arr.add(o);
            }
            JsonObject data = new JsonObject();
            Activity a = App.activity();
            data.addProperty("activity", a == null ? "" : a.getClass().getName());
            data.addProperty("count", views.size());
            data.add("webviews", arr);
            return data;
        });
    }


    private JsonObject webviewRunJs(JsonObject args) {
        String script = str(args, "script");
        if (TextUtils.isEmpty(script)) throw new IllegalArgumentException("script 不能为空");
        int index = parseInt(str(args, "index", "0"), 0);
        final WebView web = pickWebView(index);
        long timeout = parseLong(str(args, "timeoutMs", "5000"), 5000);
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> result = new AtomicReference<>("");
        final AtomicReference<Throwable> error = new AtomicReference<>();
        App.post(() -> {
            try {
                web.evaluateJavascript(script, value -> {
                    result.set(value);
                    latch.countDown();
                });
            } catch (Throwable t) {
                error.set(t);
                latch.countDown();
            }
        });
        try {
            if (!latch.await(timeout, TimeUnit.MILLISECONDS)) {
                JsonObject data = new JsonObject();
                data.addProperty("ok", false);
                data.addProperty("error", "evaluateJavascript 超时（页面可能在加载或 JS 未回调）");
                return data;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("等待 JS 结果被中断", e);
        }
        JsonObject data = new JsonObject();
        if (error.get() != null) {
            data.addProperty("ok", false);
            data.addProperty("error", String.valueOf(error.get()));
        } else {
            data.addProperty("ok", true);
            data.addProperty("script", script);
            data.addProperty("result", result.get());
        }
        return data;
    }

    private JsonObject getPageSource(JsonObject args) {
        int index = parseInt(str(args, "index", "0"), 0);
        final WebView web = pickWebView(index);
        long timeout = parseLong(str(args, "timeoutMs", "5000"), 5000);
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> html = new AtomicReference<>("");
        App.post(() -> {
            try {
                web.evaluateJavascript("document.documentElement.outerHTML", value -> {
                    html.set(unquoteJs(value));
                    latch.countDown();
                });
            } catch (Throwable t) {
                latch.countDown();
            }
        });
        try {
            if (!latch.await(timeout, TimeUnit.MILLISECONDS)) throw new RuntimeException("读取页面源码超时");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("等待页面源码被中断", e);
        }
        JsonObject data = new JsonObject();
        data.addProperty("url", onMain(() -> web.getUrl() == null ? "" : web.getUrl()));
        data.addProperty("html", html.get());
        data.addProperty("length", html.get().length());
        return data;
    }

    private JsonObject webviewNavigate(JsonObject args) {
        String url = str(args, "url");
        if (TextUtils.isEmpty(url)) throw new IllegalArgumentException("url 不能为空");
        int index = parseInt(str(args, "index", "0"), 0);
        final WebView web = pickWebView(index);
        final String target = url;
        App.post(() -> web.loadUrl(target));
        return ok("已导航到: " + url);
    }

    private String unquoteJs(String value) {
        if (value == null) return "";
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            try {
                return GSON.fromJson(value, String.class);
            } catch (Exception e) {
                return value.substring(1, value.length() - 1).replace("\\\"", "\"").replace("\\n", "\n");
            }
        }
        return value;
    }

    // ================================================================ 文件沙箱

    private File root() {
        return new File("/storage/emulated/0/WebHTV");
    }

    private File resolve(String path) {
        if (TextUtils.isEmpty(path)) path = "";
        File file = new File(path);
        // 相对路径以 WebHTV 为基准（截图/像素落点）；绝对路径不再限制沙箱，
        // 允许读写设备任意可达路径（如 /storage/emulated/0/WebHTV/tmp 下的脚本）。
        // MCP 默认关闭且仅供开发调试，调用方需自行确认目标路径。
        if (!file.isAbsolute()) file = new File(root(), path);
        return absolute(file);
    }

    private File absolute(File file) {
        try { return file.getCanonicalFile(); } catch (Exception e) { return file.getAbsoluteFile(); }
    }

    private JsonObject listFiles(JsonObject args) {
        File dir = resolve(str(args, "path"));
        JsonArray items = new JsonArray();
        boolean recursive = "true".equalsIgnoreCase(str(args, "recursive", "false"));
        if (recursive) listRecursive(dir, items, 0);
        else {
            File[] children = dir.listFiles();
            if (children != null) {
                Arrays.sort(children, Comparator.comparing(File::getName));
                for (File f : children) items.add(fileItem(f));
            }
        }
        JsonObject data = new JsonObject();
        data.addProperty("path", dir.getAbsolutePath());
        data.addProperty("count", items.size());
        data.add("items", items);
        return data;
    }

    private void listRecursive(File dir, JsonArray out, int depth) {
        if (depth > 8) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        Arrays.sort(children, Comparator.comparing(File::getName));
        for (File f : children) {
            out.add(fileItem(f));
            if (f.isDirectory()) listRecursive(f, out, depth + 1);
        }
    }

    private JsonObject fileItem(File f) {
        JsonObject item = new JsonObject();
        item.addProperty("name", f.getName());
        item.addProperty("path", f.getAbsolutePath());
        item.addProperty("dir", f.isDirectory());
        item.addProperty("size", f.isFile() ? f.length() : 0);
        item.addProperty("modified", f.lastModified());
        return item;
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
        data.addProperty("size", file.length());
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
        data.addProperty("totalLines", countLines(file));
        data.add("lines", GSON.toJsonTree(lines));
        return data;
    }

    private int countLines(File file) {
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            int n = 0;
            while (br.readLine() != null) n++;
            return n;
        } catch (Exception e) {
            return -1;
        }
    }

    private JsonObject writeFile(JsonObject args, boolean createOnly) {
        File file = resolve(str(args, "path"));
        if (createOnly && file.exists()) throw new IllegalArgumentException("文件已存在: " + file);
        File parent = file.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) throw new RuntimeException("无法创建目录: " + parent);
        // 原子写：先写临时文件再 rename，避免并发读时看到截断到一半的文件。
        File tmp = new File(file.getParentFile(), file.getName() + ".mcp-tmp-" + java.util.UUID.randomUUID());
        try (java.io.OutputStreamWriter fw = new java.io.OutputStreamWriter(new java.io.FileOutputStream(tmp), StandardCharsets.UTF_8)) {
            fw.write(str(args, "content"));
        } catch (Exception e) {
            try { tmp.delete(); } catch (Exception ignored) {}
            throw new RuntimeException("写入失败: " + e.getMessage(), e);
        }
        if (!tmp.renameTo(file)) {
            boolean replaced = false;
            try { replaced = file.delete() && tmp.renameTo(file); } catch (Exception ignored) {}
            if (!replaced) {
                try { tmp.delete(); } catch (Exception ignored) {}
                throw new RuntimeException("写入失败: 无法替换目标文件 " + file);
            }
        }
        return ok("已写入: " + file.getAbsolutePath() + " (" + file.length() + " 字节)");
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
        // 所有 edits 的行号都按「原始文件」计：先校验全部范围，再按 from 降序应用。
        // 若按数组顺序应用，前一段合并/删除行会让后续段的原始行号错位（实测 E 行被覆盖丢失）。
        List<int[]> ranges = new ArrayList<>();
        List<String> replacements = new ArrayList<>();
        for (JsonElement el : edits) {
            if (!el.isJsonObject()) continue;
            JsonObject e = el.getAsJsonObject();
            int from = parseInt(str(e, "from"), 0);
            int to = parseInt(str(e, "to"), from);
            if (from < 1 || to < from || to > lines.size()) throw new IllegalArgumentException("编辑范围越界: " + from + "-" + to);
            ranges.add(new int[]{from, to});
            replacements.add(str(e, "content"));
        }
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < ranges.size(); i++) order.add(i);
        order.sort((a, b) -> Integer.compare(ranges.get(b)[0], ranges.get(a)[0]));
        for (int idx : order) {
            int from = ranges.get(idx)[0], to = ranges.get(idx)[1];
            lines.set(from - 1, replacements.get(idx));
            for (int i = to - 1; i >= from; i--) lines.remove(i);
        }
        // 原子写：先写同目录临时文件再 rename，避免 FileOutputStream 截断原文件到写完之间
        // 的窗口被并发读线程看到空文件（实测 5 线程并发编辑会读到 0 行报"编辑范围越界"）。
        File tmp = new File(file.getParentFile(), file.getName() + ".mcp-" + java.util.UUID.randomUUID() + ".tmp");
        try {
            try (java.io.OutputStreamWriter fw = new java.io.OutputStreamWriter(new java.io.FileOutputStream(tmp), StandardCharsets.UTF_8)) {
                for (String line : lines) fw.write(line + "\n");
            }
            if (!tmp.renameTo(file)) {
                // 部分文件系统不允许 rename 覆盖已存在文件：删旧再 rename（窗口极小，仍优于截断写）。
                if (!file.delete() || !tmp.renameTo(file)) throw new java.io.IOException("rename failed");
            }
        } catch (Exception e) {
            try { if (tmp.exists()) tmp.delete(); } catch (Exception ignored) {}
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

    // ================================================================ MCP 接管增强（源管理/播放/壳/WebView 诊断/截图）
/** 列出观看历史，用于核对历史 cid/siteKey/vodId 是否正确。 */
    private JsonObject historyList(JsonObject args) {
        int limitRaw = parseInt(str(args, "limit", "50"), 50);
        final int limit = (limitRaw <= 0 || limitRaw > 200) ? 50 : limitRaw;
        String keyword = str(args, "keyword", "").trim();
        boolean cidGiven = args.has("cid") && !args.get("cid").isJsonNull();
        int cid = cidGiven ? parseInt(str(args, "cid", ""), -1) : com.fongmi.android.tv.api.config.VodConfig.getCid();
        return onMain(() -> {
            java.util.List<com.fongmi.android.tv.bean.History> all = cidGiven
                    ? com.fongmi.android.tv.bean.History.get(cid)
                    : com.fongmi.android.tv.bean.History.getForDisplay();
            JsonArray items = new JsonArray();
            int matched = 0;
            if (all != null) {
                for (com.fongmi.android.tv.bean.History h : all) {
                    if (h == null) continue;
                    String name = h.getVodName() == null ? "" : h.getVodName();
                    if (!keyword.isEmpty() && !name.toLowerCase(java.util.Locale.ROOT).contains(keyword.toLowerCase(java.util.Locale.ROOT))) continue;
                    if (items.size() >= limit) { matched++; continue; }
                    JsonObject o = new JsonObject();
                    o.addProperty("key", h.getKey() == null ? "" : h.getKey());
                    o.addProperty("vodName", name);
                    o.addProperty("episodeName", h.getVodRemarks() == null ? "" : h.getVodRemarks());
                    o.addProperty("siteKey", h.getSiteKey() == null ? "" : h.getSiteKey());
                    o.addProperty("siteName", h.getSiteName() == null ? "" : h.getSiteName());
                    o.addProperty("vodId", h.getVodId() == null ? "" : h.getVodId());
                    o.addProperty("cid", h.getCid());
                    o.addProperty("position", h.getPosition());
                    o.addProperty("updateTime", h.getUpdateTime());
                    items.add(o);
                    matched++;
                }
            }
            JsonObject data = new JsonObject();
            data.addProperty("cid", cid);
            data.addProperty("keyword", keyword);
            data.addProperty("limit", limit);
            data.addProperty("count", items.size());
            data.addProperty("matched", matched);
            data.add("items", items);
            return data;
        });
    }

    /** 从观看历史续播，复用历史页点击的同一入口。 */
    private JsonObject historyOpen(JsonObject args) {
        String key = str(args, "key", "").trim();
        String name = str(args, "name", "").trim();
        if (key.isEmpty() && name.isEmpty()) throw new IllegalStateException("需要提供 key 或 name");
        return onMain(() -> {
            com.fongmi.android.tv.bean.History target = null;
            if (!key.isEmpty()) {
                target = com.fongmi.android.tv.bean.History.find(key);
                if (target == null) throw new IllegalStateException("找不到历史 key: " + key);
            } else {
                java.util.List<com.fongmi.android.tv.bean.History> hits = com.fongmi.android.tv.bean.History.findByName(name);
                if (hits == null || hits.isEmpty()) throw new IllegalStateException("找不到片名匹配的历史: " + name);
                if (hits.size() > 1) {
                    JsonArray items = new JsonArray();
                    for (com.fongmi.android.tv.bean.History h : hits) {
                        if (h == null) continue;
                        JsonObject o = new JsonObject();
                        o.addProperty("key", h.getKey() == null ? "" : h.getKey());
                        o.addProperty("vodName", h.getVodName() == null ? "" : h.getVodName());
                        o.addProperty("episodeName", h.getVodRemarks() == null ? "" : h.getVodRemarks());
                        o.addProperty("cid", h.getCid());
                        items.add(o);
                    }
                    JsonObject data = new JsonObject();
                    data.addProperty("ambiguous", true);
                    data.addProperty("message", "片名匹配到多条历史，请用 key 精确定位");
                    data.add("candidates", items);
                    return data;
                }
                target = hits.get(0);
            }
            android.app.Activity activity = App.activity();
            if (activity == null) throw new IllegalStateException("当前没有前台 Activity，无法续播");
            com.fongmi.android.tv.ui.activity.HistoryResumeCoordinator.open(activity, target);
            JsonObject data = new JsonObject();
            data.addProperty("ok", true);
            data.addProperty("key", target.getKey() == null ? "" : target.getKey());
            data.addProperty("vodName", target.getVodName() == null ? "" : target.getVodName());
            data.addProperty("cid", target.getCid());
            data.addProperty("message", "已从历史续播");
            return data;
        });
    }

    /**
     * 点播换线：完全基于当前正在播放的源解析线路并起播。
     *
     * <p>不访问 Activity 内部的 flag 状态；用 {@code PlayerManager.getKey()} 找到当前播放历史，
     * 拿到 siteKey/vodId/当前集；再用 {@code SiteApi.detailContent} 取该片源的全部线路(flag)，
     * 选定目标线路后按当前集名匹配 episode，{@code SiteApi.playerContent} 解析真实播放地址，
     * 最后 {@code PlayerManager.start(PlaySpec)} 起播。等同"用当前源测试另一条线路"。
     */
    private JsonObject playbackSwitchLine(JsonObject args) {
        String action = str(args, "action", "list");
        return onMain(() -> {
            com.fongmi.android.tv.player.PlayerManager pm = com.fongmi.android.tv.playback.PlaybackRuntime.currentPlayer();
            if (pm == null || pm.isReleased()) throw new IllegalStateException("当前没有活跃播放器，无法换线");
            String key = pm.getKey();
            if (TextUtils.isEmpty(key)) throw new IllegalStateException("当前播放器没有 history key");
            com.fongmi.android.tv.bean.History history = com.fongmi.android.tv.bean.History.find(key);
            if (history == null || TextUtils.isEmpty(history.getKey())) throw new IllegalStateException("找不到当前播放历史: " + key);
            String siteKey = history.getSiteKey();
            String vodId = history.getVodId();
            if (TextUtils.isEmpty(siteKey) || TextUtils.isEmpty(vodId)) {
                throw new IllegalStateException("当前历史缺少 siteKey/vodId（siteKey=" + siteKey + " vodId=" + vodId + "）");
            }

            // 用当前源重新拉详情，拿到全部线路(flag)。
            com.fongmi.android.tv.bean.Result detail;
            try {
                detail = com.fongmi.android.tv.api.SiteApi.detailContent(siteKey, vodId);
            } catch (Throwable t) {
                throw new RuntimeException("detailContent 失败: " + t.getMessage(), t);
            }
            if (detail == null || detail.hasMsg()) throw new IllegalStateException("详情解析失败: " + (detail == null ? "null" : detail.getMsg()));
            com.fongmi.android.tv.bean.Vod vod = !detail.getList().isEmpty() ? detail.getList().get(0) : detail.getVod();
            if (vod == null) throw new IllegalStateException("详情中没有影片数据");
            java.util.List<com.fongmi.android.tv.bean.Flag> flags = vod.getFlags();
            java.util.List<String> names = new java.util.ArrayList<>();
            for (com.fongmi.android.tv.bean.Flag f : flags) names.add(f == null ? "" : f.getFlag());

            String currentFlag = history.getVodFlag();
            JsonObject data = new JsonObject();
            data.addProperty("siteKey", siteKey);
            data.addProperty("vodId", vodId);
            data.addProperty("vodName", history.getVodName());
            data.addProperty("currentFlag", currentFlag);
            data.addProperty("episodeName", history.getVodRemarks());
            data.addProperty("lineCount", names.size());
            data.add("lines", toJsonArray(names));

            if ("list".equalsIgnoreCase(action)) {
                data.addProperty("action", "list");
                return data;
            }

            int target = -1;
            String lower = action.toLowerCase(java.util.Locale.ROOT);
            if (lower.startsWith("index:")) {
                target = parseInt(lower.substring("index:".length()).trim(), -1);
            } else if (lower.startsWith("flag:")) {
                String wanted = action.substring("flag:".length()).trim();
                for (int i = 0; i < names.size(); i++) if (names.get(i).equalsIgnoreCase(wanted)) { target = i; break; }
                if (target < 0) throw new IllegalArgumentException("线路名不存在: " + wanted + "，可选=" + names);
            } else if ("next".equals(lower)) {
                target = (indexOfIgnoreCase(names, currentFlag) + 1) % Math.max(1, names.size());
            } else if ("prev".equals(lower)) {
                int cur = indexOfIgnoreCase(names, currentFlag);
                target = (cur - 1 + names.size()) % Math.max(1, names.size());
            } else {
                throw new IllegalArgumentException("未知 action: " + action + "（list/next/prev/index:N/flag:线路名）");
            }
            if (names.isEmpty() || target < 0 || target >= names.size()) throw new IllegalStateException("没有可切换的线路");
            String newFlag = names.get(target);
            if (newFlag.equalsIgnoreCase(currentFlag) && names.size() > 1 && !lower.startsWith("index:") && !lower.startsWith("flag:")) {
                // next/prev 至少前进一格：同名时再挪一步，避免"点了没反应"。
                target = (target + 1) % names.size();
                newFlag = names.get(target);
            }

            // 跨线路定位同一集：不同线路的集名/集 URL 往往不同（如"HD国语"vs"国语中字"、
            // /py/515567-1-1.html vs /py/515567-2-1.html），按集名或旧 URL 在新线路里通常都匹配不到。
            // 正确口径是"当前集在原线路里的序号"，换线后取新线路同序号的集；先按 URL/集名精确匹配，
            // 都不中再按序号兜底。绝不能拿旧线路的集 URL 直接去新线路 playerContent，那会解析出旧线路。
            com.fongmi.android.tv.bean.Flag selected = flags.get(target);
            String episodeUrl = history.getEpisodeUrl();
            String episodeName = history.getVodRemarks();
            java.util.List<com.fongmi.android.tv.bean.Episode> episodes = selected == null ? null : selected.getEpisodes();
            int currentIndex = -1;
            for (int i = 0; i < flags.size(); i++) {
                com.fongmi.android.tv.bean.Flag f = flags.get(i);
                if (f == null || !f.getFlag().equalsIgnoreCase(currentFlag)) continue;
                java.util.List<com.fongmi.android.tv.bean.Episode> cur = f.getEpisodes();
                if (cur == null) break;
                for (int j = 0; j < cur.size(); j++) {
                    com.fongmi.android.tv.bean.Episode e = cur.get(j);
                    if (e == null) continue;
                    if (!TextUtils.isEmpty(episodeUrl) && episodeUrl.equals(e.getUrl())) { currentIndex = j; break; }
                    if (!TextUtils.isEmpty(episodeName) && episodeName.equals(e.getName())) { currentIndex = j; break; }
                }
                break;
            }
            com.fongmi.android.tv.bean.Episode match = null;
            if (episodes != null && !episodes.isEmpty()) {
                // 1) 先在新线路里按 URL/集名精确匹配（剧集跨线路常见）。
                for (com.fongmi.android.tv.bean.Episode e : episodes) {
                    if (e == null) continue;
                    if (!TextUtils.isEmpty(episodeName) && episodeName.equals(e.getName())) { match = e; break; }
                    if (!TextUtils.isEmpty(episodeUrl) && episodeUrl.equals(e.getUrl())) { match = e; break; }
                }
                // 2) 精确匹配不到，按当前集在原线路的序号取新线路同序号（电影/各线路集名不同）。
                if (match == null && currentIndex >= 0 && currentIndex < episodes.size()) match = episodes.get(currentIndex);
                // 3) 新线路只有一集，直接用它。
                if (match == null && episodes.size() == 1) match = episodes.get(0);
            }
            String playId = match != null ? match.getUrl() : episodeUrl;
            if (TextUtils.isEmpty(playId)) throw new IllegalStateException("无法确定当前集在新线路下的播放地址（episodeUrl=" + episodeUrl + " episodeName=" + episodeName + " currentIndex=" + currentIndex + "）");

            // 用源解析新线路真实播放地址。
            com.fongmi.android.tv.bean.Result result;
            try {
                result = com.fongmi.android.tv.api.SiteApi.playerContent(siteKey, newFlag, playId);
            } catch (Throwable t) {
                throw new RuntimeException("playerContent 失败(flag=" + newFlag + "): " + t.getMessage(), t);
            }
            if (result == null || result.hasMsg()) throw new IllegalStateException("线路解析失败: " + (result == null ? "null" : result.getMsg()));
            if (TextUtils.isEmpty(result.getRealUrl())) throw new IllegalStateException("线路 " + newFlag + " 没有返回播放地址");

            // 立即起播：保留进度与倍速。
            com.fongmi.android.tv.player.engine.PlaySpec spec = com.fongmi.android.tv.player.engine.PlaySpec.from(
                    result, key, androidx.media3.common.MediaMetadata.EMPTY);
            long position = history.getPosition();
            float speed = history.getSpeed();
            pm.start(spec, com.fongmi.android.tv.Constant.TIMEOUT_PLAY, true, position > 0 ? position : androidx.media3.common.C.TIME_UNSET);
            if (speed > 0 && speed != 1f) {
                try { pm.setSpeed(speed); } catch (Throwable ignored) { }
            }

            data.addProperty("action", action);
            data.addProperty("switchedToFlag", newFlag);
            data.addProperty("switchedToIndex", target);
            data.addProperty("playId", playId.length() > 200 ? playId.substring(0, 200) + "…" : playId);
            data.addProperty("playUrl", result.getRealUrl().length() > 200 ? result.getRealUrl().substring(0, 200) + "…" : result.getRealUrl());
            data.addProperty("resumePositionMs", Math.max(0, position));
            data.addProperty("ok", true);
            return data;
        });
    }

    private static int indexOfIgnoreCase(java.util.List<String> list, String value) {
        if (TextUtils.isEmpty(value)) return 0;
        for (int i = 0; i < list.size(); i++) if (value.equalsIgnoreCase(list.get(i))) return i;
        return 0;
    }

    private static JsonArray toJsonArray(java.util.List<String> list) {
        JsonArray arr = new JsonArray();
        for (String s : list) arr.add(s == null ? "" : s);
        return arr;
    }


    /** 调试日志总开关：只开分类不打开总开关时不会记录任何日志，排障第一步。 */
    private JsonObject debugSetEnabled(JsonObject args) {
        boolean enabled = "true".equalsIgnoreCase(str(args, "enabled", "true"));
        Setting.putDebugLog(enabled);
        JsonObject data = new JsonObject();
        data.addProperty("ok", true);
        data.addProperty("enabled", DebugLogStore.isEnabled());
        data.addProperty("message", "调试日志总开关已" + (enabled ? "开启" : "关闭") + "，当前分类=" + DiagnosticCategories.summary(DebugLogStore.categories()));
        return data;
    }

    /** 列出当前所有站点(key/name/api/type)，含本地脚本源标注。 */
    private JsonObject siteListMcp(JsonObject args) {
        JsonArray arr = new JsonArray();
        try {
            List<Site> sites = VodConfig.get().getSites();
            for (Site site : sites) {
                JsonObject o = new JsonObject();
                o.addProperty("key", site.getKey());
                o.addProperty("name", site.getName());
                o.addProperty("displayName", site.getDisplayName());
                o.addProperty("api", site.getApi() == null ? "" : site.getApi());
                o.addProperty("type", site.getType());
                o.addProperty("searchable", site.getSearchable());
                o.addProperty("changeable", site.getChangeable());
                o.addProperty("localScript", com.fongmi.android.tv.setting.LocalSpiderSetting.isLocalSite(site));
                arr.add(o);
            }
        } catch (Throwable t) {
            throw new RuntimeException("读取站点列表失败: " + t.getMessage(), t);
        }
        JsonObject data = new JsonObject();
        data.addProperty("count", arr.size());
        data.add("sites", arr);
        return data;
    }

    /** 添加一个本地 .js/.py 脚本源到注册表，并可立即刷新站点列表使其生效。 */
    private JsonObject siteAdd(JsonObject args) {
        String raw = str(args, "path");
        if (TextUtils.isEmpty(raw)) throw new IllegalArgumentException("path 不能为空");
        // 常驻与否跟随用户当前设置，可用 persistent 显式覆盖（persist 为兼容别名）；MCP 不再擅自打开常驻总开关。
        String persistArg = args.has("persistent") ? "persistent" : "persist";
        boolean persistent = "true".equalsIgnoreCase(str(args, persistArg,
                com.fongmi.android.tv.setting.LocalSpiderSetting.isPersistentEnabled() ? "true" : "false"));
        boolean refresh = "true".equalsIgnoreCase(str(args, "refresh", "true"));
        // isSupported = 文件存在且为 .js/.py。否则 buildSite 会把任意文件（如 lab.json）伪装成 .js 源
        // 挂进站点列表，出现"返回已添加、registered=false，但站点列表却多一个无效站点"的不一致。
        boolean supported = com.fongmi.android.tv.setting.LocalSpiderSetting.isSupported(raw);
        if (supported && persistent) {
            com.fongmi.android.tv.setting.LocalSpiderSetting.setPersistentEnabled(true);
            com.fongmi.android.tv.setting.LocalSpiderSetting.add(raw);
            if (refresh) reloadVodSites("mcp-site-add");
        } else if (supported) {
            // 临时加载：不写注册表、不动常驻总开关，仅挂到当前内存并设为首页（重启即失效）。
            com.fongmi.android.tv.setting.LocalSpiderSetting.remove(raw);
            Site site = com.fongmi.android.tv.setting.LocalSpiderSetting.buildSite(raw);
            if (site != null && !site.isEmpty()) VodConfig.get().setHomeEphemeral(site);
        }
        String abs = new java.io.File(raw.startsWith("file://") ? raw.substring(7) : raw).getAbsolutePath();
        JsonObject data = new JsonObject();
        data.addProperty("ok", true);
        data.addProperty("path", abs);
        data.addProperty("key", com.fongmi.android.tv.setting.LocalSpiderSetting.key(abs));
        data.addProperty("persistent", persistent);
        // added 表示本次是否真的挂到站点/注册表；registered 仅反映常驻注册表，历史语义不变。
        data.addProperty("added", supported);
        // registered 仅反映常驻注册表；临时源有意不入库，避免误读为"添加失败"。
        data.addProperty("registered", supported && persistent && com.fongmi.android.tv.setting.LocalSpiderSetting.contains(raw));
        data.addProperty("refreshed", supported && persistent && refresh);
        data.addProperty("message", !supported
                ? "不是有效的 .js/.py 脚本文件，未添加: " + abs
                : "已添加本地脚本源（" + (persistent ? "常驻" : "临时，重启失效") + "）");
        return data;
    }

    /** 删除一个本地脚本源。 */
    private JsonObject siteRemove(JsonObject args) {
        String raw = str(args, "path");
        if (TextUtils.isEmpty(raw)) throw new IllegalArgumentException("path 不能为空");
        boolean refresh = "true".equalsIgnoreCase(str(args, "refresh", "true"));
        com.fongmi.android.tv.setting.LocalSpiderSetting.remove(raw);
        // 临时源不在注册表里，只挂在内存首页；key 匹配时同步清掉，否则 remove 对临时源是空操作。
        com.fongmi.android.tv.api.config.VodConfig.get().clearHomeEphemeral(
                com.fongmi.android.tv.setting.LocalSpiderSetting.key(raw));
        if (refresh) reloadVodSites("mcp-site-remove");
        JsonObject data = new JsonObject();
        data.addProperty("ok", true);
        data.addProperty("registered", com.fongmi.android.tv.setting.LocalSpiderSetting.contains(raw));
        data.addProperty("refreshed", refresh);
        data.addProperty("message", "已删除本地脚本源" + (refresh ? "并刷新站点列表" : "（下次配置加载生效）"));
        return data;
    }

    /** 列出/添加/删除本地脚本源注册表条目。 */
    private JsonObject localSourceRegistry(JsonObject args) {
        String action = str(args, "action", "list");
        if ("add".equalsIgnoreCase(action)) return siteAdd(args);
        if ("remove".equalsIgnoreCase(action) || "delete".equalsIgnoreCase(action)) return siteRemove(args);
        JsonArray arr = new JsonArray();
        for (com.fongmi.android.tv.setting.LocalSpiderSetting.Entry e : com.fongmi.android.tv.setting.LocalSpiderSetting.entries()) {
            JsonObject o = new JsonObject();
            o.addProperty("path", e.getPath());
            o.addProperty("name", e.getName());
            o.addProperty("key", com.fongmi.android.tv.setting.LocalSpiderSetting.key(e.getPath()));
            o.addProperty("supported", com.fongmi.android.tv.setting.LocalSpiderSetting.isSupported(e.getPath()));
            arr.add(o);
        }
        JsonObject data = new JsonObject();
        data.addProperty("count", arr.size());
        data.add("entries", arr);
        return data;
    }

    /** 让本地脚本源改动立即生效：清空并重解析当前配置（等同 Manage.reloadConfigs）。 */
    private void reloadVodSites(String reason) {
        // 必须等 load 完成再返回：原先 App.post 排队后立刻返回，VodConfig.clear() 已清空内存站点、
        // load 回调还没执行，调用方紧接着 site_list 会读到 count=0 的空窗口（实测 1~2 秒）。
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        App.post(() -> VodConfig.get().clear(reason).config(VodConfig.get().getConfig()).load(new com.fongmi.android.tv.impl.Callback() {
            @Override public void success() {
                com.fongmi.android.tv.event.RefreshEvent.home();
                done.countDown();
            }
            @Override public void error(String msg) {
                DebugLogStore.add("mcp", "reloadVodSites error=" + msg);
                done.countDown();
            }
        }));
        // 仅在非主线程等待：主线程若调到这里，App.post 的任务也在本线程队列，await 会自锁。
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return;
        try {
            // 配置加载走本地/网络，给 10 秒上限；超时不阻塞 MCP 线程，但如实记日志。
            if (!done.await(10, java.util.concurrent.TimeUnit.SECONDS))
                DebugLogStore.add("mcp", "reloadVodSites timeout=" + reason);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 复用 PlaybackService 控制播放：play/pause/stop/prev/next/replay/repeat。 */
    private JsonObject playbackControl(JsonObject args) {
        String action = str(args, "action").trim().toLowerCase(Locale.ROOT);
        if (TextUtils.isEmpty(action)) throw new IllegalArgumentException("action 不能为空");
        if (!java.util.Arrays.asList("play", "pause", "stop", "prev", "next", "replay", "repeat").contains(action))
            throw new IllegalArgumentException("未知 action: " + action + "（play/pause/stop/prev/next/replay/repeat）");
        com.fongmi.android.tv.server.Server server = com.fongmi.android.tv.server.Server.get();
        if (server == null || server.getService() == null) throw new IllegalStateException("播放服务未启动");
        final com.fongmi.android.tv.service.PlaybackService service = server.getService();
        return onMain(() -> {
            com.fongmi.android.tv.player.PlayerManager pm = service.player();
            if (pm == null) throw new IllegalStateException("播放服务没有可用播放器");
            JsonObject before = controlSnapshot(pm);
            JsonObject data = new JsonObject();
            data.addProperty("action", action);
            data.add("before", before);
            // 这些控制大多经导航回调异步生效；执行后回读一次快照，让调用方看到真实结果而非仅回显 action。
            switch (action) {
                case "play": pm.play(); break;
                case "pause": pm.pause(); break;
                case "stop": service.dispatchStop(); break;
                case "prev": service.dispatchPrev(); break;
                case "next": service.dispatchNext(); break;
                case "replay": service.dispatchReplay(); break;
                case "repeat": service.dispatchRepeat(); break;
            }
            JsonObject after = controlSnapshot(pm);
            data.add("after", after);
            boolean changed = !before.toString().equals(after.toString());
            data.addProperty("changed", changed);
            boolean executed = true;
            String reason = "";
            if ("next".equals(action) || "prev".equals(action) || "replay".equals(action)) {
                if (before.get("state").getAsInt() == androidx.media3.common.Player.STATE_IDLE) {
                    executed = false;
                    reason = "当前无播放内容（IDLE），无可切换项";
                }
            } else if ("play".equals(action) || "pause".equals(action)) {
                // play/pause 的效果受缓冲与异步 controller 影响，实际出帧与否无法在同步返回里可靠判定
                // （BUFFERING 时 playing=false 是正常的）。因此只要播放器有内容（非 IDLE）即视为已下发，
                // 并在快照里如实给出 playing/playWhenReady 供调用方判断，避免把缓冲中的 play 误报为失败。
                if (before.get("state").getAsInt() == androidx.media3.common.Player.STATE_IDLE) {
                    executed = false;
                    reason = "当前无播放内容（IDLE），无可播放项";
                } else {
                    executed = true;
                    reason = "已下发 " + action + " 意图，实际出帧状态见 after.playing/playWhenReady";
                }
            }
            data.addProperty("ok", executed);
            data.addProperty("executed", executed);
            data.addProperty("message", executed ? "播放控制已执行: " + action : "播放控制未生效: " + action);
            if (!TextUtils.isEmpty(reason)) data.addProperty("reason", reason);
            return data;
        });
    }

    /** 进度跳转：positionMs(绝对) 与 deltaMs(相对) 二选一。 */
    private JsonObject playbackSeek(JsonObject args) {
        boolean hasPosition = args.has("positionMs") && !args.get("positionMs").isJsonNull();
        boolean hasDelta = args.has("deltaMs") && !args.get("deltaMs").isJsonNull();
        if (hasPosition == hasDelta) throw new IllegalArgumentException("positionMs 与 deltaMs 必须且只能提供其一");
        long position = hasPosition ? parseLong(str(args, "positionMs"), -1L) : 0L;
        long delta = hasDelta ? parseLong(str(args, "deltaMs"), 0L) : 0L;
        if (hasPosition && position < 0) throw new IllegalArgumentException("positionMs 须为非负整数");
        if (hasDelta && delta == 0) throw new IllegalArgumentException("deltaMs 须为非零整数");
        com.fongmi.android.tv.server.Server server = com.fongmi.android.tv.server.Server.get();
        if (server == null || server.getService() == null) throw new IllegalStateException("播放服务未启动");
        final com.fongmi.android.tv.service.PlaybackService service = server.getService();
        return onMain(() -> {
            com.fongmi.android.tv.player.PlayerManager pm = service.player();
            if (pm == null || pm.isReleased()) throw new IllegalStateException("当前没有活跃播放器，无法跳转进度");
            long before = pm.getPosition();
            long target = position;
            if (hasDelta) {
                try { target = Math.addExact(before, delta); }
                catch (ArithmeticException e) { target = delta > 0 ? Long.MAX_VALUE : 0L; }
                target = Math.max(0L, target);
            }
            pm.seekTo(target);
            long after = pm.getPosition();
            JsonObject data = new JsonObject();
            data.addProperty("ok", true);
            data.addProperty("mode", hasPosition ? "absolute" : "relative");
            data.addProperty("targetMs", target);
            data.addProperty("beforeMs", before);
            data.addProperty("afterMs", after);
            data.addProperty("durationMs", pm.getDuration());
            return data;
        });
    }

    /** 播放器控制前后的可观测快照。 */
    private JsonObject controlSnapshot(com.fongmi.android.tv.player.PlayerManager pm) {
        JsonObject o = new JsonObject();
        if (pm == null) {
            o.addProperty("active", false);
            o.addProperty("state", androidx.media3.common.Player.STATE_IDLE);
            o.addProperty("stateText", "IDLE");
            o.addProperty("playing", false);
            o.addProperty("playWhenReady", false);
            o.addProperty("positionMs", 0);
            o.addProperty("key", "");
            return o;
        }
        int state = pm.getPlaybackState();
        o.addProperty("active", true);
        o.addProperty("state", state);
        o.addProperty("stateText", playbackStateText(state));
        o.addProperty("playing", pm.isPlaying());
        // playWhenReady 表示播放意图，BUFFERING/初始化阶段 playing=false 但它已为 true。
        androidx.media3.common.Player player = pm.getPlayer();
        o.addProperty("playWhenReady", player != null && player.getPlayWhenReady());
        o.addProperty("positionMs", pm.getPosition());
        o.addProperty("key", safeGet(pm::getKey));
        return o;
    }

    /**
     * 从零启播一个地址。
     *
     * <p>关键设计：数据装载与 UI 宿主分离，且都绕开订阅注入的 push_agent spider（其 jar 可能 404）。
     * ① 直接用播放服务 start(PlaySpec) 把 url/headers/进度装进内核——这一步已实测可稳定出画面，
     *    且不依赖任何 spider/jar。② 再打开 VideoActivity 作为 UI 宿主提供 Surface；用与 Activity
     *    getHistoryKey() 同格式的 key（push_agent@@@url@@@cid）起播，让页面的 isOwner() 认领这次
     *    播放并绑定 Surface。webview:// 仍走官方推送入口，由 PlaybackActivity 内 WebViewPlayer 拦截。
     */
    private JsonObject playbackStart(JsonObject args) {
        String url = str(args, "url").trim();
        if (TextUtils.isEmpty(url)) throw new IllegalArgumentException("url 不能为空");
        String title = str(args, "title").trim();
        long positionMs = parseLong(str(args, "startPositionMs", "0"), 0L);
        if (positionMs < 0) positionMs = 0;
        final HashMap<String, String> headers = parseHeaders(args);
        final String format = normalizeFormat(str(args, "format").trim(), url);
        boolean web = com.fongmi.android.tv.ui.custom.WebViewPlayer.isWebViewUrl(url);
        final String finalUrl = url;
        final String finalTitle = title;
        final long finalPosition = positionMs;
        // 原生内核需要播放服务已创建；冷启动时幂等初始化并等待就绪（在工作线程，避免主线程死锁）。
        final boolean serviceReady = web || ensurePlaybackService();
        return onMain(() -> {
            Activity activity = App.activity();
            JsonObject data = new JsonObject();
            data.addProperty("url", finalUrl);
            data.addProperty("title", finalTitle);
            data.addProperty("format", TextUtils.isEmpty(format) ? null : format);
            data.addProperty("mode", web ? "webview" : "native");
            if (web) {
                if (activity == null) throw new IllegalStateException("当前没有前台 Activity，无法打开 webview:// 播放页");
                String input = TextUtils.isEmpty(finalTitle) ? finalUrl : finalUrl + "|" + finalTitle;
                com.fongmi.android.tv.ui.activity.VideoActivity.start(activity, input);
                data.addProperty("ok", true);
                data.addProperty("message", "已打开 webview:// 播放页（WebViewPlayer 壳）");
                return data;
            }
            com.fongmi.android.tv.server.Server server = com.fongmi.android.tv.server.Server.get();
            if (server == null || server.getService() == null) throw new IllegalStateException("播放服务初始化超时");
            // key 必须与 VideoActivity.getHistoryKey()=getKey()@@@getId()@@@cid 完全一致，页面才能认领并绑 Surface。
            // Activity 从 push intent 取 id = push.getId() = 有标题时 "url|标题"、无标题时 "url"（见 PushParser.getId）。
            String pushId = TextUtils.isEmpty(finalTitle) ? finalUrl : finalUrl + "|" + finalTitle;
            String playKey = com.fongmi.android.tv.api.SiteApi.PUSH + com.fongmi.android.tv.db.AppDatabase.SYMBOL
                    + pushId + com.fongmi.android.tv.db.AppDatabase.SYMBOL + com.fongmi.android.tv.api.config.VodConfig.getCid();
            androidx.media3.common.MediaMetadata metadata = new androidx.media3.common.MediaMetadata.Builder()
                    .setTitle(TextUtils.isEmpty(finalTitle) ? finalUrl : finalTitle).build();
            com.fongmi.android.tv.player.engine.PlaySpec spec = com.fongmi.android.tv.player.engine.PlaySpec.from(
                    playKey, finalUrl, headers, metadata);
            if (!TextUtils.isEmpty(format)) spec.setFormat(format);
            server.getService().player().start(spec, com.fongmi.android.tv.Constant.TIMEOUT_PLAY, true,
                    finalPosition > 0 ? finalPosition : androidx.media3.common.C.TIME_UNSET);
            // 暂存 headers：VideoActivity 的 detail→playerContent 会以无 header 的 Result 二次起播，
            // 不在此处合入就会用默认 UA 覆盖内核首播；key 与 PlaySpec 完全一致才能命中。
            McpPlaybackHeaders.put(playKey, headers);
            // 同样暂存 format：页面二次解析的 Result 不带 format，DASH/MPD 会被当普通容器解析失败（3003）。
            McpPlaybackHeaders.putFormat(playKey, format);
            // 打开 VideoActivity 作为 UI 宿主（Surface）。页面二次 detail/playerContent 会取走同一份 headers/format。
            if (activity != null) {
                String input = TextUtils.isEmpty(finalTitle) ? finalUrl : finalUrl + "|" + finalTitle;
                com.fongmi.android.tv.ui.activity.VideoActivity.start(activity, input);
            }
            data.addProperty("ok", true);
            data.addProperty("key", playKey);
            data.addProperty("startPositionMs", finalPosition);
            data.addProperty("serviceInitialized", serviceReady);
            data.addProperty("message", "已用播放内核装载数据并打开播放页");
            return data;
        });
    }

    /**
     * 确保 PlaybackService 已创建并注册到 Server。冷启动时用户没进过播放页，服务未 start，
     * Server.get().getService() 为 null。这里 post 主线程 startService（onCreate 会 setService），
     * 当前工作线程轮询等待就绪。幂等：服务已存在时直接返回 true。
     */
    private boolean ensurePlaybackService() {
        com.fongmi.android.tv.server.Server server = com.fongmi.android.tv.server.Server.get();
        if (server != null && server.getService() != null) return false; // 已就绪，未触发初始化
        App.post(() -> {
            try {
                App.get().startService(new android.content.Intent(App.get(), com.fongmi.android.tv.service.PlaybackService.class));
            } catch (Throwable t) {
                DebugLogStore.add("mcp", "ensurePlaybackService startService error=" + t.getMessage());
            }
        });
        for (int i = 0; i < 50; i++) {
            if (server != null && server.getService() != null) return true; // 本次触发了初始化
            try { Thread.sleep(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        throw new IllegalStateException("播放服务初始化超时（startService 已发出，5s 内未注册）");
    }

    /** 从 MCP 参数读取请求头（UA/Cookie/Referer 等）。 */
    private static HashMap<String, String> parseHeaders(JsonObject args) {
        HashMap<String, String> headers = new HashMap<>();
        if (args.has("headers") && args.get("headers").isJsonObject()) {
            JsonObject h = args.getAsJsonObject("headers");
            for (Map.Entry<String, JsonElement> e : h.entrySet()) {
                if (e.getValue().isJsonNull()) continue;
                headers.put(e.getKey(), e.getValue().getAsString());
            }
        }
        return headers;
    }

    /** 推送一个 URL 到前台播放页起播（MCP 封装，等同 /action?do=push）。 */
    private JsonObject pushPlayUrl(JsonObject args) {
        String url = str(args, "url").trim();
        if (TextUtils.isEmpty(url)) throw new IllegalArgumentException("url 不能为空");
        String title = str(args, "title").trim();
        HashMap<String, String> headers = parseHeaders(args);
        boolean web = com.fongmi.android.tv.ui.custom.WebViewPlayer.isWebViewUrl(url);
        if (web) {
            // webview:// 由 WebViewPlayer 壳自己加载，headers 无透传通道，沿用旧 EventBus 推注入口。
            com.fongmi.android.tv.event.ServerEvent.push(TextUtils.isEmpty(title) ? url : url + "|" + title);
        } else {
            JsonObject startArgs = new JsonObject();
            startArgs.addProperty("url", url);
            if (!TextUtils.isEmpty(title)) startArgs.addProperty("title", title);
            JsonObject headerJson = new JsonObject();
            for (Map.Entry<String, String> e : headers.entrySet()) headerJson.addProperty(e.getKey(), e.getValue());
            startArgs.add("headers", headerJson);
            String format = str(args, "format").trim();
            if (!TextUtils.isEmpty(format)) startArgs.addProperty("format", format);
            return playbackStart(startArgs);
        }
        JsonObject data = new JsonObject();
        data.addProperty("ok", true);
        data.addProperty("accepted", true);
        data.addProperty("url", url);
        data.addProperty("title", title);
        data.addProperty("mode", web ? "webview" : "native");
        data.addProperty("message", web ? "已推送到前台播放页（webview 忽略 headers）" : "已推送到前台播放页（headers 已透传）");
        return data;
    }

    /** App 内反射启动 Activity，绕过系统 am start 限制。 */
    private JsonObject appActivityLaunch(JsonObject args) {
        String className = str(args, "className").trim();
        if (TextUtils.isEmpty(className)) throw new IllegalArgumentException("className 不能为空");
        return onMain(() -> {
            Activity activity = App.activity();
            if (activity == null) throw new IllegalStateException("当前没有前台 Activity，无法启动 " + className);
            String fullName = className.contains(".") ? className
                    : "com.fongmi.android.tv.ui.activity." + className;
            Class<?> clazz;
            try {
                clazz = Class.forName(fullName);
            } catch (Throwable e) {
                throw new IllegalArgumentException("找不到 Activity 类: " + fullName, e);
            }
            if (!android.app.Activity.class.isAssignableFrom(clazz))
                throw new IllegalArgumentException(fullName + " 不是 Activity");
            android.content.Intent intent = new android.content.Intent(activity, clazz);
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            if (args.has("extras") && args.get("extras").isJsonObject()) {
                JsonObject ex = args.getAsJsonObject("extras");
                for (Map.Entry<String, JsonElement> e : ex.entrySet()) {
                    JsonElement v = e.getValue();
                    if (v.isJsonNull()) continue;
                    if (v.isJsonPrimitive()) {
                        JsonPrimitive p = v.getAsJsonPrimitive();
                        if (p.isBoolean()) intent.putExtra(e.getKey(), p.getAsBoolean());
                        else if (p.isNumber()) intent.putExtra(e.getKey(), p.getAsLong());
                        else intent.putExtra(e.getKey(), p.getAsString());
                    } else {
                        intent.putExtra(e.getKey(), v.toString());
                    }
                }
            }
            activity.startActivity(intent);
            JsonObject data = new JsonObject();
            data.addProperty("ok", true);
            data.addProperty("className", fullName);
            data.addProperty("message", "已启动 Activity");
            return data;
        });
    }

    /** 显式、幂等地初始化播放服务；冷启动第一调用。 */
    private JsonObject playerServiceInit() {
        com.fongmi.android.tv.server.Server server = com.fongmi.android.tv.server.Server.get();
        boolean wasReady = server != null && server.getService() != null;
        boolean initialized = ensurePlaybackService();
        JsonObject data = new JsonObject();
        data.addProperty("ready", true);
        data.addProperty("wasReady", wasReady);
        data.addProperty("initializedNow", initialized);
        data.addProperty("serviceRunning", com.fongmi.android.tv.service.PlaybackService.isRunning());
        data.addProperty("playerState", onMain(() -> {
            com.fongmi.android.tv.player.PlayerManager pm = com.fongmi.android.tv.playback.PlaybackRuntime.currentPlayer();
            if (pm == null) return "NO_PLAYER";
            return playbackStateText(pm.getPlaybackState());
        }));
        return data;
    }

    /**
     * 一键播放：searchContent(可选) → detailContent → 选 flag/episode → playerContent → playback_start。
     * 每一步原样数据都记进返回的 steps，便于定位到底断在哪一环。
     */
    private JsonObject playVod(JsonObject args) {
        String siteKey = str(args, "siteKey").trim();
        if (TextUtils.isEmpty(siteKey)) throw new IllegalArgumentException("siteKey 不能为空");
        String name = str(args, "name").trim();
        String vodId = str(args, "vodId").trim();
        String episodeSel = str(args, "episode").trim();
        String flagSel = str(args, "flag").trim();
        String keyword = str(args, "keyword").trim();
        if (TextUtils.isEmpty(vodId) && TextUtils.isEmpty(name))
            throw new IllegalArgumentException("name 与 vodId 至少给一个");
        Site site = requireSite(siteKey);

        JsonObject data = new JsonObject();
        JsonArray steps = new JsonArray();
        data.addProperty("siteKey", siteKey);
        data.addProperty("siteName", site.getName());
        data.add("steps", steps);

        // 1) 搜索拿 vodId
        if (TextUtils.isEmpty(vodId)) {
            String kw = TextUtils.isEmpty(keyword) ? name : keyword;
            long t = System.currentTimeMillis();
            JsonObject step = new JsonObject();
            step.addProperty("step", "searchContent");
            step.addProperty("keyword", kw);
            steps.add(step);
            com.fongmi.android.tv.bean.Result searched;
            try {
                searched = com.fongmi.android.tv.api.SiteApi.searchContent(site, kw, false, "1");
            } catch (Throwable e) {
                step.addProperty("ok", false);
                step.addProperty("error", String.valueOf(e));
                step.addProperty("costMs", System.currentTimeMillis() - t);
                data.addProperty("ok", false);
                data.addProperty("failedStep", "searchContent");
                return data;
            }
            int count = searched == null || searched.getList() == null ? 0 : searched.getList().size();
            step.addProperty("ok", true);
            step.addProperty("count", count);
            step.addProperty("costMs", System.currentTimeMillis() - t);
            com.fongmi.android.tv.bean.Vod matched = null;
            if (searched != null && searched.getList() != null) {
                for (com.fongmi.android.tv.bean.Vod v : searched.getList()) {
                    if (v != null && name.equals(v.getName().trim())) { matched = v; break; }
                }
                if (matched == null && !searched.getList().isEmpty()) matched = searched.getList().get(0);
            }
            if (matched == null) {
                step.addProperty("error", "搜索无结果");
                data.addProperty("ok", false);
                data.addProperty("failedStep", "searchContent:empty");
                return data;
            }
            vodId = matched.getId();
            step.addProperty("matchedId", vodId);
            step.addProperty("matchedName", matched.getName());
            data.addProperty("name", matched.getName());
        } else {
            data.addProperty("name", name.isEmpty() ? vodId : name);
        }
        data.addProperty("vodId", vodId);

        // 2) 详情拿线路/集
        long t = System.currentTimeMillis();
        JsonObject step = new JsonObject();
        step.addProperty("step", "detailContent");
        steps.add(step);
        com.fongmi.android.tv.bean.Result detail;
        try {
            detail = com.fongmi.android.tv.api.SiteApi.detailContent(siteKey, vodId);
        } catch (Throwable e) {
            step.addProperty("ok", false);
            step.addProperty("error", String.valueOf(e));
            step.addProperty("costMs", System.currentTimeMillis() - t);
            data.addProperty("ok", false);
            data.addProperty("failedStep", "detailContent");
            return data;
        }
        if (detail == null || detail.hasMsg()) {
            step.addProperty("ok", false);
            step.addProperty("error", detail == null ? "null" : detail.getMsg());
            data.addProperty("ok", false);
            data.addProperty("failedStep", "detailContent:msg");
            return data;
        }
        com.fongmi.android.tv.bean.Vod vod = !detail.getList().isEmpty() ? detail.getList().get(0) : detail.getVod();
        if (vod == null || vod.getFlags() == null || vod.getFlags().isEmpty()) {
            step.addProperty("ok", false);
            step.addProperty("error", "详情无线路数据");
            data.addProperty("ok", false);
            data.addProperty("failedStep", "detailContent:no-flags");
            return data;
        }
        step.addProperty("ok", true);
        step.addProperty("costMs", System.currentTimeMillis() - t);
        java.util.List<com.fongmi.android.tv.bean.Flag> flags = vod.getFlags();

        // 3) 选 flag + 选集
        com.fongmi.android.tv.bean.Flag chosenFlag = null;
        if (!TextUtils.isEmpty(flagSel)) {
            for (com.fongmi.android.tv.bean.Flag f : flags) if (f != null && flagSel.equals(f.getFlag())) { chosenFlag = f; break; }
            if (chosenFlag == null) {
                data.addProperty("ok", false);
                data.addProperty("failedStep", "select-flag");
                data.addProperty("error", "线路不存在: " + flagSel);
                return data;
            }
        } else {
            for (com.fongmi.android.tv.bean.Flag f : flags) if (f != null && f.getEpisodes() != null && !f.getEpisodes().isEmpty()) { chosenFlag = f; break; }
            if (chosenFlag == null) chosenFlag = flags.get(0);
        }
        String flagName = chosenFlag.getFlag();
        java.util.List<com.fongmi.android.tv.bean.Episode> episodes = chosenFlag.getEpisodes();
        data.addProperty("flag", flagName);
        data.addProperty("flagCount", flags.size());
        data.addProperty("episodeCount", episodes == null ? 0 : episodes.size());
        JsonObject selStep = new JsonObject();
        selStep.addProperty("step", "select-episode");
        selStep.addProperty("episode", episodeSel);
        steps.add(selStep);
        com.fongmi.android.tv.bean.Episode chosenEp = null;
        if (episodes != null && !episodes.isEmpty()) {
            if (!TextUtils.isEmpty(episodeSel)) {
                Integer idx = parseIntOrNull(episodeSel);
                if (idx != null) {
                    if (idx >= 0 && idx < episodes.size()) chosenEp = episodes.get(idx);
                } else {
                    for (com.fongmi.android.tv.bean.Episode e : episodes) if (e != null && episodeSel.equals(e.getName())) { chosenEp = e; break; }
                }
            } else {
                chosenEp = episodes.get(0);
            }
        }
        if (chosenEp == null) {
            selStep.addProperty("ok", false);
            selStep.addProperty("error", "未匹配到集（episode=" + episodeSel + "）");
            data.addProperty("ok", false);
            data.addProperty("failedStep", "select-episode");
            return data;
        }
        selStep.addProperty("ok", true);
        selStep.addProperty("episodeIndex", episodes.indexOf(chosenEp));
        selStep.addProperty("episodeName", chosenEp.getName());
        String playId = chosenEp.getUrl();

        // 4) playerContent 解析真实地址
        t = System.currentTimeMillis();
        step = new JsonObject();
        step.addProperty("step", "playerContent");
        step.addProperty("flag", flagName);
        step.addProperty("id", playId);
        steps.add(step);
        com.fongmi.android.tv.bean.Result player;
        try {
            player = com.fongmi.android.tv.api.SiteApi.playerContent(siteKey, flagName, playId);
        } catch (Throwable e) {
            step.addProperty("ok", false);
            step.addProperty("error", String.valueOf(e));
            step.addProperty("costMs", System.currentTimeMillis() - t);
            data.addProperty("ok", false);
            data.addProperty("failedStep", "playerContent");
            return data;
        }
        if (player == null || player.hasMsg() || TextUtils.isEmpty(player.getRealUrl())) {
            step.addProperty("ok", false);
            step.addProperty("error", player == null ? "null" : (player.hasMsg() ? player.getMsg() : "无播放地址"));
            step.addProperty("costMs", System.currentTimeMillis() - t);
            data.addProperty("ok", false);
            data.addProperty("failedStep", "playerContent:no-url");
            return data;
        }
        step.addProperty("ok", true);
        step.addProperty("costMs", System.currentTimeMillis() - t);
        step.addProperty("url", player.getRealUrl());
        step.addProperty("parse", player.getParse());
        step.addProperty("format", player.getFormat());
        data.addProperty("playUrl", player.getRealUrl());

        // 5) 起播（复用 playback_start 的冷启动兜底 + 主线程）
        JsonObject playArgs = new JsonObject();
        playArgs.addProperty("url", player.getRealUrl());
        playArgs.addProperty("title", str(data, "name"));
        if (!TextUtils.isEmpty(player.getFormat())) playArgs.addProperty("format", player.getFormat());
        if (player.getHeader() != null) {
            JsonObject headers = new JsonObject();
            for (Map.Entry<String, String> e : player.getHeader().entrySet()) headers.addProperty(e.getKey(), e.getValue());
            playArgs.add("headers", headers);
        }
        JsonObject startResult = playbackStart(playArgs);
        JsonObject startStep = new JsonObject();
        startStep.addProperty("step", "playback_start");
        startStep.addProperty("ok", startResult.has("ok") && startResult.get("ok").getAsBoolean());
        steps.add(startStep);
        data.addProperty("ok", startStep.get("ok").getAsBoolean());
        return data;
    }

    private Integer parseIntOrNull(String value) {
        try { return Integer.valueOf(value); } catch (Exception e) { return null; }
    }

    /** 读取指定 WebView 内所有 video/iframe 的真实状态，专治 webview:// 全屏黑屏。 */
    private JsonObject webviewVideoInfo(JsonObject args) {
        int index = parseInt(str(args, "index", "0"), 0);
        final WebView web = pickWebView(index);
        String script = "(function(){"
                + "function info(v){var r=v.getBoundingClientRect(),s=getComputedStyle(v);return {"
                + "src:(v.currentSrc||v.src||'').slice(0,300),readyState:v.readyState,networkState:v.networkState,"
                + "paused:v.paused,ended:v.ended,vw:v.videoWidth,vh:v.videoHeight,"
                + "w:Math.round(r.width),h:Math.round(r.height),x:Math.round(r.left),y:Math.round(r.top),"
                + "display:s.display,vis:s.visibility,err:v.error?v.error.code:null};}"
                + "var out={url:location.href,title:document.title,videos:[],iframes:[]};"
                + "var vs=document.querySelectorAll('video');for(var i=0;i<vs.length;i++)out.videos.push(info(vs[i]));"
                + "var fs=document.querySelectorAll('iframe');for(var j=0;j<fs.length;j++){var f=fs[j],r=f.getBoundingClientRect();"
                + "out.iframes.push({src:(f.src||'').slice(0,300),w:Math.round(r.width),h:Math.round(r.height)});}"
                + "var b=document.body.getBoundingClientRect();out.body={w:Math.round(b.width),h:Math.round(b.height)};"
                + "out.screen={w:screen.width,h:screen.height};"
                + "out.target=window.__fongmiPlaybackTarget?{kind:window.__fongmiPlaybackTarget.kind,"
                + "tag:window.__fongmiPlaybackTarget.element?window.__fongmiPlaybackTarget.element.tagName:null,"
                + "connected:window.__fongmiPlaybackTarget.element?window.__fongmiPlaybackTarget.element.isConnected:false}:null;"
                + "return JSON.stringify(out);})()";
        final JsonObject js = evalOnWebView(web, script, 6000);
        // WebView.getUrl() 必须在主线程调用，否则 Android 抛 "A WebView method was called on thread NanoHttpd..."
        final String url = onMain(() -> web.getUrl() == null ? "" : web.getUrl());
        JsonObject data = new JsonObject();
        data.addProperty("index", index);
        data.addProperty("url", url);
        data.add("result", js);
        return data;
    }

    /** 在指定 WebView 主线程执行 JS 并等待结果。 */
    private JsonObject evalOnWebView(WebView web, String script, long timeout) {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> result = new AtomicReference<>("");
        final AtomicReference<Throwable> error = new AtomicReference<>();
        Runnable evaluate = () -> {
            try {
                web.evaluateJavascript(script, value -> { result.set(value); latch.countDown(); });
            } catch (Throwable t) { error.set(t); latch.countDown(); }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) evaluate.run();
        else App.post(evaluate);
        try {
            if (!latch.await(timeout, TimeUnit.MILLISECONDS)) {
                JsonObject d = new JsonObject();
                d.addProperty("ok", false);
                d.addProperty("error", "evaluateJavascript 超时");
                return d;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("等待 JS 结果被中断", e);
        }
        JsonObject d = new JsonObject();
        if (error.get() != null) { d.addProperty("ok", false); d.addProperty("error", String.valueOf(error.get())); }
        else { d.addProperty("ok", true); d.add("value", parseMaybeJson(result.get())); }
        return d;
    }

    /** JS 结果常是带引号的 JSON 字符串，尽量解析成结构化对象。 */
    private JsonElement parseMaybeJson(String raw) {
        if (raw == null || raw.isEmpty()) return JsonNull.INSTANCE;
        try {
            JsonElement el = JsonParser.parseString(raw);
            if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()) {
                try { return JsonParser.parseString(el.getAsString()); } catch (Exception ignored) { return el; }
            }
            return el;
        } catch (Exception e) {
            return new JsonPrimitive(raw);
        }
    }

    /** 接管 webview:// 播放壳（WebViewPlayer）：定位/播放控制/重新加载/重注入全屏/关闭。 */
    private JsonObject playerShellControl(JsonObject args) {
        String action = str(args, "action");
        if (TextUtils.isEmpty(action)) throw new IllegalArgumentException("action 不能为空");
        return onMain(() -> {
            WebViewPlayerRef ref = findPlayerShell(args);
            WebView wv = ref == null ? null : ref.web;
            if ("list".equalsIgnoreCase(action)) {
                JsonArray arr = new JsonArray();
                List<WebView> all = findWebViews();
                for (int i = 0; i < all.size(); i++) {
                    WebView w = all.get(i);
                    JsonObject o = new JsonObject();
                    o.addProperty("index", i);
                    o.addProperty("url", w.getUrl() == null ? "" : w.getUrl());
                    o.addProperty("isPlayerShell", w.getTag() != null && String.valueOf(w.getTag()).equals("WebViewPlayerHolder"));
                    o.addProperty("visible", w.getVisibility() == View.VISIBLE);
                    arr.add(o);
                }
                JsonObject data = new JsonObject();
                data.addProperty("count", all.size());
                data.addProperty("shellFound", wv != null);
                data.add("webviews", arr);
                return data;
            }
            if (wv == null) throw new IllegalStateException("当前没有 webview:// 播放壳（请先用 webview:// 起播或检查是否处于播放页）");
            switch (action.toLowerCase(Locale.ROOT)) {
                case "play":
                    if (ref.player != null && !ref.player.isPlaying()) ref.player.togglePlay();
                    else wv.evaluateJavascript("(function(){var t=window.__fongmiPlaybackTarget;if(t&&t.element&&t.element.paused){var p=t.element.play();if(p&&p.catch)p.catch(function(){});}})()", null);
                    break;
                case "pause":
                    if (ref.player != null && ref.player.isPlaying()) ref.player.togglePlay();
                    else wv.evaluateJavascript("(function(){var t=window.__fongmiPlaybackTarget;if(t&&t.element&&!t.element.paused)t.element.pause();})()", null);
                    break;
                case "toggle":
                    if (ref.player != null) ref.player.togglePlay();
                    else wv.evaluateJavascript("(function(){var t=window.__fongmiPlaybackTarget;if(!t||!t.element)return;if(t.element.paused){var p=t.element.play();if(p&&p.catch)p.catch(function(){});}else{t.element.pause();}})()", null);
                    break;
                case "reload":
                    String url = wv.getUrl();
                    if (TextUtils.isEmpty(url)) throw new IllegalStateException("壳 WebView 当前无 URL");
                    wv.reload();
                    break;
                case "reapply_fullscreen":
                    // FULLSCREEN_JS 在 onPageFinished 注入且有 window.__wvpOn 幂等保护：清标记 + reload 即可重新-applied。
                    // 不等待回调（已在主线程，evaluateJavascript 回调也投递主线程，等待会死锁）。
                    wv.evaluateJavascript("(function(){try{delete window.__wvpOn;}catch(e){}window.location.reload();})()", null);
                    break;
                case "dismiss":
                    if (ref.player != null) ref.player.dismiss();
                    else throw new IllegalStateException("未能取得 WebViewPlayer 实例");
                    JsonObject dismissed = new JsonObject();
                    dismissed.addProperty("ok", true);
                    dismissed.addProperty("action", "dismiss");
                    return dismissed;
                default:
                    throw new IllegalArgumentException("未知 action: " + action + "（list/play/pause/toggle/reload/reapply_fullscreen/dismiss）");
            }
            JsonObject data = new JsonObject();
            data.addProperty("ok", true);
            data.addProperty("action", action);
            data.addProperty("url", wv.getUrl() == null ? "" : wv.getUrl());
            return data;
        });
    }

    /** 定位播放壳 WebView + 其 WebViewPlayer 实例。 */
    private WebViewPlayerRef findPlayerShell(JsonObject args) {
        int explicit = args.has("index") && !args.get("index").isJsonNull() ? parseInt(str(args, "index", "-1"), -1) : -1;
        List<WebView> all = findWebViews();
        WebView chosen = null;
        if (explicit >= 0 && explicit < all.size()) chosen = all.get(explicit);
        else {
            for (WebView w : all) {
                if (w.getTag() != null && "WebViewPlayerHolder".equals(String.valueOf(w.getTag()))) { chosen = w; break; }
            }
        }
        if (chosen == null) return null;
        com.fongmi.android.tv.ui.custom.WebViewPlayer player = null;
        Activity a = App.activity();
        if (a != null) {
            View v = a.getWindow().getDecorView().findViewWithTag("WebViewPlayerHolder");
            if (v instanceof com.fongmi.android.tv.ui.custom.WebViewPlayer) player = (com.fongmi.android.tv.ui.custom.WebViewPlayer) v;
        }
        return new WebViewPlayerRef(chosen, player);
    }
    private static final class WebViewPlayerRef {
        final WebView web;
        final com.fongmi.android.tv.ui.custom.WebViewPlayer player;
        WebViewPlayerRef(WebView web, com.fongmi.android.tv.ui.custom.WebViewPlayer player) { this.web = web; this.player = player; }
    }

    /** 截取当前 Activity 或指定 WebView：View.draw 到 Bitmap，PNG base64 或落沙箱文件。 */
    private JsonObject screenshotView(JsonObject args) {
        return onMain(() -> {
            View target;
            boolean onlyWeb = args.has("index") && !args.get("index").isJsonNull();
            if (onlyWeb) {
                int index = parseInt(str(args, "index", "0"), 0);
                target = pickWebView(index);
            } else {
                Activity a = App.activity();
                if (a == null) throw new IllegalStateException("无前台 Activity");
                target = a.getWindow().getDecorView().getRootView();
            }
            int maxWidth = parseInt(str(args, "maxWidth", "720"), 720);
            if (maxWidth < 64) maxWidth = 720;
            int w = target.getWidth(), h = target.getHeight();
            if (w <= 0 || h <= 0) throw new IllegalStateException("目标视图尺寸为 0，可能尚未布局");
            float scale = w > maxWidth ? (float) maxWidth / w : 1f;
            int outW = Math.max(1, Math.round(w * scale)), outH = Math.max(1, Math.round(h * scale));
            android.graphics.Bitmap bitmap = android.graphics.Bitmap.createBitmap(outW, outH, android.graphics.Bitmap.Config.ARGB_8888);
            android.graphics.Canvas canvas = new android.graphics.Canvas(bitmap);
            if (scale != 1f) canvas.scale(scale, scale);
            target.draw(canvas);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            if (!bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bos)) throw new RuntimeException("PNG 压缩失败");
            byte[] bytes = bos.toByteArray();
            JsonObject data = new JsonObject();
            data.addProperty("ok", true);
            data.addProperty("width", outW);
            data.addProperty("height", outH);
            String format = str(args, "format", "base64");
            if ("path".equalsIgnoreCase(format)) {
                File out = resolve("mcp_screenshot.png");
                try (java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) { fos.write(bytes); }
                catch (Exception e) { throw new RuntimeException("保存截图失败: " + e.getMessage(), e); }
                data.addProperty("path", out.getAbsolutePath());
            } else {
                data.addProperty("base64", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP));
            }
            bitmap.recycle();
            return data;
        });
    }

    /** 用 PixelCopy 抓取当前 Window 真实合成像素（含 SurfaceView/视频层），并给出像素统计。 */
    private JsonObject capturePixels(JsonObject args) {
        int maxWidth = parseInt(str(args, "maxWidth", "360"), 360);
        if (maxWidth < 64) maxWidth = 360;
        boolean sample = !args.has("sample") || args.get("sample").isJsonNull() || Boolean.parseBoolean(str(args, "sample", "true"));
        String format = str(args, "format", "base64");
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            JsonObject d = new JsonObject();
            d.addProperty("ok", false);
            d.addProperty("error", "PixelCopy 需要 Android 8.0+(API26)，当前 API=" + Build.VERSION.SDK_INT);
            return d;
        }
        final int outW = maxWidth;
        final CountDownLatch latch = new CountDownLatch(1);
        final int[] status = { -1 }; // PixelCopy.SUCCESS == 0
        final android.graphics.Bitmap[] holder = new android.graphics.Bitmap[1];
        // 在主线程拿 Activity/Window 并发起 PixelCopy（request 必须在主线程调用）。
        App.post(() -> {
            try {
                Activity a = App.activity();
                if (a == null || a.isFinishing()) { latch.countDown(); return; }
                android.view.Window window = a.getWindow();
                android.view.View root = window.getDecorView().getRootView();
                int w = root.getWidth(), h = root.getHeight();
                if (w <= 0 || h <= 0) { status[0] = -2; latch.countDown(); return; }
                float scale = w > outW ? (float) outW / w : 1f;
                int bw = Math.max(1, Math.round(w * scale)), bh = Math.max(1, Math.round(h * scale));
                holder[0] = android.graphics.Bitmap.createBitmap(bw, bh, android.graphics.Bitmap.Config.ARGB_8888);
                android.os.Handler main = new android.os.Handler(Looper.getMainLooper());
                android.view.PixelCopy.request(window, holder[0], result -> {
                    status[0] = result;
                    latch.countDown();
                }, main);
            } catch (Throwable t) {
                status[0] = -3;
                latch.countDown();
            }
        });
        try {
            if (!latch.await(8, TimeUnit.SECONDS)) {
                JsonObject d = new JsonObject();
                d.addProperty("ok", false);
                d.addProperty("error", "PixelCopy 超时");
                return d;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("等待 PixelCopy 被中断", e);
        }
        if (status[0] != android.view.PixelCopy.SUCCESS || holder[0] == null) {
            JsonObject d = new JsonObject();
            d.addProperty("ok", false);
            d.addProperty("error", "PixelCopy 失败，code=" + status[0] + "（SurfaceView 可能尚未绘制，或窗口不可见）");
            return d;
        }
        android.graphics.Bitmap bitmap = holder[0];
        JsonObject data = new JsonObject();
        data.addProperty("ok", true);
        data.addProperty("width", bitmap.getWidth());
        data.addProperty("height", bitmap.getHeight());
        data.addProperty("pixelCopyStatus", status[0]);
        if (sample) {
            int[] px = new int[bitmap.getWidth() * bitmap.getHeight()];
            bitmap.getPixels(px, 0, bitmap.getWidth(), 0, 0, bitmap.getWidth(), bitmap.getHeight());
            long sum = 0, sumSq = 0, nonBlack = 0;
            int n = px.length;
            for (int i = 0; i < n; i++) {
                int c = px[i];
                int g = ((c >> 16 & 0xFF) + (c >> 8 & 0xFF) + (c & 0xFF)) / 3;
                sum += g; sumSq += (long) g * g;
                if (g > 12) nonBlack++;
            }
            double mean = n > 0 ? (double) sum / n : 0;
            double std = n > 0 ? Math.sqrt(Math.max(0, (double) sumSq / n - mean * mean)) : 0;
            JsonObject st = new JsonObject();
            st.addProperty("mean", Math.round(mean * 10) / 10.0);
            st.addProperty("std", Math.round(std * 10) / 10.0);
            st.addProperty("nonBlackRatio", n > 0 ? Math.round((double) nonBlack / n * 1000) / 10.0 : 0);
            st.addProperty("black", mean < 8 && std < 6);
            data.add("sample", st);
        }
        if ("path".equalsIgnoreCase(format)) {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bos);
            File out = resolve("mcp_pixels.png");
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) { fos.write(bos.toByteArray()); }
            catch (Exception e) { throw new RuntimeException("保存像素截图失败: " + e.getMessage(), e); }
            data.addProperty("path", out.getAbsolutePath());
        } else {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bos);
            data.addProperty("base64", android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP));
        }
        bitmap.recycle();
        return data;
    }

    // ---------------------------------------------------------------- helpers

    /**
     * VodConfig.getSite(key) 为兼容历史/收藏路由，在找不到时会返回 new Site()（key/name 均空、
     * 无 spider），而不是 null。MCP 工具必须显式校验空 key，否则无效站点会被当成"爬虫空返回"，
     * 误导调用方。所有接收站点 key 的 MCP 工具统一走这里。
     */
    private static Site requireSite(String key) {
        Site site = VodConfig.get().getSite(key);
        if (site == null || TextUtils.isEmpty(site.getKey()))
            throw new IllegalArgumentException("site not found: " + key + "（用 spider_site_list 查看可用 key）");
        return site;
    }

    /**
     * 归一化 MCP 传入的媒体格式；未传时按 URL 后缀兜底识别 DASH/HLS。
     * 返回的 MIME 直接喂给 ExoPlayer MediaItem.setMimeType，必须是播放器认识的值。
     */
    static String normalizeFormat(String raw, String url) {
        String fmt = raw == null ? "" : raw.trim();
        String lower = fmt.toLowerCase(Locale.US);
        if (lower.isEmpty()) {
            String u = url == null ? "" : url.toLowerCase(Locale.US);
            // 去掉查询串再判后缀，兼容 ?token=xxx 之类
            int q = u.indexOf('?');
            if (q >= 0) u = u.substring(0, q);
            if (u.contains(".mpd")) return androidx.media3.common.MimeTypes.APPLICATION_MPD;
            if (u.endsWith(".m3u8")) return androidx.media3.common.MimeTypes.APPLICATION_M3U8;
            return "";
        }
        // 简写 → 标准 MIME
        if ("dash".equals(lower) || "mpd".equals(lower)) return androidx.media3.common.MimeTypes.APPLICATION_MPD;
        if ("hls".equals(lower) || "m3u8".equals(lower)) return androidx.media3.common.MimeTypes.APPLICATION_M3U8;
        // 已经是 MIME：原样返回（application/dash+xml、application/vnd.apple.mpegurl 等）
        return fmt;
    }

    private String str(JsonObject o, String key) {
        return str(o, key, "");
    }

    private String str(JsonObject o, String key, String def) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : def;
    }

    private int parseInt(String value, int def) {
        try { return Integer.parseInt(value); } catch (Exception e) { return def; }
    }

    private long parseLong(String value, long def) {
        try { return Long.parseLong(value); } catch (Exception e) { return def; }
    }

    private JsonObject flag(String key) {
        JsonObject o = new JsonObject();
        o.addProperty(key, true);
        return o;
    }

    private String stackTrace(Throwable t) {
        if (t == null) return "";
        StringWriter sw = new StringWriter();
        t.printStackTrace(new PrintWriter(sw));
        String s = sw.toString();
        return s.length() > 3000 ? s.substring(0, 3000) + "\n...(truncated)" : s;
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
            char[] buf = new char[4096];
            int n;
            while ((n = br.read(buf)) != -1) sb.append(buf, 0, n);
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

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

    private static class JsonPrimitiveSafe {
        private final JsonElement element;
        JsonPrimitiveSafe(Object id) {
            if (id instanceof JsonElement) element = (JsonElement) id;
            else if (id instanceof Number) element = new JsonPrimitive((Number) id);
            else if (id instanceof Boolean) element = new JsonPrimitive((Boolean) id);
            else element = new JsonPrimitive(String.valueOf(id));
        }
        JsonElement get() { return element; }
    }
}