# Harness 编码要求 v1

> 适用范围：`harness-j` 全部模块与后续新增模块。评审、自检、AI 协作均按条号引用（例："违反 CR-1.5"）。
> 配套阅读：`Harness概要设计-v2.md`（分层）、`Harness详细设计-v2.md`（各层细节）、`README.md`（模块地图与日志落点）。
> 本版由日志/可观测落地（`harness-log` / `harness-log-log4j2` / `harness-deps`）反推成文，条目都是**已验证可执行**的要求，不是愿望清单。

---

## CR-0 总则

**每一行代码都要能被事后解释。** harness 是"为大模型写的微型操作系统"：模型的行为不可控，所以承载它的这层必须**可读、可查、可复盘**。
任何"跑起来对不对只能靠猜"的实现，视为未完成。

---

## CR-1 可观测优先（硬性，PR 不满足即打回）

> 一句话：**重要的节点、策略、变更，都必须有 log 或可观测节点。**

### 1.1 三类必留观测点

| 类别 | 具体指 | 反例（禁止） |
|---|---|---|
| **关键节点** | 决策分叉（走/不走、放行/拒绝）、外部调用出入口（LLM/HTTP/git/DB/ASR）、生命周期边界（run/turn/tool/session）、降级与熔断 | 只 `return`，事后无人知道走了哪条分支 |
| **策略生效值** | 配置项在运行期真正取到的值 + 该值来自哪一层 + 由它派生出的阈值 | 配置在 `harness.json` 里写了，运行时到底生效成什么没人能说清 |
| **变更** | 覆盖（后层赢前层）、开关翻转（`auto=false`）、状态机跃迁（compact/prune/retry/revert/权限 deny）、异常被吞 | `catch (Exception ignore) {}` |

### 1.2 四条通道，各司其职

| 通道 | 受众 | 载体 | 原则 |
|---|---|---|---|
| **stdout** | 使用产品的用户 | `TerminalReporter`（订阅事件流） | 只放对话与进度；**不是日志**，不要往里塞诊断信息 |
| **`event` 表** | 会话回放、UI、跨进程排障 | `SessionStore.appendEvent(sid, type, json)` | 结构化、可 join、append-only；**数据**而非文本 |
| **Span / trace** | 单次 run 的耗时树 | `dev.harnessj.ctx.Span` + `observability.Tracer` | 只放耗时与属性，不放业务结论 |
| **log4j2（门面）** | 运维、跨会话、事后取证 | `dev.harnessj.log` | 有级别、可过滤、可落文件 |

- **同一节点最多落 2 条通道**（通常：一条 `event` 给产品 + 一条 log 给运维）。
- log 里**不要重复** `event` 已存的大 payload，打引用即可（`sid` + `seq`）。
- 判据："三个月后只用这一条信息，能不能复原当时为什么这么做？" 不能 → 补观测。

### 1.3 级别约定（不许把 INFO 当 printf 用）

| 级别 | 用在 |
|---|---|
| `ERROR` | 功能已经不可用或结果不可信：摘要轨溢出、store 写失败、revert 半途而废、重试耗尽 |
| `WARN` | 有损但不致命，且**需要人知道**：配置非法被忽略、熔断触发、密度估算触边、权限/人工拒绝、工具失败、耗时超阈值 |
| `INFO` | 一次运行中的"发生了什么"：装配生效快照、每次压缩/剪枝/外部调用、会话生命周期。**每类节点每次运行有界条数** |
| `DEBUG` | 未触发的判定过程（水位余量、候选数、无动作原因） |
| `TRACE` | 逐帧/逐事件细节 |

### 1.4 日志内容要求

1. **量化，且分子分母同框**：写 `estimated=142k watermark=600k 余量=-42k`，不写 `overflow=true`。判定类日志必须同时带**输入值**与**阈值**。
2. **可归因**：带维度 `session` / `turn` / `reason` / `model` / `tool`；配置类日志带**来源层**（`sources={threshold=model:xxx}`）。
3. **可 grep 的稳定关键字**：动作词开头 + `k=v`，不写整句中文散文；专线 logger 名（如 `dev.harnessj.compaction`）便于前缀调级。
4. **必须脱敏**：`Redaction.text/url/value/truncate`；Authorization / apiKey / token / secret / query 一律不落原文。
5. **有界**：长文本走 `Redaction.truncate(s, N)`，禁止整段请求体/响应体进日志。

### 1.5 明确禁止

- 禁止 `catch (Exception ignore) { }` 无痕迹（确需吞 → 至少 `debug`，重复发生则一次性 `warn`，见 CR-7）。
- 禁止在主循环/热路径做字符串拼接或 `String.format` 构造日志参数 → 用 `{}` 占位 + 必要时 `isDebugEnabled()`。
- 禁止把策略常量写死在使用处而不在默认值常量表与日志里出现（见 CR-5）。
- 禁止 `System.out/err.println` 承担诊断职责（用户可见的产品输出除外）。
- 禁止业务代码 import 任何日志实现（见 CR-4）。

### 1.6 已落地节点清单（新增同类节点按此对齐，别自创口径）

| 节点 | 位置 | 级别 | 必带字段 |
|---|---|---|---|
| 生效配置快照 | `cli/Assemble` | INFO | model/protocol/limit/small/snapshot/yolo/plan + compaction 全字段 + `reserved`/`viewWatermark` 派生量 + **来源层** |
| 溢出预检 | `engine/AgentEngine` | INFO(触发)/DEBUG(未触发) | prompt, deltaChars, extra, estimated, **watermark**, threshold, ratio, messages |
| 压缩触发归一 | `triggerCompaction` | INFO | `reason∈{pre_check,stream_finish,manual}` + 上表数值 |
| 摘要轨决策 | `context/SummaryCompactor` | INFO | tailStart, tailBudget, ceiling, protectTurns, headChars, reusePrevSummary, usable |
| 压缩完成/失败 | `runCompaction` | INFO/ERROR | ms, messages before→after, mode(llm-summary/marker-only) |
| prune 轨 | `SummaryCompactor.prune` | INFO/DEBUG | 打标条数、approxTokens、protectTokens、ratio |
| 视图整形命中 | `buildHistory` | INFO | watermark, maskedMessages, history, ratio |
| 上下文窗口快照 | `engine/emitContextWindow` | 不占日志（每步两帧，走事件+`event`表+Span） | phase, anchorTokens, deltaChars, delta, used, guarded, limit, watermark, known, estimated, messages, ratio |
| 密度估算触边 | `context/TokenRatioEstimator` | WARN | ratio, sTokens, sChars |
| LLM 重试/放弃 | `llm/RetryingLlmClient` | WARN/ERROR | attempt, delayMs, type, model |
| 快照探活失败/熔断/revert | `snapshot/ShadowGit` | WARN/ERROR | workTree, to, head |
| 工具失败 / 权限 deny / 人工拒绝 / doom_loop | `engine/AgentEngine` | WARN | tool, reason, blocked, args 摘要(脱敏) |
| 事件订阅者异常 | `event/EventBus` | ERROR | 订阅者异常本身 |
| 配置层级与非法项 | `cli/ModelConfig` | INFO/WARN | 生效文件链、被忽略的节 |
| **进程开机自述** | `d-impl/harness-probe-agent/BootReport` | INFO（崩溃/未干净退出为 WARN） | pid/java/cpu、生效 JVM 参数、heap 上限、gcLog/jfr/hsErr 路径、上次是否硬退出、遗留崩溃现场大小与时间 |
| **进程心跳读数** | 同上 `Heartbeat` | INFO | `up heap=used/committed/max(%) meta code direct buf fd threads gc cpu load`（变化不足则静默，最长 10 拍必打） |
| **进程越水位** | 同上 `Alarm` | WARN/ERROR | heap 70/85%、committed 未回落、Metaspace/CodeCache/direct/fd 逼近、两拍 GC 占比、死锁线程名；同源 600s 冷却 |
| **未捕获异常兜底** | 同上 `Ueh` | ERROR | 线程名（虚拟未命名显式标注）、异常类、顶部帧、有界栈；原有处理器仍被调用 |
| **进程退出遗言** | 同上 `ExitReport` | INFO | `up ticks alarms sources reason logOwner`；`harness.log.owner=core` 时**不再**反射 `Logs.shutdown()`（让路给核心收尾，见 CR-1.8） |
| **落库收尾汇总** | `observability/FlushCoordinator` | INFO(全成功)/WARN(有降级) | `scope totalMs budgetMs steps=<name=status(ms)>`，退出档另带 `pending=[...]`（声明哪些步骤在报告之后才跑） |
| **WAL 回放进主库** | `store/SqliteSessionStore.checkpoint` | INFO(搬了东西)/WARN(busy=1)/DEBUG(无数据) | `busy walBefore walAfter moved` **字节**（TRUNCATE 后 PRAGMA 帧数被清零，报帧数会把每次真回放误判成"无事可做"，实测踩过） |
| **被打断运行的计时封存** | `observability/TimingCollector.sealUnfinished` | INFO | `why 条数 剩余现场`；payload 带 `sealedBy` + `inFlight[{tool,callId,elapsedMs}]`（在飞工具**不**补 tool_timing，编造的 ms 会被页面当实测值消费） |
| **停机收尾结果** | `cli/ServeCommand./api/shutdown` | INFO(stdout，非门面) | `ok shutdownMs totalMs steps`。走 stdout 是因为此刻日志流已按收尾序关掉，门面日志只会进控制台不进文件 |

> 进程级四条走探针自己的 `probe-<pid>.log`，**不经门面**（理由见 CR-11.2 与 README「进程自述探针」：
> 门面的 Console appender 在首次写入时绑定 `System.err`，预主阶段调用会把全进程日志从会话 tee 里摘走）。

### 1.7 新增观测节点的验收方式

**三通道同时断言**（照抄 `harness-engine/.../CompactionObservabilityTest` 的写法）：
事件流有对应 `Events.*`；`event` 表有对应 type 行；trace 树上挂了 Span。
只补了一条通道的观测，按"未完成"处理——回归中最常见的正是"日志加了、事件忘了"。

### 1.8 进程 stop 的落库收尾（唯一出口 = `FlushCoordinator`）

> 一句话：**"把所有数据落库"只有一个出口，且它的执行序是契约而不是实现细节。**

需求是进程 stop 时把三类数据全部落库：业务数据（消息/事件/投影）、观测数据（计时/用量）、日志（tee 流 + 日志后端）。三条硬约束：幂等、不阻塞退出、步骤互不影响。

**阶段序不可颠倒**（`FlushCoordinator.Step.PHASE_*`，实测每个颠倒都对应一个已修的缺陷）：

| 阶段 | 动作 | 颠倒的后果 |
|---|---|---|
| GATE | 摘断外部任务源（IM 长连接） | 它在收尾期间继续新起 run，"等在途 run 结束"变成追不上的移动靶 |
| QUIESCE | 取消并等在途 run 走完引擎自己的落库路径 | 库里留下永不终态的 tool part（有 tool_use 无 tool_result） |
| OBSERVE | 封存没发 RunDone 的计时现场 | 被打断的那次运行在库里**零记录**，恰是最该留证据的一次 |
| LOG_FLUSH | 刷 tee 流（不关） | 报告要读的"最后一行"还堵在缓冲里 |
| REPORT | 写 `process_exit` 事件 + 打汇总日志 | 报告晚于 checkpoint → 这条证据本身不在主库，重启读不到 |
| STORE | WAL 回放进主库 | 先 checkpoint 就把后面写的 event 行留在 `-wal` 里等死 |
| LOG_CLOSE | 关 tee 流；日志后端由 hook 兜底关 | 顺序反了会让后端往已关闭的流里写，那几行彻底消失 |

**四条设计决定（都有踩坑记录，别改回原样）**：

1. **作用域收口用 `applies()` + `exitOnly()` 工厂，不靠注册点写 `if (scope != ...)`**。漏判的后果是**不可逆动作被反复执行**：实测 `im-unmount` 漏判，每轮 run-end 都摘一次飞书连接（`ImMount.stopped` 置位后不再重挂），服务答完第一句话 IM 侧就永久静默。更隐蔽的是**报告会撒谎**——自判空的步骤照样记成 `done(0ms)`，读报告的人以为真做了。现在不适用的步骤**不进报告**。
2. **`Logs.shutdown()` 必须在 flush 步骤之外再兜一次**（`RunLog.closeSafely`）。只挂在步骤里，flush 中途抛异常就没人关 bufferedIO，尾部日志整段丢——而那正是最需要看日志的时刻。
3. **日志后端关闭权靠系统属性交接**（`harness.log.owner=core`，键名登记在 `d-interface/harness-probe`）。探针与核心之间没有编译期通道（CR-11.2 禁止互相 import），用字符串约定的代价是改一侧字面量会**静默失效**，故由 `FlushOwnershipTest` 在构建期解析源码钉住两侧一致。
4. **收尾预算与 `bin/harness-j-stop.sh` 的 SIGTERM 窗口是一对耦合常量**（3000ms < 20×0.25s）。违约的表现不是报错而是 flush 被 `kill -9` 掐在 checkpoint 中途，故由 `ConstantGuards` 的 C-CONST-G 在启动期断言，改任一侧都得同步改另一侧。
5. **`process_exit` 有两条写入路径，读库时必须能分辨**：
   - **进程自述**（`FlushSinks.reportExit`）：字段齐（含 `steps` 明细与 `logTails`），`degraded` 反映"哪些步骤没做成"；
   - **脚本代笔**（`harness-j-stop.sh` 的 `record_exit`）：只在真的动用 SIGKILL 时写，形状对齐但**刻意不带** `logTails`，靠 `source="stop-script"` 标记身份；`totalMs` 是脚本实测的"TERM→KILL 等待毫秒"。

   为什么非脚本不可：`kill -9` 之后没有任何进程能替死者说话，而 serve 日志里那句 `flush scope=process-exit ... steps=` 本身也可能被强杀吞掉——**库才是唯一可靠的现场**。不补这条，事后翻到"没有退出记录"就分不清是"优雅停但报告留在 `-wal`"还是"强杀掐在写一半"，而后者还要额外去查 `-wal` 残留与未终态的 tool part。

   三条口径别改回去（都有实弹/测试依据）：**① 自述记录落在窗口内也照样代笔**（自述很可能写 `degraded=false`：flush 步骤都成功、只是线程卡住没让进程退出；跳过不写等于在库里留下"一次干净的优雅停机"，那是主动撒谎），但会用 `overrideOfSelfReport` 记下被覆盖的那条；**② 归属判定按 `ts ≥ 发 SIGTERM 时刻`**，窗口之前的自述行属于上一次退出，不能免除本次代笔；**③ 工作区按 `--dir` 参数 → 进程 cwd → `$HARNESS_WORK_DIR` 三级找**，只按 cwd 会把记录写进别的库（装配层 `Assemble.build` 认的是 `--dir`，且同机常有好几个 `harness.db`）。

   跨语言部分（`EV_TYPE/EV_SCOPE` 字面量、窗口乘积、留痕必须早于下手、落库 JSON 合法性）由 `StopExitRecordTest` 在构建期解析脚本源码 + 用真 sqlite3 跑一遍函数来钉住；脚本用 `HARNESS_STOP_LIB=1` 提供"只装函数、不动任何进程"的可测试缝（**绝不能**让测试整跑脚本——那会执行全量探针扫描，把并发会话正在跑的工具子进程带走）。

**RUN_END 档的边界**：只做 OBSERVE + LOG_FLUSH（封该会话残留现场、刷流），**不取消任何东西**——serve 多会话并发，A 会话答完话若顺手中断 B 正在跑的 run，表现为 B 那一轮莫名其妙提前结束。停某个会话走入口层 `/api/stop`。

**接线顺序契约**（`Assemble`）：run-end 收尾必须用 `subscribeAll` 且注册在 `timings.attach()` **之后**。`EventBus.publish` 先跑类型订阅再跑通配订阅，而 `TimingCollector` 在通配侧；写成 `subscribe(RunDone.class)` 会抢在采集器之前封存摘除现场，它的 `finish()` 拿到 null 直接 return——本轮耗时与 `RunTiming` 事件双双消失（实测症状"一次 run 收尾给出 0 条分解"）。由 `TimingWiringTest` 钉住。

**验收口径**：停服后**只拿 `harness.db` 单文件**（不带 `-wal`）必须能读到 `process_exit` 事件行与最后一轮 `run_timing`；`-wal` 应已消失。结构化日志里应能看到 `flush scope=process-exit` 与 `wal_checkpoint ... moved=Nbytes` 两条。

---

## CR-2 分层即模块，依赖只能向下

- 一个架构层 = 一个 Maven 模块；模块间单向依赖，**零循环**。
- 破环只用接口反转：`AgentRunner` / `AskGateway` / `QuestionGateway` / `TodoSink` / `CompactionService` 这类网关接口，由上层注入实现，下层不反向依赖上层。
- 观测类能力以**装饰器**插入（`CostTracker implements LlmClient`），引擎不依赖观测模块。
- 新模块必须同时回答两件事：**谁允许依赖我**、**我在默认级别是否可观测**（`Assemble` 打一行装配 INFO）。
- 「契约 / 实现」不得与核心代码同目录混放，物理落位见 **CR-11**。

---

## CR-3 第三方依赖：一处注册、门禁拦越界

1. 版本**只**写在 `harness-deps/pom.xml`，并注释"谁在用、干什么"。业务模块声明第三方只写 `groupId:artifactId`。
2. 越界由两道闸拦下：
    - `DependencyGateTest`（import 白名单 + pom 写死版本即红）
    - maven-enforcer：`banDuplicatePomDependencyVersions` / `requireUpperBoundDeps`
3. 新增第三方的唯一合法姿势：改 `harness-deps` + 在 `DependencyGateTest.THIRD_PARTY` 登记 + 在 `DepsCommand.USAGE` 补用途说明。
4. 交付时能一句话回答"除了 JDK 还引了什么"：`harness deps`（清单打包期落 `META-INF/harness/third-party.txt`，含传递依赖）。
5. 默认立场是**禁欲**：能用 JDK（`java.net.http`、`com.sun.net.httpserver`、`java.sql`）或外部进程（git）解决的，不加 jar。

---

## CR-4 日志只面向门面

```java
// 正确
private static final Log log = Logs.get(Foo.class);            // 或专线：Logs.get("dev.harnessj.compaction")
log.session(sid).with("turn", turn).info("trigger reason={} watermark={}", reason, wm);

// 禁止
import org.apache.logging.log4j.*;                              // 只允许出现在 harness-log-log4j2
LoggerFactory.getLogger(...) / System.err.println(...)          // 诊断用途一律走门面
```

- 门面 = `dev.harnessj.log`（模块目录 `d-interface/harness-log`），纯 JDK，**任何模块可依赖，自己零依赖**。
- 实现 = `d-impl/harness-log-log4j2`，只在装配层（`harness-cli`）以 `runtime` 引入；删掉这一行，日志自动退回内置 `simple`（stderr），工程照常跑——这是门面是否真的隔离的试金石（同款试金石见 CR-11）。
- 级别唯一真源：`HARNESS_LOG` / `-Dharness.log.level` / `--log-level`，语法 `info,dev.harnessj.context=debug`（前缀最长匹配）。实现方配置不得比它更严（`Log4j2Provider` 已按门面 `minimum()` 同步 root）。
- 上下文维度用**不可变视图** `log.with(k,v)` 显式传递（可塞进 `Ctx`），**不用 MDC/ThreadLocal**——`EventBus` 在虚拟线程上派发，ThreadLocal 既会丢也白占内存。

---

## CR-5 默认值与配置

- 常量集中在 `harness-common`：`EngineDefaults` / `ContextDefaults` / `CliDefaults` 等，命名 `DEF_XXX`；**使用处不得出现裸魔法数**。
- 配置层级 merge（全局 → `$HARNESS_CONFIG` → 项目向上至 git root → `$HARNESS_CONFIG_CONTENT`），后层显式字段覆盖前层；**每个字段记录最终来源层**（`CompactionCfg.sources`）。
- 未声明字段回落 `default`，并在生效快照日志里显示为内置默认——"没配"和"配了默认值"必须可区分。
- 新增配置项的三件配套事：解析入 `ModelConfig` → 落到 `EngineConfig` 的不可变 record → **出现在生效快照日志**。缺第三件按未完成处理。

---

## CR-6 状态与执行模型

- **持久化优先**：真源在 `SessionStore`，每轮从 store 重载（`buildHistory`），内存对象只是投影。
- **`Ctx` 必须是首参**并全链路透传（取消、超时、attributes、Span 都挂在它上面）。跨线程只传 `Ctx`，不传裸 ThreadLocal。
- 虚拟线程用于并发批次（Fork-Join 只读并发、含写串行），**结果按索引保序**。
- 可观测写入（`appendEvent` / `bus.publish` / `span.attribute`）与主流程副作用分离：前者永不改变后者结果。

---

## CR-7 观测与副作用不得阻断主循环

- 所有观测写入包 `try { ... } catch (Exception ignore)`，注释写明"观测失败绝不阻断主循环"。
- 需要吞掉的异常：吞之前必须留痕（`debug`/`warn`），**且对同源噪声做一次性化**（参考 `RunState.autoOffWarned`、`TokenRatioEstimator.lastWarned`），既不能刷屏也不能静默。
- 熔断类设计（如 `ShadowGit` 失败即停用）必须让"已停用"这件事在日志与后续行为上都可见。

---

## CR-8 代码风格

- Java 21；能用 `record` 表达的值类型一律 `record`；不可变优先（`List.copyOf` / 返回新视图）。
- 无 lombok、无 Spring、无框架注解；装配是手写 DI（`Assemble`）。
- Javadoc 用中文一句话说清"这块在架构里的位置 + 为什么这样设计"，行内注释解释**为什么**而非**是什么**。
- **溯源标注**：`[JC F-xx]`（概要设计需求号）、`[OC 文件:行]`（opencode 1.17 参考点）、`[§x]`（详细设计章节）。有出处的行为必须标出处。
- 一个类只做一层的事；`AgentEngine` 这类核心类里不出现 UI/IO 细节（I/O 与引擎解耦，见 `TerminalReporter`）。

---

## CR-9 测试要求

- 纯 JUnit 5（无 mockito/assertj），替身自己写（`MockLlmClient`、`Spy` 服务实现）。
- 测试方法名用中文描述被测行为，断言消息必须带上"实际值"（`assertEquals(x, y, "应自然结束，实际=" + r.stopReason())`）。
- 每个关键节点至少一条**行为回归**；涉及可观测性的改动按 CR-1.7 三通道断言。
- 离线可跑：默认走 mock provider，真实网络/key 不得成为测试前提。
- **禁止为测试而增加方法**：不得因为单元测试、测试用例等在生产类或接口中新增只有测试使用的可见方法（含 `protected`、包级可见、仅为测试暴露的 getter/setter/钩子）。测试需要的能力，要么走公开 API 组合达成，要么把测试挪到能触达该行为的更高层（如经 `Assemble` 装配后走端到端）；确有接缝需求的，按 CR-2 以接口/装饰器做依赖反转，而不是给实现类开测试后门。
- 提交前最低门槛：`mvn install`（含 `DependencyGateTest`）全绿；改引擎行为再跑 `harness bench`。

---

## CR-10 变更与文档同步

- 行为变更（尤其"默认值改了""开关语义变了""新增一条触发路径"）必须同步：设计文档相关章节 + CR-1.6 节点清单 + `README.md`（若影响用户可见配置）。
- 一次 PR 只做一件事；跨层改动按"先门面/清单，后业务埋点，最后测试"顺序提交，方便 bisect。

---

## CR-11 依赖层与核心代码物理隔离（契约 / 实现分目录）

> 一句话：**契约、实现、核心，三者不放在同一个目录层级里。** 核心目录 `harness-*` 只留引擎本体；跨层可复用的契约进 `d-interface/`，可拆走的产品进 `d-impl/`。

### 11.1 三个落位

| 目录 | 放什么 | 允许依赖 | 整目录删掉之后 |
|---|---|---|---|
| `d-interface/` | 契约层：纯接口、门面、维度常量、无行为注册表 | 只 `java.*` / `jdk.*` / 同层其他契约 | **编译不过**（有人真在用），说明它是契约不是装饰 |
| `d-impl/` | 可插拔实现：日志实现、进程探针、未来的导出器 | `d-interface` + 自己在 `harness-deps` 注册的第三方 | **静默降级**（log4j2 缺→`simple`；probe 缺→无进程自述），核心照常跑 |
| 根目录 `harness-*` | 核心：schema / ctx / event / llm / store / permission / tool / context / agent / engine / snapshot / observability / cli | 向下的核心模块 + `d-interface` | — |

### 11.2 硬性规则

1. 核心模块**不得 `import` 任何 `d-impl` 里的类型**。唯一例外：装配层 `harness-cli` 以 `runtime` scope 声明依赖（`harness-log-log4j2` 是既有先例）。
2. 新能力若属于「可观测 / 可关断 / 旁路」，必须两段式落位：契约 `d-interface/harness-<name>`，实现 `d-impl/harness-<name>-<impl>`。**不得**把采集、上报、探针实现写进 `harness-engine` / `harness-cli`。
3. **激活不得要求核心代码调用它**。允许通道只有三条：① `META-INF/services`（shade 已配 `ServicesResourceTransformer`，声明会被合并）；② `-javaagent` 预主；③ 系统属性 / 环境变量。核心代码里出现 `if (probe != null)`、`Probe.start()` 这类调用 = 隔离失败。
4. 契约层的注册表必须**无实现即空转**：实现缺席或开关 `off` 时写入是 no-op、可安全调用、**且不得刷屏打日志**（没有消费者不是异常，是常态）。
5. 命名：契约模块用短名（`harness-log`、`harness-probe`），实现模块带实现后缀（`harness-log-log4j2`、`harness-probe-agent`）。一个契约可以有多个实现候选，由 `LogProvider#priority()` 式的排序择一。
6. 构建：`d-interface/pom.xml`、`d-impl/pom.xml` 是 `packaging=pom` 聚合器，根 pom `<modules>` 只列聚合器 + 核心模块。目录移动属**破坏性变更**，同一个 commit 内必须同步三处：根 pom `<modules>`、`DependencyGateTest.modules()`（现为浅层 `Files.list(root)`，移动后会**静默漏检**）、`DependencyGateTest` 里硬编码的 `harness-log/src/main/java` 路径。门禁漏检比门禁报错更严重——前者会让越界 import 悄悄通过。
7. 产物隔离：`d-impl` 的 jar **不得**被 shade 进核心 fat jar 之外的方式混入（只有装配层 `runtime` 依赖会带上）；验收方式见 11.3 第 2 条。
8. 文档：`README.md` 模块地图与详细设计必须画出 interface / impl 分栏，并写明每个 `d-impl` 的降级行为。

### 11.3 剥离验收（每个 `d-impl` 模块必须能过）

1. `mvn -q package` 后 `unzip -l harness-cli/target/*.jar | grep <impl 包名>` 为空（证明没被夹带进别的产物）。
2. 删除 `d-impl/harness-<name>-<impl>/` + 删装配层那一行 `runtime` 依赖（或 `-javaagent` 那一行）→ `mvn install` 全绿、端到端行为回到基线、`~/.harness*` 下无新增残留。
3. 开关关闭（`HARNESS_LOG_PROVIDER=simple` / `HARNESS_PROBE=off`）时，与第 2 条同等行为。
4. 实现内部抛任何异常（含 `Error`）**不得**影响主流程：探针类线程全 `daemon`、包 `catch (Throwable)`，且遵守 CR-7 的一次性化要求。

---

## 附：PR 自检清单

1. [ ] 新节点是否留了 log / 事件 / Span 之一，且按 CR-1.7 三通道对齐？
2. [ ] 判定类日志是否**同时**带输入值与阈值？
3. [ ] 新配置项的**生效值与来源层**是否出现在快照日志里？
4. [ ] 是否有被吞异常没留痕？是否有同源噪声未做一次性化？
5. [ ] 是否出现 `import org.apache.logging.*`（非实现模块）或 `System.err.println` 承担诊断？
6. [ ] 日志文本是否可能带出密钥/长响应体（需要 `Redaction`）？
7. [ ] 新增第三方是否改了 `harness-deps` 并登记用途？`harness deps` 输出是否符合预期？
8. [ ] 是否引入循环依赖或用 ThreadLocal 承载跨线程状态？
9. [ ] 新能力是否按 **CR-11** 两段式落位（契约 `d-interface/`、实现 `d-impl/`）？核心代码里是否出现了对 `d-impl` 类型的 `import` 或直接调用？
10. [ ] 涉及 `d-impl` 或目录变动：CR-11.3 四条剥离验收是否跑过？`DependencyGateTest` 的模块扫描范围与硬编码路径是否仍有效（**漏检比报错更危险**）？
11. [ ] 测试：离线可跑？断言带实际值？覆盖新行为？是否有只为测试使用的方法混入生产类/接口？
12. [ ] `mvn install` 全绿（enforcer + 门禁）。
