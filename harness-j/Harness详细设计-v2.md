# 自建 Agent Harness 详细设计 v2（融合版）

> 实现语言：**Java 21+（虚拟线程、StructuredTaskScope、record/sealed interface）**，零应用框架，纯手工装配。
> 溯源标签：[JC]=原两份文档(go-tiny-claw 课程)，[OC]=opencode 1.17.13 本地源码（路径相对
`$HOME/workspace/ai/opencode-1.17.13/packages`，附文件:行号），[CC]/[CX]/[LE]/[PI] 等同概要设计。
> 上位文档：[Harness概要设计-v2.md](./Harness概要设计-v2.md)

---

## 0. 工程布局与技术选型

```
harness-j/
├── schema/          # 统一数据模型：Message/Part/ToolCall/事件/错误码（隔绝外部 SDK 的唯一通用语言）
├── ctx/             # Ctx：取消/超时/attributes/Span 挂载（对齐"ctx 第一参数"铁律）
├── llm/             # Provider 适配：LLMEvent 流、OpenAI兼容/Anthropic、错误分类、RetryPolicy
├── engine/          # Main Loop、任务队列、Thinking 双阶段、中断清理、Reporter
├── context/         # PromptComposer、InstructionFinder、SkillLoader、Compactor(双轨)、Overflow、
│                    # Recovery、ReminderInjector、PlanMode
├── tool/            # Registry、Middleware、内置工具、Truncate/OutputStore、InvalidTool、EditLadder
├── permission/      # Rule/RuleSet、ArityTable、ApprovalManager、ShellParser
├── store/           # SQLite(事件溯源+投影)、SessionStore、TodoStore、PricingTable
├── event/           # EventBus（进程内 PubSub）、事件清单
├── snapshot/        # git 影子仓库、track/revert
├── agent/           # Agent 定义(primary/subagent/hidden)、SubagentRunner
├── observability/   # CostTracker、Span/Tracer
├── eval/            # Benchmark（复用主装配）
├── im/              # 飞书 ChatOps（Reporter 事件消费者 + 审批口令）
└── cli/             # picocli：run(交互/headless)、approve/reject、session、benchmark、loop 子命令
```

依赖（刻意最少）：Jackson（JSON）、sqlite-jdbc（WAL）、picocli、JLine(可选 TUI)、OkHttp/`java.net.http`(SSE)。LSP/tree-sitter/MCP
走演进位。虚拟线程映射表 [JC→Java]：goroutine→虚拟线程；channel(cap=1)→`SynchronousQueue`/`CompletableFuture`；WaitGroup→
`StructuredTaskScope.Joiner`；mutex→`ReentrantReadWriteLock`（虚拟线程 pinning 风险低，synchronized 短临界区可接受）；context
timeout→`Ctx.withDeadline` + `StructuredTaskScope.Timeout`。

装配序列（main() 手工 DI）[JC]：

```java
HarnessConfig cfg   = ConfigLoader.load(globalFiles, projectFiles, env);      // §9.3
Db db               = Db.open(Path.of(dataDir, "harness.db"));               // §8
EventBus bus        = new EventBus();
Provider provider   = new OpenAICompatProvider(cfg.model(), auth);
LlmClient llm       = new CostTracker(new Retrying(provider, retryPolicy), pricing, db);
ToolRegistry reg    = ToolRegistry.builtin(new OutputStore(dataDir), perms); // read,write,edit,bash,glob,grep,todowrite,question[,task,read_skill]
PermissionEngine pm = new PermissionEngine(rulesFrom(cfg, agent));
Engine              = new AgentEngine(llm, reg, pm, store, snapshotter, opts);
Reporter            = new TerminalReporter(terminal);  bus.subscribeAll(reporter::onEvent);
```

---

## 1. schema：消息与事件模型

v1 的扁平 Message 保留为 **API 视图**；持久化与引擎内部升级为 opencode 的 **Message + Parts** 结构（part
是增量渲染/审计/压缩标记的挂载点）[OC: schema/src/v1/session.ts]。

```java
enum Role { SYSTEM, USER, ASSISTANT }
record ToolCall(String id, String name, String rawArguments) {}          // 延迟解析 [JC]
record Usage(int input, int output, int reasoning, int cacheRead, int cacheWrite) {
    int total() { ... } }                                                // [OC: overflow.ts:31]

sealed interface Part {                                                  // 每条 Message 由 parts 组成
    record Text(String text, boolean synthetic, boolean ignored) implements Part {}
    record Reasoning(String text, Instant start, Instant end, Map<String,Object> providerMeta) implements Part {}
    record Tool(String callId, String tool, String input, ToolState state) implements Part {}
    record File(String path, String mime, byte[] inline) implements Part {}
    record Compaction(boolean auto, boolean overflow, String tailStartId) implements Part {}
    record StepFinish(Usage usage, BigDecimal cost, String snapshotHash) implements Part {} // F-33/F-30
    record Patch(Map<String,Integer> additions, Map<String,Integer> deletions) implements Part {}
}
enum ToolState { PENDING, RUNNING, COMPLETED(completedAt, compactedAt?), ERROR(String error) }
   // completedAt/compactedAt 时间戳是 prune 的"标记不删除"载体 [OC: compaction.ts:243-287]

record Message(String id /* 单调递增 ULID */, Role role, List<Part> parts,
               Usage usage, BigDecimal cost, String finishReason, boolean summary) {}
   // id 不用数组位置定序：压缩重排后仍可按 id 取 latest [OC: prompt.ts:1096, message-v2.ts:585-601]
   // summary=true 标记"这是一条压缩摘要" [OC: compaction.ts:356]
```

统一 LLM 流事件（F-25）[OC: packages/llm schema/events.ts:78-206]：

```java
sealed interface LlmEvent { // TextStart/TextDelta/TextEnd, ReasoningStart/..., 
    // ToolInputStart/ToolInputDelta/ToolInputEnd, ToolCall(id,name,input),
    // ToolResult(callId, output, isError), StepFinish(usage,...), Finish(reason), ProviderError(err)
}
```

要点 [JC 保留]：工具结果无独立角色，包装 `Role=USER + toolCallId`；`rawArguments` 不解析；模型是全系统唯一通用语言。
新增 [OC]：`synthetic=true` 的消息（压缩续跑提示、subagent 后台结果注入）**落库但渲染模型请求时可剔除**，与 [JC] Reminders
的"伪装 User 消息"同构。

---

## 2. engine：Main Loop（v2 完整算法）

持久化优先：内存不持有历史，每轮从 `store.loadWorkingHistory()` 读投影 [OC: prompt.ts:1092]。同 Session 串行由 runner
状态机保证（正在跑则排队/合并，杜绝并发串台）[OC: effect/runner.ts:117-139]——这也从根上解决了 [JC] F-18 的"多 goroutine
串台"问题。

```
run(ctx, session, input):
  appendUserMessage(input); loop(ctx, session)

loop:  while true:                                        # 不设硬性步数默认(Infinity) [JC]，可配 agent.steps
    msgs = store.filterCompacted(session)                 # ①投影：[compaction,summary,tail] 重排 [OC: message-v2.ts:520-576]
    (lastUser, lastAssistant, tasks) = latest(msgs)       #   按 id 而非下标
    if exitCondition(lastAssistant, lastUser, msgs): break# ②三重退出：finish≠tool-calls && 
                                                        #   无未回填 tool call && lastUser.id < lastAssistant.id [OC: prompt.ts:1111-1130]
    if tasks.hasSubtask(): runSubtask(); continue         # ③任务队列优先：subtask/compaction 是持久化"任务消息"[OC: prompt.ts:1144]
    if tasks.hasCompaction(): runCompaction(); continue
    if isOverflow(lastAssistant.usage, model.limit):      # ④轮前溢出预检 [OC: prompt.ts:1161-1168]
        queueCompaction(auto=true); continue
    if stepCount >= agent.steps:                          # ⑤步数软着陆：不硬停，
        appendAssistantPrefill(MAX_STEPS_PROMPT)          #   "已达最大步数，只准文本回复" [OC: max-steps.ts]
    assistant = store.createAssistant()                   # ⑥先建空消息行，part 增量落库(流式渲染/崩溃可续)
    snapshotHash = snapshotter.track()                    # ⑦预捕获：流开始前 track，防 SDK 先执行工具 [OC: processor.ts:99-102]
    system = composer.compose(agent, planMode)            # ⑧§9 组装
    result = process(llm.stream(ctx, history, tools), assistant)  # ⑨核心一轮，见下
    switch result: COMPACT -> queueCompaction(); continue
                   BLOCKED -> break                       # 权限拒绝默认断循环 [OC: processor.ts:631]
                   STOP    -> break
    snapshotter.trackDone(); pruneForked()                # ⑩循环退出后异步 prune [OC: prompt.ts:1337]
    reminders.checkAndInject(session)                     # ⑪§4.5
```

### process()：流消费与工具执行 [OC: processor.ts:98-691]

```
stream = llm.stream(...)
   .retry(RetryPolicy)          # §3.4；ContextOverflowError 不在其内
   .takeUntil(ctx.needsCompaction)   # 流内溢出即刻掐断 [OC: processor.ts:640-644]
for event in stream:
  text-*     → currentText part 增量落库 + 事件发布
  reasoning-*→ 按 id 分桶；孤儿 delta 静默丢弃 [OC: processor.ts:293]
  tool-input-* → 只建 ToolPart(state=PENDING)，不解析不落参数 [OC: processor.ts:214-251]
  tool-call  → 参数完整才转 RUNNING 并写最终 input；先查 repairToolCall(§3.5)；
               doom-loop 指纹计数(§4.6)；permission.ask(§6) → ask 挂起则本工具 fiber park
  tool-result→ completed 落库；isError 则 Recovery 模板注入(§4.4)
  step-finish→ usage/cost 结算(§7.1)、isOverflow→needsCompaction=true
on interrupt/abort:              # 中断清理三件套 [OC: processor.ts:569-592, message-v2.ts:349-360]
  等各 toolCall 完成最多 250ms；仍 pending/running 的：写 error + metadata.interrupted=true；
  发送历史时合成 output-error "[Tool execution was interrupted]" —— 保证 Anthropic 类
  "每个 tool_use 必有 tool_result" 硬约束不被打破（这是 v1 孤儿剔除算法的完备版）。
```

工具并行 [JC F-08 升级]：单 Turn 多 tool-call 用 `StructuredTaskScope` 全并发 fork（opencode
即并行执行 [OC: tools.ts:98-129]），但：

1. 预分配按索引写结果保序 [JC]；
2. **批次降级**：批内含任何 write/edit/bash → 整批串行（[JC] 演进落地为默认）；工具声明 `readOnly()` 元数据驱动；
3. per-path 读写锁在 FileService 层（Registry 之下统一收口），bash 视为全局写锁；
4. 并发上限 Semaphore(5)；每工具独立超时派生；`catch(Throwable)` 转 isError（等价 panic recover）。

Thinking 双阶段 [JC F-02]：保留 Phase1 `generate(history, tools=null)`"小黑屋"；opencode 佐证其价值——工具列表按权限过滤后才暴露、
`toolChoice:"required"` 只在需要结构化收敛时用 [OC: request.ts:208-214]。Phase1 输出作为 TextPart 落库（不是独立消息类型），Phase2
历史含它，天然满足 ASSISTANT 消息合并约束。

错误处理规约 v2 [JC 表 + OC: message-v2.ts:603-731]：

| 错误                              | 处理                                                              |
|---------------------------------|-----------------------------------------------------------------|
| 网络/5xx/HeaderTimeout/ECONNRESET | RetryPolicy 指数退避重试（§3.4），发 `retry` 事件                           |
| ContextOverflowError（API 报的溢出）  | **永不重试**；needsCompaction → 压缩路径 [OC: retry.ts:69]               |
| provider 429/配额                 | 解析 retry-after；FreeUsageLimit 类转"带订阅链接的行动建议"文案                  |
| 工具 isError                      | 不中断，Observation 回传自纠 [JC]                                       |
| 权限 reject/question reject       | blocked → break（可配 continue_loop_on_deny）[OC: processor.ts:631] |
| 未知工具/坏参数                        | invalid 工具承接（§3.5）[OC: llm.ts:296-317]                          |

---

## 3. llm：Provider 与协议归一化

3.1 分层：`Provider`（厂商 HTTP/SSE 客户端，产出 LlmEvent）→ `Retrying`（装饰器）→ `CostTracker`（装饰器，[JC] F-19 保留）→ 引擎只见
`LlmClient.stream(ctx, req, handler)`。

3.2 适配器差异表在 [JC] 3.2 基础上补 opencode 实证细节：

- OpenAI 兼容：SSE chunk `delta.tool_calls` 的 `arguments` 分片到达 → 拼完整才发 ToolCall 事件（对齐 §2 "
  参数未完整不解析"）。
- Anthropic：`system` 顶层字段提取 [JC]；tool_use input 是 map 需 marshal 回 JSON [JC]；**thinking 块签名重放**：带签名的
  reasoning 回放到请求时不能改动，空 text 分隔符重放为单空格 [OC: message-v2.ts:262-279]；不支持 tool-result 内媒体的
  provider → 附件旁路成独立 user 消息 [OC: message-v2.ts:147-159]。
- 换模型回放：丢 providerMetadata、reasoning 转 text [OC: message-v2.ts:362-376]。
- `maxOutputTokens = min(model.limit.output, 32_000)`，同时用作溢出预留量 [OC: transform.ts:18, overflow.ts:20]。
- assistant 带 tool_calls 时 content 空串显式序列化（智谱 400/1214 坑）[JC]。

3.3 模型目录：内置 `models.json`（context/input/output limit、modalities、pricing tiers、`supportsToolCall`），config.provider
可覆写；小模型槽位（标题/摘要用）[OC: models-dev.ts, provider.ts:973-1032]。

3.4 RetryPolicy [OC: retry.ts:35-95]：

```java
record RetryPolicy(Monotonic clock) {
  Duration delay(Throwable e, int attempt) {
    if (e instanceof RetryableApiError r && r.retryAfter() != null) return clamp(r.retryAfter());
    return min(Duration.ofMillis(500L << (attempt - 1)), Duration.ofSeconds(30));
  }  // 有 retry-after 头：按其等待，2s*2^(n-1) 不设短上限；无头：500ms 指数封顶 30s
  boolean retryable(Throwable e) {
    if (e instanceof ContextOverflowError) return false;   // 溢出交压缩
    if (e instanceof ServerErrorException) return true;    // 5xx 无条件
    return RATE_LIMIT_TEXT.matcher(e.message()).find();    // 纯文本限流兜底匹配
  }                                                        // 收敛靠 retryable=false，不设次数上限
}
```

3.5 repairToolCall + invalid 工具（F-28）[OC: llm.ts:294-317, tool/invalid.ts]：

```
on toolCall(name, input):
  if !registry.contains(name):
      n2 = lowerCamelFix(name); if registry.contains(n2) -> rename           # 大小写修复
      else -> route to hidden tool "invalid" with {tool:name, error:"unknown tool"}
  args decode 失败 -> ToolPart 置 ERROR(InvalidArguments.message)
      文案 = "参数校验失败: <细节>。Please rewrite the input so it satisfies the schema: <schema>"
```

坏调用成为一次"可见的失败 Observation"，循环永不因协议噪声崩溃。

---

## 4. context：上下文工程（v2 核心升级）

### 4.1 PromptComposer

三层保留 [JC]：内核(<1K token) + AGENTS.md + Skills。升级点：

- **指令发现 first-win** [OC: instruction.ts:60-133]：全局 `~/.config/harness/AGENTS.md`（不存在则尝试
  `~/.claude/CLAUDE.md`——兼容生态）；项目层从 workDir **findUp 到 git root**，`AGENTS.md > CLAUDE.md > CONTEXT.md`
  首个命中的文件名收集全部并停止（注释原话：不叠加每个祖先目录）。`config.instructions` 支持 glob/`~/`/绝对路径追加（远程 URL
  拉取为演进，5s 超时 [OC: instruction.ts:135-167]）。
- 就近指令：read 工具读到某目录文件时，向上 walk 找该目录的 AGENTS.md 作为 `<system-reminder>` 附加注入，按消息级 claims
  去重防重复 [OC: instruction.ts:179-221, read.ts:355]。
- **Skills 两段式（直接落地 v1 演进项）**[OC: skill/index.ts, tool/skill.ts:47-60]：System 只含 `<available_skills>`
  （name+description）；`read_skill(name)` 工具懒加载全文，输出包 `<skill_content name="X">...</skill_content>`；**已加载技能在
  prune 中受保护**（PRUNE_PROTECTED_TOOLS 含 skill [OC: compaction.ts:31]）；SKILL.md 解析失败静默降级 [JC]。
- Plan Mode 注入 [JC] 三步协议不变；plan 文件规范 [OC: session.ts:331]：`.harness/plans/<created>-<slug>.md`，从 plan agent
  切回 build 时注入"按既有计划执行"提醒 [OC: reminders.ts:52-83]。

### 4.2 Session/Store 交互

Session=SQLite 行（§8）；`getWorkingMemory` = filterCompacted 投影 + 最近 N 轮截取 + 孤儿剔除 [JC]（完备版见 §2
中断三件套）。SessionID 路由保留 [JC]（目录哈希/ChatID/OpenID）。**引擎无状态**强化：所有 run 间可恢复性由事件日志提供，Session
对象只是 id+workDir+配置句柄。

### 4.3 Compaction 双轨制（F-24）

```java
record CompactionConfig(boolean auto, Integer reserved, Integer preserveRecentTokens, boolean prune) {}
```

**溢出判定** [OC: overflow.ts:8-33]：

```
usable = limit.input>0 ? limit.input - reserved : limit.context - maxOutput
reserved = cfg.reserved ?? min(20_000, maxOutputTokens)
isOverflow(usage) = usage.total >= usable
```

三触发点：轮前预检（§2④）、流内 step-finish（takeUntil 掐断）、API ContextOverflowError（halt 中置 needsCompaction）。`auto=false`
时溢出直接报错停机。

**摘要压缩** [OC: compaction.ts:289-511]：

1. 实现为一条 `user + CompactionPart` 的**任务消息**（持久化排队，崩溃后仍会执行）；
2. 切 tail：以 user 消息为界分 turn，从最新往回保 `preserveRecent = clamp(2k..8k, usable*0.25)` token 预算内的完整
   turn，预算不足可 `splitTurn` 在 turn 内按消息切；tail 起点写 `tail_start_id`；
3. head 交 hidden compaction agent（全权限 deny、小模型可选）生成 summary assistant 消息（`summary=true`）；输入做媒体剥离 +
   工具输出截 2000 字符 [OC: compaction.ts:349-354]；
4. Summary prompt 固定模板 [OC: compaction.ts:16-51]：
   `Goal / Constraints & Preferences / Progress[Done|In Progress|Blocked] / Key Decisions / Next Steps / Critical Context / Relevant Files`
   ；已有旧摘要时走 **"更新 `<previous-summary>`"增量合并**（去过时项），滚动而非重写；
5. 旧压缩对被 `completedCompactions` 标记隐藏，投影顺序 `[compaction-user, summary, tail..., continue-user]`；
6. auto 模式追加 synthetic user："Continue if you have next steps..."；**溢出兜底路径**额外 replay
   触发溢出的原始用户请求（媒体换占位符），保证压缩后模型知道要干什么 [OC: compaction.ts:310-326, 473-502]；
7. 压缩请求自身仍溢出 → 抛 ContextOverflowError 停机（不可救药场景明示）[OC: compaction.ts:404-413]。

**Prune 机械剪枝**（独立开关，正交于摘要）[OC: compaction.ts:241-287]：

```
倒序扫描；跳过最近 2 个 user turn；遇已完成 summary 停止；
累计 completed ToolPart 输出估算 token（length/4 [OC: token.ts:4]）；
最近 40k token（PRUNE_PROTECT）内工具输出不动；候选总量 >20k（PRUNE_MINIMUM）才执行；
动作 = part.state.compactedAt = now()（不改内容不删行）；
渲染时 compactedAt≠null 的 ToolPart 输出替换为 "[Old tool result content cleared]"、丢附件
[OC: message-v2.ts:293-296]；read_skill/skill 输出豁免。
```

对比 [JC] F-12 单体压缩器：掐头去尾策略**保留**用于 Prune 之外的"保护区内超长单条"（前500+后500），但整体升级为双轨——这是
opencode 给出的更优解：贵语义压缩按需触发、免费机械剪枝常态化。"视图压缩、全量存储"铁律两系完全一致（opencode
用标记投影实现，等价且更强：可回放可 revert）。

### 4.4 Recovery（领域错误码落地）

[JC] 规则表升级为错误码 enum（Registry/FileService 层定义，随 ToolResult 透传），`switch(code)`
匹配不再依赖中英文案 [OC 佐证：协议错误分类在 executor 层做]：

| Code                        | 触发          | 注入 Hint（原文保留 [JC]）                                                       |
|-----------------------------|-------------|--------------------------------------------------------------------------|
| ERR_EDIT_NOT_FOUND          | edit 全部阶梯失败 | 先 read_file 重读最新内容                                                       |
| ERR_EDIT_MULTI_MATCH        | 多处命中        | 增加上下相邻行保证唯一                                                              |
| ERR_EDIT_STALE              | CAS 失败      | "File changed after approval. Read it again." [OC: file-mutation.ts:144] |
| ERR_FILE_NOT_FOUND          | open 失败     | 附 did-you-mean 3 候选（同目录编辑距离）[OC: read.ts:76-99] + 先 bash ls              |
| ERR_OUTSIDE_WORKSPACE       | 越界路径        | 需 external_directory 审批                                                  |
| ERR_BASH_TIMEOUT            | 超时          | 常驻服务转后台 nohup [JC]                                                       |
| ERR_BASH_SYNTAX / NOT_FOUND | stderr 分类   | 原样 [JC]                                                                  |

未命中不污染；命中拼 `原始错误 + "\n\n[系统救援指南]: hint"`。演进："AI 治愈 AI"小模型翻译未知报错 [JC]。

### 4.5 ReminderInjector

[JC] 滑动窗口指纹 + role=USER 末尾注入 + 成功复位，全部保留；两点升级：

1. **指纹归一化**（v1 演进落地）：path `normalize()`、JSON 键排序折叠空白、bash 用 §6.3 分词后的 token 序列做指纹，防尾空格/相对路径微变体绕过；
2. 与 doom_loop 审批（§6.5）构成两段式：警告注入管"语义层近因效应"，审批管"物理层卡执行"。阈值同为 3（opencode
   `DOOM_LOOP_THRESHOLD=3` 交叉验证了 [JC] 的经验值 [OC: processor.ts:29]）。

### 4.6 记忆分层演进位

Working Memory → State(PLAN/TODO 双轨 F-31) → Episodic(`memory/日期.md`+MEMORY.md，压缩前静默落盘) → Hybrid
Retrieval。[JC] 蓝图不变；借鉴 Aider repo-map（符号索引喂 System）列为中期项 [A]。

---

## 5. tool：工具层规格（逐工具）

5.0 注册表 [JC F-05 保留 + OC: tool.ts:99-149]：

```java
interface BaseTool {
  String name();  ToolDefinition definition();  boolean readOnly();
  ToolOutput execute(Ctx ctx, String rawJson, ToolEnv env);   // env: sessionID/callId/messages/ask()
}
record ToolOutput(String title, String output, Map<String,Object> metadata, List<Attachment> attachments) {}
```

Registry.execute 统一流水：
`参数解码(失败→Invalid 文案) → middleware 链 → permission.ask(§6) → tool.execute → Truncate.output(§5.6) → 错误码 Recovery(§4.4) → 事件发布`
。工具不存在/异常 → isError=true 不抛出 [JC]。description 支持插件位钩子 `tool.definition` 改写 [OC: registry.ts:266-306]。

### 5.1 read_file [OC: read.ts]

- 常量：`DEFAULT_LIMIT=2000 行`、`MAX_LINE_LENGTH=2000 字符/行`（超长行后缀 `... (line truncated to 2000 chars)`）、
  `MAX_BYTES=50KB`、探测 `SAMPLE_BYTES=4096`（v1 的 8000 字节统一升级到 50KB，对齐工具层截断常量）。
- 输出带 `N: ` 行号前缀、offset 1-indexed [OC: read.ts:339]（SWE-agent ACI 原则：带行号的窗口视图能显著降编辑错误率 [SWE]
  ）；截断语明示 `Use offset=c to continue` [OC: read.ts:344-350]。
- 目录：列条目排序、目录名带 `/`、分页提示 [OC: read.ts:264-297]；binary：扩展名+NUL+不可打印 >30% 拒读 [OC: read.ts:182-227]
  ；图片/PDF→attachments（正文只写 "Image read successfully"）[OC: read.ts:303-325]。
- 副作用：读成功后 `readRegistry.put(path, contentHash, mtime)`（供 §5.2 CAS）+ 就近 AGENTS.md 注入(§4.1) + 不存在时
  did-you-mean。

### 5.2 edit_file（F-27，v1 骄傲的 4 级阶梯升级为 9 级 [OC: edit.ts:694-729]）

```java
List<Replacer> LADDER = List.of(
  new Simple(),            // L1 精确 count==1
  new LineTrimmed(),       // L2 逐行 trim 滑动窗口（≈JC L4）
  new BlockAnchor(),       // L3 首末行锚定+块长容差±25%+中间行 Levenshtein 平均相似度≥0.65
  new WhitespaceNormalized(), // L4 \s+→单空格 词重建正则（≈JC L2+L3 强化）
  new IndentationFlexible(),  // L5 去公共最小缩进（=JC L4 的改进版：保留 new_text 缩进补齐！）
  new EscapeNormalized(),  // L6 反转义 \n \t \" 
  new TrimmedBoundary(),   // L7 trim 首尾（=JC L3）
  new ContextAware(),      // L8 首末锚+中间行≥50%逐行相等
  new MultiOccurrence());  // L9 replaceAll 语义提示
```

- CRLF 检测后把 old/new 归一到文件行尾、BOM 保留 [OC: edit.ts:129-131]（v1 L2 只处理 \r\n 单向，此处双向）。
- 唯一性底线 [JC 保留，OC 印证]：非 replaceAll 时 `indexOf!=lastIndexOf` → 跳下一策略，全败后报 `Found multiple matches`；*
  *任何策略命中多处不盲替换**。
- **失比例防护**（新增，防锚点过吃）：命中区间行数 `>= max(old行+3, old行*2)` 或字符 `>= max(old+500, old*4)` →
  拒绝并要求重读 [OC: edit.ts:731-737]。
- **CAS 防陈旧写**（v1 TOCTOU 遗留的解法）：write 前重读磁盘字节与 readRegistry 记录/审批时快照比对，不等 →
  `StaleContentError("File changed after permission approval. Read it again before editing.")` [OC: core/tool/edit.ts:191, file-mutation.ts:144]
  ；per-path `Semaphore(1)` 串行同文件编辑 [OC: edit.ts:35-45]。
- 失败信息原样回传 + 错误码救援；v1 "L3/L4 不保留缩进"技术债由 IndentationFlexible 的基准缩进补齐解决。
- 演进：写后诊断回灌（opencode edit 成功后 LSP diagnostics 拼进输出：仅 severity=error、每文件 20 条、跨文件 5
  个 [OC: edit.ts:196-201]；Java v1 可先接 `javac -d /tmp` 单文件级）。
- write_file [JC 保留]：自动建父目录、局部修改必须走 edit 的纪律写进 description；GPT 系模型走 apply_patch
  格式的门控策略列为演进 [OC: registry.ts:272-275, patch/index.ts seekSequence 四趟降级]。

### 5.3 bash [OC: shell.ts + v1 四底线]

- 必须 `-c`（Windows 对应 `context`），stdout+stderr 合并捕获 [JC]；`stdin=ignore` 无交互 [OC: shell.ts:303]。
- 超时：默认 120s、上限 600s（v1 的 30s 太紧，跑测试/构建常超）[OC: shell.ts:347, core/bash.ts:19]；超时返回"
  已捕获输出+转后台提示"不报 error [JC]。
- **输出保留尾部**（head/tail 方向分歧点：日志价值在尾部错误）[OC: shell.ts:439-450]：滚动缓冲至 2×capture
  上限（1MB）后从头部丢弃，收尾按行 tail 截取（UTF-8 边界回退）；历史超 1MB 即整体落盘 append，输出前缀
  `...output truncated...\nFull output saved to: <file>` [OC: shell.ts:500-580]。
- **常驻服务卡死坑** [JC]：子进程 stdin 必须关闭/ignore；后台化靠 `<&-` + nohup 引导模型（description 教导）；进程终止：
  `ProcessHandle.descendants()` 递归 destroyForcibly（macOS 无 setsid，进程组 kill 列为演进——Java `ProcessBuilder` 不直接支持
  setpgid，可用 `script`/fork 包装术演进）[OC 的 group kill: cross-spawn-spawner.ts:292-321]。
- **无危险黑名单**：安全全部交 §6 Permission（v1 的 `rm\s+-r` 正则黑名单废弃，opencode 证明 AST+arity
  才是可运维方案 [OC: shell.ts:311-410]）。
- 演进：BackgroundTaskManager（常驻进程池+日志 buffer+kill 工具）[JC] ≈ opencode BackgroundJob+synthetic
  注入 [OC: task.ts:202-229]。

### 5.4 glob/grep（新增两工具，v1"极简四工具"的务实扩展）

- 都走 ripgrep 二进制（PATH/自动下载）[OC: core/ripgrep.ts]：glob `--files --glob=P --glob=!**/.git/**`，limit 100 判截断；grep
  `--json --hidden --no-messages`，limit 100，按文件分组输出 `path:` +
  `  Line N: text` [OC: glob.ts:49-62, grep.ts:63-99]。
- 理由：read_file 全目录扫描是 token 黑洞；SWE-agent 证明"compact search 输出"是 ACI 核心 [SWE]。工具预算评估（P1）：两 schema
  约 300 token，远低于其节省的 token。

### 5.5 task（Subagent，F-09 强化 [OC: tool/task.ts]）

- 参数：`{description(3-5词), prompt, subagent_type, task_id?, background?(演进)}`；未注册实验开关时 schema 覆盖隐藏
  background 字段 [OC: task.ts:341]。
- description 模板尾部动态追加**可用 subagent 清单**（按 task 权限过滤）[OC: registry.ts:251-264]。
- 权限继承 [OC: subagent-permissions.ts:14-27]：子 ruleset = 父 session 的 **deny 集 + external_directory 规则** + 子
  agent 自身规则；未显式允许则追加 `todowrite/task` deny（**防递归**）。
- 模型：subagent 配置优先，否则继承父 assistant 消息的 model [OC: task.ts:167-170]。
- 上下文：子 session 全新历史（DB 独立行，parent_id 关联）——[JC]"物理隔离"用持久化层表达；结果 = 子会话最后一个 text part，包
  `<task id state="completed"><task_result>...</task_result></task>` 回传 [OC: task.ts:64-79, 199]。
- 内置 `explore` 子代理 = [JC] 只读 Registry 的等价物：`"*": deny` + read/glob/grep/bash(只读子集)
  allow [OC: agent.ts:198-212]；hidden agents（compaction/title/summary 用）全 deny [OC: agent.ts:219-232]。
- 父 Ctx cancel 级联子会话 [OC: task.ts:296-333]；`task_id` 续跑复用子会话上下文（增量探路）[OC: task.ts:47-50]。
- System=探路者纪律 prompt 保留 [JC]：只搜索不捏造、没找到继续搜、找到即停并纯文本总结。

### 5.6 Truncate 中间件（F-27 [OC: tool/truncate.ts]）

```java
class OutputStore {
  static final int MAX_LINES = 2000, MAX_BYTES = 50*1024;                 // 可配置覆盖
  Truncated output(String toolId, String text, Direction dir) {          // 默认 HEAD；bash 用 TAIL
    if (lines<=MAX_LINES && bytes<=MAX_BYTES) return none;
    Path file = dataDir/"tool-output"/ascendingId();                      // 完整落盘，7 天 GC(启动 1 分钟后每小时) [OC: truncate.ts:13,143-148]
    return dir==HEAD ? head预览+"...N lines truncated...\nFull output saved to: file"+指引
                     : 指引+tail预览;
  } // 指引两版 [OC: truncate.ts:124-137]：有 task 权限→"Do NOT read the full file yourself - delegate to save context"
    //                        无→"Use Grep to search / Read with offset to continue"
}
```

统一在 Registry 流水应用（工具不各自实现），`metadata.truncated/outputPath` 落库；v1 "Tool Output Offloading 演进项"就此落地。

### 5.7 todowrite / question / invalid

- todowrite [OC: tool/todo.ts:31-41]：全量替换语义、落 SQLite（事务 delete+insert，带 position）、输出即 JSON 全表回灌上下文、
  `Updated` 事件推 UI——与 PLAN.md 文件轨并存（P2 双轨）。
- question [OC: tool/question.ts + question/index.ts:86-111]：
  `{questions:[{question, header≤30字符, options[], multiple?}]}`；`CompletableFuture` pending 挂起（与审批共用
  ApprovalManager 机制）；回传文本 `User has answered: "Q"="A"...`；reject→RejectedError→blocked。
- invalid：§3.5。webfetch/websearch 列演进位（上限 5MB/30s、html→markdown [OC: webfetch.ts]）。

### 5.8 MCP Lite（F-35，演进）

stdio 客户端（`ProcessBuilder` 子进程 + JSON-RPC over stdio）、命名 `<sanitize(server)>_<sanitize(tool)>`（非
`[A-Za-z0-9_-]`→`_` [OC: catalog.ts:117-119]）、输出统一过 Truncate、`isError` 抛文本、资源工具三件套；默认配置为空（P1
工具预算制：接 MCP 须过 token 成本评审）。

---

## 6. permission：权限引擎（F-29）

### 6.1 规则模型 [OC: permission/index.ts:28-38, wildcard.ts:3-13]

```java
record Rule(String tool, String pattern, Action action) // ALLOW|ASK|DENY
class RuleSet { List<Rule> rules;                      // 有序
  Decision evaluate(String tool, String res) {
    return rules.stream().filter(r -> matchTool(r.tool, tool) && wildcard(r.pattern, res))
                 .reduce((a,b)->b)                     // findLast：后写赢（遮蔽），合并顺序即优先级
                 .map(Rule::action).orElse(ALLOW);     // 默认 allow（YOLO 底色）
  } }
// wildcard: * → .*, ? → .；尾缀 " X *" 特例 → "( .*|\\b)"，即 `git *` 也匹配裸 `git`
// 合并链: defaults → agent 内置规则 → 全局用户配置 → session 运行时覆写(持久化，最高优先级)
```

### 6.2 默认规则集 [OC: agent.ts:119-136]

`"*": allow`；`doom_loop: ask`；`external_directory: {"*": ask}` + 白名单 allow（tool-output/tmp/skill
目录 [OC: agent.ts:108-113]）；`read: {"*.env": ask, "*.env.*": ask, "*.env.example": allow}`；`question: deny`(
交互入口才开)。**deny 即隐藏工具**：`disabled()` 把 deny+"*" 的工具从 availableTools
剔除，模型无从尝试 [OC: permission/index.ts:204-214]。

### 6.3 bash 匹配：分词拆链 + arity 前缀（替代 v1 黑名单）

```
ShellParser.split(command)  → 按 | ; && || 子shell 拆出 command 节点序列（v1: shlex 状态机；演进: tree-sitter-bash）
每节点独立 evaluate("bash", 节点全文)                    # 管道段各管各 [OC: shell.ts:123-125]
ASK 时 always 建议 = arityPrefix(tokens) + " *"          # ArityTable: git→2, npm run→3, docker compose→2...
  git checkout main → 记 "git checkout *"（不是整条命令！审批记忆粒度 [OC: shell.ts:407-410, arity.ts]）
文件类命令(rm/cp/mv/cat/...)解析路径参数 → 越出 workDir 追加 external_directory 审批(dir/*)
  含 $( ) ${} 反引号 → 跳过静态路径解析（不做假安全）[OC: shell.ts:174-179, 263-291]
```

### 6.4 审批流转（F-17 升级 [OC: permission/index.ts:67-166]）

```
ask: evaluate==ASK → pending.put(id, CompletableFuture) → 发 PermissionAsked 事件(IM 卡片/TUI 弹窗)
     → future.get(timeout=审批超时兜底, ctx cancel 联动)      # [JC] 演进项落地：超时 + ctx 透传
reply(once)    → complete; 不持久
reply(always)  → approved.add(rule)（V2 持久化到 sqlite permission_saved，重启仍有效 [OC: permission/saved.ts]）
               → 扫描同 session 其他 pending，被新规则全覆盖者自动放行（防连环弹窗）
reply(reject[,feedback]) → RejectedError/CorrectedError(feedback 作为工具错误文本回喂模型)
               → **级联拒绝同 session 全部 pending** + blocked → 循环 break [OC: index.ts:129-138]
               （模型收到拒绝理由 → [JC] "优雅收尾"验收剧本的行为基础）
taskId = ToolCallID [JC 保留，两系一致]
```

### 6.5 doom_loop 权限

独立 permission：同工具+归一化参数连续 3 次 → ask("doom_loop")，人在卡片上决定放行/叫停；与 §4.5
警告双轨。[OC: processor.ts:352-377]

### 6.6 agent 级预设与 yolo

`plan` agent = `edit: {"*": deny, ".harness/plans/*.md": allow}` + `task.general: deny` [OC: agent.ts:160-178]；
`explore` = deny 全集+只读白名单。CLI `--yolo` → auto 模式对 ask 直接回 once [OC: cli/tui.ts:110]；
`HARNESS_PERMISSION='{"bash":{"rm *":"deny"}}'` env JSON 注入 [OC: config.ts:544]。策略文件热加载 [JC 演进]：watch
`.harness/permissions.d/*.json`。

---

## 7. observability（F-19/20 + F-33）

7.1 CostTracker 装饰器 [JC 保留] 升级三层汇总 [OC: session.ts:338, projector.applyUsage]：step-finish part（单次
usage+BigDecimal cost）→ message 累加 → session 聚合列；pricing 表外置 json（input/output/cacheRead/cacheWrite/reasoning
五类单价，支持 tier）；cache token 单独记账（Anthropic 写读价差大）。输入 token O(n²) 曲线自动导出为 benchmark 指标 [JC]。

7.2 Tracing [JC F-20 保留百行内实现]：五埋点不变（Root/Turn/LLM.Thinking/LLM.Action/Tool.Execute），关键 attr 补
`context_message_count`、`snapshot_hash`、`interrupted`；导出 JSON → 演进 OTLP。日志脱敏：任何 HTTP 录制/调试日志对
Authorization/apiKey/query redact [OC: executor.ts:41-70]。

7.3 EventBus（F-23/36）：进程内 `Map<Class<E>, List<Consumer<E>>>` + 虚拟线程派发；事件清单对齐 [OC: event-manifest]：
`session.updated / message.part.updated / permission.asked / question.asked / todo.updated / retry.status / compaction.*`
。TerminalReporter 与飞书 Bot 均为订阅者（F-04 的终态）；`serve` 子命令 = JDK HttpServer：REST + `GET /event?session=`
SSE [OC: handlers/event.ts]。

---

## 8. store：SQLite 事件溯源 + Snapshot（F-23/30）

### 8.1 表结构（对齐 [OC: core/src/session/sql.ts, event.ts]）

```sql
session(id PK, parent_id, workdir, title, model, agent, cost REAL, tokens_i/o/r/cache, 
        permission JSON, share_url, created, updated)
message(id PK /*ULID*/, session_id FK, data JSON)          -- role/parts 摘要列可后补
part(id PK, message_id FK, call_id, data JSON)             -- tool state/timestamps 所在
event(seq INTEGER, session_id, type, payload JSON, ts)     -- append-only 每 session 整数全序
permission_saved(project_id, tool, pattern)                -- always 持久化
todo(session_id, content, status, priority, position)      -- F-31
```

- 写路径：业务动作 → `publish(event)` → **同事务**内 projectors 改投影表 + insert event 行 [OC: projector.ts]。
- 读路径全走投影表（filterCompacted 等）。`v1 简化许可`：首阶段可只写投影表+JSONL 双写 event，重放能力后补——但 schema 一步到位。
- WAL 模式、外键级联、单写者队列（虚拟线程上串行化写）。

### 8.2 Snapshot/Undo（F-30 [OC: snapshot/index.ts, session/revert.ts]）

- 影子仓库：`GIT_DIR=<data>/snapshot/<projectHash>`，work-tree=真实 workDir，用户 `.git` 零污染；首次 init 用
  `objects/info/alternates` 指向源仓库 objects（免重算哈希，大仓友好）+ 复制 index；尊重 .gitignore（check-ignore）、跳过 >
  2MB、每小时 `gc --prune=7.days`。

- **回收的三条约束**（12-22 熔断事故的复盘，实现曾写成 `prune --expire=now` 而偏离本节）：
  ① `--expire` 必须是**正缓冲**——git 按 mtime 判定 loose 对象，本轮刚 `commit-tree` 出的对象 mtime==now，
  零缓冲会在它还没写上 ref 时被当场删掉（`repack -a -d` 自身默认保留近两周不可达对象，不是杀手）；
  ② **顺序必须是「先锚定 ref → 再删旧 ref → 最后回收」**，反过来等于自己制造无保护窗口；
  ③ 影子仓低于体积闸门（默认 64MiB，实测仅 5.1M）就跳过回收——没东西可省就别去和 track 抢同一个 gitDir。
  参数全在 `SnapshotPolicy`（模块内，`-Dharness.snapshot.*` 可覆盖），不进 harness-common。

- **失败形状**：ref 写不进属软失败，只弃当帧并累计（默认 3 次才软熔断，冷却 30 分钟自愈，
  因为 `~/.harness/skills` 这类目录不在用户 git 仓库内，永久熔断等于没有第二重退路）；
  只有 git 超时/无 git 才是硬关闭（不自愈）。链头**只写"确实可达"的 commit**，
  锚定失败必须 `headCache.remove` —— 原实现无条件 put 野指针，才把一次竞态放大成整工作区永久失效。
- track()：`git add -A` + `git write-tree` → hash；step 前预捕获、step-finish 记入 part（§2⑦）→ patch part（文件增删行数）供
  UI/diff。
- revert(messageId)：扫其后 assistant parts 的 snapshot.files → `git checkout <hash> -- file`（快照无则删）；undo=回上一条用户消息边界。执行器：
  `ProcessBuilder("git", ...)` 环境注入，非 JGit（CLI 行为与 opencode 完全一致且省依赖）。
- 定位：这是 YOLO 哲学 [JC] "Git 兜底"的**产品化**——不要求用户仓库干净，checkpoint 由 harness
  自己持有 [CC 同类能力叫 checkpoints]。

---

## 9. 配置系统（对齐 [OC: config.ts]）

层级 merge（后者覆盖前者；数组并集去重）：
`全局 ~/.config/harness/config.json` → `HARNESS_CONFIG` 指向文件 → 项目 cwd findUp 至 git root 的 `harness.json(c)` →
`.harness/` 目录内 agent/command markdown 定义 → `HARNESS_CONFIG_CONTENT`(内联 JSON) → **MDM/managed 目录（最强，企业位，演进）
**。
文本预处理：`{env:VAR}`/`{file:path}` 占位替换 [OC: variable.ts:34-90]。
关键节：
`model/small_model/instructions[]/permission/agent{name:{mode,model,prompt,steps,permission}}/compaction{auto,reserved,preserve_recent_tokens,prune}/tool_output{max_lines,max_bytes}/mcp/skills{paths,urls(演进)}`。
auth：`credentials.json`(0600) `api{key}|oauth{refresh,access,expires}`；`ZHIPU_API_KEY` 等 env 兜底 [JC]；OAuth
插件化 [OC: plugin/*] 列演进。

> **已落地（模型 + 权限 + 压缩节）**：`harness-cli/ModelConfig` 读取上述层级（`~/.config/harness/config.json|harness.json` →
> `$HARNESS_CONFIG` 排他单文件 → cwd 向上至 git root 的 `harness.json|harness.jsonc|.harness/harness.json|config/harness.json`
> → `$HARNESS_CONFIG_CONTENT`），支持 `{env:VAR}`/`{file:path}` 与注释/尾逗号；`Assemble` 按
> `provider/<id>/npm|protocol` 选 Anthropic 或 OpenAI 兼容客户端，`models/<id>/limit.context|output` 直接作为
> `ModelLimit`（取代写死的限额简表），顶层 `model`/`small_model` 决定主模型与摘要压缩用模型。
> `permission` 节（`"allow"` 简写 / `{tool:"ask"}` / `{tool:{pattern:"deny"}}` / 数组）展开成有序条目经
> `RuleSet.applyPermission` 追加在内置默认集之后（同 tool+pattern 后者赢，非法 action 报警忽略）；
> `compaction` 节（`auto/reserved/preserve_recent_tokens/prune`，可写在顶层或 provider/model 层逐层覆盖）落到
> `EngineConfig.Compaction`，接管三处溢出触发点、`Overflow` 预留量、prune 保护区与开关，手动入口
> `AgentEngine.compactNow` ↔ CLI `/compact`、`harness compact`。
> **暂不支持**：`mcp`（McpLoader 不再接入装配）、`agent`、`tool_output`、`skills`、`instructions` 各节，
> 以及 `credentials.json`/OAuth；这些节存在即被忽略，非模型项仍走 `config/harness.conf` 的 `HARNESS_*` 兜底。

---

## 10. eval：Benchmark v2（F-21 + [LE] 护栏）

[JC] TestCase 三件套保留（setup 靶机/task/validate bash exit0，Fail-to-Pass）+ 沙箱目录隔离 [JC]。升级：

1. **指标扩展**（v1 演进落地）：retries、工具错误数、轨迹评估（关键工具调用序列比对）、每用例成本曲线；
2. **maker/checker 分离** [LE]：verifier 用独立 agent（`edit: deny`）跑评审 prompt，"implementer 不能给自己打分"；
3. **回归基线**：结果 JSON 入 git，改 Compactor 阈值/Edit 阶梯/截断常量后 `harness bench --diff`
   对比成功率，跌则回滚（数据驱动代替玄学 [JC]）；
4. 用例补充清单：`test_003_overflow_compaction`（灌 300KB 日志验证双轨压缩后续跑且原请求被 replay）、`test_004_stale_edit`
   （外部篡改→StaleContent→重读重试成功）、`test_005_bash_tail`（长输出保尾+落盘 Grep 可达）、`test_006_subagent_explore`
   （大库探路且主上下文只增一段摘要）、`test_007_doom_loop`（3 连败触发审批而非死循环）、`test_008_resume`（kill -9 后同
   session 续跑无孤儿）。

## 11. loop：循环自动化（F-34，新增模块，全 [LE]）

Harness 提供原语，编排交给外部调度器（cron/systemd/CI）——opencode 无 TUI 依赖即可 headless
驱动，同理 [LE: examples/opencode]：

```
harness run -p "<指令>" --agent implementer --dir <worktree> --session <id> --yolo|permission-file ...
```

- 目录组织（starter 模式）：`AGENTS.md`（常驻安全规则）+ `LOOP.md`（cadence/human gates/budget）+ `skills/*/SKILL.md`
  （triage/pr-review SOP）+ `state.md`（持久脊柱：待办/进行中/阻塞）。
- 护栏内置到 SOP skill：**human gates 清单**（安全/计费/生产 infra/依赖升级/>10 文件/同目标第 3 次重试 → 强制升级人类）；路径
  denylist（.env/secrets）写进 permission 而非 prompt；**预算**：`loop-budget.md` 触顶 80% 自动降级 report-only；每 fix 一
  worktree、verifier REJECT 即弃；kill switch label；STATE 文件禁贴凭据 + 日志脱敏 [LE: safety.md]。
- 模式库（cadence+预算直接抄）：daily-triage(1d/报告)、pr-babysitter(5-15m：红 CI/冲突/48h 未评审/未回复评论)、ci-sweeper(
  5-15m：仅单文件明确回归才自动修，infra/security 升级人类)、dependency-sweeper(6h-1d：先 30 天 patch+低危)
  、changelog-drafter/issue-triage(L1 只出草稿) [LE: patterns/]。
- 三个量化 CLI 复刻：`harness loop audit`（就绪评分）、`loop cost`（花费预估）、`loop context`（断路器）[LE]。

## 12. 入口装配

12.1 CLI（picocli）[JC 9.1 保留]：`run(-p/-dir/-session/--agent/--yolo/--thinking/--plan)`、`approve|reject <id>`（本地审批通道复用
ApprovalManager）、`resume`、`serve`、`bench`、`loop`。交互模式 JLine；YOLO 本地默认 + snapshot 兜底（§8.2 替代裸 Git 兜底）。
12.2 飞书 AgentOps [JC 9.2 全部保留]：webhook 每消息独立虚拟线程；Factory per request（持久化架构下 session 串行由 runner
状态机保证 [OC: runner.ts]）；Reporter=事件订阅者经 ctx 绑定；`approve/reject` 口令解析 → ApprovalManager；预置 AGENTS.md
运维红线 + ops_troubleshoot skill [JC]。

## 13. 设计取舍与风险登记表 v2

| #  | 决策                        | 换取                  | 风险→对策                                                  |
|----|---------------------------|---------------------|--------------------------------------------------------|
| 1  | 四原语+glob/grep 六件套，MCP 默认空 | 低 schema 成本         | 特定场景低效→预算制评审扩容                                         |
| 2  | 持久化优先(每轮重载 DB)            | 崩溃续跑/多端/undo        | 性能开销→投影表+分页；量级(消息<10⁴/session)可忽略 [OC 验证               |
| 3  | 双轨压缩(摘要+prune)            | 语义保全+免费常态裁剪         | 摘要质量不可控→固定模板+增量合并+压缩自身溢出明示报错                           |
| 4  | 9 级 edit 阶梯               | 治愈幻觉                | 模糊命中错文件→唯一性/失比例/CAS 三重防护 [OC]                          |
| 5  | arity 前缀授权替黑名单            | 可运维安全               | arity 表维护→内置 30 高频命令+config 扩展；分词先于 AST [OC: arity.ts] |
| 6  | always 持久化                | 少弹窗                 | 权限漂移→per-project 表可审计、`/permissions` 列出                |
| 7  | steps 软着陆 prefill         | 不粗暴截断               | 模型无视 prefill→仍靠 doom_loop+预算兜底                         |
| 8  | 影子 git 快照                 | undo 后悔药、YOLO 底气    | 大仓成本→alternates+跳 2MB+gc [OC]                          |
| 9  | reject 级联+断循环默认           | 尊重人类                | 误伤并行只读调用→continue_loop_on_deny 开关                      |
| 10 | 事件溯源 v1 先双写简化             | 落地速度                | 重放不完备→schema 一步到位后补 projector                          |
| 11 | 虚拟线程全程                    | [JC] goroutine 语义直译 | pinning/同步阻塞→工具全用非阻塞 IO 或短 synchronized，压测验证           |

## 14. 里程碑 v2（在 [JC] M1-M7 上重排）

| 里程碑       | 内容                                                                       | 功能               |
|-----------|--------------------------------------------------------------------------|------------------|
| M1 能跑且不死  | schema+parts、Main Loop(Mock+真 Provider)、Registry+read/bash、**SQLite 投影** | F-01/03/05/23    |
| M2 有手有脚   | edit 9 级阶梯+CAS、write/glob/grep、Truncate 中间件、bash 尾保留                     | F-06/07/27/28    |
| M3 流式与稳   | LLMEvent 流式、RetryPolicy、中断三件套、Thinking、并行 Fork-Join                      | F-02/08/25/26    |
| M4 不失忆    | PromptComposer+多级指令+两段 Skills、Compaction 双轨+三触发、Plan Mode、Todo           | F-10/13/24/31    |
| M5 有监督    | Recovery 错误码、Reminders+doom_loop、Subagent                                | F-09/14/15       |
| M6 上生产    | Permission 引擎(arity/级联/持久化)、飞书、CLI 总装                                    | F-16/17/18/29    |
| M7 可度量可后悔 | CostTracker 三层、Tracing+EventBus、Benchmark v2、Snapshot/Undo               | F-19/20/21/30/33 |
| M8 进循环    | headless run、worktree 隔离、LOOP 护栏三 CLI、starter 模板                         | F-34             |
| M9 演进位    | serve/SSE、MCP Lite、LSP/patch、tree-sitter、Episodic Memory、沙箱              | F-35/36          |

## 附录 A：opencode 参考索引（本地源码直达路径）

| 主题                                | 文件（相对 packages/）                                                                                 |
|-----------------------------------|--------------------------------------------------------------------------------------------------|
| 主循环/退出/溢出预检/steps                 | opencode/src/session/prompt.ts:1081-1346; effect/runner.ts:117-139                               |
| 流消费/工具执行/中断/usage                 | opencode/src/session/processor.ts:98-691; retry.ts:35-95                                         |
| 压缩/prune/溢出公式                     | opencode/src/session/compaction.ts（core 版 :16-51,80-239,241-287,289-511）; overflow.ts:8-33       |
| parts 模型/孤儿回填/投影                  | opencode/src/session/message-v2.ts:147-360,520-731; schema/src/v1/session.ts                     |
| 工具定义/截断/invalid                   | opencode/src/tool/tool.ts:24-169; truncate.ts; invalid.ts; registry.ts:109-239                   |
| edit 阶梯/CAS                       | opencode/src/tool/edit.ts:694-737; core/src/tool/edit.ts:113-191; core/src/file-mutation.ts:144  |
| shell                             | opencode/src/tool/shell.ts:225-584; permission/arity.ts; core/src/cross-spawn-spawner.ts:292-393 |
| read/glob/grep/task/question/todo | opencode/src/tool/{read,glob,grep,task,question,todo}.ts; subagent-permissions.ts                |
| 权限                                | opencode/src/permission/index.ts:28-198; core/src/permission.ts:249; wildcard.ts                 |
| 事件溯源/存储                           | core/src/event.ts:205-367; session/sql.ts; projector.ts; database/database.ts                    |
| 快照                                | opencode/src/snapshot/index.ts; core/src/session/revert.ts                                       |
| 指令/skills                         | opencode/src/session/instruction.ts; skill/index.ts; tool/skill.ts                               |
| LLM 协议/错误                         | packages/llm/src/{schema/events.ts, route/executor.ts, llm.ts:110-186}; provider-error.ts        |
| 配置/auth                           | opencode/src/config/config.ts:258-550; auth/index.ts                                             |

## 附录 B：外部经验速查（非本地源码，按公开文档/实践）

- **Claude Code** [CC]：hooks（工具前后外部命令拦截/注入）→ 我们的 Middleware+EventBus 演进对照；plan mode 两阶段审批；CLAUDE.md
  记忆层级；checkpoints=我们的 snapshot/undo；subagents 独立上下文。
- **Codex CLI** [CX]：审批三态(suggest/auto-edit/full-auto)≈YOLO 梯度；OS 级沙箱（macOS seatbelt / Linux
  landlock+bwrap）是真沙箱演进的第一站——比 Docker 轻、进程级默认断网。
- **pi / tiny agents** [PI]：极简到只有 read/edit/write/bash + "模型即专家"提示词，验证 [JC] 极简工具论的下界；其 session
  树（fork/branch）值得 M9 后对照我们的投影模型加 fork。
- **Aider** [A]：repo-map（PageRank 排序的符号地图进 System）=长程大仓探索的性价比方案；edit format diff(unified) 与
  apply_patch 同谱。
- **SWE-agent** [SWE]：ACI（Agent-Computer Interface）原则——搜索结果必须 compact+行号+窗口化，观察视图为模型注意力设计；直接支撑
  §5.1/§5.4 的输出格式决策。
