# MCP 日志排障速查（webhtv-dev-mcp）

面向用 MCP 端点 `http://<设备>:9978/mcp` 定位播放/写源问题的实操速查。所有过滤都在服务端完成，只回命中结果，**不要抓整堆日志回本地再找**。

> 验证基线：2026-12-12，真机 `http://192.168.0.101:9978/mcp`，serverInfo `webhtv-dev-mcp/2.6.1`（git `9647bde`）。标注「已实测」的项在该版本验证通过；`source=full` 的去重修复（git `578e1d8`）当时仍在编译，标注「待复测」。

## 1. 标准排障流程

```
debug_set_enabled(true)          # 开总开关（必须，否则任何日志都不记录）
debug_set_category(all=true)     # 一次全开 7 类采集，省去逐个开
复现问题
spider_get_debug_logs(source=memory, tag/grep...)   # 快查
   └─ 找不到 → spider_get_debug_logs(source=full, grep=...)  # 挖磁盘全历史
```

收尾（可选）：`debug_set_enabled(false)` 关闭，避免长期记录。调试日志只在本次进程有效，不持久化开关。

## 2. 工具与参数

### 开关类

| 工具 | 参数 | 说明 |
|---|---|---|
| `debug_set_enabled` | `enabled=true/false` | 总开关。排障第一步先开 |
| `debug_set_category` | 三选一：`category=playback` / `categories=["playback","video"]` / `all=true`，配 `enabled` | 分类采集开关。`all=true` 一次开/关全部 7 类（playback/network/video/audio/subtitle/system/lab） |

### 读取类：`spider_get_debug_logs`

| 参数 | 默认 | 说明 |
|---|---|---|
| `source` | `memory` | `memory`=内存最近窗口（快）；`full`=磁盘保留窗口（pinned+incident+4 分段+内存，突破 1MB 限制，挖历史用） |
| `lines` | `200` | 过滤后取最后 N 行 |
| `afterSeq` | `-1` | 增量起始 seq（仅 `memory`，配合返回的 `logGeneration` 轮询） |
| `category` | 空 | 粗筛分类。注意是**文本匹配**：匹配日志行里的分类名/中文标题，自定义 tag 不含这些字样会被过滤掉（见 §5） |
| `tag` | 空 | **精确按日志标签**过滤（如 `exo-seek`/`spider`/`av-diag`/自定义 tag），不误命中正文 |
| `grep` | 空 | 关键词：`a\|b` 多词任一命中（大小写不敏感）；`regex:前缀` 走正则；非法正则自动回退为字面量 |
| `context` | `0` | 命中行前后各带 N 行（上限 50） |
| `invert` | `false` | 反向过滤（排除命中行） |

返回关键字段：`text`（结果文本）、`lines`（返回行数）、`matched`（命中数）、`source`、`fullPartial`（full 模式是否部分导出）、`reset`/`gap`（增量连续性）、`version`/`logGeneration`/`oldestSeq`/`newestSeq`/`health`、`categories`、`observedOrigins`。

## 3. 典型命令

```jsonc
// 开总开关 + 全开分类
{"name":"debug_set_enabled","arguments":{"enabled":true}}
{"name":"debug_set_category","arguments":{"all":true,"enabled":true}}

// 快查：只看播放器标签的日志，带 2 行上下文
{"name":"spider_get_debug_logs","arguments":{"source":"memory","tag":"exo-seek","context":2,"lines":50}}

// 多词 OR：早切相关关键词任一命中
{"name":"spider_get_debug_logs","arguments":{"grep":"early_cut|cut|EOF|error","lines":100}}

// 正则：匹配某一类结构化事件
{"name":"spider_get_debug_logs","arguments":{"grep":"regex:diag\\.session\\.(begin|end)","lines":50}}

// 排除噪音：反向过滤
{"name":"spider_get_debug_logs","arguments":{"grep":"server: POST /mcp","invert":true,"lines":50}}

// 挖历史：内存窗口找不到时读磁盘全量
{"name":"spider_get_debug_logs","arguments":{"source":"full","grep":"jump|seek|换集","lines":100}}

// 手动打点，标记关键节点
{"name":"debug_log_add","arguments":{"tag":"mcp-probe","message":"开始播放第2集"}}
```

## 4. 增量轮询注意事项

返回的 `reset=true` 表示采集代际变了（clear/重启/禁用后重开），此前拿到的 `afterSeq` 失效，**必须重新全量拉**。`gap=true` 表示增量区间有丢行，同样应重新全量拉。正常连续时两者都为 `false`。

`health` 里的 `evictedMemory`/`droppedNormal`/`completeness` 能判断日志是否完整；若 `evictedMemory>0` 说明内存窗口有行被挤出，此时用 `source=full` 去磁盘找。

## 5. 已知边界（使用注意，非 bug）

- **`category` 是文本匹配，不是读真实分类字段。** 自定义 tag（如 `mcp-probe`）的日志行不含 "playback" 或分类中文名，用 `category=playback` 会把它过滤掉，即使采集时按分类属于播放。**精准定位优先用 `tag=`/`grep=`，`category` 只作粗筛。**
- **`source=full` 每次触发一次 export**（写临时文件、1 秒超时、受 exportLease 保护），适合排障偶发调用，**不适合高频轮询**。先 `memory` 快查，找不到再 `full`。
- `source=full` 的 `oldestSeq`/`newestSeq` 仅代表内存窗口，主体来自磁盘分段/incident，seq 不连续，不作为增量依据。

## 6. 验证记录

真机实测（git `9647bde`，已通过）：

| 项 | 结果 |
|---|---|
| instructions 含新引导 / `debug_set_enabled(true)` | ✓ |
| `debug_set_category(all=true)` 一次开 7 类 | ✓ |
| `tag=mcp-probe` 精确过滤（21 行中命中 2 行） | ✓ |
| `grep=a\|b` 多词 OR + `context=1` | ✓ |
| `regex:gamma.*marker` 正则 | ✓ |
| `invert=true` 反向过滤 | ✓ |
| 非法正则 `regex:[invalid(` 回退字面量（写入含该字面量日志后命中） | ✓ |
| `context=999` clamp 到 50 | ✓ |
| 返回 `reset`/`gap`/`health` 字段 | ✓ |

待复测（去重修复 git `578e1d8`，安装后更新）：

- `source=full` 曾发现同一 `logSeq` 因 export 同时含快照与磁盘 timeline 而**重复出现两次**；已按 `[logSeq=N]`/`"seq":N` 去重修复（git `578e1d8` 及后续转义修复）。新版安装后确认 `matched` 应等于实际条数、无重复行。
