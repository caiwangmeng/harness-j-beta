# 自建 Agent Harness 详细设计

> 素材来源：极客时间专栏《从0开始构建 Harness》全 24 讲（原型项目 go-tiny-claw，Go 实现）。
> 本文档为工程实现级详细设计，接口签名以语言中立方式描述（原型为 Go；移植到 Java 时 goroutine/channel
> 对应线程/阻塞队列，json.RawMessage 对应原始 JSON 字符串延迟解析）。
> 上位文档：[Harness概要设计.md](./Harness概要设计.md)

---

## 0. 总体架构与模块划分

```
harness/
├── entry/            # 入口层：CLI(claw)、AgentOps 服务端(Webhook)、Benchmark 跑分器
├── engine/           # 核心引擎：MainLoop、Session 交互、Reminders、Reporter 接口
├── provider/         # 大脑适配：LLMProvider 接口 + Claude/OpenAI兼容 实现
├── schema/           # 全局统一数据模型（隔绝所有外部 SDK 的核心包）
├── context/          # 上下文工程：PromptComposer、Compactor、Recovery、SkillLoader、Session/SessionManager
├── tools/            # 工具层：Registry、Middleware 链、read/write/edit/bash、SubagentTool
├── memory/           # 文件持久化记忆：PLAN.md/TODO.md 协议、(演进) Episodic Memory
├── approval/         # 高危审批：ApprovalManager、危险命令策略（与 IM 通道协作）
├── im/               # 飞书集成：Bot、Reporter 实现、审批口令解析
├── observability/    # CostTracker、Span/Tracing
└── eval/             # TestCase、BenchmarkRunner
```

装配顺序（引擎启动序列，纯手工 DI，无任何应用框架）：

```
1. provider = new ZhipuOpenAIProvider(model)            // 大脑
2. session  = SessionManager.getOrCreate(id, workDir)   // 记忆容器
3. tracked  = new CostTracker(provider, model, session) // 装饰大脑
4. registry = new Registry(); register(read,write,edit,bash[,subagent]); use(middlewares...)
5. engine   = new AgentEngine(tracked, registry, planMode, enableThinking)
6. reporter = new TerminalReporter() | new FeishuReporter(chatId)
7. rootSpan = startSpan(ctx, "Agent.Run"); engine.run(ctx, session, reporter); exportTrace()
```

全局约束：

- `ctx`（上下文对象：取消/超时/Trace-Span 挂载）是所有接口第一个参数，全链路透传。
- 所有模块间通信收敛为**单一数据流**：`List<Message>` 的 append-only 时间线。

---

## 1. schema 包：统一消息模型

```
Role: SYSTEM | USER | ASSISTANT

Message {
    role: Role
    content: string
    toolCalls: List<ToolCall>        // ASSISTANT 输出
    toolCallId: string               // USER 消息作为工具响应时必填，维系推理链
    usage: Usage?                    // LLM 响应的 token 计量（Provider 层填充）
}
ToolCall   { id, name, arguments: RawJson }   // arguments 延迟解析，Main Loop 不理解
ToolResult { toolCallId, output: string, isError: bool }
ToolDefinition { name, description, inputSchema: JsonSchema(map) }
Usage { promptTokens: int, completionTokens: int }
```

要点：

- 工具结果**没有独立角色**，包装为 `Role=USER + toolCallId`，兼容各模型 API。
- `arguments` 保持原始 JSON 不解析——极致解耦，只有具体工具自己反序列化。
- 消息模型是全系统唯一"通用语言"，Provider/Tools/Engine/Context 均只依赖它。

---

## 2. engine：Main Loop（心脏）

### 2.1 接口契约

```
LLMProvider.generate(ctx, messages: List<Message>, availableTools: List<ToolDefinition>) -> Message
Registry.getAvailableTools() -> List<ToolDefinition>
Registry.execute(ctx, call: ToolCall) -> ToolResult

AgentEngine.run(ctx, session: Session, reporter: Reporter) -> void
```

`availableTools == null/空` 即语义化触发"慢思考小黑屋"——接口不加分辨方法。

### 2.2 每轮 Turn 完整算法

```
systemMsg = composer.build()                       // F-10 动态组装
loop {                                             // 不设硬性 max_turns
    turnSpan = startSpan(ctx, "Turn-N")
    raw = session.getWorkingMemory(20)             // 故意放大条数，给压缩器留判断空间
    history = [systemMsg] + raw
    history = compactor.compact(history)           // F-12 发送前最终整形

    // Phase 1: Thinking（EnableThinking=true 时）
    if enableThinking:
        thinkResp = provider.generate(ctx, history, null)   // 剥夺工具 → 只能输出文本
        reporter.onThinking(); 记录 LLM.Thinking Span
        history += thinkResp;  session.append(thinkResp)

    // Phase 2: Action
    actionResp = provider.generate(ctx, history, registry.getAvailableTools())
    记录 LLM.Action Span;  reporter.onMessage(actionResp.content)

    // 合并：thinking + action 拼装为单条合法 ASSISTANT 消息（含 tool_calls）
    session.append(assistantMsg)

    if actionResp.toolCalls.isEmpty(): break       // 退出条件=模型不再请求工具

    // Fork-Join 并行执行工具（见 5.4）
    observations = executeToolCallsParallel(ctx, actionResp.toolCalls)   // 每个错误结果经 Recovery 增强(F-14)
    session.appendAll(observations)

    // 死循环探测（F-15）：先写结果、后注入提醒，都在下一轮推理之前
    reminder = reminderInjector.checkAndInject(lastToolCall, lastToolResult)
    if reminder != null: session.append(reminder)
}
```

### 2.3 错误处理规约

| 错误源                              | 处理                                                 |
|----------------------------------|----------------------------------------------------|
| provider.generate 失败             | 抛异常终止本次 Run（模型不可用无法继续）                             |
| registry.execute 返回 isError=true | **不中断**，作为 Observation 回传，交给模型自纠错（Self-Correction） |
| 工具 panic/崩溃                      | 应有 recover 兜底（原型遗留项），转为 isError 结果                 |

### 2.4 Reporter 接口（输出反转，I/O 解耦）

```
Reporter {
    onThinking(ctx)
    onToolCall(ctx, toolName, args)
    onToolResult(ctx, toolName, result, isError)
    onMessage(ctx, content)
}
```

- 实现：TerminalReporter（args 截断 150 字符）、FeishuReporter（OnToolResult 成功仅发 ✅，失败发 ⚠️+截断 200 字符——*
  *人类视图缩略，模型视图全量**）。
- Run 内所有回调判空 `if reporter != null`；Benchmark 时传 null。

### 2.5 API 兼容性硬约束（重要工程细节）

- assistant 带 tool_calls 时，即使 content 为空也必须**显式序列化空串**（智谱/OpenAI 兼容端点否则报 400 code 1214 "
  messages 参数非法"）。
- ToolCall↔ToolResult 必须成对且连续：截断/压缩不得产生"孤儿 ToolResult"（见 6.2、7.3）。

---

## 3. provider：大脑适配层

### 3.1 职责

双向翻译：`List<Message> + List<ToolDefinition>` ↔ 厂商请求体；厂商响应 → 统一 `Message`。

### 3.2 协议差异映射表

| 差异点                 | OpenAI 兼容                           | Claude(Anthropic)                                      |
|---------------------|-------------------------------------|--------------------------------------------------------|
| System Prompt       | messages 数组内一条 system 消息            | 请求体顶层 `system` 字段（需从 messages 提取剥离）                    |
| 工具结果                | 独立 ToolMessage(content, toolCallId) | UserMessage 内嵌 ToolResultBlock(id, content)            |
| Assistant ToolCalls | message.tool_calls 数组               | content 中 tool_use block（input 为 map，需 marshal 回 JSON） |
| InputSchema         | 自由 map（FunctionParameters）          | 结构体，需拆 properties/required                             |
| 响应结构                | choices[0].message 单点取              | content[] 多态 block 数组遍历（text 拼接 + tool_use 提取）         |
| MaxTokens           | SDK 默认                              | 需显式设置（demo 4096，应可配置）                                  |

### 3.3 Generate 流程（四步）

```
1. 翻译 messages（逐条按 role/toolCallId/toolCalls 分流）
2. 翻译 toolDefinitions；若 availableTools 为空 → 请求不带 tools（支撑 Phase 1）
3. 发送；空响应校验（如 choices 为空 → error）
4. 反向翻译：role=ASSISTANT + content + toolCalls + usage{promptTokens, completionTokens}
```

### 3.4 要点

- 底座统一用智谱双协议端点（OpenAI 兼容 + Claude 协议），一套代码验证两种适配器。
- 换模型品牌 Main Loop 零改动；Usage 字段在此层透传给 observability。
- 演进：流式接口（回调/channel），当前阻塞式。

---

## 4. tools：Tool Registry 与 Middleware

### 4.1 接口

```
BaseTool {
    name() -> string                        // 与模型可见的 ToolDefinition.name 一致
    definition() -> ToolDefinition          // 自带 JSON Schema，描述要"教导"模型如何正确使用
    execute(ctx, args: RawJson) -> (output: string, error?)
}

Registry {
    register(tool)                          // 重名覆盖+告警；Map<name, BaseTool> O(1) 路由
    use(middleware: MiddlewareFunc)         // 追加中间件链
    getAvailableTools() -> List<ToolDefinition>   // 建议按名排序保证 payload 稳定
    execute(ctx, call) -> ToolResult        // 工具不存在/执行异常 → isError=true，不抛出
}

MiddlewareFunc = (ctx, call: ToolCall) -> (allowed: bool, rejectReason: string)
```

### 4.2 Execute 分发流程

```
查表找工具 → 依次跑 middlewares（任一拒绝 → 返回 isError=true + 拒绝理由）→ tool.execute
→ error 转 ToolResult{isError:true, output: 错误文本}
```

### 4.3 四个内置工具规格

#### read_file(path)

- 拼 workDir 相对路径；读取；**>8000 字节硬截断**（附截断提示，返回成功而非 error）。
- 演进①路径穿越 containment 校验（realpath + allowed-root 检查，`filepath.Join` 不足以拦截 `../../etc/passwd`）；演进② Tool
  Output Offloading：超限内容落盘临时目录，返回"头部预览+尾部预览+总行数+临时文件路径"，模型按需局部重读。

#### write_file(path, content)

- 自动创建父目录（0755），文件 0644，全量覆盖。
- 仅用于新建/整体重写；局部修改必须走 edit_file（全量重写大文件耗 token 且易丢失内容）。
- 演进：临时文件+rename 原子写。

#### bash(command)

四条驾驭底线：

1. **超时 30s**（context timeout）；超时返回"已捕获输出+警告：常驻服务请转后台 nohup"，**不返回 error**。
2. **工作目录绑定** workDir（默认执行环境，非强沙箱）。
3. **错误原样回传**：命令失败拼 `执行报错: err + 输出` 返回给模型（探索性失败是宝贵信号）。
4. **输出 8000 字节截断**；空输出返回"命令执行成功，无终端输出"。

- 必须 `bash -c`，支持 `&&` 链式；stdout+stderr 合并捕获。
- 坑：**子进程 stdin/stdout 管道未分离会导致常驻命令（`./server &`）永不返回卡死引擎** → 需显式处理流分离/后台化；演进
  BackgroundTaskManager（常驻进程池+日志 buffer+kill 工具）。

#### edit_file(path, old_text, new_text) —— 多级模糊匹配（容错艺术）

目标：**把容错做在工具底层，主动吸收 LLM 的缩进/换行幻觉**，避免 `old_text not found` 死循环。

降级阶梯（责任链）：

```
L1 精确匹配: count(content, old)==1 → 替换;  >1 → 立即报错(唯一性底线，不再降级);  0 → 下一档
L2 换行归一化: \r\n→\n（content 与 old 同做）→ count==1 → 替换（注意结果 content 已被归一化）
L3 Trim 首尾空白: TrimSpace(old) 在 content 中唯一 → 替换
L4 逐行去缩进滑动窗口: old 按行拆分逐行 TrimSpace；对 content 每行同样 TrimSpace 做窗口对齐比对;
   0 命中 → 报"未找到，请先 read_file 确认内容与缩进";
   >1 命中 → 报"模糊匹配到 N 处，请提供更多上下行";
   唯一命中 → content[:start] + new_text + content[end:]
```

- 所有失败原因**原样回传模型**触发自纠错；Description 里"教导"模型提供足够上下文保证唯一。
- 已知技术债：L3/L4 命中时不保留原缩进（new_text 原样塞入，格式难看但优于死循环）；演进：提取匹配处 Base Indentation 自动补齐
  new_text；终极演进：AST/LSP 语义化编辑。

### 4.4 并行工具执行（Fork-Join）

```
observations = array[len(toolCalls)]           // 预分配固定长度
for i, call in toolCalls:  launch goroutine:
    result = registry.execute(ctx, call)
    observations[i] = Message{USER, result.output, toolCallId: call.id}   // 各写各的索引坑位 → 无锁
join(all); session.append(observations)        // 天然保持模型发出顺序
```

设计前提：**独立性假设**——模型同 Turn 并行下发的调用视为互不依赖（RLHF 已教会模型"有依赖分多 Turn"）；模型犯错则靠错误回传自纠。
性能收益：总耗时 O(Σn) → O(max n)。
生产必须补齐（原型已知缺陷）：

- 同文件读写竞争 → Registry 层 path 级 RWMutex（读 RLock/写 Lock）；且 RWMutex 只保单次 I/O 原子性，不解决 TOCTOU 序列一致性。
- 批次级调度（作者推荐）：**全只读工具→并发；含任何写→整批顺序执行**。
- 并发上限 Semaphore（如 5）防对端限流；per-tool 超时派生；panic recover。

### 4.5 Subagent 子智能体（spawn_subagent 工具）

- 注册为主 Registry 的**普通工具**（极简哲学，不引入 Chat Graph 概念），参数 `{task_prompt}`。
- 装配双 Registry：子智能体专用 **只读 Registry（read_file+bash，限制爆炸半径）**；主 Agent 全功能 Registry。
- `runSub(ctx, taskPrompt, readOnlyRegistry, reporter)`：全新局部 contextHistory（**物理隔离，绝不污染主上下文**
  ）；System=探路者纪律（只靠工具搜索、不许捏造、没找到继续搜、找到后停止调用工具输出纯文本总结）；**关闭慢思考**求快；maxTurns=10
  硬上限；内部同样 Fork-Join + Recovery 注入；退出时 content 即浓缩报告回传主 Agent。
- 依赖抽象 `AgentRunner` 接口打破 tools↔engine 包循环。
- 演进：并行委派多任务、黑板架构、多 Agent 辩论投票。

---

## 5. context：Prompt Composer / Session / Compactor

### 5.1 PromptComposer（三层内核编译）

```
systemMsg = 极简内核(硬编码 <1000 token: 身份+工具纪律+重试要求+语言)
          + AGENTS.md 内容（存在则用 ```markdown 块包裹注入；读失败静默跳过）
          + Skills 全量拼接（#### 技能名 / **触发条件** / **执行指南**）
```

- Skill 规范：`{workDir}/.claw/skills/{name}/SKILL.md`，YAML Frontmatter（name+description=触发条件）+ Markdown 正文；零依赖手写解析（
  `---` 切割 + 逐行前缀提取），解析失败降级默认值，**组装永不报错阻塞主流程**。
- 注入点：Run 首轮 `contextHistory[0]`。
- 已知缺陷：Eager Loading 全量拼接有 Token 爆炸风险 → 演进 Progressive Disclosure：System 只放 name/description 元数据，新增
  `read_skill` 工具懒加载正文。
- AGENTS.md 验证效果：零行代码即让模型严格遵守"API 返回 JSON 含 code/message、报错中文、commit 带 emoji 前缀"等团队规范。

### 5.2 Session / SessionManager

```
Session {
    id, workDir, createdAt, updatedAt
    history: List<Message>            // 全量历史池（append-only）
    totalPromptTokens, totalCompletionTokens, totalCost   // 记账字段
    rwLock                            // 并发安全
}
Session.append(msgs...)               // 写锁；预留 JSONL 落盘点 {workDir}/.claw/sessions/{id}.jsonl
Session.getWorkingMemory(limit) -> 最近 limit 条深拷贝
SessionManager.getOrCreate(id, workDir)   // 全局单例 Map+锁；ID 来源：终端目录哈希/飞书 ChatID/用户 OpenID
```

**孤儿 ToolResult 剔除算法**（防 400）：截取后若首条是带 toolCallId 的 USER 消息（其 ToolCall 已被截掉），循环左弹
`res = res[1:]` 直到首条为正常消息。
引擎无状态化：Run 接收 Session 而非 prompt；WorkDir 跟 Session 走。多工作区复用单引擎并非主流形态（Claude Code/OpenClaw
均全局唯一 workDir）；若确需多目录，通过 ctx 透传动态 workDir，而非工具构造时写死。
条数限制 ≠ 体积限制：单条 5MB 结果仍能瞬间打穿窗口 → 必须配 Compactor。

### 5.3 Compactor（阶梯降级压缩，OS 的 GC/OOM Killer）

```
Compactor { maxChars: 水位线（生产按模型窗口换算：英文 1 token≈4 字符，中文≈1.5）
            retainLastMsgs: 保护区条数（如 6） }
estimateLength(msgs) = Σ|content| + Σ(|toolName| + |arguments|)   // 必须含 ToolCalls 体积
```

算法（**纯函数，返回新切片；值拷贝改写，绝不修改 Session 底层数据**）：

```
if estimateLength(msgs) <= maxChars: return msgs
分区: [system] | [远期历史] | [最近 retainLastMsgs 条保护区]
防线1 远期历史: ToolResult 且 len>200 → 替换为 "...[早期工具输出已强制清理，原始长度: N 字节]..."
              Assistant 长推理 → 折叠 "...[早期推理已折叠]..."
防线2 保护区: 单条 ToolResult len>1000 → 掐头去尾保留 前500+后500（报错开头含错因、结尾含堆栈总结）
system 消息神圣不可侵犯
绝不修改 msg.toolCalls —— 这是"模型行动的证据"
```

核心铁律：

- **视图压缩、全量存储**：写入 Session 的永远是全量真实数据（审计/回放/重启恢复）；压缩只作用于发往 API 的临时视图。
- **不能整条删除超长消息**：模型看到自己发过 `bash cat log` 的 ToolCall 却找不到 ToolResult，会以为命令没执行而重复发起 →
  死循环。丢冗余数据，保意图与逻辑链。
- 压缩前后打日志观测（9221→2217）。
- 局限与演进：掐头去尾可能丢中间关键信息；演进为 Usage 真实 Token 反馈的自适应压缩、LLM 摘要接力、Vector DB 记忆分页。

### 5.4 RecoveryManager（Error Recovery 模板注入）

```
analyzeAndInject(toolName, rawError) -> string
```

规则表（工具名 × 错误特征 → 祈使句锦囊）：

| 工具              | 匹配特征                                     | 注入 Hint                             |
|-----------------|------------------------------------------|-------------------------------------|
| edit_file       | 未找到 old_text                             | 请先用 read_file 重读最新内容再编辑             |
| edit_file       | 匹配到多处                                    | 在 old_text 增加上下相邻行保证唯一              |
| read/write_file | `no such file or directory`（POSIX 稳定英文串） | 勿凭空猜路径，先用 bash `ls -la`/`find` 确认结构 |
| read/write_file | `permission denied`                      | 检查工作区限制或换文件                         |
| bash            | command not found                        | 思考替代命令或先安装                          |
| bash            | 超时/DeadlineExceeded                      | 常驻服务转后台 `nohup ... &`               |
| bash            | syntax error                             | 检查引号转义，确保终端可直接运行                    |

- 未命中 → 原样返回（不污染）；命中 → `原始错误 + "\n\n[系统救援指南]: hint"`。
- 注入点：工具执行后、写 Observation 前（`result.isError` 时）。属**内容层增强**，不改流程结构、不新增消息。
- ⚠️ 中文文案 `contains` 匹配是脆弱反模式（改一字即失效）；工业级：匹配 POSIX 稳定英文串，或 Registry 层定义**领域错误码**
  （ERR_FILE_NOT_FOUND / ERR_EDIT_MATCH_FAILED...），错误码+文本一起进上下文后按码 switch。
- 演进："用 AI 治愈 AI"——未知报错交廉价小模型翻译成一句人话建议（评估延迟/成本/幻觉，超时降级原样返回）。

### 5.5 ReminderInjector（System Reminders 防死循环）

原理：连续同类报错使上下文末尾被重复模式主导（内容分布偏移）+ Lost-in-the-Middle 近因偏差 → 顶端 System Prompt 的"
失败请停止"被无视 → 必须**在决策前一刻把警告怼到脸上**。

```
ReminderInjector { consecutiveFailures: Map<fingerprint, int> }
fingerprint = MD5(toolName + args 原始字节)
checkAndInject(lastToolCall, lastResult):
    if !lastResult.isError: 清空全表; return null            // 此路走通即放下执念
    failCount = ++consecutiveFailures[fingerprint]
    if failCount >= 3:                                        // 驾驭底线：同一处跌倒 3 次强打断
        return Message{role=USER(!), text="[SYSTEM REMINDER 警告] 你已连续 N 次以相同参数调用
               'X' 且都失败。立即停止无效重试：1.停止猜测参数跳出局部思维 2.彻底改变策略
               3.确实无法解决则结束任务并向用户说明需要何种人工帮助"}
    return null
```

- **Role 必须是 USER**：保证下一轮 API 请求中位于末尾、近因权重最高。
- 时序：工具全部 Observation 写入 Session **之后**、下一轮推理发起**之前**追加。
- 与 Recovery 分层：Recovery=单点定向纠偏（"你该怎么做"，改内容）；Reminders=跨 Turn 强制打断（"你别再这样做了"，加消息）。
- 局限：精确哈希会被微变体参数绕过（尾空格/相对路径）→ 演进：参数归一化（path clean、JSON 键排序/折叠空白、bash token 化）或降级哈希（仅
  toolName+目标 path）。阈值 3 只在"失败后"干预，**拦不住一次性高危成功操作**（`rm -rf` 一步成功）→ 必须靠 Middleware 执行前拦截。

### 5.6 记忆沉淀协议（Plan Mode，F-13）

引擎**零新增记忆代码**，全部由 PromptComposer 在 planMode=true 时注入"微代码"式工作流提示词：

```
STEP 1 强制环境嗅探: bash ls -la 检查 PLAN.md/TODO.md
  不存在 → write_file 先建 PLAN.md(理解/架构/选型) 再建 TODO.md(checkbox 拆解)
  已存在 → 绝不覆盖！read PLAN.md 掌握全局，读 TODO.md 找第一个 "- [ ]" 从断点继续
STEP 2 单步执行+实时打勾: 每完成一个子任务必须立即 edit_file 把该行改 "- [x]"，
  显式禁止一口气写完再补勾
STEP 3 迷失自救: 报错/不知下一步时 read TODO.md 确认位置
```

收益：断点续传（引擎崩溃 100 次只要 TODO.md 还在即无缝恢复）、人类直接编辑文件即完成纠偏（零成本
Human-in-the-loop）、记忆沉淀在物理文件不占/不怕 Compaction。
TODO 数据结构=Markdown Checkbox 分组清单（文件即数据结构，无代码 struct）。
Plan Mode ≠ 慢思考：前者宏观导航（防长程跑偏），后者微观手术刀（防跳步/不验证/不权衡），正交互补。演进：**动态算力分配**——PLAN
目标变更时下一 Turn 开慢思考校准；工具返回非预期时当前 Turn 内插入慢思考；确定性步骤直接执行省算力。
多层记忆体系（演进蓝图）：Working Memory（会话内）→ State Memory（PLAN/TODO，随任务生灭）→ Episodic Memory（`memory/日期.md`
日志 + `MEMORY.md` 长期事实；Compaction 前自动静默轮次落盘；可选 Dreaming 后台对短期信号评分晋升）→ Hybrid
Retrieval（memory_search = 向量语义 + BM25 精确合并排序，本地 Markdown + SQLite 向量索引）。

---

## 6. approval + im：高危拦截与飞书 ChatOps

### 6.1 ApprovalManager

```
ApprovalManager { rwLock, pendingTasks: Map<taskId, BlockingQueue<ApprovalResult>(cap=1)> }
waitForApproval(taskId, toolName, args, reporter) -> (allowed, reason):
    ch = new channel; pendingTasks[taskId] = ch
    reporter 发审批卡片（含 taskId/工具/参数/理由）
    block on ch.take()                 // 挂起当前 goroutine ——大脑停在决策点
resolveApproval(taskId, allowed, reason):
    pendingTasks.remove(taskId).put(ApprovalResult)   // 另一协程唤醒
```

- taskId 直接用模型生成的 ToolCallID，天然唯一。
- 队列容量 1 防无接收者死锁；应加 `ctx timeout` 防永久挂起。

### 6.2 危险命令策略（IsDangerousCommand）

```
read_file/list/grep → false（只读白名单 YOLO 放行）
write_file/edit_file → 生产环境 true（改文件=高危）；本地 false
bash → 命中危险正则黑名单则 true：
  rm\s+-r  |  sudo\s+  |  drop\s+  |  >.*\.go  |  nginx\s+-s  |  systemctl\s+  |  kill\s+
```

- 通过 `registry.use(middleware)` 挂载：命中 → waitForApproval；拒绝/超时 → `(false, reason)` → Registry 转 isError
  ToolResult，**强制模型阅读拒绝理由**（被 reject 后模型应优雅收尾而非重试）。
- 演进：allow/ask/deny 三态策略外部 YAML/JSON 配置 + fsnotify 热加载；意图过滤器（仅 @机器人或明确物理操作意图才唤醒 Main
  Loop）。

### 6.3 飞书集成

- SDK：官方 oapi-sdk-go v3；事件分发器（verifyToken/encryptKey）注册"接收消息"回调（已读事件静默忽略）。
- **每条消息起独立 goroutine 跑完整 ReAct**，绝不阻塞 HTTP webhook；天生支持海量并发会话。
- main 是 Web Server：`POST /webhook/event`，默认 :48080，公网可达（本地开发用内网穿透）；challenge 验证需服务先启动。
- 审批口令：消息文本前缀 `approve <taskId>` / `reject <taskId>` → resolveApproval，不启新任务。
- **并发防串台**：禁止 Bot 持有全局单一 engine/reporter；用 `AgentEngineFactory(session) -> Engine` 每请求建引擎（每请求专属
  CostTracker 绑各自 Session 记账），Reporter 经 **Context 键值对跨界传递**给底层 Middleware。
- 已知隐患（生产必须补）：文本提取应 json.Unmarshal 而非字符串裁剪；ctx 应透传而非 Background；同 WorkDir 多 Agent 并发的
  Workspace 级互斥/任务队列。

---

## 7. observability：成本追踪与链路追踪

### 7.1 CostTracker（装饰器，零侵入）

```
CostTracker implements LLMProvider {
    next: LLMProvider; modelName; session
    generate(ctx, msgs, tools):
        t0 = now()
        resp, err = next.generate(...)
        latency = since(t0)
        if err: 只记耗时不计费; return err
        if resp.usage != null:
            cost = (prompt*inPrice + completion*outPrice) / 1M      // 计费表（外置配置）
            log "[Tracker] 耗时|输入tk|输出tk|花费"
            session.recordUsage(prompt, completion, cost)
        return resp
}
```

- 装 Provider 层而非 Loop 内 → Subagent 的调用也自动被监控；Run 结束按 Session 打印财务报表。
- 实测规律：输入 Token 逐轮累积近似 O(n²) 增长——Compaction 必要性的量化证据。
- 演进：Registry Middleware 补工具本地执行耗时；接 OpenTelemetry/Prometheus。

### 7.2 Tracing（树状 Span，百行内零依赖）

```
Span { name, startTime, endTime, durationMs, attributes: Map, children: List<Span>, mutex }
startSpan(ctx, name) -> (newCtx, span)     // ctx 私有 key 存当前 Span；父在则自动 append 到 children
span.endSpan()                             // 计 duration
span.addAttribute(k, v)                    // 内部加锁，并发安全
exportTraceToFile(root, workDir, sessionId) -> {workDir}/.claw/traces/trace_{id}_{ts}.json
```

五个埋点：

1. Run 入口 Root Span（attrs: SessionID/WorkDir/Prompt），defer 保证失败也导出
2. 每 Turn 一个 Span（attrs: `context_message_count` —— 排查上下文膨胀/幻觉的关键指标）
3. LLM.Thinking / 4. LLM.Action 叶 Span
5. Tool.Execute 叶 Span（attrs: tool_name/arguments/output_preview(截100)/error/intercepted/reject_reason）；并行工具挂
   turnCtx，多 Span 平行挂载验证 Fork-Join。
   用途：并发加速验证、模型自验逻辑审计、性能瓶颈定位（甘特读图：LLM 网络 vs 本地执行）、幻觉审查。
   演进：Exporter 抽象（文件/OTLP）、Jaeger 看板、跨 Agent trace_id 传播拼 DAG。

---

## 8. eval：Benchmark 自动化跑分（SWE-bench 微缩版）

```
TestCase { id, name, setupScript(bash 建靶机), taskPrompt, validateScript(bash, exit0=通过), maxTurns(需实际生效) }
TestResult { testCaseId, passed, totalCost, durationMs, errorMsg }
BenchmarkRunner.runSuite(cases) / runSingleTest(tc):
    1. 物理隔离沙箱 workspace/{id}_{ts}
    2. 执行 setupScript（失败=用例无效）
    3. 组装：Provider + 新 Session + CostTracker + 四工具 Registry + Engine
    4. session.append(taskPrompt); engine.run(ctx, session, null)     // 裁判视角屏蔽刷屏
    5. 执行 validateScript → 非0 即 Failed（"Agent 吹得再天花乱坠，跑不过预写脚本就是 0 分"）
报表: 总数/成功数/成功率/总成本/每用例耗时花费
```

- 范式=Fail-to-Pass（修前失败的测试修后转通过）+ 无回归。
- 用例样例：`test_001_edit`（edit_file 把 config.json v1.0.0→v2.0.0，validate=`grep '"version": "v2.0.0"'`）；
  `test_002_code_gen`（读 math.go 写测试，validate=`go test ./...`）。
- 用途：改 Compactor 阈值/Fuzzy Edit 算法后跑分对比基线，成功率跌了就回滚——数据驱动代替玄学。
- 演进指标：重试次数/工具调用错误数（区分"一发入魂"vs"5 次才成"
  ）、轨迹评估（Trajectory-based）、子目标完成率加权、LLM/Agent-as-Judge、动态评测集防数据污染、CI/CD 集成自动回归。

---

## 9. 入口装配（CLI / AgentOps）

### 9.1 CLI（cmd/claw）

- flags：`-prompt`(必填)、`-dir`(默认 cwd)、`-session`(支持复用→断点续传)；环境变量 `ZHIPU_API_KEY`。
- 模式：**YOLO（不挂审批 Middleware）+ PlanMode + EnableThinking**；彩色 TerminalReporter；结束打印总耗时/累计花费/Token；
  `go build` 单二进制。
- 端到端验收场景：未知项目中自主 `ls→find *.go→read` 探索，检出无锁 count++ 竞态，`go run -race` 复现，生成 mutex/atomic/CAS
  多方案对比验证并性能测试，全程 PLAN/TODO 打勾，edit 失败触发救援指南自愈，产出 README。

### 9.2 AgentOps 服务端（cmd/agentops）

- 服务器守护进程 + 飞书 Webhook；生产模式：读类 YOLO、写类与高危 bash 全部走审批。
- 工作区预置 AGENTS.md（运维红线）+ skills/ops_troubleshoot/SKILL.md（Nginx 502 排查 SOP：看 error.log 尾部→定位 nginx.conf
  错指令→edit_file 精准修→bash nginx -s reload 触发审批）。
- 验收剧本：读 2000 行大日志验证 Compactor 不 OOM；edit_file 与 nginx reload 两次弹卡片（一次 approve 一次 reject）；reject
  后模型确认被拒即优雅退出 ReAct 并汇报；结束导出 Trace + 花费回群。

---

## 10. 设计取舍与风险登记表（评审要点）

| #  | 决策                   | 换取               | 遗留风险 → 对策                         |
|----|----------------------|------------------|-----------------------------------|
| 1  | 四原语工具，无 MCP/专用工具     | 低 Context 占用、低维护 | 特定场景效率低 → 按需 MCP Lazy Client      |
| 2  | 不设 max_turns         | 长任务可行            | Token 失控 → Compactor+Reminders 兜底 |
| 3  | 独立性假设并行工具            | 数量级提速            | 同文件竞争 → 只读并发/涉写串行+路径锁             |
| 4  | 硬截断 8000B            | 防 OOM 简单可靠       | 中段信息丢失 → Offloading 首尾预览          |
| 5  | 视图压缩全量存储             | 审计/恢复能力          | 无                                 | 
| 6  | 字符串特征匹配错误            | 演示直观             | Flaky → 领域错误码                     |
| 7  | 指纹精确哈希               | 实现简单             | 微变体绕过 → 参数归一化                     |
| 8  | 硬编码黑名单+全局单例审批器       | 快速落地             | 不可运维 → 策略引擎 allow/ask/deny+热加载+DI |
| 9  | Eager Loading Skills | 简单               | Token 爆炸 → 元数据+read_skill 懒加载     |
| 10 | 阻塞式 API              | 简单               | 体验差 → 流式 provider                 |
| 11 | YOLO 本地信任            | 生产力              | 误操作 → Git 兜底；生产强制审批+沙箱            |

接口一致性备忘（原型文中不一致处，实现时必须统一）：`NewAgentEngine` 布尔参数顺序/语义（planMode vs
enableThinking，建议改选项模式）、成本货币字段单位、`TestCase.MaxTurns` 需真实生效、Session 创建 API 统一为 `getOrCreate`。

---

## 11. 实现优先级建议（里程碑）

| 里程碑    | 内容                                                              | 对应功能          |
|--------|-----------------------------------------------------------------|---------------|
| M1 能跑  | schema + Main Loop + Mock Provider + Registry/read_file         | F-01/05       |
| M2 有手  | OpenAI/Claude Provider + 四工具（含 Fuzzy Edit）+ bash 底线             | F-03/06/07    |
| M3 快与稳 | Thinking 双阶段 + Fork-Join 并行 + Reporter/Terminal                 | F-02/04/08    |
| M4 不失忆 | PromptComposer(AGENTS/Skills) + Session + Compactor + Plan Mode | F-10/11/12/13 |
| M5 有监督 | Recovery + Reminders + Subagent                                 | F-14/15/09    |
| M6 上生产 | Middleware + 飞书审批 + AgentOps 服务                                 | F-16/17/18    |
| M7 可度量 | CostTracker + Tracing + Benchmark + CLI 总装                      | F-19/20/21/22 |

---

## 八、飞书接入实现状态（2026-12-18，已落地并通过验证）

> §6.3 与 §12.2 原文按 TypeScript/Go 描述（`oapi-sdk-go` + goroutine），**与 Java 实现无关**，
> 以下为实际落点，旧段落保留作背景但不再反映代码事实。

### 8.1 落位（两段式，对齐 CR-11）

| 模块 | 位置 | 职责 | 依赖 |
|---|---|---|---|
| 契约层 | `d-interface/harness-im` | `ImChannel`/`ImChannelProvider`/`ImHost`/`ImInbound`/`ImCard`/`ImConfig`/`ImDefaults`/`ImChannelLoader` | **纯 JDK**（门禁强制） |
| 实现层 | `d-impl/harness-im-feishu` | `FeishuChannel`/`FeishuCards`/`StreamReply`/`FeishuProvider` | `com.larksuite.oapi:oapi-sdk:2.9.0`（唯一允许 import `com.lark.*` 的模块） |
| 装配层 | `harness-cli/dev.harnessj.cli.im` | `ImMount`(开关与降级)/`ImBridge`(路由与卡片)/`ImReporter`(事件订阅)/`ImBindings`(会话映射)/`ImSettings`(配置装载)/`ImView`(只读视图)/`Runner`(宿主能力) | 只依赖契约层 |

### 8.2 可禁用性的物理落法（四条独立开关，任一成立即完全不影响主流程）

1. **构建期**：`harness-im-feishu` 不在 `d-impl` 默认 `<modules>`，需 `-Pfeishu` 才构建 → 默认 `mvn package` 不下载 21MB SDK；
2. **打包期**：SDK **不进** `harness-cli` fat jar（实测主 jar 18M、外挂 jar 27M 分离）；
3. **启动期**：`bin/harness-j.sh` 的 `harness_launch` 仅在飞书实现 jar 存在时改用 `-cp 主jar:实现jar`，否则保持原 `-jar` 形态（`serve_pid()`/`harness-j-stop.sh` 三种形态均已适配并实测）；
4. **运行期**：配置缺失 / `enabled:false` / `HARNESS_FEISHU=off` 任一成立 → `ImSettings` 直接返回 disabled（`off` 时**连凭据文件都不读**），契约类不加载、不订阅事件、不建表。实测禁用态飞书日志 **0 行**、`/api/*` 全 200。

### 8.3 与 Web 共享 session 的机制

- `chat_id → session_id` 落 `.harness/im-bindings.properties`（IM 层私有，**不进** `SessionStore` 契约；跨重启复用同一会话，否则历史加载失效）；
- 会话 id 前缀 `fs-`，而 `isUserSession` 只排除 `sub-` → **IM 会话自动出现在 Web 列表**，两端同一条会话实时互见；
- 发指令必须经 `Runner.run` → `ServeCommand.startRun`（返回 boolean 区分「新起 run」/「已注入」），**busy 单 run 约束只有一处实现**；
- `resolve(..., callerSessionId)` 与提问归属校验照守：caller 解析不出来即拒绝，杜绝飞书成为绕过隔离的后门。

### 8.4 事件接入模式

`transport=websocket`（SDK `LarkChannel` 长连接）：本机无公网/无 HTTPS 域名，免内网穿透，**直接消解 §6.3 的穿透前置条件**。
飞书域名已加入 `bin/jvm-opts.sh` 的 `http.nonProxyHosts`（实测 macOS JDK 会把 `open.feishu.cn` 塞给系统代理 127.0.0.1:7897，代理一退即永久断连且无报错）。

### 8.5 已支持能力

入站：自由文本（新任务/运行中注入）、`/help` `/status` `/sessions`（别名 `/ls` `/list`） `/history [n]` `/switch` `/new` `/console`（别名 `/web` `/im`） `/stop` `/thinking` `/dir` `/pending` `/approve` `/reject` `/answer` `/rename` `/compact`。
出站：审批卡片（once/always/reject + 倒计时）、提问卡片（多题逐题 `answerNext`）、运行异常、**一轮结束时的一条结论**（正文 + 耗时/花费汇总；stopReason 含 error/abort/overflow 时打 ⚠️）；审批另有 45s `snapshot` 兜底轮询（事件只推一次，错过即挂到超时）。

**过程静默、结论必达**（2026-12-20，两项默认值都改成不推）：
- `push_stream=false`：生成过程不流式 patch，连 `stream_initial_text`「🤔 已收到，正在处理…」占位卡片也不发；增量文本仍攒在 `ImReporter.buffers`，`RunDone` 时作为**一条**完整消息发出（超长由 `FeishuChannel` 按行分片，不截断）。代价是发消息到出结论之间聊天窗口无动静，长任务可能静默数分钟——判断卡住请看日志或 Web 控制台。设 true 恢复旧的逐段改写（`stream_throttle_*` 那组参数届时才生效）。
- `push_tool_error=false`：单次工具调用失败不单独插 danger 卡片。探索型任务里模型多半自己就重试掉了，逐条推会把真正要动手的审批/提问顶出屏幕，违背 §2.4「人类视图缩略、模型视图全量」。失败细节仍进 Web 端、trace 与模型上下文；运行级异常另有独立卡片。

落点都在 `ImReporter`（EventBus 订阅者，与 `TerminalReporter` 平级，引擎不感知）。结论送达有保障：`AgentEngine` 对 `RunDone` 做了兜底补发（正常尾部发一次，收尾链路再抛时补发一次），不存在"整轮静默"。

### 8.5.0.1 会话显示名的唯一事实源 = 引擎 `session.title`

两条改名入口原本不对称：`/api/rename`（PC 端）**只写** `store.setTitle`；`ImBridge.rename`（飞书端）**双写**别名表 `ImBindings.name.*` + 引擎标题。而管理台四处渲染一度都写成「别名优先」，于是只要某条会话在飞书里改过一次名，那条旧别名就会永久遮蔽 PC 端后续改名——症状是"页面改了名、飞书不动"，反方向因双写看着正常，像单向同步。

现在统一走 `ImView.displayTitle(session, alias, fallback)`：**有效 title → IM 别名 → 会话 id**。title 可以当事实源，因为引擎自动命名（`AgentEngine.autoTitleFromFirstMessage`）只在标题仍是 `StoreDefaults.DEF_SESSION_TITLE` 时触发，不会覆盖用户改名；别名则退为兜底（会话已删/标题为空时仍显示得出人起的名字，不会退化成一串裸 id）。回归用例见 `ImConsoleTest.titleWinsOverImAlias` 与 `renameFromWebReflectsInConsoleLabel`。

### 8.5.1 会话入口三件套（对齐 aily 体验，2026-12-19）

飞书自建机器人只有「自定义菜单」这一个按钮位置，且事件体里**只有 open_id 没有 chat_id**，
所以"新建 / 列表 / 管理"必须三处分工，缺一不可：

| 入口 | 落点 | 能做到 | 做不到 |
|---|---|---|---|
| 机器人自定义菜单 | `FeishuMenuHook`（反射注入通道 dispatcher）→ `ImBridge.onMenuEvent` | 按 `event_key` 分派四个动作：新建会话 / 列卡片 / 回管理台链接 / 帮助 | 菜单本身**只会推事件**——"新建会话"是我们收到 `menu_v6` 后自己建 session 再回执做出来的，飞书不提供任何原生入口 |
| 会话列表卡片 | `ImBridge.writeSessions` + `card.action.trigger` 回调 | 一行一切换、新建、跳管理台 | 搜索/重命名/删除（卡片只有按钮） |
| **网页应用（侧边栏）** | `im.html` + `cli.im.ImConsole`（`GET/POST /api/im`） | 搜索、重命名、切换、看"谁占着哪条会话"、手工绑定、直达对话 | 起 run（唯一入口仍是 `/api/run` 的 busy 表） |

链接形态：`https://applink.feishu.cn/client/web_url/open?mode=<web_app_mode>&url=<转义后的 …/im.html?chat=oc_…>`
——裸 http 只会开独立浏览器窗口；`mode` 写错飞书**不报错**、静默退回普通窗口，故在 `ImConfig` 归一。
菜单事件标识与 `web_app_mode` 都直接显示在该页左栏（配错的表现是"点了没反应"，只能靠抄）。

### 8.6 已知边界

- 群聊需先 `+` 机器人才可对话；`dm_allowlist` 默认空＝任何单聊可用（自用建议配 `dm_mode: allowlist`）。
- 历史「展开全文」目前走 `/history [n]` 取更多轮，未做 `/api/raw` 的按 seq 回源分页；工具输出原文与思考过程不进 IM（§2.4 人类视图缩略）。
- 卡片按钮依赖 `card.action.trigger` 经长连接推送，SDK 有 `CardActionHandler` 但**该路径需真机点击验证**。
- 配置模板 `config/feishu_config.example.json`（标准 JSON）；同时兼容 `APP ID: xxx` 手写文本（只认 app_id/app_secret，要开关请用 JSON）。
- 自定义菜单：只在**单聊**渲染（群里不出现，群要靠 @ + 命令）；事件体没有 `chat_id`，投递目标靠
  `ImBindings` 学到的 open→chat 映射，**从没私聊过的人点菜单会被静默丢弃**（只记 info 日志）——
  管理台页因此保留「手工绑定」入口。菜单发布后约 5 分钟生效，`menu_v6` 需反射注入 dispatcher
  （SDK 的 `ChannelEventDispatcherFactory` 不注册它，见 `FeishuMenuHook`）。
- `im.html` 不挂 SSE，靠 8s 轮询（与主控制台同拍）；**不提供删除会话**——删除只在主控制台，
  那里有"运行中拒绝删"的 busy 闸，同一件事不做两个入口。
- AppLink 的 `mode` 实际表现（侧边栏宽度、旧客户端行为）**未真机确认**；不支持时飞书静默按
  普通窗口打开，可把 `web_app_mode` 改成 `window`，或置空发裸链接。

### 8.7 装配层新增：`ImConsole`（网页应用后端面）

`/api/im` 的渲染与动作全部落在 `harness-cli/dev.harnessj/cli/im/ImConsole.java`，
`ServeCommand` 里只留**三行**路由 + 一个判空。这么放是为 8.2 的第四条开关服务的：
若把上百行飞书专用 JSON 写进 `ServeCommand`，"删掉挂载点即彻底摘除"就做不到——
摘不干净会留下悬空引用，而那条约束的验收方式是**逐字节比对禁用态行为**。

未启用飞书时该页面**照样可用**（搜索/重命名是引擎能力，与长连接无关），因为取数只依赖
`SessionStore` + `ImBindings`（后者未接入时是空表）；涉及通道的动作才由 `ImMount` 返回
明确文案（`IM 通道未接入`）。这不是偷懒，而是用户最需要它的时刻恰恰是"还没接通、正在照着
页面抄事件标识"的时候。测试因此显式喂 `ImConfig.disabled()` 而非走 `ImSettings.load()`
——真实配置在 `self/feishu/` 下，测试读它等于读开发机凭据（见《20261219_飞书会话管理台-实施记录》§2.5）。
