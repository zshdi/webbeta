# 开发模式调试 MCP（webhtv-dev-mcp）v2.0

## 目标

在 9978 NanoHTTPD 服务上提供一套面向 **写源 / 调试源 / 定位软件问题** 的 MCP 端点，
让 AI 客户端直接拿到运行时现场数据（爬虫原始返回、调试日志、配置状态、崩溃日志、
WebView DOM），把"看日志猜问题"变成"AI 直接调工具取现场"。

## 端点与安全

| 端点 | 方法 | 说明 |
|---|---|---|
| `/mcp` | POST | MCP 主端点，JSON-RPC 2.0（Streamable HTTP） |
| `/mcp` | GET | SSE 流（保持连接语义，无主动推送） |
| `/mcp` | DELETE | 关闭会话（带 `Mcp-Session-Id`） |
| `/mcp/sse` | GET | Legacy SSE 兼容 |
| `/mcp/status` | GET | 查看开关状态（不受开关保护） |
| `/mcp/enable` | GET | 打开开关（不受保护） |
| `/mcp/disable` | GET | 关闭开关并清会话（不受保护） |

- 默认关闭：`Setting.isDevMcp()` 读 `Prefers["dev_mcp"]`，默认 false。
- 文件工具路径规则：相对路径以 `/storage/emulated/0/WebHTV` 为基准；**绝对路径不限制目录，可读写设备任意可达路径**（早期版本的 VodPlus 沙箱限制已取消）。MCP 默认关闭且仅供本地开发调试，调用方须自行确认目标路径，尤其 `delete_path`。
- 9978 无鉴权，调试完务必 `/mcp/disable`，不要暴露公网。

## 协议

- JSON-RPC 2.0，`protocolVersion: 2025-06-18`，serverInfo = `webhtv-dev-mcp/2.0.0`。
- `initialize` → 返回 `Mcp-Session-Id` header → 后续请求必须带该 header。
- `tools/call` → `{name, arguments}` → `{content:[{type:"text",text}], isError}`。
- `inputSchema` 带公共宽松属性 + 每工具 `required`；**参数说明以 description 为准**。

## 工具集（32 个，四类）

### A. 爬虫 / 写源（核心）
| 工具 | 说明 |
|---|---|
| `spider_site_list` | 列出所有站点 key/name/api/ext/jar/type/playerType/timeout/searchable/changeable/categories/header/homePage/isHome |
| `spider_call` | 直接调 home/category/detail/search/play 任一方法，返回**原始返回+耗时+异常堆栈+JSON 合法性**；写源验证核心 |
| `spider_parse` | 调解析站解析播放地址（url/name/flag），返回解析结果或错误 |
| `site_test` | 一键冒烟：home→category(首分类)→search，每步 ok/耗时/条目数/错误，快速定位哪一环坏 |
| `spider_get_debug_logs` | 读调试日志：source=memory(快)/full(磁盘全历史)，tag 精确过滤/grep 多词或正则/context 上下文/invert 反向/category 粗筛/lines/afterSeq 增量；返回 text/lines/matched/source/fullPartial/reset/gap/health。实操见 `MCP-LOG-TROUBLESHOOT-QUICKREF.md` |
| `spider_clear_debug_logs` | 清空日志缓冲区 |
| `debug_set_category` | 开/关分类采集：category 单个 / categories 数组 / all=true 全部；分类 playback/network/video/audio/subtitle/system/lab |
| `debug_log_add` | 手动打点写日志 |

`spider_call` 的 params 依方法：
- `homeContent`: `filter`(0/1)
- `categoryContent`: `tid`(或 `t`)、`pg`、`filter`、`extend`(对象)
- `detailContent`: `ids`(字符串或数组) 或 `id`
- `searchContent`: `wd`、`quick`(0/1)
- `playerContent`: `flag`、`id`、`flags`(数组)

### B. 软件诊断（定位问题）
| 工具 | 说明 |
|---|---|
| `diagnose` | 综合诊断：版本/设备/网络/IP/前后台/当前Activity/配置(订阅URL/站点数/解析数/首页站)/日志版本/代理端口/缓存路径/最近崩溃摘要 |
| `config_dump` | 导出 VOD/Live/Wall 配置摘要：URL、站点、解析接口(name/type/url/flag)、flags、广告规则数 |
| `setting_get` | 读单个核心设置项（支持模糊匹配 key） |
| `setting_dump` | 读全部核心设置快照 |
| `app_state` | 前台状态/当前Activity/启动耗时/内存/WebView 数量 |
| `crash_logs` | 读最近崩溃日志（CrashReport），定位闪退 |
| `http_probe` | 从 App 侧发 HTTP GET（同爬虫网络栈），返回状态码/响应头/响应体样本；判断源站挂了还是本地解析问题。参数 url、timeoutMs、maxBytes |

### C. 文件工具（无目录沙箱）
`list_files`(可递归) / `read_file` / `read_lines` / `write_file` / `create_file` /
`edit_file` / `make_dir` / `move_path` / `rename_path` / `delete_path`
- 相对路径基于 `/storage/emulated/0/WebHTV`（截图/像素落点）；绝对路径直达设备任意可达目录，不设白名单。
- `delete_path` 删目录需 `recursive=true` 且 `force=true`；无回收站，删除不可撤销，调用前务必确认路径。
- 安全前提：MCP 默认关闭、9978 无鉴权、仅本机调试使用。任何能访问该端口的人都能以 App 权限读写文件。

### D. WebView（写源页面验证）
| 工具 | 说明 |
|---|---|
| `webview_open` | 应用内 CatWebActivity 打开 URL |
| `webview_list` | 列出当前屏幕 WebView 的 url/title/可见性 |
| `webview_run_js` | **真实执行** JS（主线程 evaluateJavascript，带超时），返回表达式结果 |
| `get_page_source` | **真实读取**当前 WebView 完整 HTML（document.documentElement.outerHTML） |
| `webview_navigate` | 当前 WebView 导航到指定 URL |

> WebView 工具通过 `App.activity()` 取当前 Activity，递归遍历 view hierarchy 找 WebView，
> 用 `App.post()` 切主线程执行 `evaluateJavascript`，CountDownLatch 等待回调（默认 5s 超时）。

## 典型排障链（AI 自主串联）

**写源验证**：
1. `spider_site_list` 确认站点 key / api / jar 是否正确
2. `spider_call{key, method:"homeContent"}` 看原始 JSON 与耗时
3. `spider_call{key, method:"searchContent", params:{wd:"..."}}` 验证搜索
4. `spider_call{key, method:"playerContent", params:{flag,id}}` 验证播放
5. `spider_get_debug_logs{lines:300}` 看爬虫链路日志
6. 若站点用网页抓取：`webview_open` → `webview_run_js{script:"document.title"}` / `get_page_source`

**一键体检**：`site_test{key}` 一次跑完 home/category/search，结果带每步耗时和错误。

**播放/解析问题**：
1. `diagnose` 看整体状态（首页站、当前解析、日志版本、最近崩溃）
2. `spider_call playerContent` 拿播放地址；`spider_parse{url}` 验证解析站
3. `http_probe{url}` 判断源站是否可达
4. `debug_set_category{category:"network",enabled:true}` 只开网络日志
5. `spider_get_debug_logs{afterSeq:<上次newestSeq>}` 增量拉新日志

**闪退问题**：`crash_logs{lines:200}` → `diagnose` 看版本/设备/配置。

## 实现落点

- `app/src/main/java/com/fongmi/android/tv/server/process/McpProcess.java`：协议 + 32 工具 + 文件沙箱 + WebView 注入。
- `app/src/main/java/com/fongmi/android/tv/server/Nano.java`：注册路由（未变）。
- `app/src/main/java/com/fongmi/android/tv/setting/Setting.java`：`isDevMcp/putDevMcp` 开关（未变）。

底层复用：`SpiderApi` 的 `site.recent().spider()`、`DebugLogStore` 诊断缓冲、
`CrashReport.readRecent()`、`OkHttp`/`okhttp3.Call`、`CatWebview.open()`、`App.activity()/post()`。
无新增第三方依赖。

## 验证

- 编译：`bash gradlew :app:compileLeanbackArm64_v8aDebugJavaWithJavac :app:compileMobileArm64_v8aDebugJavaWithJavac --offline`
  —— 两 flavor 均 BUILD SUCCESSFUL（v2.0, 2026-12-09）。
- 运行时握手：`curl /mcp/enable` → POST `/mcp` initialize 拿 session → `tools/list` 应返回 32 个工具。
