---
name: template-import
version: 1.0.0
agent_created: true
description: Bulk-enter handwritten sample inventories into Freezer's sample registration workbook (cell, virus, primer, plasmid, bacteria, antibody sheets). Use for sample registration from photos or lists, clone-number completion, primer-sequence backfill, correction diff-and-write-back, and rebuilding batches against a new template. Delivers a working copy plus a correction copy kept in sync and records lessons in references/迭代日志.md.
display_name: 样本登记模板导入
display_name_en: Sample registration workbook import
description_zh: 把「手写样本盘点 / 散装清单」批量录进 Freezer 样本登记模板的规程，覆盖细胞、病毒、引物、质粒、细菌、抗体六类表。当用户给出盘点照片或清单要求登记、要求补全引物序列与订购日期、交回订正件要求比对回写、或要求按新版模板重建批次时使用。要点：先盘点模板再动笔；照片按行带裁切后再识别；列位一律按字段名映射；产出「底稿 + 订正件」两份，用户下修改指令时两份同步改；每轮从用户订正中收敛规则，写入 references/迭代日志.md。
description_en: Procedure for bulk-entering handwritten sample inventories into a Freezer sample registration workbook, covering cell, virus, primer, plasmid, bacteria and antibody sheets. Use when the user supplies inventory photos or lists for registration, asks to backfill primer sequences and order dates, returns a correction copy for diff-and-write-back, or asks to rebuild a batch against a new template. Key points: inventory the template before writing; crop photos into row bands before recognition; map fields by name rather than column index; deliver two files (working copy + correction copy) and keep both in sync on every change request; converge lessons from each correction round into references/迭代日志.md.
---

# 样本登记模板导入

把纸面上的样本清单，变成能直接导入 Freezer 的登记表。目标不是「录完」，是**一次录对**：位置合法、名称规范、字段不漏、用户只需订正个别字。

## 什么时候用

- 用户给出样本盘点照片（细胞盒 / 菌液 / 引物 / 质粒 / 抗体），要求录进登记模板
- 要求补全引物 `序列`、追溯订购日期
- 用户交回订正件，要求逐格比对并回写
- 要按新版模板重建已有批次

## 加载顺序（按需，不要一次全读）

| 顺序 | 文件 | 何时读 |
|---|---|---|
| 1 | `references/用户约定.md` | **每轮开工先读**——既定口径，避免重复提问 |
| 2 | `references/迭代日志.md` | 每轮开工读**最近 5 条**——上次踩的坑 |
| 3 | `references/rules.md` | 遇到具体判断（位置、克隆号、同上、引物…）时按需查 |
| 4 | `references/常见名称.md` | 名称存疑、形近字、拼写变体时查 |
| 5 | `scripts/*.py` | 需直接改 xlsx / 读 .xls 时调用，不必读入上下文 |

`references/rules.md` 较长，用检索定位：`rg -n "铁律 11" references/rules.md`。

## 流程骨架

1. **盘点模板**：工作表清单、各表表头、位置字典、说明页。列序不可信，按字段名映射。
2. **判类别与容器**：问清容器名、行列数、位置字典编号。不要自拟容器名。
3. **识别**：照片按行带裁切放大再读（先实测行距与行高）；多排版面要分块裁切。
4. **写入**：复制模板 → 写数据 → **清掉所有类型表第 2 行示例** → 标记附属字段（如名称带 `去内` → `内毒素=是`）。
5. **两版交付**：底稿 + 订正件（由助手生成，用户直接改），按固定四段模板回复。
6. **回写订正**：读订正件 → 逐格 diff → 差异回写底稿 → 更新对照表与名称库。

## 铁律索引（全文见 `references/rules.md`）

| # | 一句话 |
|---|---|
| 0 | 先要模板再盘点，路径读不到就报「未找到」 |
| 1 | 手写页按行带裁切，不整图直读 |
| 2 | 列序不一致，只能按字段名映射 |
| 3 | 位置只用 `A1`/`1-1`/`1行1列`，写完正则校验 |
| 4 | 样本名称是硬门禁，为空整行跳过 |
| 5 | 口径从既有实例反推，不自己设计 |
| 6 | 容器名必须问，不许自拟 |
| 7 | 横线、斜杠是「同上」，不是空孔 |
| 8 | 先判缩写还是全称，再查对照表 |
| 9 | 类别先问，别猜表 |
| 10 | 两版制：两份都由助手出；改指令下达时**两份同步改** |
| 11 | 只写克隆号的格子，按「上一完整名」补全 |
| 12 | 一批一文件夹，文件名带「底稿/订正」，靠文件夹+清单认批次 |
| 13 | 先判版式，再判行末数字（数量 vs 克隆号） |
| 14 | 引物批次：序列与订购日期来自用户指定文件夹，按「精确→归一化→模糊→回问」四级匹配 |
| 15 | `日期` 优先订购日期，无则当天或留空；按模板实际列处理 |
| 16 | `备注` 会入库，只写业务事实，推断外置到 CSV/清单 |
| 17 | 第 2 行示例数据必须清干净（除 `位置字典`） |
| 18 | 名称带「去内」→ `内毒素` 填「是」 |

## 交付前自检（逐条过）

- 位置列全部合规，无重复无空缺
- 样本名称非空，分隔符符合用户口径
- `备注` 默认全空；推断只在 CSV 与批次清单
- 日期列已按口径填或留空
- 名称含「去内」的行，`内毒素` 已标「是」
- 所有类型表第 2 行无示例残留
- 底稿与订正件在本次变更字段上一致
- 回复按四段式模板，结尾含四处关键词

## 迭代约定（随使用人演进）

**每轮订正回写后必须收敛一次**，否则同类错误会重复犯：

1. 把 diff 归类：形近字 / 拼写变体 / 大小写 / 前缀缺失 / 符号误读（如 `Δ`→`6`）
2. 名称类 → 追加 `references/常见名称.md`（正确写法 + 常见误写 + 判读要点）
3. 流程类 → 补充 `references/用户约定.md` 或修订 `references/rules.md`
4. **无论哪类，都在 `references/迭代日志.md` 追加一条**（日期 / 批次 / 错几处 / 错在哪类 / 改到哪个文件）
5. 同类错误累计 ≥2 次，升级为铁律或自检项，不能只躺在日志里

日志格式示例（占位内容）：

```text
## YYYY-MM-DD 质粒批次A（N 行）
- 错 2 处，均为符号/缩写误读：`Δ24`→`624`、`NT`→`WT`
- 已补常见名称 2 条；自检项不变
```

## 附带脚本

以下脚本只使用 Python 标准库，临时目录由 `tempfile` 创建并在结束时清理：

| 脚本 | 用途 |
|---|---|
| `scripts/build_from_csv.py` | 从 CSV（`位置,样本名称`）写入模板副本的目标类型表，写入前清空该表旧数据行 |
| `scripts/clean_example_row.py` | 清理未写入类型表第 2 行示例数据；目标表裁掉多余的示例列 |
| `scripts/mark_endo.py` | 质粒表名称以「去内」结尾的行，在 `内毒素` 列填「是」 |
| `scripts/set_cells.py` | 按 `ref=value` 批量设置单元格 |
| `scripts/biff_dump.py` | 极简 BIFF8 `.xls` 读取器，输出指定列的非空行 |
