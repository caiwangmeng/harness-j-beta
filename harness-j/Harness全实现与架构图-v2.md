# harness-j 全实现功能与架构图 v2

> 2026-11-27。14 个 Maven 模块 / 81 个 Java 文件 / 约 6900 行，Java 21 虚拟线程，零框架。
> 本文 = 全部已实现功能清单 + 三张图（agent 流程图 / 会话请求流转图 / 模块调用图）+ 验证结论。
> 上承：`Harness概要设计-v2.md`、`Harness详细设计-v2.md`、`Harness实现纪要-v1.md`。

## 0. 验证结论（全部实测）

| 项                                                                                                                | 结果            |
|------------------------------------------------------------------------------------------------------------------|---------------|
| `mvn clean package` 14 模块                                                                                        | BUILD SUCCESS |
| `mvn test`（16 个 @Test：schema 编解码/llm 平铺与分类/permission 规则与拆链/store 投影/engine 冒烟）                                  | 全绿            |
| 集成校验 19 项（SQLite resume、中断合成、prune 渲染、错误分类、压缩双轨、arity 记忆、doom 拦截、question、snapshot revert、Benchmark 2/2、MCP 净化…） | ALL PASS      |
| CLI：`run`/`--plan`/`--thinking`/`serve`(REST+SSE 7 事件)/`bench`(2/2)/`sessions`/`revert`                          | 通过            |
| 跨进程 resume：两次独立 JVM 同 `-s`，进程2 首轮 ctx=6（历史重载），DB 8 行                                                             | 通过            |
| 产物：`harness.db`(六表)、`traces/*.json`(Span 树)、`snapshot/`(影子仓库)、`tool-output/`(截断落盘)                               | 存在            |

## 1. 功能全清单（按层）

### schema（通用语言）

Message/Part sealed(Text·Reasoning·ToolCallPart·CompactionTask·StepFinish) · ToolState 四态含 `compactedAt` prune 标记 ·
LlmEvent 流事件协议 · ModelLimit(maxOutput=min(out,32k)) · 单调 Ids · MessageJson 全类型编解码。[JC §1][OC message parts]

### ctx

取消级联(父→子)、withTimeout/deadline、链式 attributes、onCancel 回调注册、checkCancelled、Span 载体树。[JC 约束1]

### event

EventBus(类型订阅+通配+异常隔离) · 14 类事件(RunStarted/TurnStarted/TextDelta/ToolCall*
/PermissionAsked/Resolved/QuestionAsked/TodosUpdated/Reminder/Retry/Error/RunDone)。[F-04 终态]

### llm（模型接入）

LlmClient 流式接口(Request.toolless=小黑屋) · **OpenAICompatClient**(SSE、tool 参数分片拼完整才 Ready、content
空串显式序列化、include_usage、retry-after) · **AnthropicClient**(system 顶层、tool_use/tool_result 块、thinking
事件、跨模型回放降级) · ErrorClassifier(10 条溢出正则，ContextOverflow 永不重试) · RetryPolicy(有头依头/无头 500ms×2ⁿ 封顶
30s) · RetryingLlmClient · HistoryFlattener(空占位丢弃/中断合成/prune 渲染/孤儿剔除) · MockLlmClient。[F-03/25/26/28]

### store（持久化优先地基）

SessionStore 接口 18 方法 · **SqliteSessionStore**(WAL、session/message/event/task/grant/todo 六表、appendMessage 同事务写
event 行) · InMemorySessionStore · Projection(filterCompacted：[marker,summary,tail,continue] 重排 + 孤儿左弹) · Task
队列(Compaction/Subtask 持久化任务)。[F-23/11]

### permission

Rule(findLast 遮蔽+wildcard，`git *` 匹配裸 git) · **ShellParser**(引号感知拆 `|`/`&&`/`;`/换行) · **ArityTable**(git
checkout→2 → always 记 `git checkout *`) · decideCommand 逐段求值 · DefaultPermissionEngine(grants 载入/持久化 hook/deny
即隐藏) · **ApprovalManager**(once/always/reject，**reject 级联**，**always 后自动放行同 session 覆盖中的 pending**，超时/取消
DENY，ctx 联动) · QuestionManager(同底座挂起-唤醒)。[F-16/17/29/32]

### tool

ToolRegistry(重名告警/按名排序/未知工具与坏 JSON→isError 兜底/异常 recover) · Middleware 链 · **Truncate**(2000 行/50KB
head 截断，完整落盘+双版指引，7 天目录) · read_file(行号 N:/三重截断/目录列举/二进制嗅探/did-you-mean/read 快照登记) ·
write_file(原子写 rename) · edit_file(**4 级阶梯** 精确→换行归一→Trim→去缩进窗口，多处命中安全底线，**CAS 防陈旧
ERR_STALE_CONTENT**) · bash(120s 超时不报 error/合并输出/**尾保留+落盘**/stdin=/dev/null/**ProcessHandle 进程树杀**) ·
todowrite(全量替换落库) · question(挂起) · read_skill(懒加载+prune 保护) · task(子代理派生) · **MCP Lite**(stdio
JSON-RPC，`server_tool` 命名净化，输出过截断)。[F-05~09/27/28/31/32/35]

### context

PromptComposer(内核+**AGENTS.md 多级 first-win**+Skills 元数据两段式+Plan Mode 三步协议) · Compactor(
机械视图压缩：远期掩码/保护区掐头去尾/system 不可犯/永不删 ToolCall) · Overflow(usable=context-reserved, reserved=min(
20k,maxOut)) · **SummaryCompactor**(LLM 摘要轨：tail 预算 clamp(2k..8k,usable/4)、previous-summary
增量、marker+summary+continue 落库、压不下上抛) + **prune**(40k 保护/20k 起剪/跳最近 2 turn/只打标记) · Recovery(
错误码救援表) · ReminderInjector(归一化指纹+3 连败注入)。[F-10~15/24]

### snapshot

**ShadowGit**(影子 GIT_DIR 不污染用户 repo、alternates 复用对象库、track= add+write-tree+commit-tree 父链、revert=diff
目标后逐文件恢复/删除、失败静默不阻塞主流程)。[F-30]

### agent / observability / eval

Agent(primary/subagent 预设) + **AgentRunner 接口破环** · **CostTracker**(装饰器，step→session 记账、pricing
子串匹配、cache/reasoning 分列) + Tracer(Span 树→JSON) · **BenchmarkRunner**(setup 靶机→agent→validate
exit0，Fail-to-Pass，内置 2 用例离线脚本)。[F-09/19/20/21/33]

### engine（核心）

持久化优先每轮重载 · 三重退出 · 任务队列优先(compaction/subtask) · 溢出三触发(轮前预检/流内 Finish/doom 外) · Thinking
小黑屋 · ToolInput 分片缓冲 · **Fork-Join**(只读并发/含写串行/预分配保序) · **doom_loop 前置审批**(指纹计数≥3 卡执行) ·
reject/question-deny→blocked 断循环(可配) · StepFinish part(usage+快照 hash) · 权限继承 derive(父 deny 透传+防递归
task/todowrite/写类 deny) · 中断清理(250ms 等待+合成回填由 flattener 兜底) · 退出后 prune。[F-01/02/08/15/17]

### cli（入口）

`run`(-p/-d/-s/--thinking/--plan/--turns/--no-yolo/--provider openai|anthropic|mock/--model/--mem/--no-snapshot) ·
provider=auto(检测 *_API_KEY，智谱 base-url 内置) · headless+**REPL**(引擎跑虚拟线程、主线程泵 stdin
/approve|/reject|/answer，审批永不死锁) · `serve`(JDK HttpServer：POST /run、GET /sessions、**GET /event SSE 订阅过滤**、POST
/approve once/always/reject)
· **响应式交互**：REPL 多轮持久会话；**运行中直接输入即注入会话，引擎下一轮重载投影自然转向**(steering)；`/stop`/Ctrl+C 取消当前
run(Signal→Ctx.cancel，Provider SSE 循环同步退出，状态安全落库，续跑由 HistoryFlattener 合成 interrupted)；EOF
等在途任务收尾不丢消息。实测：管道连发两条消息 turn2 ctx=5 即被模型看到 · `bench`(脚本 mock 离线 2/2 或真模型) · `revert`(
**撤销最后一轮：按 StepFinish hash 逐文件回滚**) · `sessions` · trace JSON 自动导出 · TerminalReporter
着色。[F-18/22/34 基座/36]

### harness-h5（Web 控制台，独立目录 `/Users/apple/soft/ai/harness-j-beta/harness-front/harness-h5`）

opencode 风格深色 UI，零构建零依赖 vanilla JS：`index.html` + `style.css` + `js/`（18 个 ES Module）。
入口 `js/main.js` 以 `<script type="module">` 加载，**无需 bundler/npm/dev-server**——后端 `handleStatic`
本就按 webDir 取任意路径、`.js→text/javascript` 且 `no-cache`，`import` 直接生效。
模块划分即功能地图（state/stats/ctx/md/scroll/turn/tool/card/sse/pager/history/cull/workdir/session/revert/mic/input/main），
循环依赖刻意允许：跨模块引用都在函数调用期，无模块在顶层求值时读别的模块活值。
自检脚手架 `harness-front/tools/h5-check.js`（Node ESM 链接 + Proxy 全局抓漏 import）与
`h5-equiv.js`（新旧实现纯函数对照），可在改动后重跑。

- **持续会话**：侧栏多会话切换，`/api/history` 首屏回放，`/api/sessions` 新建
- **响应式流**：`/api/event` SSE → TextDelta 打字机(rAF 节流)、ThinkingDelta 慢思考块、ToolCall 卡片(run/ok/err
  状态+展开输出)、代码块高亮+复制、标题/粗体轻量 markdown
- **人机协同**：PermissionAsked 审批卡片(一次/始终/拒绝→POST /approve)、QuestionAsked 选项卡片(点选或自答)
- **运行中注入**：busy 会话再发消息返回 injected → 引擎下一轮转向；■ 停止按钮调 /api/stop
- 后端 `serve` 升级为静态托管 + busy 跟踪 + 兜底续跑(hasUnanswered)

## 2. Agent 流程图（Main Loop，harness-engine/AgentEngine）

```
                        run(ctx, session, input)
                                 │ append user message
                                 ▼
                    ┌──────────────────────────◄──────────────────────┐
                    │  ①store.loadWorkingMemory()   ←持久化优先(重载) │
                    │     Projection: [压缩标记,摘要,tail]重排+剔孤儿  │
                    │  ②取 lastUser/lastAssistant(按 id)              │
                    │  ③有排队任务? ──yes──► compaction→LLM摘要轨     │
                    │      │no              subtask→子会话 ──► ①     │
                    │  ④三重退出? ──yes──►  END(natural)             │
                    │   finish=stop ∧ 无未回填 ∧ assistant新于user    │
                    │  ⑤溢出预检? ──yes──► enqueue 压缩任务 ──► ①    │
                    │  ⑥步数到限? → 强制 tools=∅ (软着陆文本收尾)    │
                    │  ⑦建空 assistant 行 + snapshot.track() + Span   │
                    ├─────────────────────────────────────────────────┤
                    │  Phase1 Thinking(可选): tools=∅ 小黑屋          │
                    │     LLM 流式 → 仅文本/推理 parts 落库           │
                    │  Phase2 Action:                                 │
                    │     llm.stream(→Retrying→Provider)              │
                    │       text/reasoning delta → 缓冲+发事件        │
                    │       ToolCallReady → part(Running)+收集        │
                    │       Finish.usage → 溢出判定(takeUntil 语义)   │
                    │     Fork-Join 执行:                             │
                    │       每 call: doom计数≥3 → doom_loop 审批 ─┐   │
                    │         permission.decide/decideCommand     │   │
                    │         ├ DENY → isError 回喂               │   │
                    │         └ ASK  → ApprovalManager 挂起 ◄─────┘   │
                    │                (reject→级联+断循环)             │
                    │         ALLOW → registry 流水:                 │
                    │           解码→middleware→tool.execute         │
                    │           →Truncate(落盘)→Recovery(救援指南)    │
                    │     observations 按序回填(成对连续硬约束)       │
                    │     assistant.withParts+withFinish(usage)       │
                    │     +StepFinish(usage, snapshotHash)            │
                    │     Reminders: 成功复位; 3连败→注入警告消息     │
                    └───────┬──────────────────────┬──────────────────┘
                       有工具调用                  无工具调用/被拦
                            │                      │
                            └──► ①───────────► END(blocked/natural)
                                                 │
                              退出后: prune(机械轨) · RunDone 事件 · trace 导出
```

## 3. 会话请求流转图（一次 run 的跨模块时序）

```
用户CLI/HTTP            engine                 store(SQLite)          llm链                 tool链            permission        event总线/订阅者
   │ AgentEngine.run(prompt)
   ├──────────────────────►│
   │                       │ appendMessage(user) ──► event行+message行 同事务
   │                       │ loop{
   │                       │  workingMemory() ────► 投影查询(重排/剔孤儿)
   │                       │  createAssistant() ──► 空行落库(崩溃可续)
   │                       │  stream(ctx,[system+history],tools)
   │                       ├────────────────────────────────►│ CostTracker
   │                       │                                 ├─► Retrying ─► OpenAI/Anthropic/Mock
   │                       │                                 │    SSE→LLMEvent 流: TextDelta/ToolCallReady/Finish
   │                       │  ◄── 事件回调逐条 ──────────────┘
   │                       │    TextDelta ────────────────────────────────────────────────────► publish ► TerminalReporter/SSE/飞书
   │                       │    ToolCallReady → executeToolCalls(Fork-Join)
   │                       │       decide/decideCommand(拆链+arity) ──────────────────────────► PermissionEngine
   │                       │       ASK? → approvals.request(park虚拟线程) ────────────────────► PermissionAsked ► UI
   │                       │                ◄──────────────── resolve(once/always/reject) ─────┘ (reject级联)
   │                       │       registry.execute: decode→mw→tool→Truncate→Recovery
   │                       │            ├ bash: ProcessBuilder(bash -c) 尾保留/进程树杀
   │                       │            ├ read/write/edit: FileStates CAS + tool-output 落盘
   │                       │            └ task: AgentRunner►engine(子session隔离/权限deny继承)
   │                       │  appendMessage(observation×n 按序) ──► 落库
   │                       │  replaceAssistant(parts+usage+StepFinish{snapshotHash})
   │                       │  reminder 判定 ──注入──► appendMessage(synthetic user)
   │                       │ }
   │                       │ prune(标记) · RunDone ──────────────────────────────────────────► publish ► 花费打印/SSE
   │◄── RunResult(turns,cost,trace)
```

子智能体支路：
`task 工具 → AgentRunner.runSubagent → 新 sid(子会话) → 只读 Registry + derivePermission(父deny+防递归deny) → 递归 loop → 末条 text 包 <task_result> 回灌父 observation`。

## 4. 模块间调用图（14 模块 DAG，分层即模块零循环）

```
                          ┌─────────────┐      ┌────────────┐
  入口交互层 ────────────►│ harness-cli │─────►│harness-eval│(bench 复用装配)
                          └──────┬──────┘      └─────┬──────┘
                                 │ 组合根(六步DI)     │
                                 ▼                   ▼
                          ┌───────────────────────────────────┐
  核心引擎层 ────────────►│ harness-engine  (实现 AgentRunner) │
                          └──┬────┬────┬────┬────┬────┬────┬───┘
              ┌──────────────┘    │    │    │    │    │    └────────────┐
              ▼                   ▼    ▼    ▼    ▼    ▼                 ▼
        ┌───────────┐   ┌──────────────┬──────────┬──────────┐   ┌──────────────┐
 模型层 │harness-llm│   │harness-obs.  │harness-  │harness-  │   │harness-      │
        │(provider,│   │(CostTracker, │ store    │permission│   │harness-snapshot
  │     │ 装饰链)  │   │ Tracer)      │(SQLite/  │(规则/审批│   │(ShadowGit)   │
  │     └────┬─────┘   └──────┬───────┘ │投影)    │/arity)   │   └──────┬───────┘
  │          │                │         └────┬───┘└────┬─────┘          │
  │  ┌───────▼─────────────────────────────────────────────────────────▼──────┐
  │  │                          harness-tool (Registry/内置8工具/MCP Lite)    │◄┘(task 依赖 agent.AgentRunner)
  │  └───────┬───────────────────────────────────────────────┬────────────────┘
  │          ▼                                               ▼
  │   ┌──────────────┐  harness-context              ┌──────────────┐
  │   │ PromptCompactor/Compactor/                 │harness-agent │
  │   │ SummaryPrune/Recovery/ReminderInjector      │ Agent+Runner │
  │   └──────┬───────┘                              └──────┬───────┘
  │          │                                             │
  └──────────┼─────────────────────────────────────────────┘
             ▼
      ┌─────────────────────┐   ┌────────────────┐   ┌────────────────┐
基础  │ harness-event       │   │ harness-ctx    │   │ harness-schema │
层    │ (EventBus/Events)   │◄──│ (Ctx/Span)     │◄──│ (通用语言,     │
      └─────────────────────┘   └────────────────┘   │  零依赖之根)   │
                                                     └────────────────┘
   依赖方向全部向下；llm/tool 通过"函数网关接口"(AskGateway/QuestionGateway/TodoSink/AgentRunner)
   反转依赖 → tools↔engine、tool↔permission 零环；observability 以 LlmClient 装饰器插入，
   engine 不依赖它；store 被 cli 装配注入 → 分层严格单向。
```

## 5. 与 v1 纪要"未做清单"的对账

| v1 缺口                        | 现状                                                     |
|------------------------------|--------------------------------------------------------|
| 1 真实 Provider                | ✅ OpenAICompat+Anthropic 流式实现（未接真实 key 跑通协议路径，逻辑经集成校验） |
| 2 SQLite 事件溯源                | ✅ 六表+WAL+跨进程 resume 实测                                 |
| 3 CostTracker/Tracing        | ✅ 三层汇总+trace JSON 导出实测                                 |
| 4 LLM 摘要轨+Prune              | ✅ SummaryCompactor+prune 双轨，投影重排实测                     |
| 5 doom_loop 前置审批             | ✅ 指纹计数≥3 执行前弹审批，reject 断循环实测                           |
| 6 bash 拆链+arity+always 持久化   | ✅ ShellParser+ArityTable+grant_row 表实测                 |
| 7 Snapshot/Undo              | ✅ ShadowGit+revert 子命令实测                               |
| 8 task 工具+权限继承               | ✅ 接口绑定+子会话隔离（父 deny 透传简化版）                             |
| 9 JUnit 运行                   | ✅ 16 @Test mvn test 全绿                                 |
| 10 question/todo/serve/bench | ✅ 全部实现并实测（MCP 代码就绪，未接真 server）                         |
| 11 read_skill                | ✅ 元数据注入+懒加载，prune 豁免                                   |
| 12 错误码贯通                     | ✅ read/edit/bash/快照/审批路径带 ERR_* 码+救援表                  |
| 13 流式分片                      | ✅ ToolInputDelta 引擎侧缓冲合并                               |

**仍未做（下一里程碑 M9）**：Anthropic 协议细节全量(签名 thinking 重放/媒体旁路)、GPT 系 apply_patch、LSP 写后诊断、tree-sitter
真 AST、Episodic Memory/向量检索、真沙箱、飞书 im 模块本体、hooks 扩展点、多模型目录 models.json 外置、revert 的文件清单
UI、投机执行/Best-of-N 等发散项。
