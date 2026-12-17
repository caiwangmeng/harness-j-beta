# 动态 Tokenizer 实施与修正纪要（2026-12-08）

> 主题：Main Loop 上下文溢出判定去分词化——用"指数衰减密度比（ratio）"替代固定 `chars/4` 估算。
> 状态：**已落地，`mvn clean test` 全绿**。本文 = 定稿方案存档 + 首版评审两处 P0 的根因与修复论证。
> 关联代码：`harness-context` / `harness-engine` / `harness-store` / `harness-schema` / `harness-event`。
> 本纪要独立成文，不回写《概要设计》《详细设计》。

---

## 1. 方案总览

无分词依赖的 chars→tokens 密度估算，全程 O(1) 内存（每会话两个 double），三个消费点：

| 消费点 | 位置 | 口径 |
|---|---|---|
| **溢出判定**（发送前预检） | `AgentEngine.loop()` 循环顶 | 基线 + 增量 × ratio × **1.15 余量** |
| **溢出判定**（流内 Finish） | `AgentEngine.streamOnce()` Finish 事件 | 本轮实测 prompt 裸值 vs 水位线（extra=0） |
| **tail / prune 预算 + 日志** | `SummaryCompactor`、`prompt_budget`/`overflow_check` 事件 | chars × ratio，**无余量原值** |

### 1.1 采样与换算（定稿原文口径，分子分母定义不变）

- **采样**：每个 LLM step 一次，粒度=本次请求（`streamOnce` 每调用一次采一个样本；
  Phase1 慢思考与 Phase2 行动是两次请求，各采一次）。
- **分子**：`usage.input + cacheRead + cacheWrite`（不含 output/reasoning）。
- **分母**：真正写进 body 的文本字符——各 system 段、tools schema、Text part、
  `ToolCallPart.arguments`；不含 JSON 结构字符、不含 reasoning（provider 不回放）。
- **无效样本**：`promptChars < 500` 或 `promptTokens <= 0` → 直接跳过（不衰减、不计入）。

### 1.2 聚合（两个 double，不存样本列表）

```
S_t = S_t*λ + promptTokens;   S_c = S_c*λ + promptChars      (λ=0.8)
ratio = clamp(S_t / S_c, 0.2, 1.2)
冷启动：S_c = PRIOR(20000), S_t = 0.5*PRIOR  → 初始 0.5，随样本量自动退让
```

- 短会话由先验 0.5 主导，长会话由真实密度主导。
- **两个 double 落 session meta**（SQLite `session.ratio_st/ratio_sc` 列；接口
  `SessionStore.saveRatioState/loadRatioState`），重启从 meta 水合，**不回落 0.5**。
  从未采样（列值 0/NULL）时 load 返回 null → 调用方走冷启动。

### 1.3 判定（定稿公式的修正版，差异见 §6）

```
estimated = usage.promptTokens() + ceil(deltaChars × ratio × 1.15)
溢出 ⇔ estimated ≥ usable,   usable = context - reserved（reserved 默认 min(40k, maxOutput)）
```

- `deltaChars` = 自锚点（上一轮带回真实 usage 的 assistant）以来**新进入 body 的文本**：
  锚点自身回放内容（text/tool 名/args）+ 其后所有非 system 消息（工具输出、插话、合成中断观察）。
- **1.15 只乘增量**；基线是实测值，不放大。
- 与定稿字面式的唯一差别：基线 `usage.total()` → `usage.promptTokens()`（根因见 §5.2）。

### 1.4 复算示例（λ=0.8；context=200000、reserved=20000 → usable=180000）

| step | promptChars | promptTokens | S_t | S_c | ratio |
|---|---|---|---|---|---|
| 初始 | — | — | 10000 | 20000 | 0.500 |
| 1 | 3000 | 750 | 8750 | 19000 | 0.461 |
| 2 | 1000 | 300 | 7300 | 16200 | 0.451 |
| 3 | 20000 | 6000 | 11840 | 32960 | 0.359 |
| 4 | 29000 | 10800 | 20272 | 55368 | 0.366 |

第 5 步：实测基线 170000，新工具输出 deltaChars=30000：

```
30000×0.366 = 10980 → ×1.15 → ceil = 12627
170000 + 12627 = 182627 ≥ 180000 → 触发压缩 ✓
（无余量原值 170000+10980=180980 亦已越线，未漏判；原值口径写入 overflow_check 事件）
```

> 注：实现里 ratio 不四舍五入（20272/55368=0.36613…），增量实际算得 12632，结论不变。

---

## 2. 实现地图

| 文件 | 职责 |
|---|---|
| `harness-common/.../ContextDefaults.java` | 常量组：λ=0.8、PRIOR_CHARS=20000、先验密度 0.5、clamp[0.2,1.2]、余量 1.15、最小有效样本 500 字符 |
| `harness-context/.../TokenRatioEstimator.java` **（新）** | 两个 double 的聚合体：`sample()`（含无效样本跳过）、`ratio()`、`estTokens()`（原值）、`estDeltaWithMargin()`（判定）、`ratioOf()` 纯函数（供读 meta 侧）、ceil 带 1e-9 浮点尾差容差 |
| `harness-context/.../PromptSizer.java` **（新）** | body 文本计量：`measure()` 三段体积（system/tools/history）、`messageChars()`（assistant 只数 Text+name+args，reasoning 除外）、`deltaSince()`（锚点含、剔除每轮重生的 SYSTEM 段） |
| `harness-context/.../Overflow.java` | 判定入口：新增 5 参 `isOverflow(…, extraTokens)`，基线=`usage.promptTokens()`；`usableTokens()` 公开；usage=null 直接 false |
| `harness-schema/.../Message.java` | `Usage.promptTokens()` = input+cacheRead+cacheWrite（long），采样分子/判定基线/流内检查三处共用的唯一口径 |
| `harness-store/.../SessionStore.java` + InMemory + Sqlite | `saveRatioState/loadRatioState`；SQLite 迁移补 `ratio_st/ratio_sc REAL DEFAULT 0`（0=从未采样→null） |
| `harness-event/.../Events.java` | `PromptBudget` 事件增 `ratio` 字段 |
| `harness-engine/.../AgentEngine.java` | 接线（见 §3 时序）：`tokenRatios` per-session 缓存 + `ratioOf()` meta 水合、流尾 `sampleRatio()` 落盘、发送前预检（含 `overflow_check` 事件）、prompt_budget 带 ratio |
| `harness-context/.../SummaryCompactor.java` | `currentRatio(store,sid)`（从 meta 读原值）；prune 的 `acc` 与 Llm.compact 的 tail 预算改 `tokensOf(chars, ratio)` |

---

## 3. 每轮时序（接线后的完整数据流）

```
loop 顶部
 ├─ buildHistory() ──────────────┐ 工作视图（Compactor 整形后）
 ├─ ①任务队列  ②三重退出  ③溢出预检
 │        ③：est = ratioOf(sid)                       ← meta 水合（重启不回落）
 │            delta = PromptSizer.deltaSince(normalize(history), lastAssistant)
 │            isOverflow(lastAssistant.usage(), …, est.estDeltaWithMargin(delta))
 │            命中 → overflow_check 事件（记原值）→ auto? 排队压缩(overflow=false) : 警告一次
 ├─ 追加空 assistant 占位
 └─ streamOnce()（每次调用 = 一个 LLM step）
      ├─ body = HistoryFlattener.normalize(history)   ← 与 Provider 序列化前列表同源（幂等，见 §5.1）
      ├─ budget = PromptSizer.measure(body, tools)    ← 分母 = 这份 body
      ├─ prompt_budget 事件（三段 chars + ratio + 原值 estTokens）
      ├─ llm.stream(Request(body, tools…))            ← 同一份 body 进请求
      │    └─ Finish 事件：needsCompaction = isOverflow(usage, …, extra=0)   ← "本轮 prompt 已贴线"
      ├─ sampleRatio(budget.total(), usage)           ← 分子 usage.promptTokens()
      │    └─ est.sample 有效 → store.saveRatioState(S_t, S_c)               ← O(1) 落盘
      └─ 执行工具 →（needsCompaction 则）排队压缩(overflow=true)
循环退出后：SummaryCompactor.prune（tail 保护预算按 ratio 原值折算）
```

---

## 4. 首版评审发现的两处 P0（均已修复）

### P0-1 分母与真实 body 不同源：prune 后 ratio 系统性低估 → 漏判（危险方向）

**症状链**（首版实现中）：

1. 引擎在 `buildHistory()` 视图上 `measure`，而 provider 内部还有一步
   `HistoryFlattener.normalize(req.messages())`（AnthropicClient/OpenAICompatClient 均然）。
2. `normalize` 把 prune 命中（`Completed.compactedAt≠null`）的 observation 换成
   `"[Old tool result content cleared]"` 占位（HistoryFlattener.java:49-50）；
   而 `Compactor.compactParts` 只掩 assistant 的 `Completed.output`——**该字段根本不进 body**
   （两 provider 的 assistant 分支只回放 Text + tool_use arguments，工具输出由独立的
   observation USER 消息承载）。
3. 结果：分子=真实 prompt tokens（按占位符），分母=全文 → 分母系统性虚大 →
   ratio 被压向钳制下限 0.2 → 增量估小 → **漏判 → 请求真发出 → Provider 硬
   ContextOverflowError → run 中止**。
4. 触发条件是常态而非边角：`compaction.prune=true` 是默认值，每轮 run 退出即打标——
   专挑"已经 prune 过的长会话"（最贴线的一批）发作。

**修复**：`streamOnce` 与预检都先 `HistoryFlattener.normalize` 再计量，且把**同一份
normalized 列表**传入 `LlmClient.Request`（AgentEngine.java:359-361、273）。

**为什么安全（normalize 幂等性论证）**：provider 会对已规范化的列表再跑一遍，逐条核验无害——

| normalize 动作 | 二次经过的行为 |
|---|---|
| prune observation → 占位 | pruned 映射仍由 `compactedAt` 建，重写同串占位符，幂等 |
| 非终态 tool part → Failed(interrupted) + 合成观察 | 已是 Failed → 原样保留，不再重复合成 |
| 空 assistant 丢弃 | 已不在列表 |
| 孤儿 observation 剔除 | 已不在列表 |

`PromptSizerTest.计量作用于规范化视图_prune占位符不入分母` 把该语义钉死为回归用例
（同一列表 raw vs normalized 的分母差恰等于 prune 省下的字符数）。

**顺带修正的认知**（评审时提及但不成立）：空 assistant 占位其实无偏差——
`messageChars` 对空 parts assistant 恒返 0；真正的次级偏差是孤儿剔除（分母虚大）与
合成中断观察（分母少算），同随 normalize 前置一并消除。

### P0-2 锚点内容双计 + 基线含不回放量：estimated 系统性偏高 → 无谓压缩

**症状**：判定式 `usage.total() + ceil(deltaSince(锚点含) × ratio × 1.15)` 中——

1. **双计**：锚点 usage 的语义是"那次请求 prompt=P、生成 C"。`total()=P+C(+R)` 已含 C，
   而 `deltaSince` 取 `id ≥ anchor` 把锚点重放内容又计进增量 → C 计了两次。
   （我首版注释"锚点内容产生于被度量请求之后"只对一半：不在**那次请求的 prompt** 里，
   但在 **total() 的 output 项**里。）
2. **基线含不回放量**：两 provider 都不回放 reasoning，`total()` 含它 → 虚高。
3. **评审未点破的第三个同向误差**：OpenAI 口径 `Usage.reasoning` 是从
   `completion_tokens_details` 另记的一列，而 `output=completion_tokens` 本身已含
   reasoning → `total()` 源头双计 thinking；r1 类重思考模型下这块可达数万 token，
   比锚点双计更重。

方向均为高估 → 提前压缩、上下文早丢、白烧一次摘要调用。

**修复**：基线统一为 `usage.promptTokens()`（`Message.java` 新增，与采样分子同一方法）。
维度上这才是自洽的——ratio 的定义域就是 *prompt tokens / prompt chars*，
`deltaSince` 数的恰好是"下一请求新进入 prompt 的 chars"（锚点重放 + 新消息）。

**基线-增量配对矩阵**（自洽的只有两格，实现取 (b)）：

| 基线 | 增量取法 | 评价 |
|---|---|---|
| (a) total() | 仅锚点**之后** | 定稿字面式；无重复，但 reasoning/双计残差仍在 |
| **(b) promptTokens()** | **锚点回放 + 其后（现状 >=）** | **精确；与采样分子同口径；已采用** |
| (c) total() | 锚点含 + 其后 | 首版组合 = 两处 P0 叠加，错误 |
| (d) promptTokens() | 仅锚点之后 | 漏算锚点重放，反向漏判，错误 |

`deltaSince` 的 `>=` 语义本就正确，错的是基线——保留 `>=`，换基线，即收敛到 (b)。
流式采样侧 `sampleRatio` 早已用三桶口径，本次只是判定侧对齐。

### 附带定稿：流内 Finish 触发点统一口径（方案 A）

基线换 `promptTokens()` 后，流内检查自然弱化为"**本轮请求的 prompt 实测值自己贴线**"
（extra=0）。这不是漏洞，而是语义归位：

- Finish 时刻 observation 尚未执行、增量不存在，该点唯一能诚实回答的问题就是
  "本轮 prompt 是否已达水位线"——恰好也是 `overflow=true` 标记的本义（首版里
  P=9500 未贴线却因 total 虚高被标"已溢出"，flag 说谎）。
- "P 未过线但下一轮会过"的投影职责**整体属于发送前预检**：任何一次请求发出前必过
  循环顶部（loop 结构 ①任务→②退出→③预检→④发送），且预检拿得到真实增量（锚点回放
  + 工具输出字符）× 刚采样的 ratio × 1.15 余量，比流内拿 total() 硬猜更准。
  数值验证（usable=10000, ratio=0.366, P=9500, 锚点回放≈2200 chars, 新观测≈5500 chars）：
  `9500 + ceil(7700×0.366×1.15) = 9500+3240 = 12740 ≥ 10000` → 下一轮顶部拦截，请求未发出。
- 代价仅两点，均可接受：触发时刻从"本轮流尾"移到"下一轮循环顶"（中间不花模型调用）；
  auto=false 时告警由预检统一发出（行为不变）。

---

## 5. 与定稿原文的差异声明

| 定稿原文 | 实施版 | 原因 |
|---|---|---|
| `estimated = usage.total() + ceil(deltaChars×ratio×1.15)` | 基线改 `usage.promptTokens()` | §5.2 双计 + reasoning 不回放 + OpenAI reasoning 源头双计；(b) 配对与采样分子同口径 |
| （未指明分母列表形态） | 分母=**normalize 后**的 body 列表；同一列表进 Request | §5.1 prune 占位导致分子分母不同源，漏判方向 |
| "例：上一轮真实 usage.total()=170000" | 例中 170000 视作**实测 prompt** | 数值演示结论不变 |

其余（λ/先验/clamp/无效样本/1.15 只乘增量/meta 落盘/tail·prune·日志无余量）与定稿一致。

---

## 6. 可观测性（运维口径）

- `prompt_budget` 事件（每次请求一条）：`system/tools/history` 三段 chars + messages +
  **ratio**（当前密度原值）+ estTokens 原值折算。
- `overflow_check` 事件（预检命中时一条）：`prompt`（基线）/ `deltaChars` / `ratio` /
  `rawExtra`（无余量）/ `estimated`（= prompt + rawExtra，**日志记原值不记余量值**，
  与 tail/prune 同一口径约定）。
- session 表 `ratio_st/ratio_sc` 即估算器持久态，页面/排障可直接除算当前 ratio。

---

## 7. 测试覆盖

| 用例 | 钉死的行为 |
|---|---|
| `TokenRatioEstimatorTest.方案表格逐样本回放` | 定稿表格四步 S_t/S_c/ratio 逐格复算 |
| `…无效样本直接跳过既不加权也不衰减` | chars<500 / tokens<=0 零副作用 |
| `…密度钳制在区间内` | clamp [0.2, 1.2] 两端 |
| `…增量换算_原值无余量判定含115` | 10980 原值 / 12627 余量值（ceil 浮点尾差容差生效） |
| `…方案端到端示例_第5步触发压缩` | usable=180000、基线+30000 chars → 触发；原值同判 |
| `…判定只在边界差之毫厘时依赖余量` | 原值差 99 未越线、×1.15 越线——余量的存在意义 |
| `OverflowTest.基线只取prompt三桶_output与reasoning不污染` | P0-2 回归：total=19000 但 prompt=7000 不溢出；cache 两桶计入 |
| `OverflowTest.增量token并入判定_边界精确` | 基线+extra 边界（8000 含、7999 不含） |
| `OverflowTest.无真实usage不判定` | usage=null 不可当基线（防压缩后自触发循环） |
| `PromptSizerTest.计量作用于规范化视图_prune占位符不入分母` | P0-1 回归：raw/normalized 分母差 = prune 省下的字符；deltaSince 同步 |
| `PromptSizerTest.三段体积各归其位` | reasoning 不入 body；system/tools/history 分段 |
| `PromptSizerTest.增量取锚点…跳过重生system段` | 每轮新 id 的 SYSTEM 段不计入 delta（字典序陷阱） |
| `RatioStateTest`（内存 + SQLite 重开库） | meta 往返；未采样→null；重启不回落 |
| `TokenRatioEngineTest.采样落盘_新引擎从meta续算不回落05` | 端到端：换引擎实例（模拟重启）S_t=9200≠冷启动 10000×0.8+n |
| `TokenRatioEngineTest.纯usage未溢出但增量顶线_发送前触发压缩` | 预检增量的独立价值：prompt=8500<usable=10000，靠 delta 触发，且 `overflow=false` |
| 既有 `CompactionConfigTest`/`AgentEngineSmokeTest` | 全数通过——三处判定入口语义变化不破坏旧行为 |

---

## 8. 已知边界与取舍

- **压缩/剪枝让旧消息变小的部分不回抵 delta**：宁可高估、提早压缩，不误判安全。
- **tools schema 变化不计入 delta**（集合稳定、变化罕见），下一轮实测 usage 自然纠偏。
- **摘要消息 usage=null**：预检跳过基线；其后续真实轮次会重新给基线——与修复前一致，
  且正是防"压缩刚完又被增量误触发压缩"循环的关键守卫。
- **子智能体**独立 session、独立两 double，互不污染（子会话成本回计父会话的旧逻辑不变）。
- **`tokenRatios` 内存缓存**与 store 真源同步（每个有效样本即落盘）；`SummaryCompactor`
  侧（prune/摘要预算）直接读 meta，两侧口径同源。
- **`Usage.total()` 保留原样**：它仍是计费/展示口径（含 output+reasoning），只有**判定基线**
  换为 `promptTokens()`；OpenAI 侧 reasoning 双计属 provider 口径既有问题，判定已绕开，
  账单展示若要修需另立改动。

---

## 9. 后续可选（未实施）

1. `harness.json` 增 `compaction.ratio{lambda,prior,margin}` 覆盖常量（当前全走 ContextDefaults）。
2. 页面 stats 卡展示当前 ratio 与 S_t/S_c（数据已在 session 行，纯前端取数）。
3. 流内 `overflow=true` 压缩任务在 UI 上按语义变化重新标注（现在起它真表示"实测已贴线"）。
