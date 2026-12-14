# harness-j

> 为大模型写的微型操作系统（Agent Harness）。技术栈：**Java 21 + 虚拟线程 + 零应用框架纯手工装配**。
> 设计依据：`Harness概要设计-v2.md` / `Harness详细设计-v2.md`（融合 go-tiny-claw 课程 + opencode 1.17 源码 + Claude
> Code/Codex/pi/Aider/SWE-agent 经验）。
> **分层即模块**：架构每一层对应一个独立 Maven 模块，层间单向依赖、零循环。
> **编码要求**：`Harness编码要求-v1.md`（CR-1 起首条即"重要节点、策略、变更必须有 log 或可观测节点"）。

## 模块地图（层 → Java 模块）

| 模块                   | 层        | 职责                                                                                | 状态              |
|----------------------|----------|-----------------------------------------------------------------------------------|-----------------|
| `harness-schema`     | 通用语言     | Message/Part/ToolCall/LlmEvent/ModelLimit/Ids/错误码                                 | ✅ 实现            |
| `harness-ctx`        | 横切-上下文   | Ctx 取消/超时/attributes、Span 载体                                                      | ✅ 实现            |
| `harness-event`      | 横切-事件    | EventBus 进程内 PubSub + 生命周期事件清单                                                    | ✅ 实现            |
| `harness-log`          | 横切-可观测   | **日志门面**：Log/Levels/LogFmt/Redaction + LogProvider SPI，纯 JDK 零依赖；业务只 import 这里       | ✅ 实现            |
| `harness-log-log4j2`   | 横切-可观测   | Log4j2 2.24.3 实现（唯一允许 import org.apache.logging 的模块，内置 console/滚动文件配置）              | ✅ 实现（可摘除）      |
| `harness-deps`         | 构建-依赖治理  | 第三方 jar/sdk 版本唯一真源（BOM）；`harness deps` 可打印实际清单                                     | ✅ 实现            |
| `harness-store`      | 横切-存储    | SessionStore 接口 + **持久化优先**投影读写；InMemory 实现（SQLite 版同接口替换）                        | 🟡 内存版          |
| `harness-llm`        | 模型接入     | LlmClient 流式接口 + 错误分类 + RetryPolicy + Retrying + Mock                             | ✅ Anthropic/OpenAI 兼容 |
| `harness-permission` | 权限安全     | Rule/RuleSet(findLast+wildcard) + PermissionEngine + ApprovalManager(挂起/级联reject) | 🟡 简化 arity     |
| `harness-tool`       | 工具执行     | ToolRegistry + Middleware + Truncate(落盘) + 内置 read/write/edit(阶梯+CAS)/bash        | ✅ 核心可用          |
| `harness-context`    | 上下文工程    | PromptComposer(AGENTS/Skills) + Compactor(视图压缩) + Overflow + Recovery + Reminders | 🟡 LLM摘要轨待补     |
| `harness-agent`      | 编排       | Agent 定义 + **AgentRunner 接口**（打破 tools↔engine 循环）                                 | ✅ 实现            |
| **`harness-engine`** | **核心引擎** | **AgentEngine Main Loop**：持久化优先/Thinking双阶段/Fork-Join/溢出三触发/steps软着陆/中断清理         | ✅ **本轮主交付**     |
| **`harness-cli`**    | **入口交互** | Main(headless+REPL) + Assemble(六步DI) + ModelConfig(harness.json) + TerminalReporter  | ✅ **本轮主交付**     |

> 未建模块（后续里程碑）：`harness-im`、`harness-mcp`（`harness-tool` 内的 McpClient/McpLoader 保留但**暂未接入装配**，
> `harness.json` 的 `mcp` 段被忽略）。`harness-observability`/`harness-eval`/`harness-snapshot` 已落地；
> `harness.json` 的 `permission`/`compaction` 两节已接入（分别驱动 `RuleSet` 与压缩三轨：视图整形 / 机械 prune / LLM 摘要）。
>
> **日志与依赖治理**：业务代码一律 `Logs.get(X.class)` 取门面（`dev.harnessj.log`），不 import log4j2；
> 级别用 `HARNESS_LOG=info,dev.harnessj.compaction=debug` 或 `--log-level`，实现可用
> `HARNESS_LOG_PROVIDER=simple|none` 切换（摘掉 `harness-log-log4j2` 依赖即退回内置 stderr 实现）。
> 第三方清单看 `harness deps`，版本只在 `harness-deps/pom.xml` 声明（`DependencyGateTest` + enforcer 拦越界）。

## 配置

**模型配置 = opencode 全局 JSON 风格**（`harness.json`，允许 `//` 注释与尾逗号）：

```jsonc
{
  "$schema": "https://harness-j.dev/schema/harness.json",
  "provider": {
    "bailian-token-plan": {
      "npm": "@ai-sdk/anthropic",          // 含 anthropic → Anthropic 协议；openai/glm/deepseek… → OpenAI 兼容
      "options": {
        "baseURL": "https://token-plan.cn-beijing.maas.aliyuncs.com/apps/anthropic/v1",
        "apiKey": "{env:HARNESS_API_KEY}"  // 字面值或 {env:VAR}
      },
      "models": {
        "auto": { "name": "Auto", "limit": { "context": 1000000, "output": 393216 } }
      }
    }
  },
  "model": "bailian-token-plan/auto",           // 默认模型 provider/model
  "small_model": "bailian-token-plan/qwen3.6-flash",  // 摘要/压缩轻模型（可省）

  "compaction": {                 // 压缩三轨（视图整形/剪枝/摘要；也可写在 provider/model 层，后者覆盖前者）
    "auto": true,                 // 溢出发起 LLM 语义摘要；false 时只能 /compact 手动
    "prune": true,                // 循环退出后跑机械剪枝轨
    "reserved": 20000,            // 溢出判定预留 token；0 = min(40000, maxOutputTokens)
    "threshold": 0.6,             // 触发水位线=usable×该比例（usable=context-reserved）；0=纯溢出。默认 0.6
    "protect_last_turns": 2,      // 摘要轨尾部保护「轮数」下限(floor)，≥1 消灭尾部清零；0=纯 token 预算。默认 2
    "tail_budget_ratio": 0.1,     // tail 软目标 = usable×该比例（usable=整窗口-reserved，非触发线）。默认 0.1
    "tail_ceiling_ratio": 0.2,    // tail 保护区上限 ceiling = usable×该比例；floor 撑出的保护区超此按整轮回缩。默认 0.2
    "tail_budget_tokens": 0,      // >0 时覆盖 tail_budget_ratio，直接给绝对 token 值。默认 0（关闭）
    "tail_ceiling_tokens": 0,     // >0 时覆盖 tail_ceiling_ratio，直接给绝对 token 值。默认 0（关闭）
    "view_watermark_ratio": 0.3,  // 视图整形水位=usable×该比例(token)，须<threshold；夹[12k, usable]。默认 0.3
    "view_protect_turns": 2,      // 视图整形保护区：最近 N 个 user 轮不整段掩码；prune skip 轮数同此对齐。默认 2
    "prune_protect_ratio": 0.2,   // prune 最近保护区 = usable×该比例。默认 0.2（200k→~40k，与旧固定值持平）
    "preserve_recent_tokens": 0   // prune 保护区绝对覆盖；>0 时优先于 prune_protect_ratio。默认 0（走比例）
  },

  "permission": {                 // 追加在内置默认集/yolo 之后，同 tool+pattern 后者赢
    "bash": { "rm *": "ask", "git push*": "deny" },
    "read": { "*.env": "ask" },
    "web_fetch": "allow"          // 工具级简写＝该工具所有资源同一 action；整节写 "allow" 即全放行
  }
}
```

- `permission` 的三态 `allow|ask|deny` 直接喂 `RuleSet`（工具名按 permissionKey 归一：
  `bash` / `read` / `edit`（=write_file+edit_file）/ `web_fetch` / `task` / `todowrite` / `question` / `read_skill`，
  别名 `write→edit`、`webfetch→web_fetch`）；`ask` 走审批卡片，`deny` 直接阻断（引擎以 `blocked` 收尾）。
- `compaction` 各键分别接管：触发与流内判定开关（`auto`）、水位线预留（`reserved`）、比例水位线
  （`threshold`，**默认 0.6**：用到 `context×0.6` 即压，与 `context-reserved` 取小，只收紧不放松，`0` 退回纯溢出触发）、
  摘要轨尾部保护（**按「轮」夹逼**：保护区 = `max(tailBudget, min(protect_last_turns 轮, ceiling))`，
  `tailBudget`/`ceiling` **按整窗口 `usable`（= context−reserved，非触发线）比例自适应**——默认
  `tail_budget_ratio=0.1` / `tail_ceiling_ratio=0.2`，使 1M 窗口的尾部预算/上限自动放大到 ~96k/192k，
  不再被旧的固定 8000/16000 卡死；`*_tokens` 可填绝对值覆盖比例，并强制不变式 `tailBudget ≤ ceiling ≤ usable`。
  `protect_last_turns` **默认 2**——≥1 即可消灭「单条巨型消息→尾部清零」；ceiling 防「N 个巨型轮」把保护区撑爆；
  切点始终落在 user 轮起点，绝不拆散 `tool_call↔observation` 对。`threshold` 与尾部比例互相解耦：调 threshold
  只挪触发时机，不改尾部大小）、
  prune 保护区与开关（`preserve_recent_tokens`/`prune`）、视图整形轨（`view_watermark_ratio` 默认 **0.3**，
  水位 = `usable×比例`（token，下限 12k），须 < `threshold`；`view_protect_turns` 默认 **2**——最近 N 轮不整段掩码，
  由旧的"固定 48k 字符 + 最后 6 条"统一到与摘要轨**同一 token/轮口径**），并同步给摘要请求的预算。
  手动入口：REPL `/compact` 或 `harness compact -s <sid>`（不受 `auto=false` 影响）。
- 合并链（存在即读，后者**深覆盖**前者）：`~/.harness/config/config.json` → `~/.harness/config/harness.json`
  （旧路径 `~/.config/harness/*` 仍兼容兜底，优先级更低）
  → `$HARNESS_CONFIG`（**排他单文件**，不再合并其它层级）→ 自 cwd 向上到 git root 每级的
  `harness.json` / `harness.jsonc` / `.harness/harness.json` / `config/harness.json`
  → `$HARNESS_CONFIG_CONTENT`（内联 JSON，最高优先级）。`-c <file>` 等价于 `$HARNESS_CONFIG`。
- 全局目录布局：`~/.harness/config/harness.json`（全局模型/权限配置）、`~/.harness/config/AGENTS.md`（全局守则）、
  `~/.harness/skills/`（全局技能，任何工作目录都会加载）。
- **会话级技能加载**：新建会话或会话切换工作目录时，重新加载 全局 `~/.harness/skills` +
  工作目录下 `.harness/skills` / `.claude/skills`（同名项目级覆盖全局），并打印 `[skills]` 加载日志。
- 占位：字符串里的 `{env:VAR}` / `{file:/path}` 在解析前展开，密钥可只留在环境变量或单独文件里。
- 优先级：`--model`（支持 `provider/model` 或裸 `model`）> `harness.json` 的 `model` > 环境变量 > 内置默认。
- `limit.context/output` 直接喂给溢出判定与 `maxOutputTokens`，取代原先写死的模型限额简表（无配置时才按模型名猜）。
- 模板：`config/harness.json.example`；真实文件 `config/harness.json`（含密钥，已 gitignore）。

**非模型配置**仍在 `config/harness.conf`（600 权限，已 gitignore）：`JAVA_HOME`、`HARNESS_PROMPT_CACHE`、
ASR（`HARNESS_ASR/WHISPER_*`）。查找顺序 `$HARNESS_CONF → ./config/harness.conf → ../config/harness.conf`，
环境变量优先。**无 harness.json 时**，其中的 `HARNESS_PROVIDER/BASE_URL/API_KEY/MODEL` 仍作为兜底老路径。

一键使用：`./config/harness.sh run -d <dir> -p "任务"` 或 `./config/harness.sh serve 48080`。

## 构建与运行

```bash
export JAVA_HOME=/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home   # 需 21，系统默认是 8
mvn -o clean package -DskipTests

# headless（有 config/harness.json 走真模型；无配置则内置 mock 演示完整 Main Loop）
java -jar harness-cli/target/harness-cli-*.jar run -p "冒烟测试" -d /tmp/demo

# 交互 REPL（运行中 /approve <id>、/reject <id>、/sessions；空闲时 /compact 手动摘要压缩）
java -jar harness-cli/target/harness-cli-*.jar --no-yolo

# 开关：--thinking(慢思考双阶段) --plan(PLAN.md协议) --turns N(软着陆) --session id
#      --model provider/model|model  --provider <harness.json 里的 id>|openai|anthropic|mock  -c <harness.json>
# 子命令：harness compact -s <sid>   # 手动跑一次摘要压缩（compaction.auto=false 时的入口）
```

> 离线环境 surefire 的 junit-platform provider 不可下载，`mvn test` 暂不能跑；已用
> ①可执行 jar 端到端冒烟，②`tools-verify/Check.java` 独立校验工具层（write/read行号/edit
> L1+L4+多处安全底线+CAS防陈旧/bash合并输出/未知工具兜底，全 PASS）。联网后 `mvn test` 即启用 JUnit 5 用例。

## JVM 参数（本机定档）

`bin/harness-j` 与 `config/harness.sh` 经 `bin/jvm-opts.sh` 注入 JVM 参数（**必须落在 `-jar` 之前**，否则会被当成
`String[] args` 传给 `Main`）。档位按本机 `macOS 12.7 x86_64 / 2核4线程 / 8GB` 实测标定：无参启动时 ergonomics 给的
默认上限是 `MaxHeapSize=物理内存1/4=2G`，而本机长期只剩百来 MB 空闲，且实测空载 serve 只用 26MB 堆 / 33MB Metaspace
—— 所以「封顶 + 能把内存还给系统」是主要目标。逐项理由见 `bin/jvm-opts.sh` 行内注释。

| 档位 | 用于 | 关键项 |
|---|---|---|
| serve | `harness-j`（无参后台控制台）、`harness-j serve` | `-Xms96m -Xmx768m`、G1 + `G1HeapRegionSize=4m`（大字符串别成 humongous）、`SoftMaxHeapSize=384m` + `G1PeriodicGCInterval=300000`（大会话后周期 uncommit）、OOM 时 dump 到 `~/.harness/logs` 并 `+ExitOnOutOfMemoryError`（半死的 serve 占着 48080 会让脚本误判"已在运行"） |
| cli | `run/repl/sessions/bench/deps/compact…` | `-Xmx256m` + `UseSerialGC` + `TieredStopAtLevel=1` + `-Xshare:auto`：短进程优先省 CPU 与启动耗时（本机 `harness deps` 实测 5.6~6.5s → 4.2~4.4s）。**勿用 `-Xshare:on`**：本机 Temurin 21 映射 archive 失败会直接拒绝启动 |

两类共用系统属性：`-Djava.io.tmpdir/-Dorg.sqlite.tmpdir=~/.harness/tmp`（sqlite-jdbc 解的 native 库放 `/tmp` 会被
macOS 三天清理掉，而常驻进程常常跑上旬）、`-Dstdout/stderr.encoding=UTF-8`、`-Duser.timezone=Asia/Shanghai`
（与 `harness-j-log db` 的 `datetime(...,'localtime')` 对齐）、`-Dhttp.nonProxyHosts=localhost|127.*|[::1]|*.aliyuncs.com`
（macOS 的 JDK 启动即读系统代理，实测会把百炼网关流量塞进 `127.0.0.1:7897`；国内网关直连更快，且代理软件退出后
常驻进程不会再读新配置）、`-Djdk.httpclient.keepalive.timeout=30`（默认 1200s 会留陈旧连接，表现为首次调用 reset）。

覆盖（写进 `config/harness.conf` 即可，脚本 `set -a` source）：`HARNESS_JAVA_OPTS` 整套替换、
`HARNESS_JAVA_OPTS_EXTRA` 追加（同 `-D` 后者赢，排障用 `-Djdk.tracePinnedThreads=full`——本项目
`SqliteSessionStore` 全方法 `synchronized` 且锁内做 SQLite IO，JDK 21 会钉住载体线程）、
`HARNESS_TMP_DIR` / `HARNESS_LOG_DIR` / `HARNESS_TMP_KEEP_DAYS` / `MAVEN_OPTS`。

验证：`jcmd <pid> VM.flags | tr ' ' '\n' | grep -E "MaxHeapSize|G1HeapRegion|SoftMax|PeriodicGC"`、
`jcmd <pid> GC.heap_info`（看 committed 是否随周期 GC 回落）、`tail ~/.harness/logs/gc-*.log`。

## 设计铁律在代码中的落点

- **持久化优先**：`AgentEngine.buildHistory()` 每轮从 `store.workingMemory()` 重载，内存不持有真源。[§2]
- **三重退出条件**：`loop()` 中 `isFinishedText && !hasUnresolvedTools && lastAssistant.id>lastUser.id`。[§2②]
- **ctx 第一参数全链路透传**：所有接口首参 `Ctx`，取消/超时经 `Ctx.withTimeout` 级联。[约束1]
- **ToolCall↔ToolResult 成对**：`executeToolCalls()` 按发出顺序 `Message.observation(callId,...)` 回填。[约束3]
- **延迟解析**：`ToolRegistry` 用 Jackson 把 `rawArguments` 解成 `JsonNode` 交工具自己读，Main Loop 不懂工具细节。[约束2]
- **deny 即隐藏 / 审批挂起**：`runOneTool` 的 AskGateway 调 `PermissionEngine.decide`，ASK 时 `ApprovalManager.request`
  park `CompletableFuture`。[§6]
- **视图压缩全量存储**：`Compactor.compact()` 纯函数掩码，`FileStates` 记录 read 快照供 edit CAS。[§4.3/§5.2]
- **Thinking 小黑屋**：`enableThinking` 时 Phase1 以 `tools=List.of()`（请求不带工具）硬隔离。[§2]
- **Fork-Join**：全只读批次走虚拟线程并发、含写则串行，结果按索引保序。[§5.4]

## 目录

```
harness-j/
├── pom.xml                 # 父：Java 21、harness-deps(BOM)、enforcer、shade
├── harness-deps/ harness-log/ harness-log-log4j2/   # 依赖治理 + 日志门面/实现
├── harness-schema/ ... harness-cli/   # 分层模块
└── tools-verify/Check.java # 离线工具层冒烟校验器
```

## Web 控制台

前端目录：`/Users/apple/soft/ai/harness-front/harness-h5`（零构建 vanilla JS）。

```bash
HARNESS_WEB_DIR=/Users/apple/soft/ai/harness-front/harness-h5 \
  $JAVA_HOME/bin/java -jar harness-cli/target/harness-cli-0.1.0-SNAPSHOT.jar serve 48080
# 打开 http://localhost:48080
```

能力：多会话侧栏 / SSE 流式打字机 / 思考块 / 工具卡片(状态+输出展开) / 审批卡片(once/always/reject) /
提问卡片(选项+自答) / 运行中输入=注入转向 / 停止按钮 / 花费统计 / **上下文窗口占用仪表（顶部 `~63% 189k/1M`）**。
API：/api/{sessions,history,run,stop,approve,answer,event,stats}。

> 上下文占用口径全在后台（`harness-context/ContextMeter`，与 `Overflow` 判定同算式）：引擎每步发两帧
> `context_window`（`pre_request` 预测 / `measured` 实测），同时进事件流（SSE 实时）与 `event` 表
> （`/api/stats` 的 `ctx` 字段，页面刷新后读回）。前端只做 `used/limit` 的除法与 70%/90% 上色，
> 未知窗口显示 `—` 而非 0%，估算值打 `~`；悬停可见锚点/增量/密度/水位线/余量。

## 日志在哪里

- **会话日志**（每个 session 一份）：`~/.harness/tmp/harness/logs/harness-<sid>.log`
    - 即 `java.io.tmpdir`（由 `bin/jvm-opts.sh` 从 `/tmp` 钉到 `~/.harness/tmp`，原因见「JVM 参数」节；
      改回系统临时目录：`HARNESS_TMP_DIR=$TMPDIR`，超期文件由 `HARNESS_TMP_KEEP_DAYS` 清理）；
    - CLI run/repl：boot 输出会自动并入 `harness-<sid>.log`，整个进程只产出这一份文件；
    - serve：每个会话独占一份文件，并发互不串台；进程级启动噪声落在 `harness-serve-boot-<ts>.log`。
- 进程 stdout 镜像（nohup 落点）：`~/.harness-j.log`（`harness-j-log [行数|follow]`）
- JVM 侧产物：`~/.harness/logs/gc-<时间>.log`（轮转 5×20MB）、heap dump、`hs_err_pid*.log`
- 事件溯源表: `<工作区>/.harness/harness.db`（`harness-j-log db`）
- Span trace: `<工作区>/.harness/traces/*.json`（`harness-j-log trace`）
- 工具输出全文: `<工作区>/.harness/tool-output/`
- 运行日志（门面 `dev.harnessj.log`，实现 log4j2 可换）：默认 stderr，被上面的 RunLog tee 一并落盘。
    - 级别：`HARNESS_LOG=info,dev.harnessj.compaction=debug` 或 `harness --log-level ...`（前缀最长匹配）；
    - 换实现/关掉：`HARNESS_LOG_PROVIDER=simple|none`；另落滚动文件：`-Dharness.log.file=~/.harness-j/harness.log`；
    - 自带配置：`HARNESS_LOG_CONFIG=<路径|URL>`；第三方 jar 清单与日志绑定自检：`harness deps`。
