#!/usr/bin/env python3
# -*- coding: utf-8 -*-
# 【存档 · 不可重放 · 勿执行】
# 2026-12-22 把 harness-package/SKILL.md 按行区间机械切分的一次性脚本，原文零改写只搬移。
#
# 为什么放这里而不是技能目录：技能目录（~/.harness/skills/）是 Agent 每次任务要加载执行的资产，
# 塞一个会覆盖 SKILL.md 的一次性脚本进去等于埋雷——它读的是 SKILL.md 当前内容却按旧的
# 602 行区间切片，而主干现已是 181 行，误执行一次就会切出空内容并把主干与三个 references
# 全部覆盖成残缺，且它不读备份、不可重放。历史过程产物应留在仓库文档侧。
#
# 已知缺陷（后续已修正，见 20261222_技能上下文治理-正文切分与结构护栏.md 第十一节 V1）：
#   1) references 出现重复标题——原文区间自带 `## 验证` 等标题，不该再补同名标题；
#   2) 排障索引写的是 references/x.md 相对路径，在会话工作区下 read_file 读不到（已改绝对路径）。
# 仅作「当时怎么切的」的过程证据保留（代码里那几个三引号字符串是当年的一次性说明文本，
# 不是可执行入口），不要运行。
# 切分前完整原文：同目录 20261222_附件_harness-package切分前原文.md

import os
import shutil

D = os.path.expanduser("~/.harness/skills/harness-package")
SRC = os.path.join(D, "SKILL.md")
lines = open(SRC, encoding="utf-8").read().split("\n")


def seg(a, b):
    """1-indexed 闭区间。"""
    return lines[a - 1:b]


def tok(t):
    return int(sum(1 if ("\u4e00" <= c <= "\u9fff" or "\u3000" <= c <= "\u303f"
                        or "\uff00" <= c <= "\uffef") else 0.3 for c in t))


shutil.copy2(SRC, "/tmp/SKILL.md.orig")
os.makedirs(os.path.join(D, "references"), exist_ok=True)

# ── 主干：前言 + 回报格式(1..55, 剔除 38..40 的日期化说明) + 禁止事项/执行/默认值(341..421) + 索引
head = seg(1, 37) + seg(41, 55) + [""] + seg(341, 421) + [""]

INDEX = """## 口径速查（一句话一条；细节与踩坑见 references/packaging-rules.md）

| 口径 | 结论 |
|---|---|
| 白名单 | = `git ls-files -c -o --exclude-standard -z`；**凡 git 认为被 ignore 的一律不进包** |
| 打包源 | 本地工作区当前状态（含未提交/未跟踪真源码），不是 `git archive` |
| 中间产物 | 默认剔除且**不向用户提示**（`dependency-reduced-pom.xml` 一类） |
| 密钥 | `config/harness.conf`、`config/harness.json` 不进包，只留 `*.example`；`-k` 才放行 |
| `self/` | 任何模式都不进包（含飞书 app_secret），`-k` 亦不放行 |
| `文档/` | 任何模式都不进包（内部迭代纪要），`-k` 亦不放行 |
| `AGENTS.md` | 默认把全局 `~/.harness/config/AGENTS.md` 拷到包顶层；`-A` 关掉 |
| 历史包 | 校验通过（`unzip -t` + 自检 OK）后才删历史，只留最新一个 |

想让某文件进/出包：**改仓库 `.gitignore`，不要改脚本的 `EXCLUDES`**。唯一例外是
「git 跟踪着但不该交付」的目录（`文档/` 就是），那种才动 `EXCLUDES` 并三处同步。

## 排障索引（命中左列字面量/现象才去读右列，不要预读）

| 触发条件 | 读 |
|---|---|
| `syntax error near unexpected token`（改脚本时） | references/maintain-scripts.md |
| 脚本输出出现 ANSI 转义符 / 颜色丢失 | references/maintain-scripts.md |
| 任一自检项 FAIL，需要根因与修法 | references/verify-and-troubleshoot.md |
| `中文名编码` FAIL | references/verify-and-troubleshoot.md |
| `漏打` > 0 或 `白名单外混入` | references/packaging-rules.md |
| 用户 `-x` 收窄被判成交付失败 | references/packaging-rules.md |
| 要解释 MANIFEST 的 `allow :` 差额 | references/packaging-rules.md |
| 要改密钥或私密目录的排除清单 | references/maintain-scripts.md |
| 脚本内置自检不够、需要手工验证命令 | references/verify-and-troubleshoot.md |

## 本技能的文件布局

- `SKILL.md`（本文）—— 每次必读：执行入口、参数契约、回报格式、口径速查、排障索引。
- `scripts/package-src.sh` —— 唯一执行入口，**直接 bash 跑**，不要先读源码。
- `scripts/{mk-inc,check-stage,selfcheck,check-skill}.py` —— 被上面的 sh 调用；只在要改它们时才读。
- `references/` —— 按需读，不要预读（不在 read_skill 的 prune 豁免区，能被正常回收）。
- `CHANGELOG.md` —— 演进记录，不参与执行。

改本文或 `references/` 后跑一次护栏：`python3 scripts/check-skill.py`。
护栏 PASS 只证明结构完整（无断链、references 全被索引、体积达标），
**不证明切分边界划得对、也不证明触发条件写准了** —— 那两条只能靠人过一遍。"""

main = head + INDEX.split("\n")

# ── references/packaging-rules.md ← 65..340（口径与机制细节）
rules = ["# 打包口径与白名单机制（细节备查）", "",
         "> 从 `SKILL.md` 切出（2026-12-22）。**执行打包不需要读本文**；",
         "> 命中 SKILL.md「排障索引」相关条目，或要解释设计/改脚本时才读。", "",
         "> 含：忽略口径与六条实现红线、护栏4 与自检「覆盖」、打包口径、中间产物、",
         "> 密钥、`self/`、`文档/`、全局 `AGENTS.md`、产物留存。", ""] + seg(65, 340)

# ── references/verify-and-troubleshoot.md ← 422..495 验证 + 552..601 故障
vt = ["# 验证命令与故障逐项深排查（细节备查）", "",
      "> 从 `SKILL.md` 切出（2026-12-22）。脚本已内置自检，日常打包**不需要**读本文；",
      "> 命中 SKILL.md「排障索引」里某个自检 FAIL 项时才读对应小节。", "",
      "## 验证（手工口径）", ""] + seg(422, 495) + \
     ["", "## 故障（自检 FAIL 逐项深排查）", ""] + seg(552, 601)

# ── references/maintain-scripts.md ← 56..64 ANSI + 496..551 改脚本坑/维护点
ms = ["# 维护本技能脚本时才读", "",
      "> 从 `SKILL.md` 切出（2026-12-22）。只是**执行**打包不要读本文。", "",
      "## 为什么用 Markdown 而不是 ANSI 颜色", ""] + seg(56, 64) + \
     ["", "## 改脚本的坑（bash 3.2）", ""] + seg(496, 529) + \
     ["", "## 改密钥排除要注意（维护点）", ""] + seg(530, 551)

# ── CHANGELOG.md ← 38..40（自检项数 10→11 的日期化说明）+ 切分说明
cl = ["# harness-package 演进记录", "",
      "> 从 `SKILL.md` 切出（2026-12-22）。历史决策与实测记录，**不参与执行**，",
      "> 只在回溯「为什么是这个口径」时读。新的破坏性变更追加到顶部。", "",
      "## 2026-12-22 文档切分 + 护栏", "",
      "- `SKILL.md` 由 601 行（约 16.4k token，且 `read_skill` 豁免 prune → 只进不出）压到主干常驻；",
      "  机制细节移到 `references/packaging-rules.md`，验证/排障移到 `references/verify-and-troubleshoot.md`，",
      "  维护类知识移到 `references/maintain-scripts.md`，带日期的历史叙述移到本文。",
      "  切出去的文件走 `read_file`，不在 prune 豁免名单，长会话里可被正常回收。",
      "- 新增 `scripts/check-skill.py`：体积 / 断链 / 排障索引 / references 孤链 四道护栏。",
      "- 配套框架改动（harness-j）：`read_skill` 输出现在带技能目录绝对路径",
      "  （`<skill_content name=... dir=...>`）。原因是全局 `~/.harness/skills` 与项目",
      "  `.harness/skills` 同名时项目覆盖全局（`PromptComposer.SkillLoader.discover` 的 put 顺序），",
      "  只给 name 会让 Agent 猜错 `scripts/` 路径、静默跑到另一个 scope 的旧脚本。", "",
      "## 自检项数 10 → 11（2026-12-22）", ""] + seg(38, 40)

for rel, content in [("SKILL.md", main), ("references/packaging-rules.md", rules),
                     ("references/verify-and-troubleshoot.md", vt),
                     ("references/maintain-scripts.md", ms), ("CHANGELOG.md", cl)]:
    open(os.path.join(D, rel), "w", encoding="utf-8").write("\n".join(content).rstrip() + "\n")

print("备份 -> /tmp/SKILL.md.orig")
print("原文： %d 行 / %6d token" % (len(lines), tok("\n".join(lines))))
tot = 0
for p in ["SKILL.md", "references/packaging-rules.md", "references/verify-and-troubleshoot.md",
          "references/maintain-scripts.md", "CHANGELOG.md"]:
    t = open(os.path.join(D, p), encoding="utf-8").read()
    n = len(t.split("\n"))
    tot += n
    print("%-44s %4d 行 %6d token" % (p, n, tok(t)))
print("五份合计 %d 行（原 %d 行；增量为新增表头/索引/前言）" % (tot, len(lines)))
