# 开发模式调试 MCP（webhtv-dev-mcp）

## 目标

在 webhtv-beta 已有的 9978 NanoHTTPD 服务上，提供一套与影视+ `ys-dev-mcp` 等价的 MCP 端点，
让 AI 客户端能直接调用爬虫、读取调试日志、操作沙箱文件、控制 WebView，从而把"看日志猜问题"
变成"AI 直接拿运行时现场数据"。

## 端点与安全

| 端点 | 方法 | 说明 |
|---|---|---|
| `/mcp` | POST | MCP 主端点，JSON-RPC 2.0（Streamable HTTP） |
| `/mcp` | GET | SSE 流（当前无主动推送事件，保持连接语义） |
| `/mcp` | DELETE | 关闭会话（带 `Mcp-Session-Id`） |
| `/mcp/sse` | GET | Legacy SSE 兼容端点 |
| `/mcp/status` | GET | 查看开关状态（不受开关保护） |
| `/mcp/enable` | GET | 打开 MCP 开关（不受开关保护） |
| `/mcp/disable` | GET | 关闭 MCP 开关并清空会话（不受开关保护） |

- 默认关闭：`Setting.isDevMcp()` 读 `Prefers["dev_mcp"]`，默认 false。
- 打开：`curl http://<设备IP>:9978/mcp/enable`；关闭：`/mcp/disable`。
- 文件工具沙箱：默认限制在 `/storage/emulated/0/VodPlus`，越界路径直接拒绝。
- 9978 无鉴权，MCP 打开期间不要暴露到公网/不可信局域网，调试完务必 `/mcp/disable`。

## 协议

- JSON-RPC 2.0，`protocolVersion: 2025-06-18`，serverInfo = `webhtv-dev-mcp/1.0.0`。
- capabilities 声明 `tools`/`resources`/`prompts`，`listChanged: true`。
- 握手：`initialize` → 服务端返回 `Mcp-Session-Id` header → 后续请求必须带该 header。
- 工具调用：`tools/call` → `{ name, arguments }` → 返回 `{ content:[{type:"text",text}], isError }`。

## 工具集（20 个）

| 分类 | 工具 | 说明 |
|---|---|---|
| 连通 | `ping` | 返回 ok/running |
| 文件 | `list_files` / `read_file` / `read_lines` / `write_file` / `create_file` / `edit_file` / `make_dir` / `move_path` / `rename_path` / `delete_path` | VodPlus 沙箱内文件操作；`delete_path` 删目录需 `recursive=true&force=true` |
| 爬虫 | `spider_site_list` | 列出当前站点 key/name |
| 爬虫 | `spider_call` | 直接调用 `homeContent/categoryContent/detailContent/searchContent/playerContent`，参数走 `key/method/params` |
| 日志 | `spider_get_debug_logs` / `spider_clear_debug_logs` | 读/清 `DebugLogStore` |
| WebView | `webview_open` | 用应用内 `CatWebview` 打开 URL |
| WebView | `webview_run_js` / `get_page_source` | 占位，需要 Activity 主线程 WebView 实例（见限制） |
| 诊断 | `diagnose` / `restore_settings` | 运行概览 / 开关提示 |

## 典型排障链（AI 自主串联）

1. 某站搜不到片 → `spider_call{key,method:"searchContent",params:{wd:"..."}}`，看原始返回。
2. 列表为空 → `spider_call{key,method:"homeContent"}` / `categoryContent`。
3. 播放失败 → `spider_call{key,method:"playerContent",params:{flag,id}}`。
4. 解析异常 → `spider_get_debug_logs{lines:300}`。
5. 文件/缓存问题 → `list_files` / `read_file` / `read_lines`。

## 实现落点

- `app/src/main/java/com/fongmi/android/tv/server/process/McpProcess.java`：协议 + 工具分发 + 文件沙箱。
- `app/src/main/java/com/fongmi/android/tv/server/Nano.java`：注册 `McpProcess` 到路由表。
- `app/src/main/java/com/fongmi/android/tv/setting/Setting.java`：`isDevMcp/putDevMcp` 开关。

底层复用：`SpiderApi` 的 `site.recent().spider()` 调用模型、`DebugLogStore.text()/clear()`、
`CatWebview.open()`、`VodConfig.get().getSites()`。无新增第三方依赖（Gson + NanoHTTPD 已存在）。

## 已知限制

- `webview_run_js` / `get_page_source` 目前是占位：webhtv 的 WebView 实例由各 Activity 持有，
  MCP 运行在 Nano 工作线程，跨线程执行 `evaluateJavascript` 需要主线程 Handler + Activity 引用。
  后续可在 `App` 或一个全局单例中注册"当前活跃 WebView"，再让这两个工具真正生效。
- `spider_call` 是同步调用，慢站源会阻塞 Nano 工作线程；NanoHTTPD 多线程模型下影响有限，
  但极端情况建议加超时。
- 工具 schema 是宽松的统一 schema（与影视+ 一致），AI 主要靠 description 理解参数；
  如需更严格，可按工具拆分 `inputSchema.required`。

## 验证

- 编译：`bash gradlew :app:compileLeanbackArm64_v8aDebugJavaWithJavac :app:compileMobileArm64_v8aDebugJavaWithJavac --offline`
  —— 已通过（2026-12-09）。
- 运行时握手：安装后 `curl /mcp/enable` → POST `/mcp` initialize 拿 session → `tools/list` 应返回 20 个工具。
