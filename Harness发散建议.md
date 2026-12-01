# 自建 Java Harness 发散建议集

> 定位：v2 两份设计文档（概要/详细）已覆盖主干——双轨压缩、事件溯源、权限引擎、快照、MCP、评测。
> 本文只收**增量与发散**内容，按"越靠前越值得做"排序。
> 生成日期：2026-11-26

---

## 1. 差异化定位：先垂直打穿，再横向泛化

- **做"Java 事故响应 Harness"当旗舰场景**：JVM 是家独占红利——Agent 直接消费 jstack / GC 日志 / heap dump（MAT 有编程
  API），集成 Arthas 诊断在线应用。opencode / Claude Code 都做不了这个，而目标用户（Java 工程师）密度最高、付费意愿最强。通用
  harness 是底座，垂直 agent 是招牌。
- **批量 Harness（"Agent 版 MapReduce"）**：同一任务模板 × N 个对象（N 个仓库做同款重构、N 张表做口径核对、N
  个告警做分诊），带并发上限、成本封顶、人工门。这是 CLI 单会话形态覆盖不了的，也是内部最容易被业务方采纳的形态。

## 2. JVM 近水楼台（别的语言做不了）

- **JPMS + ServiceLoader 做插件隔离**：tool / skill / provider 编译进独立 module，子 Agent 用裁剪后的 module set 跑——"
  物理隔离"从进程级下沉到类加载级。
- **ByteBuddy 热插拔**：不重启替换工具实现、给目标工具包一层观测。是 v1 设计里"middleware 链"的高配版。
- **Graal Polyglot Skills**：技能脚本用 JS/Python 写、GraalWasm/SDK 沙箱内跑，不用 JNI。等于自带一个跨语言技能市场。
- **Native Image**：CLI 毫秒启动，塞进 CI hook / git hook / 线上机器排查场景。

## 3. 引擎发散

- **投机执行（Speculative Tool Calls）**：流式输出里模型开始"说"文件名/命令时，预热执行只读工具（read/glob），tool-call
  事件到达时若指纹一致直接消费结果。只读工具免费提速 30%+。
- **Best-of-N 树搜索**：利用已有的 snapshot + revert，同一步 fork N 路 rollout、verifier 打分选优、败者回滚。把"阶梯防线"
  升级成"可回头的搜索"。预算封顶（N=2~3）即可。
- **动态算力路由**：连续 2 次工具失败自动升级强模型，顺畅时降回小模型——v1 设计里的"演进项"，值得提为必选，省钱效果立竿见影。
- **主动休眠（Park）**：agent 卡住时不是硬撞或退出，而是产出结构化"我缺什么"，park 到磁盘，调度器跑别的任务、条件满足再唤醒。把
  ReAct 从阻塞循环变成异步工作流——事件溯源架构下水到渠成。
- **对抗性自审**：高危写操作前，两个 agent 辩论（执行方 vs 红队），裁判模型一票定 allow/ask。比单一 verifier 后置检查更早拦截。

## 4. 安全发散

- **权限引擎别全自研，评估 Cedar**（AWS 开源授权语言，有原生 Java 实现）或 Rego：策略可 review、可单测、有审计工具链，比自研规则
  DSL 省一整轮"设计-实现-踩坑"循环。
- **提示词注入防火墙**：所有外部内容（webfetch、CR 评论、MCP 返回）套 `<untrusted-data>` 角色标记 + 小模型分类器探针做前置检测。Loop
  自动化会大量消费 GitHub/Jira 内容，这块迟早要还债。
- **凭证零进上下文**：工具通过 sidecar 代签/代持（STS、KeyCenter 类内部设施），agent 只见"已授权的调用"不见密钥；egress
  统一走审计代理，每次外联留痕。这是从"个人玩具"到"生产服务"的分水岭。
- **真沙箱分级**：L1 进程 ulimit+超时；L2 一次性容器（Testcontainers）；L3 microVM 池。按 permission 等级路由到不同层——把
  `ask/deny` 扩成 `ask/sandbox/deny`。

## 5. 观测与评测发散

- **Flight Recorder 调试器**：事件日志（已设计）+ 一个 `harness replay <session> --turn 7 --mutate` 命令——回放任意一步、改输入重跑。Agent
  开发最大的痛点是"不可复现"，这个工具一个人做、全团队受益，比 TUI 更高的 ROI。
- **对齐 OTel GenAI 语义约定**（`gen_ai.*` 属性），别自造 span 格式——直接白嫖 Langfuse / Jaeger 后端与社区看板。
- **混沌评测矩阵**：把失败注入系统化——工具随机报错 / 限流 / 输出超大 / 上下文溢出 / 进程 kill 五类注入 × 各防线，验证"
  阶梯防线"真的接得住，而不是靠 test_008 单个用例。
- **评测数据飞轮**：线上失败 session 自动脱敏 → 人一键"转为 benchmark case"。benchmark 套件本身可以开源，比又一个 harness
  更有传播力（参考 SWE-bench 的生态位——"Java 运维向 bench"坑位空着）。

## 6. 产品/生态发散

- **ACP（Agent Client Protocol）服务端**优先于自研 TUI：一个实现白嫖 Zed / JetBrains 接入，协议还年轻，Java 生态基本没人占位。
- **Loop 脚手架生成器**：`harness loop init ci-sweeper|daily-triage` 直接生成 LOOP.md + 预算文件 + STATE.md +
  systemd/cron 单元——把本地 loop-engineering 的方法论做成 one-command，"理念即产品"。
- **Session = Git 分支**：事件日志入 git，分享会话 = push 分支、fork 会话 = 开分支、人工纠偏 = 编辑器直接 commit 后
  resume。把"状态外部化"哲学推到协作维度，评审异步化。
- **Skill 内网市场**：SKILL.md + git 仓库寻址 + 签名校验，先发运维 SOP（发布、回滚、数据核对各是一个 skill），让非开发者也能给
  agent "投喂能力"。

## 7. 工程哲学层

- **"2000 行内核"纪律**：loop + context + permission 封顶 2000 行，超出即重构信号；所有周边插件化。对抗 opencode
  式膨胀是你和它的根本分野，值得写进 README 第一屏。
- **每个反直觉决策写 ADR**：吸收的 opencode 教训（ContextOverflow 永不重试、截断保留尾部、arity
  记忆粒度……）每条一页纸。课程素材 + 开源影响力 + 新人教材，一鱼三吃。

---

## 优先级建议

**只挑三件事先做：**

1. **Replay 调试器**（地基已有，收益立竿见影）
2. **动态算力路由 + 投机执行**（成本与延迟双降，数字最好看）
3. **Cedar 权限引擎选型 POC**（买 vs 造，早定早省）

**避坑二则：**

1. 别自研 TUI（headless + ACP 性价比高得多）
2. 别在招牌垂直场景出现前做成"第 N 个通用 harness"——差异化窗口比想象中窄
