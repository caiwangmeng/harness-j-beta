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

### 1.7 新增观测节点的验收方式

**三通道同时断言**（照抄 `harness-engine/.../CompactionObservabilityTest` 的写法）：
事件流有对应 `Events.*`；`event` 表有对应 type 行；trace 树上挂了 Span。
只补了一条通道的观测，按"未完成"处理——回归中最常见的正是"日志加了、事件忘了"。

---

## CR-2 分层即模块，依赖只能向下

- 一个架构层 = 一个 Maven 模块；模块间单向依赖，**零循环**。
- 破环只用接口反转：`AgentRunner` / `AskGateway` / `QuestionGateway` / `TodoSink` / `CompactionService` 这类网关接口，由上层注入实现，下层不反向依赖上层。
- 观测类能力以**装饰器**插入（`CostTracker implements LlmClient`），引擎不依赖观测模块。
- 新模块必须同时回答两件事：**谁允许依赖我**、**我在默认级别是否可观测**（`Assemble` 打一行装配 INFO）。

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

- 门面 = `dev.harnessj.log`，纯 JDK，**任何模块可依赖，自己零依赖**。
- 实现 = `harness-log-log4j2`，只在装配层（`harness-cli`）以 `runtime` 引入；删掉这一行，日志自动退回内置 `simple`（stderr），工程照常跑——这是门面是否真的隔离的试金石。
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

## 附：PR 自检清单

1. [ ] 新节点是否留了 log / 事件 / Span 之一，且按 CR-1.7 三通道对齐？
2. [ ] 判定类日志是否**同时**带输入值与阈值？
3. [ ] 新配置项的**生效值与来源层**是否出现在快照日志里？
4. [ ] 是否有被吞异常没留痕？是否有同源噪声未做一次性化？
5. [ ] 是否出现 `import org.apache.logging.*`（非实现模块）或 `System.err.println` 承担诊断？
6. [ ] 日志文本是否可能带出密钥/长响应体（需要 `Redaction`）？
7. [ ] 新增第三方是否改了 `harness-deps` 并登记用途？`harness deps` 输出是否符合预期？
8. [ ] 是否引入循环依赖或用 ThreadLocal 承载跨线程状态？
9. [ ] 测试：离线可跑？断言带实际值？覆盖新行为？是否有只为测试使用的方法混入生产类/接口？
10. [ ] `mvn install` 全绿（enforcer + 门禁）。
