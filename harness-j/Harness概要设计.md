# 自建 Agent Harness 概要设计

> 素材来源：极客时间专栏《从0开始构建 Harness》（go-tiny-claw，对标 OpenClaw / Claude Code 底层引擎）
> 配套文档：[Harness详细设计.md](./Harness详细设计.md)

## 1. 一句话定位

**Agent 的尽头是 OS**：Harness 就是为大模型写的一个微型操作系统——大模型是 CPU（决定智力上限），Harness
是操作系统（决定智力在现实世界能发挥出几成）。核心命题：*"The Framework Layer is Collapsing into the Harness."*

不使用 LangChain/AutoGen 类"厚重框架"（DAG + 隐式状态机），而是回归最可靠的 CS 结构：**一个无限循环（Main Loop）+
一组事件驱动的拦截器（Middleware）**。

## 2. 核心设计哲学（四条反常识但极有效的原则）

| 原则        | 内容                                                                 | 解决的问题                                        |
|-----------|--------------------------------------------------------------------|----------------------------------------------|
| **极简工具**  | 只暴露 `read / write / edit / bash` 四个基础原语，不堆砌专用工具和 MCP Server        | 工具 Schema 膨胀 → Context Bloat → 注意力稀释、降智、成本上升 |
| **状态外部化** | 不在内存维护状态机，长程任务状态写入工作区 `PLAN.md` / `TODO.md` 纯文本                    | 隐式黑盒状态不可介入；Markdown 实现断点续传 + 零成本人机协同         |
| **阶梯防线**  | Compactor（内存）→ Recovery（单错）→ Reminders（死循环）→ Middleware（高危拦截），层层兜底 | 永远不能信任大模型的理智，物理防御优先级 > 业务完整性                 |
| **科学度量**  | Cost Tracker + Tracing + Benchmark（基于测试的硬验收）替代"凭感觉调 Prompt"        | 数据驱动证明每次改进是变聪明还是变笨                           |

辅助理念：

- **控制反转（IoC）**：任务走向完全由模型实时决策，代码只提供"物理定律"（文件读写、Shell 执行）。
- **机制决定行为**：不靠 Prompt 软约束，靠架构硬隔离（如 Thinking 阶段剥夺工具）。
- **YOLO + 防御纵深**：本地开发全权信任（靠 Git 兜底），生产环境挂 Middleware 审批；反对"安全剧场"式的正则黑名单泛滥。
- **状态透明**：全循环唯一状态 = append-only 的 Context 消息列表。

## 3. 架构分层（四大层 + 两个横切层）

```
┌────────────────────────────────────────────────────────┐
│ 入口交互层：CLI / 飞书 Webhook / 人工审批异步回调          │
├────────────────────────────────────────────────────────┤
│ 核心引擎层（心脏）：Main Loop(ReAct) / Thinking 双阶段 /   │
│   Provider 适配层（Claude & OpenAI 兼容）                │
├────────────────────────────────────────────────────────┤
│ 上下文工程层（内存管理器）：Prompt Composer(AGENTS.md+     │
│   Skills) / Session / Compactor / Recovery / Reminders / │
│   文件持久化记忆(PLAN.md/TODO.md)                        │
├────────────────────────────────────────────────────────┤
│ 工具与执行层（四肢）：Tool Registry + 极简四工具(含模糊     │
│   Edit) / 并行 Fork-Join / Middleware 链 / Subagent      │
├────────────────────────────────────────────────────────┤
│ 横切：可观测性（Cost Tracker / Tracing）                  │
│ 横切：评估体系（Benchmark 自动化跑分）                     │
└────────────────────────────────────────────────────────┘
```

OS 类比映射：上下文窗口=RAM（Compactor=GC/OOM
Killer）、工具=外设驱动（Registry=设备管理器）、Middleware=系统调用拦截、Reminders=中断、PLAN.md/TODO.md=Swap/外存、Reporter=终端设备。

## 4. 必须实现的功能清单

### 4.1 核心引擎

- [ ] **F-01 ReAct Main Loop**：无限循环"组装上下文 → LLM 推理 → 执行工具 → 回填 Observation"，模型不再请求 ToolCall
  即完成；不设硬性 max_turns，零业务分支
- [ ] **F-02 Thinking 慢思考阶段**：每 Turn 拆 Phase1（无工具纯文本规划）+ Phase2（带工具行动），全局开关 EnableThinking
- [ ] **F-03 Provider 抽象**：统一 `Generate(ctx, messages, tools)` 接口，适配 Claude 协议与 OpenAI 兼容协议（智谱双协议端点），屏蔽消息/工具
  Schema/响应结构差异；System Prompt 位置、ToolResult 表达、多态响应解析全部下沉
- [ ] **F-04 Reporter 输出抽象**：引擎只在生命周期节点广播事件（OnThinking/OnToolCall/OnToolResult/OnMessage），CLI
  与飞书输出可插拔；发给"人"的视图可缩略，发给"模型"的 Observation 保持全量

### 4.2 工具与执行

- [ ] **F-05 Tool Registry**：动态注册（Register）、Schema 暴露（GetAvailableTools）、路由分发（Execute）；错误以 `IsError=true`
  回传模型自纠错，不崩溃引擎
- [ ] **F-06 极简工具集**：`read_file`（8K 截断）、`write_file`（自动建父目录）、`bash`（30s 超时、cmd.Dir 绑定、错误原样回传、输出截断）、
  `edit_file`
- [ ] **F-07 Edit 多级模糊匹配**：L1 精确唯一匹配 → L2 换行归一化 → L3 Trim 首尾空白 → L4
  逐行去缩进滑动窗口；任何级别匹配数 >1 立即报错不盲替换（唯一性安全底线）
- [ ] **F-08 并行工具执行**：单 Turn 多 ToolCall Fork-Join（WaitGroup），预分配切片按索引写入实现无锁保序；演进方向："
  只读并发、涉写串行"批次调度 + 文件路径 RWMutex + 并发数 Semaphore
- [ ] **F-09 Subagent 子智能体**：`spawn_subagent` 注册为普通工具；子智能体全新上下文物理隔离、只读工具沙箱（read+bash）、受限
  Turn 数、关闭慢思考、结果浓缩回传主上下文

### 4.3 上下文工程

- [ ] **F-10 Prompt Composer**：三层动态组装 System Prompt——极简内核(<1K Token) + 工作区守则 AGENTS.md +
  `.claw/skills/*/SKILL.md` 技能包（YAML Frontmatter）；解析失败静默降级；演进：元数据前置 + `read_skill` 懒加载
- [ ] **F-11 Session 管理**：SessionID 物理隔离（目录哈希/ChatID/OpenID 路由），全量历史池 + Working Memory 截取（最近 N 条 +
  孤儿 ToolResult 剔除防 400）；RWMutex + 深拷贝；演进：JSONL 落盘断点续传
- [ ] **F-12 Context Compaction 阶梯降级**：水位线触发；System Prompt 永不动；远期历史 ToolResult
  全量掩码、推理文本折叠；保护区内掐头去尾（前500+后500）；**视图压缩、全量存储**；绝不删 ToolCall（保逻辑链防重复发起）
- [ ] **F-13 记忆沉淀**：Plan Mode 开关；提示词强制三步协议——环境嗅探建 PLAN.md/TODO.md → 单步执行实时打勾 → 迷失时重读
  TODO.md；断点续传、人类可直接编辑文件纠偏
- [ ] **F-14 Error Recovery 注入**：按"工具名+错误特征"匹配模板，向 ToolResult 追加祈使句"救援指南"（如 edit 失败→先
  read_file；文件不存在→先 bash ls），把报错变成排障 SOP 扳机；工业级改用领域错误码
- [ ] **F-15 System Reminders 防死循环**：滑动窗口统计相同指纹（toolName+args 哈希）连续失败，≥3 次在下一轮推理前伪装最新
  User Message 注入严厉警告（利用近因效应）；成功即复位；演进：参数归一化防微变体绕过

### 4.4 安全与协同

- [ ] **F-16 Middleware 链**：Registry 层 `Use()` 挂载；执行前依次拦截，任一拒绝即 `IsError=true` 回传拒绝理由
- [ ] **F-17 高危命令审批（Human-in-the-loop）**：bash 高危正则黑名单 + 写类工具策略；命中后 Channel 挂起当前协程 →
  飞书发审批卡片（TaskID=ToolCallID）→ `approve/reject <id>` 口令回调唤醒；三态模型 allow/ask/deny；演进：超时兜底、策略外置热加载
- [ ] **F-18 飞书 ChatOps**：Webhook 事件流接入，每消息独立 goroutine 跑 ReAct 不阻塞回调；多会话 Factory 模式 + Context
  跨界传 Reporter，防并发串台

### 4.5 可观测与度量

- [ ] **F-19 Cost Tracker**：装饰器实现 LLMProvider 接口零侵入包裹真实 Provider；透传 API Usage（prompt/completion
  tokens），按计费表算成本，按 Session 累计；输入 Token 呈 O(n²) 增长是 Compaction 的量化依据
- [ ] **F-20 Tracing**：树状 Span（Root=Run / Child=Turn / Leaf=LLM.Thinking、LLM.Action、Tool.Execute），ctx
  自动级联父子，Attributes 记录 token 数、命令参数、截断输出预览、拦截标记；导出 JSON 至 `.claw/traces/`；演进 OTLP/看板
- [ ] **F-21 Benchmark 跑分**：SWE-bench 式"基于测试评估"——TestCase（Setup 靶机 + Task 指令 + Validate bash 脚本 exit 0
  判定），沙箱物理隔离，综合成功率/耗时/成本出报表；演进：轨迹评估、重试次数指标、LLM-as-Judge、CI 集成
- [ ] **F-22 CLI 完整装配**：`-prompt/-dir/-session` 参数；Provider→CostTracker→Session→Registry(四工具)
  →Engine→Reporter→RootSpan 六步纯手工依赖注入；可编译为单二进制

## 5. 关键设计约束（贯穿所有模块）

1. `ctx.Context` 作为一切接口第一参数全链路透传（超时、取消、Span 挂载的基础）。
2. ToolCall.Arguments 用原始 JSON 延迟解析，Main Loop 对工具细节完全无知。
3. ToolResult 必须以 User 角色 + ToolCallID 回填，ToolCall↔ToolResult 成对连续是 API 硬约束。
4. 引擎各防线正交：Recovery 改"内容"，Reminders 加"消息"，Middleware 断"流程"，Compactor 缩"视图"。
5. 纯手工依赖注入、零应用框架；模块高内聚低耦合，Provider/工具/入口均可热插拔。

## 6. 已知局限与演进路线图

| 方向                     | 内容                                                                                                                                                 |
|------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------|
| 流式输出                   | Provider 阻塞式 → channel+goroutine 流式接口                                                                                                              |
| Tool Output Offloading | 超大工具输出卸载到磁盘，回给模型首尾预览+路径，按需局部重读                                                                                                                     |
| Token-aware 自适应压缩      | 字符阈值 → 基于 API Usage 真实 Token 水位线；LLM 摘要接力；Vector DB 记忆分页（search_memory）                                                                            |
| 记忆分层                   | Working Memory → State Memory(PLAN/TODO) → Episodic Memory(memory/日期.md + MEMORY.md，Compaction 前静默落盘，可选 Dreaming 晋升机制) → Hybrid Retrieval(向量+BM25) |
| 并发防御                   | 文件路径 RWMutex、只读并发/涉写串行批次调度、Workspace 任务队列、并发上限、panic recover、原子写                                                                                   |
| 权限策略引擎                 | 硬编码黑名单 → allow/ask/deny 外部配置（对标 Claude Code settings.json）+ 热加载                                                                                    |
| MCP 接入                 | Registry 内轻量 MCP Client，Lazy Loading 发现内部 MCP Server                                                                                               |
| Computer Use           | 新增 take_screenshot/click_mouse/type_text GUI 原语，Main Loop 不改                                                                                       |
| AST 编辑                 | edit_file 字符串匹配 → AST/LSP 语义化重构                                                                                                                    |
| 真沙箱                    | Docker / Firecracker / Wasm 每 Agent 用完即毁的执行环境                                                                                                      |
| 自进化                    | 闲时分析失败 Trace 与人工纠偏，自动更新 AGENTS.md/Skills 沉淀新 SOP                                                                                                   |

## 7. 验收标准（端到端场景）

1. **本地 CLI**（YOLO + Plan Mode + 慢思考）：对完全未知项目下达"找并发 Bug 并修复验证"，Agent 自主探索→写 PLAN/TODO→`-race`
   复现→多方案对比修复→输出 README。
2. **飞书 AgentOps**（审批模式）：群里 @机器人排查 Nginx 502——读 2000 行日志触发压缩不 OOM；edit_file/nginx reload
   被拦截弹卡片；approve 放行、reject 后优雅收尾；结束输出花费与 Trace 文件。
3. **Benchmark**：`test_001_edit`（模糊匹配替换）与 `test_002_code_gen`（读码写测试并 `go test` 通过）全绿；改动 Compactor
   阈值/Edit 算法后跑分回归可比对。
