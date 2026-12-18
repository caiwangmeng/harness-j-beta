#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""mdflow: 语义感知的 Markdown 重排工具（纯本地零依赖，可选 LLM 辅助）。

解决的问题：从网页/PDF/IM 拷贝出来的 markdown 常常挤成一行（或断得乱七八糟），
本工具自动完成：
  1. 粘连行修复：把段内被硬换行切断的句子重新接合（含 PDF 断词 "compu-\\ntation"）。
  2. 语义分句：按中英文标点、引号括号、缩写(Mr./e.g./小数/版本号)等规则分句。
  3. 语义分段：按过渡词(首先/然而/However...)、主题连贯度(字/词重叠)把大长块拆成段落。
  4. 结构识别：从大段文本里识别 标题(第X章/3.1/一、/Title Case)、编号列表(1./①/(1)/-)。
  5. 保护性透传：代码块、表格、blockquote、front-matter、行内代码/链接 原样保留。

用法示例：
  python3 mdflow.py note.md -o note.fixed.md
  pbpaste | python3 mdflow.py            # 直接读剪贴板
  python3 mdflow.py note.md -i           # 原地修改
  python3 mdflow.py note.md --mode width --width 72
  python3 mdflow.py note.md --llm        # 用 OpenAI 兼容 API 做深度语义分段
"""

import argparse
import difflib
import json
import os
import re
import sys
import unicodedata
import urllib.request

# ---------------- 基础字符判定 ----------------

CJK = '\u4e00-\u9fff\u3400-\u4dbf\uf900-\ufaff'
CJK_SENT_END = '。！？；…'
CLOSERS = '」』）】)“”\'’"]'
OPENERS = '“‘([{《「【（'
ABBREV = {
    'mr', 'mrs', 'ms', 'dr', 'prof', 'sr', 'jr', 'st', 'vs', 'etc', 'approx',
    'inc', 'ltd', 'co', 'no', 'nos', 'fig', 'figs', 'vol', 'vols', 'ch', 'pp',
    'p', 'al', 'dept', 'est', 'ref', 'refs', 'gen', 'gov', 'hon', 'rev', 'sgt',
    'ph.d', 'e.g', 'i.e', 'u.s', 'u.k', 'cf', 'esp', 'jan', 'feb', 'mar', 'apr',
    'jun', 'jul', 'aug', 'sep', 'sept', 'oct', 'nov', 'dec',
}


def is_cjk(c):
    o = ord(c)
    return (0x4E00 <= o <= 0x9FFF or 0x3400 <= o <= 0x4DBF
            or 0xF900 <= o <= 0xFAFF)


def is_pua(c):
    return 0xE000 <= ord(c) <= 0xF8FF


def disp_w(c):
    return 2 if unicodedata.east_asian_width(c) in ('F', 'W') else 1


# ---------------- 行内原子片段保护（代码/链接/加粗等不可切分） ----------------

ATOMIC_PATTERNS = [
    re.compile(r'`{1,3}[^`\n]+?`{1,3}(?!`)'),
    re.compile(r'!\[(?:[^\[\]]|\[[^\[\]]*\])*\]\([^()\s]*(?:\s+"[^"]*")?\)'),
    re.compile(r'\[(?:[^\[\]]|\[[^\[\]]*\])*\]\([^()\s]*(?:\s+"[^"]*")?\)'),
    re.compile(r'\*\*[^*\n]+\*\*'),
    re.compile(r'__[^_\n]+__'),
    re.compile(r'(?<![\w*])\*[^*\s][^*\n]*\*(?![\w*])'),
    re.compile(r'(?<![\w_])_[^_\s][^_\n]*_(?![\w_])'),
    re.compile(r'https?://[^\s<>\u4e00-\u9fff]+'),
    re.compile(r'<(?:https?://[^>\s]+|[^<>\s@]+@[^>\s]+)>'),
]


class Bank(object):
    """文档级占位符池：相同内容复用同一 PUA 字符，避免跨块编号冲突。"""

    def __init__(self):
        self.map = {}
        self.inv = {}

    def ph(self, content):
        c = self.inv.get(content)
        if c is None:
            c = chr(0xE000 + len(self.inv))
            self.inv[content] = c
            self.map[c] = content
        return c


def protect(text, bank=None):
    """把行内原子片段替换为 PUA 占位符。"""
    if bank is None:
        bank = Bank()
    i, n = 0, len(text)
    out = []
    while i < n:
        c = text[i]
        if c in '`[!<*_':
            best, bend = 0, 0
            for pat in ATOMIC_PATTERNS:
                m = pat.match(text, i)
                if m and m.end() - i > best:
                    best, bend = m.end() - i, m.end()
            if best > 1:
                out.append(bank.ph(text[i:bend]))
                i = bend
                continue
        out.append(c)
        i += 1
    return ''.join(out), bank


def restore(text, bank):
    if not bank or not bank.map:
        return text
    return ''.join(bank.map.get(c, c) for c in text)


# ---------------- 粘连行接合 ----------------

def join_lines(lines):
    out = ''
    for ln in lines:
        ln = ln.strip()
        if not ln:
            continue
        if not out:
            out = ln
            continue
        # PDF 断词: "compu-\ntation"
        if (out.endswith('-') and out[-2:-1].isascii() and out[-2:-1].isalnum()
                and ln[:1].isascii() and ln[:1].isalpha()):
            out = out[:-1] + ln
            continue
        a, b = out[-1], ln[0]
        sep = ''
        if a.isascii() and b.isascii():
            if (a.isalnum() and b.isalnum()) or (a in '.!?' and b.isupper()):
                sep = ' '
        out += sep + ln
    return out


# ---------------- 分句 ----------------

def split_sentences(s):
    parts = []
    start = 0
    i, n = 0, len(s)

    def emit(end):
        seg = s[start:end].strip()
        if seg:
            parts.append(seg)

    while i < n:
        ch = s[i]
        if ch in CJK_SENT_END:
            j = i
            while j + 1 < n and s[j + 1] in CJK_SENT_END:
                j += 1
            k = j + 1
            while k < n and s[k] in CLOSERS:
                k += 1
            emit(k)
            start = k
            i = k
            continue
        if ch in '.!?':
            if ch == '.' and i + 1 < n and s[i + 1] == '.':
                j = i
                while j + 1 < n and s[j + 1] == '.':
                    j += 1
                k = j + 1
                emit(k)
                start, i = k, k
                continue
            if ch == '.' and i > 0 and s[i - 1].isdigit() and i + 1 < n and s[i + 1].isdigit():
                i += 1
                continue
            k = i + 1
            while k < n and s[k] == ' ':
                k += 1
            following = s[k] if k < n else ''
            ok = False
            if following:
                if following.isupper() or is_cjk(following) or is_pua(following) \
                        or following in '“\'’([{《「【':
                    ok = (k > i + 1) or following in '“\'’([{《「【' or is_cjk(following)
                    if ch == '.' and s[i - 1:i].isdigit() and not following.isascii():
                        ok = False  # “1. 条目”枚举标记，不是英文句尾
            else:
                ok = (ch in '!?')
            if ch == '?':
                ok = ok or (not following)
            if ok:
                m = re.search(r'[A-Za-z][A-Za-z.]*$', s[:i])
                prev_word = m.group(0).rstrip('.') if m else ''
                if prev_word and prev_word.lower() in ABBREV:
                    ok = False
                elif prev_word and len(prev_word) == 1 and prev_word.isalpha():
                    ok = False
                elif ch == '.':
                    prev = s[i - 1:i]
                    if not (prev.isalnum() or is_cjk(prev)):
                        ok = False  # 前面是引号/括号等时保守处理
            if ok:
                k2 = k
                while k2 < n and s[k2] in CLOSERS:
                    k2 += 1
                emit(k2)
                start, i = k2, k2
                continue
            i += 1
            continue
        i += 1
    emit(n)
    return parts


# ---------------- 列表/枚举识别 ----------------

CIRCLED = '①②③④⑤⑥⑦⑧⑨⑩⑪⑫⑬⑭⑮⑯⑰⑱⑲⑳㉑㉒㉓㉔㉕'
NUM_MARK = re.compile(
    r'(?:^|(?<=[\s。；;、，,：:）)】]))\(?(?P<n>\d{1,2})[)）、.．](?!\d)\s*')
BULLET_RE = re.compile(r'[•·●◦‣]')
DASH_RE = re.compile(r'(?<=\s)-\s+(?=\S)')


def split_enum(sent):
    """返回 (lead_text 或 None, [(n, style, text), ...])。"""
    # 带圈数字
    circ = [(m.start(), m.start() + 1, CIRCLED.index(m.group()) + 1)
            for m in re.finditer('[' + CIRCLED + ']', sent)]
    if circ:
        chain = [circ[0]]
        for st, en, v in circ[1:]:
            if v == chain[-1][2] + 1:
                chain.append((st, en, v))
        if len(chain) >= 2 or chain[0][0] > 0:
            return _cut_enum(sent, chain, 'num')
    # 数字编号
    marks = [(m.start(), m.end(), int(m.group('n'))) for m in NUM_MARK.finditer(sent)]
    if marks:
        best = []
        for idx, (st, en, v) in enumerate(marks):
            chain = [(st, en, v)]
            want = v + 1
            pos = idx + 1
            while pos < len(marks) and marks[pos][2] == want:
                chain.append(marks[pos])
                want += 1
                pos += 1
            if len(chain) > len(best):
                best = chain
        if len(best) >= 2 or (len(best) == 1 and best[0][2] == 1 and best[0][0] == 0):
            return _cut_enum(sent, best, 'num')
    # 项目符号
    bullets = [m.start() for m in BULLET_RE.finditer(sent)]
    if len(bullets) >= 2:
        chain = [(b, b + 1, i + 1) for i, b in enumerate(bullets)]
        return _cut_enum(sent, chain, 'dash')
    dashes = [m.start() for m in DASH_RE.finditer(sent)]
    if len(dashes) >= 2:
        chain = [(d, d + 2, i + 1) for i, d in enumerate(dashes)]
        return _cut_enum(sent, chain, 'dash')
    return None, []


def _cut_enum(sent, chain, style):
    lead = sent[:chain[0][0]].strip() or None
    items = []
    for j, (st, en, v) in enumerate(chain):
        end = chain[j + 1][0] if j + 1 < len(chain) else len(sent)
        txt = sent[en:end].strip().rstrip('；;，, ')
        if txt:
            items.append((len(items) + 1, style, txt))
    if not items:
        return lead if lead else None, []
    return lead, items


# ---------------- 标题识别 ----------------

SEC_WORDS = (r'摘要|前言|引言|背景|概述|简介|说明|方法|原理|架构|设计|实现|测试|实验|'
             r'结果|分析|讨论|结论|总结|展望|建议|参考|参考文献|目录|附录|致谢|术语')
SEC_WORDS_EN = (r'Abstract|Introduction|Background|Overview|Summary|Method s?|Approach'
                r'|Experiment s?|Results?|Discussion|Conclusion s?|References?|Appendix'
                r'|Acknowledg(e)?ments|Goals?|Motivation')
CN_NUM = '零一二三四五六七八九十百千'

HEAD_PATTERNS = [
    (re.compile(r'^第[' + CN_NUM + r'0-9]+[章篇卷]'), 1),
    (re.compile(r'^第[' + CN_NUM + r'0-9]+([节部分讲条]| [^ ])'), 2),
    (re.compile(r'^[' + CN_NUM + r']+、'), 2),
    (re.compile(r'^[（(][' + CN_NUM + r'一二三四五六七八九十]+[)）]'), 3),
    (re.compile(r'^(' + SEC_WORDS + r')$'), 2),
    (re.compile(r'^(' + SEC_WORDS_EN + r')$', re.I), 2),
    (re.compile(r'^[A-Z][A-Za-z]+(?: [A-Z][A-Za-z]+){0,4}$'), 2),
    (re.compile(r'^[A-Z][A-Z0-9 .,&/:-]{1,38}$'), 2),
]

GLUE_PREFIX_BAD = ('使用', '采用', '通过', '基于', '针对', '对于', '由于', '随着',
                   '我们', '你们', '他们', '这个', '那个', '目前', '随后', '之后',
                   '本次', '今年', '去年', '未来', '结合', '包括', '涉及', '如果',
                   '因为', '所以', '但是', '而且')


def heading_level(t):
    s = t.strip()
    if not (2 <= len(s) <= 60):
        return None
    if s[-1] in CJK_SENT_END + '.!?;':
        return None
    m = re.match(r'^(\d+(?:\.\d+)+)\.?\s+\S', s)
    if m and len(s) <= 50:
        return min(2 + m.group(1).count('.') - 1, 4)
    for pat, lvl in HEAD_PATTERNS:
        if pat.match(s):
            return lvl
    return None


def try_glue_heading(sent):
    """"数据层设计 PostgreSQL作为主库…" → 标题+正文"""
    m = re.match('^([' + CJK + r']{2,14}) ', sent)
    if not m:
        return None
    head, rest = m.group(1), sent[m.end():]
    if any(b in head for b in GLUE_PREFIX_BAD):
        return None
    if not re.match(r'^[A-Za-z]', rest):
        return None
    if len(rest) < 12:
        return None
    if head[-1] in '的了着和与但而则就也并把被将会是在有从对当':
        return None
    return head, rest


# ---------------- 分段（过渡词 + 主题连贯度） ----------------

MARKER_STRONG = re.compile(
    '^(?:首先|其次|再次|再者|然后|接着|最后|另外|此外|与此同时|另一方面|相比之下|与之相比'
    '|相反|反之|总之|综上(?:所述)?|由此(?:可见)?|举例来说|譬如|例如|换言之|也就是说'
    '|更重要的是|进一步(?:来说|而言)?|第[一二三四五六]|其[一二三四五]'
    '|first(?:ly)?|second(?:ly)?|third(?:ly)?|next|then|finally|last(?:ly)?'
    '|moreover|furthermore|however|nevertheless|on the other hand|in addition'
    '|additionally|for example|for instance|in (?:conclusion|short|summary)'
    '|to sum up|by contrast|alternatively|as a result)[ ,，:：]?', re.I)

MARKER_WEAK = re.compile(
    '^(?:但是|然而|不过|可是|因此|所以|于是|并且|而且|同时|当然|其实|事实上|实际上|诚然'
    '|话说回来|毕竟|但'
    '|but|and|so|yet|still|therefore|thus|also|besides|indeed|actually)[ ,，]?',
    re.I)


def _grams(t):
    cs = re.findall('[' + CJK + ']', t)
    g = set()
    for i in range(len(cs) - 1):
        g.add(cs[i] + cs[i + 1])
    g.update(re.findall(r'[A-Za-z]{3,}', t.lower()))
    return g


def cohesion(s, para_texts):
    A = _grams(s)
    B = _grams(''.join(para_texts[-2:]))
    if not A or not B:
        return 1.0
    return len(A & B) / float(min(len(A), len(B)))


# ---------------- 段落渲染 ----------------

def pangu(t):
    t = re.sub('([' + CJK + '])([A-Za-z0-9\uE000-\uF8FF])', r'\1 \2', t)
    t = re.sub('([A-Za-z0-9\uE000-\uF8FF])([' + CJK + '])', r'\1 \2', t)
    return t


def join_sents(ss):
    out = ''
    for s in ss:
        if not out:
            out = s
            continue
        a, b = out[-1], s[0]
        if is_cjk(a) or is_cjk(b) or a in '，。、；：！？）】”’…' or b in OPENERS:
            out += s
        else:
            out += ' ' + s
    return out


def wrap_display(text, width, bank):
    if width <= 0:
        return text
    units = []
    i, n = 0, len(text)
    while i < n:
        if text[i].isspace():
            j = i
            while j < n and text[j].isspace():
                j += 1
            units.append((text[i:j], 0))
            i = j
        elif is_cjk(text[i]):
            units.append((text[i], 2))
            i += 1
        elif text[i] in '，。、；：！？）】》“…':
            units.append((text[i], 2))
            i += 1
        else:
            j = i
            while j < n and not text[j].isspace() and not is_cjk(text[j]) \
                    and text[j] not in '，。、；：！？）】》“…':
                j += 1
            w = 0
            for c in text[i:j]:
                if bank and c in bank.map:
                    w += sum(disp_w(x) for x in bank.map[c])
                else:
                    w += disp_w(c)
            units.append((text[i:j], w))
            i = j
    lines, cur, cw = [], [], 0
    for u, w in units:
        if u == '' or u.isspace():
            if cw:
                cur.append(u)
                cw += w
            continue
        if cw and cw + w > width:
            if cur and cur[-1][-1] in '（【《「『“([{':
                head = cur[:-1]
                line = ''.join(head).rstrip()
                lines.append(line)
                cur = [cur[-1], u]
                cw = disp_w(cur[0]) + w
            else:
                lines.append(''.join(cur).rstrip())
                if u[0] in '，。、；：！？）】”’,.;:!?)]}':
                    cur = [u]
                else:
                    cur = [u]
                cw = w
        else:
            cur.append(u)
            cw += w
    if cur:
        lines.append(''.join(cur).rstrip())
    return '\n'.join(lines)


def process_text(raw, opts, bank):
    """核心：一段粘连文本 → tokens → 分组 → 渲染(不含 restore)。"""
    prot, bank = protect(raw, bank)
    prot = re.sub(r'[ \t]+', ' ', prot).strip()
    sents = split_sentences(prot)
    toks = []
    for s in sents:
        toks.extend(classify(s, opts))
    units = group(toks, opts)
    out = render_units(units, opts, bank)
    if opts.pangu:
        out = pangu(out)
    return out


RE_CHAPTER = re.compile(r'^(第[' + CN_NUM + r'0-9]+(?P<t>[章篇卷节部分讲条]))[ \u3000]+'
                        r'(?P<title>[^ 。；：！？.!?]{1,24})(?=[ \u3000]|$)')
RE_DOTNUM = re.compile(r'^(?P<num>\d+(?:\.\d+)+)\.?[ \u3000]+'
                       r'(?P<title>[^ 。；：！？.!?]{1,24})(?=[ \u3000]|$)')


def try_section_glue(sent):
    """'第一章 项目背景 正文…' / '3.1 数据预处理 正文…' → (标题, 层级, 正文)"""
    lvl = None
    m = RE_CHAPTER.match(sent)
    if m:
        lvl = 1 if m.group('t') in ('章', '篇', '卷') else 2
    else:
        m = RE_DOTNUM.match(sent)
        if m:
            lvl = min(1 + m.group('num').count('.'), 4)
    if not m:
        return None
    rest = sent[m.end():].strip()
    if len(rest) < 2:
        return None
    return sent[:m.end()].strip(), lvl, rest


def classify(sent, opts):
    toks = []
    if opts.headings:
        lvl = heading_level(sent)
        if lvl:
            return [{'kind': 'heading', 'level': lvl, 'text': sent}]
        g2 = try_section_glue(sent)
        if g2:
            out = [{'kind': 'heading', 'level': g2[1], 'text': g2[0]}]
            for s2 in split_sentences(g2[2]):
                out.extend(classify_plain(s2, opts))
            return out
        g = try_glue_heading(sent)
        if g:
            head, rest = g
            out = [{'kind': 'heading', 'level': 2, 'text': head}]
            rest = rest.strip()
            for s2 in split_sentences(rest):
                out.extend(classify_plain(s2, opts))
            return out
    return classify_plain(sent, opts)


def classify_plain(sent, opts):
    if opts.lists:
        lead, items = split_enum(sent)
        if items:
            toks = []
            if lead:
                toks.append({'kind': 'sent', 'text': lead})
            for (n, style, txt) in items:
                toks.append({'kind': 'li', 'num': n, 'style': style, 'text': txt})
            return toks
    return [{'kind': 'sent', 'text': sent}]


def group(toks, opts):
    units, para = [], []

    def flush():
        if para:
            units.append({'kind': 'para', 'sents': list(para)})
            del para[:]

    for t in toks:
        if t['kind'] == 'heading':
            flush()
            units.append({'kind': 'heading', 'level': t['level'], 'text': t['text']})
            continue
        if t['kind'] == 'li':
            flush()
            if units and units[-1]['kind'] == 'list':
                units[-1]['items'].append(t)
            else:
                units.append({'kind': 'list', 'items': [t]})
            continue
        s = t['text']
        if para and should_break(s, para, opts):
            flush()
        para.append(s)
    flush()
    return units


def should_break(s, para, opts):
    plen = sum(len(x) for x in para)
    if MARKER_STRONG.match(s) and plen >= 40:
        return True
    if MARKER_WEAK.match(s) and plen >= 260:
        return True
    if opts.cohesion > 0 and plen >= 180 and len(s) >= 25:
        if cohesion(s, para) < opts.cohesion:
            return True
    return False


def render_units(units, opts, bank):
    pieces = []
    for u in units:
        if u['kind'] == 'heading':
            lvl = min(max(u['level'], 1), 6)
            text = u['text'].rstrip('：:')
            pieces.append('#' * lvl + ' ' + text if opts.headings else text)
        elif u['kind'] == 'list':
            lines = []
            for it in u['items']:
                marker = '%d. ' % it['num'] if it['style'] == 'num' else '- '
                body = marker + u2text(it['text'], opts, bank, marker)
                lines.append(body)
            pieces.append('\n'.join(lines))
        else:
            pieces.append(join_para(u['sents'], opts, bank))
    return '\n\n'.join(pieces)


def u2text(sent_text, opts, bank, marker):
    prot, bank = protect(sent_text, bank)
    sents = split_sentences(re.sub(r'[ \t]+', ' ', prot).strip())
    if opts.mode == 'sentence':
        out = '\n'.join(sents)
    elif opts.mode == 'width':
        out = wrap_display(join_sents(sents), opts.width, bank)
    else:
        out = join_sents(sents)
    if opts.pangu:
        out = pangu(out)
    return out


def join_para(sents, opts, bank):
    if opts.mode == 'sentence':
        return '\n'.join(sents)
    if opts.mode == 'width':
        return wrap_display(join_sents(sents), opts.width, bank)
    return join_sents(sents)


# ---------------- 文档级块解析 ----------------

RE_FENCE = re.compile(r'^( {0,3})(`{3,}|~{3,})(.*)$')
RE_HEADING = re.compile(r'^ {0,3}#{1,6}\s+\S')
RE_HR = re.compile(r'^ {0,3}((-\s*){3,}|(\*\s*){3,}|(_\s*){3,})$')
RE_TABLE = re.compile(r'^ *\|')
RE_LISTLINE = re.compile(r'^ {0,3}([-*+]|\d{1,3}[.)])(\s+\S|$)')
RE_HTML = re.compile(r'^ *<[a-zA-Z/!]')
RE_INDENT = re.compile(r'^(?: {4}|\t)\S')


def format_document(text, opts, is_nested=False):
    text = text.replace('\u00a0', ' ').replace('\u200b', '').replace('\ufeff', '')
    lines = text.replace('\r\n', '\n').replace('\r', '\n').split('\n')
    n = len(lines)
    pieces = []
    i = 0

    # front-matter
    if not is_nested and lines and lines[0].strip() == '---':
        j = 1
        while j < n and lines[j].strip() != '---':
            j += 1
        if j < n:
            pieces.append('\n'.join(lines[:j + 1]))
            i = j + 1

    # 收集段落块（供 LLM 模式批量处理）
    parsed = []  # (kind, payload)
    while i < n:
        line = lines[i]
        if not line.strip():
            i += 1
            continue
        m = RE_FENCE.match(line)
        if m:
            fence = m.group(2)[0] * len(m.group(2))
            seg = [line]
            i += 1
            while i < n:
                seg.append(lines[i])
                if lines[i].strip().startswith(fence) and set(lines[i].strip()) - set(fence) == set():
                    i += 1
                    break
                i += 1
            parsed.append(('code', '\n'.join(seg)))
            continue
        if RE_HEADING.match(line) or RE_HR.match(line):
            parsed.append(('raw', line.rstrip()))
            i += 1
            continue
        if RE_TABLE.match(line):
            seg = []
            while i < n and lines[i].strip() and (RE_TABLE.match(lines[i]) or re.match(r'^ *[-: |]+$', lines[i])):
                seg.append(lines[i].rstrip())
                i += 1
            parsed.append(('raw', '\n'.join(seg)))
            continue
        if RE_HTML.match(line):
            seg = []
            while i < n and lines[i].strip():
                seg.append(lines[i].rstrip())
                i += 1
            parsed.append(('raw', '\n'.join(seg)))
            continue
        if RE_INDENT.match(line):
            seg = []
            while i < n and (RE_INDENT.match(lines[i]) or not lines[i].strip()):
                seg.append(lines[i].rstrip('\n'))
                i += 1
            while seg and not seg[-1].strip():
                seg.pop()
            parsed.append(('code', '\n'.join(seg)))
            continue
        if line.lstrip().startswith('>'):
            seg = []
            while i < n and lines[i].lstrip().startswith('>'):
                seg.append(re.sub(r'^\s*>\s?', '', lines[i]))
                i += 1
            parsed.append(('quote', seg))
            continue
        if RE_LISTLINE.match(line):
            items = []
            while i < n and lines[i].strip():
                if RE_LISTLINE.match(lines[i]):
                    mm = re.match(r'^( {0,3})([-*+]|\d{1,3}[.)])(\s+|$)(.*)$', lines[i])
                    marker = mm.group(1) + mm.group(2) + ' '
                    body = [mm.group(4)]
                    i += 1
                    while i < n and re.match(r'^\s{2,}\S', lines[i]):
                        body.append(lines[i].strip())
                        i += 1
                    items.append((marker, ' '.join(x for x in body if x)))
                else:
                    break
            parsed.append(('list', items))
            continue
        # 普通段落块
        seg = []
        while i < n and lines[i].strip():
            nxt = lines[i]
            if RE_FENCE.match(nxt) or RE_HEADING.match(nxt) or RE_HR.match(nxt) \
                    or RE_TABLE.match(nxt) or RE_HTML.match(nxt) \
                    or nxt.lstrip().startswith('>') or RE_LISTLINE.match(nxt):
                if seg:
                    break
            seg.append(nxt)
            i += 1
        parsed.append(('para', seg))

    # LLM 批量处理段落
    llm_results = None
    if opts.llm and not is_nested:
        blobs = [join_lines(b[1]) for b in parsed if b[0] == 'para']
        if blobs:
            llm_results = llm_format(blobs, opts)

    bank = Bank()
    pi = 0
    for kind, payload in parsed:
        if kind in ('code', 'raw'):
            pieces.append(payload)
        elif kind == 'quote':
            inner = format_document('\n'.join(payload), opts, is_nested=True).strip('\n')
            quoted = '\n'.join(('>' if not l else '> ' + l) for l in inner.split('\n'))
            pieces.append(quoted)
        elif kind == 'list':
            lines_out = []
            for marker, body in payload:
                prot, bank = protect(join_lines([body]), bank)
                sents = split_sentences(re.sub(r'[ \t]+', ' ', prot).strip())
                if opts.mode == 'sentence':
                    btxt = '\n'.join(sents)
                elif opts.mode == 'width':
                    btxt = wrap_display(join_sents(sents), opts.width, bank)
                else:
                    btxt = join_sents(sents)
                if opts.pangu:
                    btxt = pangu(btxt)
                cont = ' ' * len(marker)
                lines_out.append(marker + btxt.replace('\n', '\n' + cont))
            pieces.append('\n'.join(lines_out))
        else:  # para
            if llm_results is not None and pi < len(llm_results) and llm_results[pi]:
                pieces.append(llm_results[pi].strip())
            else:
                pieces.append(process_text(join_lines(payload), opts, bank))
            pi += 1

    result = '\n\n'.join(p for p in pieces if p.strip())
    result = restore(result, bank)
    result = re.sub(r'\n{3,}', '\n\n', result)
    lines_out = [l.rstrip() for l in result.split('\n')]
    return '\n'.join(lines_out).strip('\n') + '\n'


# ---------------- 可选 LLM 辅助 ----------------

LLM_SYSTEM = (
    '你是 Markdown 排版引擎。输入是若干粘连/排版混乱的文本块，块之间用形如 ===[BLOCK i]=== 的分隔行标记。'
    '请对每个块：1) 按语义分句换行（每句一行）；2) 按语义把内容分成段落（段间空行）；'
    '3) 识别其中的小标题并转为 #/## 标题，识别编号项并转为 markdown 列表；'
    '4) 严禁增加、删除、改写任何实质内容；保留原有行内代码、链接等标记。'
    '输出只包含排版后的各块，每块前原样输出对应的 ===[BLOCK i]=== 分隔行。')


def llm_format(blobs, opts):
    key = os.environ.get('MD_LLM_API_KEY') or os.environ.get('OPENAI_API_KEY')
    if not key:
        sys.stderr.write('[mdflow] --llm 需要环境变量 OPENAI_API_KEY 或 MD_LLM_API_KEY，回退规则引擎\n')
        return None
    base = os.environ.get('MD_LLM_BASE_URL', 'https://api.openai.com/v1').rstrip('/')
    model = os.environ.get('MD_LLM_MODEL', 'gpt-4o-mini')
    body = []
    prompt_parts = []
    for idx, b in enumerate(blobs):
        tag = '===[BLOCK %d]===' % idx
        prompt_parts.append(tag + '\n' + b)
        body.append(tag)
    user = '\n\n'.join(prompt_parts)
    payload = json.dumps({
        'model': model,
        'temperature': 0,
        'messages': [
            {'role': 'system', 'content': LLM_SYSTEM},
            {'role': 'user', 'content': user},
        ],
    }).encode('utf-8')
    req = urllib.request.Request(
        base + '/chat/completions', data=payload,
        headers={'Content-Type': 'application/json', 'Authorization': 'Bearer ' + key})
    try:
        with urllib.request.urlopen(req, timeout=120) as resp:
            data = json.loads(resp.read().decode('utf-8'))
        content = data['choices'][0]['message']['content']
    except Exception as e:  # noqa
        sys.stderr.write('[mdflow] LLM 调用失败(%s)，回退规则引擎\n' % e)
        return None
    results = [None] * len(blobs)
    cur_idx, buf = None, []

    def flush():
        if cur_idx is not None and buf:
            txt = '\n'.join(buf).strip()
            if txt:
                results[cur_idx] = txt

    for ln in content.split('\n'):
        m = re.match(r'^\s*===\[BLOCK (\d+)\]===\s*$', ln)
        if m:
            flush()
            cur_idx = int(m.group(1))
            buf = []
        elif cur_idx is not None:
            buf.append(ln)
    flush()
    ok = sum(1 for r in results if r)
    if ok < len(blobs):
        sys.stderr.write('[mdflow] LLM 覆盖了 %d/%d 块，缺失部分用规则引擎补齐\n' % (ok, len(blobs)))
    return results


# ---------------- CLI ----------------

def read_input(path):
    if path == '-':
        return sys.stdin.read()
    with open(path, 'r', encoding='utf-8') as f:
        return f.read()


def main(argv=None):
    ap = argparse.ArgumentParser(
        prog='mdflow', description='语义感知的 Markdown 自动重排（分句/分段/标题/列表）')
    ap.add_argument('input', nargs='?', default='-', help='输入文件，默认 stdin（可用 - 表示）')
    ap.add_argument('-o', '--output', help='输出文件，默认 stdout')
    ap.add_argument('-i', '--in-place', action='store_true', help='原地修改输入文件')
    ap.add_argument('--mode', choices=['sentence', 'width', 'join'], default='sentence',
                    help='sentence=每句一行(默认); width=按宽度折行; join=段落合成一行')
    ap.add_argument('--width', type=int, default=76, help='width 模式的行宽 (默认76)')
    ap.add_argument('--cohesion', type=float, default=0.12,
                    help='主题连贯度分段阈值，越小越不易拆分，0=关闭 (默认0.12)')
    ap.add_argument('--pangu', action='store_true', help='中英文之间自动加空格')
    ap.add_argument('--no-headings', dest='headings', action='store_false', help='不识别/转换标题')
    ap.add_argument('--no-lists', dest='lists', action='store_false', help='不从文本中拆分编号列表')
    ap.add_argument('--llm', action='store_true', help='用 OpenAI 兼容 API 做深度语义分段(见文件头环境变量)')
    ap.add_argument('--diff', action='store_true', help='打印 unified diff 而不是结果')
    ap.add_argument('--check', action='store_true', help='仅检查是否需要格式化，需要则退出码 1')
    ap.set_defaults(headings=True, lists=True)
    opts = ap.parse_args(argv)

    if opts.input == '-' and sys.stdin.isatty():
        ap.print_help(sys.stderr)
        return 2
    text = read_input(opts.input)
    formatted = format_document(text, opts)

    if opts.check:
        if text.rstrip('\n') == formatted.rstrip('\n'):
            return 0
        sys.stderr.write('%s 需要格式化\n' % (opts.input if opts.input != '-' else '<stdin>'))
        return 1
    if opts.diff:
        d = difflib.unified_diff(text.splitlines(), formatted.splitlines(),
                                 'a/' + str(opts.input), 'b/' + str(opts.input), lineterm='')
        out = '\n'.join(d) + '\n' if d else ''
        sys.stdout.write(out)
        return 0
    if opts.in_place:
        if opts.input == '-':
            ap.error('-i 需要指定文件')
        with open(opts.input, 'w', encoding='utf-8') as f:
            f.write(formatted)
        return 0
    if opts.output:
        with open(opts.output, 'w', encoding='utf-8') as f:
            f.write(formatted)
    else:
        sys.stdout.write(formatted)
    return 0


if __name__ == '__main__':
    sys.exit(main())
