# 工作区同步说明

本地 `/sdcard/Download/webhtv-beta` 是源码快照，没有 `.git`，Android 环境也不方便安装 git。`scripts/github_sync.py` 通过 GitHub REST API 直接完成 `status / push / pull`，只读写工作区、不依赖任何系统权限。

- 仓库：`zshdi/webhtv-beta`（private）
- 分支：`main`
- 依赖：Python 3 标准库，无第三方包

## 用法

```bash
cd /sdcard/Download/webhtv-beta

# 1) 查看本地与远端的差异
python scripts/github_sync.py status

# 2) 推送改动（--base 填当前 main 的 sha，防并发覆盖）
python scripts/github_sync.py push \
  --base <main当前sha> \
  --paths app/src/mobile/java/com/fongmi/android/tv/ui/activity/LiveActivity.java,scripts/github_sync.py \
  --message "fix(mobile/live): xxx"

# 3) 从远端更新本地
python scripts/github_sync.py pull --paths a.java,b.xml
```

不传 `--paths` 时，`push / pull` 自动取 `status` 里的 `DIFF` 列表；新增文件（`LOCAL_ONLY`）需显式写进 `--paths`。

`status` 输出含义：

| 标记 | 含义 |
|---|---|
| `D` | 双方都有但内容不同 |
| `L` | 仅本地有（新文件，未入库） |
| `R` | 仅远端有（本地缺失） |

## Token

`DEFAULT_TOKEN` 已内置在脚本中，开箱即用。覆盖优先级：

```
--token xxx  >  环境变量 GITHUB_TOKEN  >  DEFAULT_TOKEN
```

> 脚本内含长期 PAT 明文，仓库必须保持 private。轮换时改 `DEFAULT_TOKEN`，或临时传 `--token` / 设 `GITHUB_TOKEN` 覆盖，无需改脚本。

## 机制

| 动作 | 流程 |
|---|---|
| `status` | 递归取远端 tree 的 blob sha，与本地文件按 git blob sha 规则逐字节比对 |
| `push` | `--base` 乐观锁（远端被别人推过则拒绝）→ 逐文件创建 blob 并校验 sha → 以 `base_tree` 建新 tree → 建 commit → `PATCH ref` |
| `pull` | 从 contents API 取回原文写回本地 |

安全约束：所有路径做越界校验（`safe()`）；`local_tree()` 会解析工作区内所有 `.gitignore`（含 `dist/`、`plans/`、`!` 否定规则），被忽略的文件不进入 `status`，本地编译产物不再误报。`push / pull` 的显式 `--paths` 不受忽略规则限制，仍可强制操作被忽略的文件。

`status` 对存在差异的文件取远端 blob 字节、与本地做换行符归一化比对，仅 CRLF/LF 差异的单列为 `EOL`，不计入 `DIFF`，也不会被无参 `push/pull` 自动同步。`fetch()` 对非 ASCII 路径做百分号编码（中文名文件不再触发编码异常），顶层异常统一打印堆栈，避免无信息的退出。

## 其它

在电脑上正常 `git clone` 后即为原生工作副本，直接用标准 `git pull / git push` 即可，与本脚本互不冲突。
