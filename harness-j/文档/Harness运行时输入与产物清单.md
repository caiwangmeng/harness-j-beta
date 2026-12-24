# harness-j 运行时外部输入 · 运行产物落盘清单

> 实测口径：2026-12-19 15:53，macOS 12.7.6 / Temurin 21.0.13.1，2 核 4 线程 / 8GB。
> 活体进程：`pid=53021`（`harness-cli serve`，cwd=`<仓库根>`，uptime≈3.2h，fd=126/256）。
> 本文所有路径/体量均为**本机实测值**（`lsof -p 53021` + `du` + `stat` + `sqlite3` + 读代码取证），
> 代码证据格式 `类名:行号`。与 `self/清库与清日志-风险评估-20261219.md` 互为引用（那篇讲"能不能删"，这篇讲"有什么"）。

---

## 0. 一分钟总览

| 类别 | 位置 | 实测体量 |
|---|---|---|
| **外部输入（配置）** | `~/.harness/config/harness.json`、`harness-j/config/harness.conf` | 6.3KB / 2.9KB |
| **外部输入（prompt）** | `~/.harness/config/AGENTS.md`、`~/.harness/skills/*/SKILL.md` | 3.7KB / 64KB |
| **外部输入（程序）** | `bash` `git` `rg` `ffmpeg` `whisper-cli` `mvn` `scutil` `lsof` `jcmd` | — |
| **外部输入（服务）** | LLM 网关（bailian token-plan）· 飞书开放平台 · macOS 系统代理 | — |
| **DB** | `<工作区>/.harness/harness.db`（+`-wal`/`-shm`） | **13MB + 4.9MB** |
| **应用日志** | `~/.harness-j/harness.log` 等 4 族 | ~53MB |
| **JVM 日志** | `~/.harness/logs/gc-*.log` + JFR + hs_err/hprof | 19MB(+JFR 48MB) |
| **JVM 观测** | `~/.harness/logs/probe-*` | 372KB |
| **快照影子仓** | `<工作区>/.harness/snapshot/<hex>/` | 440MB（另有 **14GB 孤儿**，见 §4.1） |
| **jar 运行时副本** | `~/.harness/runtime/harness-cli-<pid>.jar` | **609MB / 34 份** |

三条主线记住就够了：

1. **输入全在 `~/.harness/config/` + 项目 `config/` 两处**，模型参数走 `harness.json` 合并链，其余零碎走 `harness.conf`（shell source，会变成真环境变量注入 JVM）。
2. **输出分三个家**：会话数据 → `<工作区>/.harness/`；JVM 与探针 → `~/.harness/logs/`、`~/.harness/tmp/`；进程标准流副本 → `~/.harness-j*`（家目录根）。
3. **同一行日志最多落 3 处**（log4j2 滚动文件 / stderr 副本 / 会话文件），这是设计如此，不是 bug。

---

## 1. 外部输入

### 1.1 配置：`harness.json` 合并链（模型/provider/压缩/权限）

加载入口 `ModelConfig.get()`（`ModelConfig.java:120-137`），后者**深覆盖**前者：

| 序 | 路径 | 本机实况 | 代码证据 |
|---|---|---|---|
| 1 | `~/.config/harness/config.json` | 不存在 | `ModelConfig.java:475` |
| 2 | `~/.config/harness/harness.json` | 不存在 | `:476` / `CliDefaults.java:26` |
| 3 | `~/.harness/config/config.json` | 不存在 | `:477` / `CliDefaults.java:22` |
| 4 | **`~/.harness/config/harness.json`** | **存在 6.3KB（当前生效主源）** | `:478` / `CliDefaults.java:24` |
| 5 | 自 cwd 向上到 git root，每级试 4 个：<br>`harness.json` / `harness.jsonc` / `.harness/harness.json` / `config/harness.json` | 仅 `harness-j/config/harness.json`(3.5KB) 命中（serve 的 cwd 是仓库根，`harness-j/` 不在其上，实际**未参与** serve 装配） | `:481-484,488`（`reverse` ⇒ 越近 cwd 越优先） |
| 6 | `-c/--config <file>` → `pointTo()` | 未用 | `:49-52`、`Assemble.java:48` |
| 7 | `HARNESS_CONFIG_CONTENT`（内联 JSON，最高优先级） | 未设 | `:131,145-165` / `CliDefaults.java:18` |

生效内容（脱敏）：`provider` 只有 1 个 id `bailian-token-plan`；`model=bailian-token-plan/auto`、`small_model=bailian-token-plan/qwen3.6-flash`；另有 `compaction`、`permission` 两段。

特性：JSONC 容错（`//` 注释 + 尾逗号，`:41-44`）；字符串占位符 `{env:VAR}`（`:535-543`，未定义→**空串**）与 `{file:path}`（`:544-559`，读失败→**保留原文 + WARN**）；合并后整棵树递归展开（`:517-533`）。

### 1.2 配置：`harness.conf`（legacy KEY=VALUE，非模型项）

`Assemble.loadConf()`（`Assemble.java:376-401`）解析序：`$HARNESS_CONF` → `<workDir>/config/harness.conf` → `<workDir>/../config/harness.conf`，**首个命中即 return（不做层级合并）**。
同时它被 `bin/harness-j.sh:79` 用 `set -a` **source**，因此其中的赋值会成为真环境变量注入 JVM；显式同名 env 在 `:80-88` 回填赢过 conf，**唯一例外是 `JAVA_HOME`（conf 优先，因为本机系统默认 java 是 1.8）**。

本机 `harness-j/config/harness.conf` 实际生效键（值已脱敏）：

```
JAVA_HOME  HARNESS_WORK_DIR  HARNESS_PROMPT_CACHE
HARNESS_ASR  HARNESS_WHISPER_BIN  HARNESS_WHISPER_MODEL  HARNESS_WHISPER_THREADS  HARNESS_WHISPER_GPU
```

其余可调项（当前注释态，模板见 `config/harness.conf.example`）：
`HARNESS_TMP_DIR` `HARNESS_LOG_DIR` `HARNESS_LOG_HOME` `HARNESS_LOG_TARGET` `HARNESS_LOG_FILE` `HARNESS_RENDER_LOG` `HARNESS_PID_FILE` `HARNESS_PORT` `HARNESS_WEB_DIR` `HARNESS_JAVA_OPTS` `HARNESS_JAVA_OPTS_EXTRA` `HARNESS_TMP_KEEP_DAYS` `HARNESS_SHELL_LOG_MAX/KEEP` `HARNESS_PROBE*` `HARNESS_APPROVAL_TIMEOUT_MS` `HARNESS_CONTINUE_ON_DENY` `HARNESS_PREMATURE_NUDGE` `HARNESS_FEISHU*` `HARNESS_ASR_KEY/BASE_URL/MODEL`。

### 1.3 prompt 注入类输入

| 用途 | 路径 | 边界 | 证据 |
|---|---|---|---|
| 机器级 AGENTS.md（本机实际生效那份） | `~/.harness/config/AGENTS.md`（3.7KB，即注入给你的这段"本机事实与工作约定"） | 存在即读 | `ContextDefaults.java:92` → `PromptComposer.java:75-76` |
| 兼容旧位置 | `~/.claude/CLAUDE.md` | 与上叠加 | 同上 |
| 项目级 AGENTS.md | 从 **会话 workDir** 向上找 `{AGENTS.md, CLAUDE.md, CONTEXT.md}`，**first-win，12 层封顶** | 本机仓库根**无** AGENTS.md → 项目层为空 | `ContextDefaults.java:88,90`；`PromptComposer.java:97-115` |
| 技能（全局） | `~/.harness/skills/*/SKILL.md`（本机 `harness-package`） | 深度 2 | `ContextDefaults.java:94` → `PromptComposer.java:152-174` |
| 技能（项目） | `<workDir>/.harness/skills`、`<workDir>/.claude/skills` | 同名覆盖全局 | `ContextDefaults.java:96,98`；懒加载 `ReadSkillTool.java:24-39` |
| 工作区根 | `HARNESS_WORK_DIR` → `HARNESS_WORKSPACE` → `user.dir`（支持开头 `~`） | 无默认落 cwd | `Assemble.java:473-481` |

⚠️ **两套 findUp 边界不一致**：`harness.json` 以 git root 为界（`ModelConfig.java:485`），`AGENTS.md` 以固定 12 层为界（`ContextDefaults.java:88`）。深目录/裸目录会出现"AGENTS.md 读到了、config 没读到"的怪现象。

### 1.4 外部可执行程序（全部 exec 调用点 + 缺失后果）

| 程序 | 怎么用 | 缺失后果 | 证据 |
|---|---|---|---|
| **`bash`** | `bash -c "set -o pipefail; <cmd>"`，cwd=会话 workDir，stdin 接 `/dev/null`，stdout+stderr 合并 | **核心工具不可用** | `BashTool.java:125-129` |
| **`git`** | 快照影子仓全套：`init --bare`/`add -A --ignore-errors`/`write-tree`/`commit-tree`/`update-ref`/`diff --name-status`/`checkout`/`repack`/`prune`/`--version`；env 注入 `GIT_DIR`/`GIT_WORK_TREE`/`GIT_INDEX_FILE` | `available()=false`，**快照静默关闭** | `ShadowGit.java:94,107,108,118,131-135,459-464` |
| **`rg`**（ripgrep） | `rg --no-config --files / --json`；探测序 `-Dharness.rg` → `$HARNESS_RG` → `PATH` → 固定候选 | 退回纯 Java 遍历 + WARN | `Ripgrep.java:71-92,139`；`ToolDefaults.java:102-106` |
| **`whisper-cli`** | `-m -f -l -np -t [-ng]`；候选名 `{whisper-cli,whisper-cpp,main}`，查找序 `$HARNESS_WHISPER_BIN`→`PATH` | ASR 后端不可用（`Status.off`） | `WhisperCppAsr.java:25,39-48,112-120` |
| **ggml 模型文件** | 本机 `~/soft/models/ggml-small-q5_1.bin`；内置候选 6 个（`~/soft/models/ggml-small.bin`、`/usr/local/models/…`、`~/.cache/whisper/…`） | 同上 | `WhisperCppAsr.java:26-31,54-59` |
| **`ffmpeg`** | 探活 `-version`(5s)；转码 `-i pipe:0 -vn -ac 1 -ar 16000 -f wav pipe:1`(60s) | **原字节透传**（whisper 收到 webm/opus 会转写失败） | `Audio.java:28-29,38-41,62-65` |
| **`mvn`** | 仅启动器：源码比 jar 新时自动 `mvn -q package -DskipTests`（`HARNESS_AUTO_BUILD=0` 关） | 构建失败→起不来 | `bin/harness-j.sh:179-205` |
| **JDK 21 的 `java`/`jfr`/`jcmd`** | 运行本体；`jfr summary`、`jcmd JFR.dump` 由日志命令调用 | 定位序 `JAVA_HOME`→`/usr/libexec/java_home -v 21`→`PATH` | `bin/resolve-jdk.sh:14-27`；`bin/harness-j-log.sh:160-168` |
| MCP server 子进程 | `ProcessBuilder(command,args)`，配置读 `<workDir>/.harness/mcp.json` | **本里程碑不接线**：`Assemble.java:99` 明确忽略，`loadInto` 无生产调用点 | `McpLoader.java:32-46`；`ToolDefaults.java:174` |
| shell 侧运维（不影响 JVM） | `lsof` `ps -ww` `scutil --proxy` `curl` `open` `sqlite3` `ulimit` | 只影响脚本能力 | `bin/harness-j.sh:216,222-247,311,351`；`bin/harness-j-log.sh:79-82` |

> 澄清一条容易误传的事实：**本工程不使用 `afplay`/`afconvert`/`avconvert`**（全仓 grep 零命中），也**不使用 `javax.sound` 直采麦克风、不读剪贴板**（无 `System.console()`、无 `pbcopy/pbpaste`）。语音只能由浏览器录好后 POST 上来。

### 1.5 网络与外部服务

| 目标 | 地址来源 | 协议/端点拼法 | 证据 |
|---|---|---|---|
| LLM 网关（当前唯一 provider） | `provider.bailian-token-plan.options.baseURL` | 协议判定序：`protocol` > `npm` 关键字 > baseURL 含 `anthropic` > 默认 openai | `ModelConfig.java:439-454,250-251` |
| ↳ anthropic 协议 | `HARNESS_BASE_URL` / provider 段 | `base[/v1]/messages`，头 `x-api-key` + `anthropic-version: 2023-06-01` | `AnthropicClient.java:80-87` |
| ↳ openai 兼容 | 同上 | `base + /chat/completions`，头 `Authorization: Bearer` | `OpenAICompatClient.java:122-128` |
| **API KEY** | `provider.options.apiKey`（推荐写 `{env:...}`/`{file:...}`）→ 否则 env：anthropic `HARNESS_API_KEY\|ANTHROPIC_API_KEY`；openai `HARNESS_API_KEY\|OPENAI_API_KEY\|ZHIPU_API_KEY\|DEEPSEEK_API_KEY` | 缺失且无 harness.json → 退回 `mock` 演示 | `Assemble.java:304-308,277-284` |
| 飞书 IM 通道 | `$HARNESS_FEISHU_CONFIG` → `$HARNESS_J_HOME/../self/feishu/…` → `.harness/feishu.json` → 工作区及父/祖父目录下的 `self/feishu/…` → **运行时推断的仓库根** `RepoPaths.repoRoot()/self/feishu/feishu_config.json`（本机命中） | 域名默认 `https://open.feishu.cn`；`HARNESS_FEISHU=off` 连文件都不读；env 值支持 `~/` 展开 | `ImSettings.java:candidates()/add()`；`RepoPaths.java`；`ImDefaults.java:60` |
| 飞书通道实现 jar | `$HARNESS_FEISHU_JAR` 或 `d-impl/harness-im-feishu/target/*-all.jar`（本机命中，`ServiceLoader` 挂载） | 缺则 `ImMount` 只 WARN | `bin/harness-j.sh:38-47`；`ImChannelLoader.java:27` |
| 云 ASR（备选） | `HARNESS_ASR_KEY/BASE_URL/MODEL/STYLE/LANG`，base 未给时从 `HARNESS_BASE_URL` 推导，兜底 `https://dashscope.aliyuncs.com/compatible-mode/v1` | 本机 `HARNESS_ASR=whisper`（离线，不走云） | `AsrFactory.java:20-24`；`QwenAsr.java:56-67` |
| `web_fetch` 任意 URL | 模型给 | UA `harness-j/0.1`，上限 8MB/15s | `WebFetchTool.java:47-60` |

**代理是输入之一（环境事实，不是配置项）**：macOS 的 JDK 启动即读系统代理，故 `bin/jvm-opts.sh:62` 显式钉白名单
`-Dhttp.nonProxyHosts=localhost|127.*|[::1]|*.aliyuncs.com|*.feishu.cn`，并由 `bin/harness-j.sh:156-170` 用 `scutil --proxy` 把代理导出成 `http(s)_proxy` 给子进程。另有 `-Djdk.httpclient.keepalive.timeout=30` 防池内陈旧连接被 `RetryPolicy` 掩盖成"偶发慢"。

### 1.6 交互 / 请求侧输入

| 通道 | 细节 | 证据 |
|---|---|---|
| **stdin** | REPL 逐行读；headless 模式泵 `/approve <id>`、`/reject <id>`、`/answer <id> <文本>`；EOF 轮询 | `Main.java:165,186,293`；`CliDefaults.java:112,114` |
| **HTTP**（serve:48080） | `POST /api/run`、`/api/approve`、`/api/answer`、`/api/workdir`、`/api/revert`、`/api/rename`、`/api/delete`、`/api/sort`、`/api/stop`；`GET /api/sessions`、`/api/history`、`/api/pending`、`/api/status`、`/api/stats`、`/api/event`(SSE)、`/api/raw`、`/api/rail`、`/api/timing`、`/api/waiting`、`/api/done`、`/api/asr-status`；`POST /api/asr` | `ServeCommand.java`（createContext 与路由表） |
| **语音裸字节** | `POST /api/asr` body=MediaRecorder 的 webm/opus 或 wav，上限 32MB，`?lang=` | `ServeCommand.java:1050-1072`；`Audio.java:13` |
| **飞书消息** | 作为第三输入通道：`/run`、审批回答、切目录（`~` 可展开，且只允许切到 defaultWorkDir 或 `$HOME` 之下） | `ImBridge.java:325-332`；`ImView.java:155-163` |
| 人工等待 | 审批 900s、提问 900s（到期前 60s 再提醒），env 可覆盖 | `EngineDefaults.java:40,47,51` |
| 子进程 stdin | **一律 `/dev/null`**（防常驻服务卡死） | `BashTool.java:128`；`Ripgrep.java:141` |

### 1.7 前端静态资源（serve 的输入，不打进 jar）

- `serve` 从**磁盘目录**按 URL 路径直读：`Files.readAllBytes(webDir/<path>)`，防穿越（`f.startsWith(webDir)`），手写 Content-Type + `Cache-Control: no-cache`（ES Module 免构建直发）— `ServeCommand.java:1591-1620`。
- 解析序（Java 侧 `ServeCommand.resolveWebDir` → `RepoPaths.webDirCandidates`）：位置参 / `--web` → `HARNESS_WEB_DIR` → 工作区兄弟目录 `harness-front/harness-h5` → 工作区内同名相对路径 → **推断出的仓库根 / 工程根** → 家目录约定；全落空则取末位候选并 WARN，绝不返回一个凭空写死的路径。脚本侧 `bin/harness-j.sh:resolve_web_dir` 同口径。本机命中 `<仓库根>/harness-front/harness-h5`。
- 实测 jar 内**无任何** `.html/.css/.js`（`harness-cli/pom.xml` 的 shade 只合 class + `META-INF/services`）→ 前端必须与工程一起部署。**换机不再需要改任何常量**：目录位置由脚本/`RepoPaths` 现场推断；只有把前端挪出上述候选布局时才需显式 `--web`/`HARNESS_WEB_DIR`。（旧实现在 `CliDefaults.DEF_FALLBACK_WEB_DIR` 写死某机器某账号的绝对路径，换环境即 404 且无提示，已废弃。）

---

## 2. 运行时输出

### 2.1 数据库（SQLite，WAL）

**唯一真源**：`<workDir>/.harness/harness.db`（`Assemble.java:51-60`；`CliDefaults.java:50` `DEF_DATA_DIR=".harness"`、`:66` `DEF_DB_FILE`）；`--mem` 时换 `InMemorySessionStore`。打开即建表并设 `journal_mode=WAL, busy_timeout=5000, foreign_keys=ON`（`SqliteSessionStore.java:29-42`）。

| 表 | 行 | 体量 | 内容 |
|---|---|---|---|
| `message` | 2510 | 8748KB | 会话消息正文（绝对大头） |
| `event` | 8317 | 940KB | **事件溯源**：`message.appended` 2588 / `context_window` 2145 / `tool_timing` 1294 / `prompt_budget` 1073 / `usage` 1072 / `injection` 95 / `run_timing` 11 |
| `session` | 13 | ~小 | workdir/model/title/turns/cost/tin/tout/cache_r/cache_w/ratio_st/ratio_sc/ord |
| `grant_row` | 4 | 极小 | 已放行的工具+pattern（`tool,pattern` 主键） |
| `todo` | 1 | 小 | 待办整棵 JSON |

进程实际持有句柄（`lsof -p 53021`）：`19u harness.db`、`20u -wal`、`21u -shm` + `-shm` 作为 `txt` 映射 —— **`.db-wal`/`.db-shm` 不是垃圾，进程存活期间删它等于删数据**。

> ⚠️ 全仓代码里**不存在** `sessions.db` 这个名字（grep 零命中），但本机 `<工作区>/.harness/sessions.db`(60KB，0 行) 与 `~/.harness/harness.db`(4.1MB) 都是**旧版本遗留孤儿**，无任何进程持有。清库风险评估里把 `sessions.db` 当现役库是错的。

### 2.2 应用日志（**四个落点，名字相近但绝不同名**）

| # | 路径 | 谁写 | 内容 | 轮转 | 读法 |
|---|---|---|---|---|---|
| 1 | **`~/.harness-j/harness.log`**（142KB） | log4j2 RollingFile | 结构化：时间戳/级别/线程，**无 ANSI，首选** | 自动：20MB×5，`filePattern=${harness.log.file}.%i` | `harness-j-log [n]` / `follow` |
| 2 | `~/.harness-j.stderr.log`（144KB） | shell `2>>` | 进程 stderr 落盘副本（= #1 的另一份拷贝，**外加未被门面接管的裸 stderr、`[jvm]`/`[launch]` 两行**） | 启动时手轮：`HARNESS_SHELL_LOG_MAX`=20MB、`KEEP`=3 | `harness-j-log raw` |
| 3 | `~/.harness-j.render.log`（**5.2MB**） | shell `>>` | 进程 stdout = CLI 渲染流（token 碎片 + ANSI） | 同上 | `harness-j-log render` |
| 4 | **`~/.harness/tmp/harness/logs/harness-<sid>.log`**（**119 份 / 36MB**） | `RunLog`（每会话一份） | 单会话全过程；serve 每会话独占一份互不串台；启动噪声落 `harness-serve-boot-<ts>.log`；CLI run/repl 的 boot 自动并入同一份 | 启动时按 **`HARNESS_TMP_KEEP_DAYS=14`** `find -mtime +14 -delete`（同时扫旧落点 `$TMPDIR/harness/logs`） | `harness-j-log sessions` / `sess [sid]` |

  实测这 119 份的构成（也是"这台机器被起了多少次"的流水账）：`harness-web-*` 54（会话）· `harness-serve-boot-*` **53（serve 启动次数）** · `harness-deps-boot-*` 5 · `harness-cli-*` 3。12-19 当天 boot 8 次。

关键实现点（排障必知）：

- **#1 只有在解析出路径时才装载**：`harness.log.file` / `HARNESS_LOG_TARGET`（`Log4j2Provider.java:228-231`）。解析不出就是 **console-only —— 没有默认文件路径**。历史上"以为开了文件日志其实没开"的根因，就是把它与 shell 侧的 `HARNESS_LOG_FILE` 混为一谈。
- **#2/#3 绝不能指向 #1**：log4j2 轮转是 `rename`，shell 持旧 fd 会跟着 inode 写进 `.1`，表现为"轮转后日志消失"（`bin/harness-j.sh:101-103`；轮转动作必须排在 `nohup` 之前，见 `:337`，实现 `rotate_shell_log()` 在 `:112-124`）。
- **`-Djava.io.tmpdir` 被钉到 `~/.harness/tmp`**（`jvm-opts.sh:51`），所以 #4 不在 `/tmp`、系统不会自动清 → 靠上面那个 14 天自回收。不走 `bin/harness-j.sh` 启动（IDE、裸 `java -jar`、e2e 脚本）就没注入该属性，#4 会掉到 `$TMPDIR/harness/logs`，实测两处并存过 42 个孤儿。
- **级别唯一真源 `HARNESS_LOG`**（默认 info）：`HARNESS_LOG=info,dev.harnessj.compaction=debug` 前缀最长匹配；换实现 `HARNESS_LOG_PROVIDER=simple|none`；自带配置 `HARNESS_LOG_CONFIG=<路径|URL>`（`Log4j2Provider.java:77-98`；`Levels.java:19-20,50`）。
- **历史遗留 `~/.harness-j.log` 仍在（36.6MB）**：改造前 stdout+stderr 混写，29.7 万行里只有 2361 行带时间戳。回溯用 `grep -E '^20[0-9]{2}-' ~/.harness-j.log`。

### 2.3 JVM 日志（`~/.harness/logs/`，即 `HARNESS_LOG_DIR`）

| 产物 | 模式 | 实测 | 参数出处 |
|---|---|---|---|
| **`gc-<时间戳>.log`** | `-Xlog:gc*:file=…gc-%t.log:time,uptime,level,tags:filecount=5,filesize=20m` | **50 个 / 18.8MB**（最大单份 2.1MB，跨 12-14→12-19） | `jvm-opts.sh:84` |
| **`serve.jfr`** | `-XX:StartFlightRecording=name=harness-serve,settings=default,disk=true,dump-on-exit=true,maxsize=64m,maxage=24h` | **0 字节**（chunk 在子目录，见 §2.5） | `jvm-opts.sh:95` |
| `hs_err_pid%p.log`（serve）/ `hs_err_cli_pid%p.log`（CLI） | `-XX:ErrorFile` | 0 个（未崩溃） | `jvm-opts.sh:81,109` |
| `*.hprof` | `-XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=$HARNESS_LOG_DIR` | 0 个 | `jvm-opts.sh:79,110` |
| `dump-<时间>.jfr` | 由 `harness-j-log jfr` 在 `serve.jfr` 为空且进程活着时 `jcmd JFR.dump` 现截 | 0 个（按需产） | `harness-j-log.sh:160-165` |

两个刻意的设计：GC 日志**不带 safepoint**（本机 2s 一条 Cleanup，一天十几 MB，会把真正的 GC 历史挤出去；要看停顿抖动单独加 `HARNESS_JAVA_OPTS_EXTRA="-Xlog:safepoint:file=…"`）；JFR **只在 serve 档开**（`default` 配置实测 <1% CPU，双核机事后取证唯一低成本手段）。

### 2.4 JVM 观测日志（进程自述探针 `-javaagent`，整层可摘）

同一目录 `~/.harness/logs/`：

| 产物 | 内容 | 实测 | 出处 |
|---|---|---|---|
| **`probe-<pid>.log`** | 启动横幅（生效 JVM 参数 / gcLog / jfr 路径）+ 周期心跳 + 越水位告警 + 未捕获异常 + 退出遗言 | **51 份 / 372KB**（每进程一份，无回收） | `ProbeLog.java:50`；轮转 **4MB 一次**（`ProbeDefaults.java:48 DEF_LOG_MAX_BYTES`） |
| **`probe.json`** | 最新体征快照（单行 JSON，覆盖式） | 2KB | `ProbeDefaults.java:42 SNAPSHOT_FILE`；写 `SnapWriter.java:44-45` |
| **`probe-state`** | 上次启动标记（判"是否硬退出"） | 67B：`boot pid=53021 at=… profile=serve java=21.0.13.1` | `BootReport.java` |

`probe.json` 当前读数（本机实况，值得抄进巡检脚本）：
`heapUsed=103MB/committed=151MB/max=787MB(12.8%)`、`meta=53MB/192MB`、`direct=4.28MB/15 buffers`、`threads=46(peak 50)`、`gcYoung=941 次/5571ms`、`gcFull=606 次/3173ms`（G1 的 concurrent cycle 计入 FGCC，非真停顿灾难）、`classes=7970`、**`fdCount=126 / fdMax=256`（49%，本机真实风险项）**、`crashFiles=0`、`ticks=192`、`alarms=10`。

开关：`HARNESS_PROBE=off|serve|on`（默认 serve，只挂常驻）、`HARNESS_PROBE_INTERVAL=60`、`HARNESS_PROBE_DIR`（默认随 `HARNESS_LOG_DIR`）、`HARNESS_PROBE_JAR`、`HARNESS_PROBE_VERBOSE=1`、`HARNESS_FD_MAX`/`-Dharness.probe.fdmax`（由 `ulimit -n` 自动带入）。**jar 不存在就静默跳过 —— 观测件绝不能把进程挡在门外。**

读法：`harness-j-log probe` / `crash` / `jfr` / `gc`；`harness deps` 做第三方清单与日志绑定自检。

### 2.5 其它运行时落盘

| 路径 | 谁写 | 用途 / 实测 | 证据 |
|---|---|---|---|
| `<工作区>/.harness/snapshot/<hex>/` | ShadowGit（裸仓，`objects/info/alternates` 指向用户仓 `.git/objects`） | 目录名=workTree 绝对路径 hashCode 的 hex；ref 前缀 `refs/harness/<sid>/{head,step-N,pre-revert-N}`，每会话留 40 步后断链+gc；可 `-Dharness.snapshot.keep` 覆盖。**实测 4 仓 / 440MB，其中 `409f2a80` 434MB（2071 loose objects + 4.6MB pack）** | `ShadowGit.java:66-72,176-181,394`；`SnapshotDefaults.java:37-58` |
| `<工作区>/.harness/tool-output/<toolId>-<nanoTime>` | Truncate | 超长工具输出全文落盘（**当前 0 个**，无自动回收） | `Truncate.java:19-24,43-48`；`ToolDefaults.java:14` |
| `<工作区>/.harness/traces/trace_<sid>_<millis>.json` | Tracer | **仅显式导出时写**（`harness … --export-trace`），4 个/16KB；无 trace 反序列化，读回不写 | `Tracer.java:19-22`；`Main.java:513` |
| `<工作区>/.harness/im-bindings.properties` | ImBindings | 飞书 chat→sid 映射 + `.at`/`.hist`/`open.*`/`name.*`（313B）；读坏退空表+WARN | `ImBindings.java:67-70,288-305`；`ImDefaults.java:88` |
| **`~/.harness/runtime/harness-cli-<pid>.jar`** | 启动器 | **每进程复制一份 jar**（避开运行中 jar 被重新 `mvn package` 替换导致 mmap 炸裂）。清理是"启动时删 mtime>1 天"→ **本机 34 份 / 609MB 全在 24h 内，一次没清掉** | `bin/harness-j.sh:26-33`（`RUN_DIR`） |
| `~/.harness/tmp/sqlite-3.45.3.0-<uuid>-libsqlitejdbc.dylib`(+`.lck`) | sqlite-jdbc | native 库解包（本机 **3 份 × 1.2MB**，`.lck` 常驻 0B）。这就是 `org.sqlite.tmpdir` 必须钉出 `/tmp` 的原因 | `jvm-opts.sh:15,52` |
| `~/.harness/tmp/<启动时间>_<pid>/*.jfr` | **JVM 自身**（JFR repository） | **真正的录像在这里**：实测活进程目录 48MB（4 个 chunk，最新 `2026_12_19_15_10_10.jfr`）、已死进程 `2026_12_19_10_56_37_23947` 仍留 516KB | `lsof -p 53021` fd 11u/85u |
| `~/.harness/tmp/harness-asr-*.wav` | Audio | ASR 中转 wav（`deleteOnExit` + 用完即删，稳态无残留） | `Audio.java:111-116` |
| `~/.harness-j.pid` | 启动器 | serve pid（6B）；`harness-j-stop`/`harness-j-log` 三方共用 | `bin/harness-j.sh:93,347` |
| git 侧被写到的用户文件 | ShadowGit | `<.git>/info/exclude`（追加 dataDir 相对路径 + `node_modules/`）、`<.git>/objects/info/alternates` | `ShadowGit.java:186-205,176-181` |
| jar 内只读资源 | — | `META-INF/harness/third-party.txt`（打包期 `dependency:list` 生成，缺失降级 CodeSource 探测）、`harness-log4j2-console*.xml` | `DepsCommand.java:29,72-88`；`Log4j2Provider.java:95,125` |

---

## 3. 目录树（家目录侧，实测）

```
~/.harness/                    15GB ← 其中 14GB 是 §4.1 的孤儿
├── config/                    7.4MB
│   ├── harness.json           ★ 生效的模型配置（6.3KB）
│   ├── AGENTS.md              ★ 生效的机器级 system 注入（3.7KB）
│   ├── harness中断根因分析-20261215.md   （顺手落在这的人写的文档）
│   └── .harness/              7.4MB ← 曾以 ~/.harness/config 为工作区跑过 → 又一个 harness.db（5 session，最后活动 12-15 16:44）
├── skills/                    14GB ★
│   ├── harness-package/       64KB  ← 真技能（SKILL.md + scripts）
│   └── .harness/snapshot/90289b44/  14GB ← 孤儿影子仓（§4.1）
├── logs/                      19MB  ← JVM 日志 + JVM 观测日志
│   ├── gc-<ts>.log ×50  18.8MB
│   ├── probe-<pid>.log ×51  372KB  +  probe.json  +  probe-state
│   └── serve.jfr 0B（chunk 在 tmp 下）
├── tmp                        90MB  ← = -Djava.io.tmpdir
│   ├── harness/logs/harness-*.log ×119  36MB   ← 会话日志（14 天自回收）
│   ├── 2026_12_19_12_35_58_53021/  48MB  ← 活进程 JFR repository
│   ├── 2026_12_19_10_56_37_23947/  516KB ← 死进程 JFR repository（残留）
│   └── sqlite-*.dylib ×3  3.6MB（+.lck）
├── runtime/                   609MB 34 份 harness-cli-<pid>.jar
├── harness.db(+shm/-wal)      旧库孤儿（12-17 后无人持有）
└── tool-output/               0
~/.harness-j/harness.log       142KB  ← log4j2 结构化（首选）
~/.harness-j.stderr.log        144KB  ← stderr 副本
~/.harness-j.render.log        5.2MB  ← stdout 渲染流
~/.harness-j.log               36.6MB ← 历史遗留混写
~/.harness-j.pid               6B

<工作区>/                      $HARNESS_REPO_ROOT（本机即 harness-j-beta 根）
├── .harness/                  465MB
│   ├── harness.db 13MB + -wal 4.9MB + -shm   ★ 现役会话库（pid 53021 持有）
│   ├── harness.db.bak-20261218 4.4MB(+shm/wal) 手备
│   ├── sessions.db 60KB       ← 旧版遗留孤儿（0 行）
│   ├── snapshot/  440MB ×4 仓
│   ├── traces/  16KB ×4
│   ├── tool-output/  0
│   └── im-bindings.properties 313B
├── self/feishu/feishu_config.json   ★ 输入（145B，未入 git）
└── harness-j/config/{harness.conf,harness.json}  ★ 输入（含明文密钥，gitignore）
```

---

## 4. 体检发现（按严重度，均来自实测）

### 4.1 🔴 `~/.harness/skills/.harness/snapshot/90289b44/` = **14GB** 孤儿影子仓
成因链很清楚：某次以 `~/.harness/skills`（或其父级）作为 workDir 起过 serve → 数据目录 `…/skills/.harness/` → 快照仓把**它自己**也当工作树内容收了（`git ls-files` 里能看到 `.harness/snapshot/90289b44/HEAD`、`harness.db-wal`，即**自我嵌套**），256 个 loose-object 目录、无 alternates 兜底、`refs` 空 ⇒ 这些对象已无人引用。
- 影响：`~/.harness` 15GB 里 14GB 是它；且**每次扫 skills 目录的技能加载路径都要路过它**。
- 处置：`rm -rf ~/.harness/skills/.harness`（refs 空 = 无恢复价值）。根因要防：技能扫描的 `maxDepth=2`（`PromptComposer.java:152-174`）目前能挡住，但 `ShadowGit` 的 `add -A` 对"工作区里嵌套 `.harness`"没有排除项——`info/exclude` 只排了 dataDir 自身与 `node_modules/`（`ShadowGit.java:186-205`），**建议把 `**/.harness/snapshot/` 加进 exclude**。

### 4.2 🟠 GC 日志的 `filecount=5` 不跨启动生效
`-Xlog:gc*:file=…/gc-%t.log` 里 `%t` 每次启动都是新 basename，于是轮转窗口只在本进程内有效 → 实测攒了 **50 个文件 / 18.8MB**（跨度 12-14→12-19），与"5×20MB 封顶"的直觉不符。同类问题：`probe-<pid>.log` 每进程一份、**完全无回收**（51 份）。
- 建议：`jvm-opts.sh` 里已有 `HARNESS_TMP_KEEP_DAYS` 的自回收范式，对 `~/.harness/logs/gc-*.log`、`probe-*.log` 补一条同样按 mtime 的 `find -delete` 即可（零风险，两个都是纯观测件）。

### 4.3 🟠 `~/.harness/runtime/` 609MB 副本，清理条件是"启动时 + mtime>1 天"
双核机上重启极频繁（RunLog 里有 **53 份 `harness-serve-boot-*`**＝累计起过 53 次 serve；12-19 一天就 8 次）→ 旧副本很少有机会超过 24h，实测 34 份全部 ≤1 天、合计 609MB。每份 18.8MB。
- 建议：把阈值改成"保留最近 N 份 + 非存活 pid"（pid 可从文件名取，比对 `kill -0`）。

### 4.4 🟠 `serve.jfr` 恒为 0 字节，录像实际在 `~/.harness/tmp/<ts>_<pid>/`
`disk=true` 只按 chunk 落 repository 目录，`filename=` 那个文件要等 `dump-on-exit` 才写。人已预见（注释 `jvm-opts.sh:89-91`），但**目录位置没人说**：`harness-j-log jfr` 是 `ls -t $GCLOG_DIR/*.jfr`，扫不到 tmp 里的 chunk 目录；而**已死进程的 chunk 目录不会被回收**（实测残留 516KB）。
- 建议：`harness-j-log.sh:155` 的 `J=` 候选里补 `"$HARNESS_TMP_DIR"/*/$(basename)`，或在 `jvm-opts.sh` 里给 JFR 加 `repository=` 显式指到 `~/.harness/logs/jfr/` 并按 `maxage` 清。

### 4.5 🟡 会话库分散：本机共 **5 个**库文件（4 个 `harness.db` + 1 个 `sessions.db`）
`<工作区>/.harness/harness.db`(13MB，**现役**，13 session / 8317 event，pid 53021 持有) · 同目录 `sessions.db`(0 行，旧版遗留) · `~/.harness/harness.db`(4.1MB，最后活动 12-16 00:50) · `~/.harness/config/.harness/harness.db`(4.9MB，5 session，最后活动 12-15 16:44) · `~/.harness/skills/.harness/harness.db`(0.5MB + 4MB 未 checkpoint 的 wal，即 4.1 的现场) —— 全是"在别的目录起了 serve"的结果，`harness-j-log db` 靠 `lsof cwd` 反推工作区才勉强不出错（`bin/harness-j-log.sh:32-44` 的 `serve_pid`/工作区探测正是为此）。

⚠️ **判"哪个库还活着"别信 mtime**：`sqlite3 <db> "select …"` 这类只读查询也会触发 checkpoint，把 mtime 刷成当下、把 `-wal` 清成 0（本文勘察过程中就把自己刚查的 `~/.harness/config/.harness` 的 mtime 从 12-15 刷成了查询时刻）。可靠依据只有两个：`lsof -t <db>` 有没有持有者、以及库内 `select datetime(max(updated)/1000,'unixepoch','localtime') from session`。顺带一条：真要做快照/拷贝，`cp` 一个带 `-wal` 的库是不一致的，得 `sqlite3 <db> ".backup <dst>"`。

盘点本机全部库 + 存活判据（一条命令搞定）：

```bash
for db in ~/.harness/harness.db ~/.harness/*/.harness/harness.db ~/.harness/*/*/.harness/harness.db \
          "$PWD"/.harness/*.db; do
  [ -f "$db" ] || continue
  printf '%s  持有=%s  session=%s 最后活动=%s\n' "$db" "$(lsof -t "$db" 2>/dev/null | tr '\n' ',')" \
    "$(sqlite3 "$db" 'select count(*) from session;' 2>/dev/null)" \
    "$(sqlite3 "$db" "select datetime(max(updated)/1000,'unixepoch','localtime') from session;" 2>/dev/null)"
done
```
- 建议：`serve` 启动时若 `workDir` 落在 `~/.harness/**` 之下（那就是数据目录本身！），直接拒绝或强制 `--mem`。

### 4.6 🟡 文档与现实不符的两处
1. **`$HARNESS_CONFIG` 未接线**：常量定义（`CliDefaults.java:16`）+ 三处文档宣称它是合并链的一层（`Main.java:554`、`ModelConfig.java:28`、`harness.conf.example:56`），但全仓唯一的读取点**不存在**（只有 `ModelConfig.java:173` 把它打进日志文案）。按文档 `export HARNESS_CONFIG=…` 会**静默无效**，排他单文件只有 `-c/--config`。
2. `.gitattributes` 不被 Java 代码读，但会被 `git add -A` 子进程**间接执行** filter —— 它是隐性输入（`ShadowGitTest.java:88` 正是用它制造慢快照来验证超时/熔断）。

### 4.7 🟢 现状健康度（serve，pid 53021）
堆 12.8%、meta 26.5%、direct 4.3MB、线程 46、FGC 606 次但累计仅 3.2s（G1 periodic concurrent cycle，符合预期）。**唯一水位告警项是 fd：126/256**（`fdMax` 是 macOS 软限，由 `-Dharness.probe.fdmax` 自动带入）。每开一个会话就多一份 RunLog 句柄 + SSE 长连接，**并发 ~100 会话会撞上限**——`HARNESS_FD_MAX` 或 `ulimit -n` 需要提。

---

## 5. 常用读法速查

```bash
harness-j-log ws            # 先跑这个：工作区/数据目录/pid/五个日志落点判定
harness-j-log [n]           # 结构化日志尾部（~/.harness-j/harness.log）★首选
harness-j-log follow        # 实时跟
harness-j-log raw|render    # stderr 副本 / stdout 渲染流
harness-j-log sessions|sess # 会话运行日志列表 / tail 某会话
harness-j-log db [n]        # 事件表（sqlite3 读 <ws>/.harness/harness.db 的 event）
harness-j-log exit [n]      # 停服体检：历次 process_exit 是「jvm自述」还是「stop脚本代笔(=被强杀)」
harness-j-log trace         # 最近 3 个 trace 文件
harness-j-log gc [n]|probe [n]|crash|jfr    # JVM 日志 / JVM 观测
```

---

## 6. 环境变量总表（输入侧速查）

| 分组 | 变量 | 默认 |
|---|---|---|
| 装配 | `JAVA_HOME` `HARNESS_WORK_DIR`/`HARNESS_WORKSPACE` `HARNESS_CONF` `HARNESS_CONFIG_CONTENT` `-c` | conf 固定 JDK21；workDir 回落 cwd |
| 落点 | `HARNESS_TMP_DIR` `HARNESS_LOG_DIR` `HARNESS_LOG_HOME` `HARNESS_LOG_TARGET` `HARNESS_LOG_FILE` `HARNESS_RENDER_LOG` `HARNESS_PID_FILE` `RUN_DIR` | `~/.harness/tmp` `~/.harness/logs` `~/.harness-j` `~/.harness-j/harness.log` `~/.harness-j.stderr.log` `~/.harness-j.render.log` `~/.harness-j.pid` `~/.harness/runtime` |
| 回收 | `HARNESS_TMP_KEEP_DAYS` `HARNESS_SHELL_LOG_MAX` `HARNESS_SHELL_LOG_KEEP` | 14 / 20971520 / 3 |
| JVM | `HARNESS_JAVA_OPTS`（整套替换）`HARNESS_JAVA_OPTS_EXTRA`（追加，同 `-D` 后者赢） | 见 `bin/jvm-opts.sh` serve/cli 两档 |
| 观测 | `HARNESS_PROBE`(serve) `HARNESS_PROBE_INTERVAL`(60) `HARNESS_PROBE_DIR` `HARNESS_PROBE_JAR` `HARNESS_PROBE_VERBOSE` `HARNESS_FD_MAX` | jar 缺则静默跳过 |
| 日志 | `HARNESS_LOG` `HARNESS_LOG_PROVIDER` `HARNESS_LOG_CONFIG` `--log-level` `-Dharness.rg` `HARNESS_RG` `HARNESS_EDIT_LOCK_WAIT_MS` `harness.snapshot.keep` | info / log4j2 / 内置 xml |
| 模型 | `HARNESS_PROVIDER` `HARNESS_BASE_URL` `HARNESS_API_KEY`(+`ANTHROPIC_/OPENAI_/ZHIPU_/DEEPSEEK_API_KEY`) `HARNESS_MODEL` `HARNESS_PROMPT_CACHE` | mock 兜底 / 缓存默认开 |
| 运行 | `HARNESS_PORT`(48080) `HARNESS_WEB_DIR` `HARNESS_APPROVAL_TIMEOUT_MS`(900000) `HARNESS_CONTINUE_ON_DENY`(1) `HARNESS_PREMATURE_NUDGE`(0) `HARNESS_QUESTION_TIMEOUT_MS` `MAVEN_OPTS`(-Xmx512m) `HARNESS_AUTO_BUILD` | 提前交卷 nudge 默认关，见 §暂时不确定/20261224_…裁决 |
| ASR | `HARNESS_ASR` `HARNESS_WHISPER_BIN/MODEL/THREADS/GPU/PROMPT` `HARNESS_ASR_KEY/BASE_URL/MODEL/STYLE/LANG` | 本机 whisper + `-ng`，threads=2 |
| 飞书 | `HARNESS_FEISHU`(off 短路) `HARNESS_FEISHU_APP_ID/APP_SECRET/CONFIG/JAR` | 找不到配置就关通道 |

> 网络前提提醒：`bash` 里的 `curl/git/npm` **只认 `http(s)_proxy` 环境变量**（`bin/harness-j.sh` 已从 `scutil --proxy` 导出），而 JVM 自动读 macOS 系统代理。境外站点（github.com / docs.spring.io / raw.githubusercontent / huggingface.co）直连是被 RST 的。
