#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""mdflow 自测: python3 tests.py"""

import sys

sys.path.insert(0, '.')
import mdflow as M


class O(object):
    def __init__(self, **kw):
        self.mode = 'sentence'
        self.width = 76
        self.cohesion = 0.12
        self.pangu = False
        self.headings = True
        self.lists = True
        self.llm = False
        self.__dict__.update(kw)


def run():
    fails = []

    def check(name, cond):
        print(('PASS' if cond else 'FAIL'), name)
        if not cond:
            fails.append(name)

    # 1. 中文粘连句子自动换行
    out = M.format_document('深度学习取得进展。卷积神经网络表现优异。', O())
    check('1 中文分句', out == '深度学习取得进展。\n卷积神经网络表现优异。\n')

    # 2. 段内硬换行先接合再分句
    out = M.format_document('深度学习在近年\n取得了巨大进展。卷积网络表现优\n秀。', O())
    check('2 接合硬换行', out == '深度学习在近年取得了巨大进展。\n卷积网络表现优秀。\n')

    # 3. 过渡词分段
    blob = ('系统采用了缓存机制，命中率显著提升。这一机制通过预热策略实现，'
            '有效降低了数据库压力。另一方面，日志系统的改造也提上日程，'
            '运维团队计划在下个月完成灰度发布与全量切换的准备工作安排。')
    out = M.format_document(blob, O())
    check('3 过渡词分段', '\n\n' in out and any(l.startswith('另一方面') for l in out.split('\n')))

    # 4. 编号列表拆分
    out = M.format_document('处理流程如下：1. 收集数据 2. 清洗数据 3. 划分数据集', O())
    check('4 编号列表', '\n1. 收集数据\n2. 清洗数据\n3. 划分数据集' in out)

    # 5. 标题识别（数字编号 + 第X章 + 粘连小标题）
    out = M.format_document('第一章 项目背景 本系统用于测试。3.1 数据预处理 数据质量影响效果。'
                            '数据层设计 PostgreSQL作为主数据库承担事务处理与数据分析任务。', O())
    check('5a 第X章标题', '# 第一章 项目背景' in out or '## 第一章 项目背景' in out)
    check('5b 3.1标题', '## 3.1 数据预处理' in out)
    check('5c 粘连小标题', '## 数据层设计' in out)

    # 6. 小数/缩写不误分句
    out = M.format_document('命中率92.5%。Mr. Chen 在 e.g. 2023 年提出建议。See Smith et al. 2020 for details.', O())
    check('6a 小数不断句', '92.5%' in out)
    check('6b 缩写不断句', any('Mr. Chen' in l and 'e.g.' in l for l in out.split('\n')))

    # 7. 代码块/表格原样透传
    src = '说明文字挤在一起。第二句也在。\n```sql\nSELECT a.b  FROM t\n  WHERE x > 3.14; -- 不动\n```\n| a | b |\n| - | - |\n| 1 | 2 |\n'
    out = M.format_document(src, O())
    check('7a 代码块保留', 'SELECT a.b  FROM t\n  WHERE x > 3.14; -- 不动' in out)
    check('7b 表格保留', '| a | b |\n| - | - |\n| 1 | 2 |' in out)

    # 8. 行内代码/链接不被切断
    out = M.format_document('运行`npm install && npm run build`命令完成构建。详见[文档首页](https://example.com/docs)。', O())
    check('8 原子片段完整', '`npm install && npm run build`' in out and '[文档首页](https://example.com/docs)' in out)

    # 9. blockquote 内部处理
    out = M.format_document('> 引用第一句。引用第二句。', O())
    check('9 引用块', out.strip() == '> 引用第一句。\n> 引用第二句。')

    # 10. 列表项保留且内部换行
    src = '- 列表项一。这是第二句。\n- 列表项二\n'
    out = M.format_document(src, O())
    check('10 列表项', out == '- 列表项一。\n  这是第二句。\n- 列表项二\n')

    # 11. width 模式
    out = M.format_document('这是一段比较长的中文文本用于测试按显示宽度进行折行的效果，看看是否能够满足基本的排版需求以及宽度控制是否准确合理。',
                            O(mode='width', width=40))
    check('11 width折行', all(sum(M.disp_w(c) for c in l) <= 42 for l in out.strip().split('\n')))

    # 12. join 模式合成一行
    out = M.format_document('第一句话。第二句话。', O(mode='join'))
    check('12 join模式', out == '第一句话。第二句话。\n')

    # 13. pangu 中英文空格
    out = M.format_document('使用python编写脚本。', O(pangu=True))
    check('13 pangu', out == '使用 python 编写脚本。\n')

    # 14. 幂等性
    with open('samples/sample_dirty.md', encoding='utf-8') as f:
        dirty = f.read()
    one = M.format_document(dirty, O())
    two = M.format_document(one, O())
    check('14 幂等', one == two)

    # 15. 英文句子
    out = M.format_document('The system uses React for the frontend. It achieves 95.3% accuracy. However, the team decided to postpone the release.', O())
    check('15 英文分段/分句', out.count('\n') >= 2)

    # 16. 已有 markdown 标题不动
    out = M.format_document('## 已有标题不被动过\n正文一段。第二句。', O())
    check('16 保留标题', '## 已有标题不被动过' in out)

    print('\n%d/%d passed' % (16 - len(fails), 16))
    return 1 if fails else 0


if __name__ == '__main__':
    sys.exit(run())
