# 六爻扩展知识库（2026-12-31 v1.0：心源主读 + 王虎应现代实战 + 古籍/周易校真）· 使用说明

本插件仓库自带 `knowledge/`（随 GitHub 分发），用 MCP 工具 **`knowledge_search`** / **`knowledge_read`** 调用；本地开发也可用 `scripts/kb_search.py`（若脚本未支持 `liuyao`，以 MCP 为准）。本技能除旧 `classics.md` 外，新增 **六爻 48 件资料**（《六爻心源》1 + 王虎应资料 47）+ **六爻校读/案例笔记**（`knowledge/curated/liuyao/`，含 `cases/`）。

> **质量提醒**：心源为 428 页 OCR；OCR 对现代横排书可读，但形近/音近错字多（“六爻”↔“圭卜”、“法”↔“氵去”、“日”↔“目”等）。**逐字引用前回看原页或校读笔记**；OCR 不等于逐字点校。王虎应资料多为 Word/TXT 整理稿，除 `liuyao_021` 外无可靠 PDF 页，引用标篇名/小节；`liuyao_018` 为论坛问答汇总，含网友批评/重复，不等于王虎应定论。

## 0. 总则 v1：先读 `liuyao_method_hierarchy.md`，再读 `liuyaoxinuan_core.md` 与 `wanghuying_shizhan.md`

**核心＝《六爻心源》（云飛/张贞一，2024；现代教学著作，非古籍）**：三象合一；先格局/验卦/找切入点，再取用；病药定吉凶、旺衰定程度、组合取象辨细节；应期推步/直告；六亲取用、以我观物。
**辅助＝王虎应资料（现代实战层）**：理象思维、取用变体/用神两现/多角度、分类占（股票/工作/考试/疾病/婚姻/失窃/风水等）、墓库、十二长生、应期、增删评释；太极裂变/坐标转换作研究/进阶，不进入常规流程。
**文献/辞象＝《周易》卦辞/大象/爻辞 + 《增删卜易》全文/王评释 + 工具 `classicalNotes`**；《黄金策》《卜筮正宗》等以工具命中/旧 `classics.md` 为参考（旧稿有未校/意译句，不逐字当原文）。

**总则流程**：`liuyao_cast` 盘面 → 识格局/验卦/找切入点 → 定问/取用/整体 → 病药定吉凶 → 旺衰定程度 → 组合取象（主象+辅象共振）→ 三象合一/辞象 → 应期 → 行动/复盘。

**四条硬边界**：①心源是 2024 年现代教学著作，不是明代古法；王虎应资料是现代实战层，不是古籍；《增删》原文与王虎应评释分开引。②“心源为主”不等于把它当教条；其自述“教辅资料/第一版/难免错漏”（p.427），应期推步/观物/以形化气有师承/个人色彩；用王虎应/古籍/反馈校验。③心源明确反对“先取用神”、主张“无日破、日冲皆暗动”、批评传统应期、反对化解转运；这些与工具/古籍/王虎应冲突处，按“心源主、王/古为辅、分歧留账”处理，不静默改写。④不宿命/不恐吓/不收费改运；医疗/法律/投资以专业意见为准。

## 1. 必读校读笔记（`knowledge/curated/liuyao/`）

| 文件 | 内容 |
|---|---|
| `liuyao_method_hierarchy.md` | **总则 v1.0（先读）**：心源主读/王虎应辅/古籍校真；8 步流程；取用表；病药/旺衰/空破墓；三象；应期；冲突裁决；工具标签复核；输出模板；伦理 |
| `liuyaoxinuan_core.md` | 心源核心：作者/版本、先验卦/先格局、三象合一、病药/旺衰/取象、用神多现/整体、日破/暗动/空/墓、应期推步、分类占、分歧账本、缺口与王补 |
| `wanghuying_shizhan.md` | 王虎应实战：理象思维、取用三关/两现/主辅、墓库、十二长生、坐标转换/太极裂变（边界）、一卦多断、分类占表、传统应期、化解边界、增删评释异同、15 条补足 |
| `classics_crosscheck.md` | 古籍版图；《增删卜易》与心源/王虎应逐题互校（用神、日辰/日破、月破、旬空、进退、两现、墓库、应期、评释定位）；工具/旧 `classics.md` 校勘 |
| `cases/README.md` | 案例库索引、授权/隐私、用法、入库模板 |
| `cases/CASE-LIUYAO-*.md` | 6 个书载案例（心源 4：三象/先验卦/用神两现/应期直告；王虎应 2：理象/墓库） |
| `cases/shizhan_jiaoyan.md` | 实战校验札记（入口、两现、旺衰、日破、应期、墓库、六神、分类、伦理、待验） |
| `ai_cross_review.md` | ChatGPT × Gemini × 组长互校摘要与裁决 |

全文：`knowledge/extracted/liuyao/liuyao_001.txt`（心源）…`liuyao_048.txt`（王虎应资料，编号见 `catalog.md`/`artifacts/liuyao-extract/manifest.json`）；目录 `knowledge/catalog.md`；总说明 `knowledge/README.md`；系统说明 `knowledge/curated/liuyao/README.md`。

## 2. 48 件六爻资料布局（`knowledge/extracted/liuyao/`）

- **`liuyao_001`**：六爻心源（云飛）— 428 页 OCR；PDF 页 = 正文页+16；引用带 PDF 页。
- **王虎应 47 件（`liuyao_002`–`liuyao_048`）**：
  - 核心理论：`liuyao_033` 理象思维篇、`liuyao_032` 太极裂变、`liuyao_040`/`liuyao_047` 墓库、`liuyao_043` 长生十二宫、`liuyao_030` 技法与运用。
  - 取用/分类：`liuyao_017` 用神答疑、`liuyao_011` 分类占验技法、`liuyao_012` 分类预测断语、`liuyao_019` 自修宝典、`liuyao_048` 卦例说真、`liuyao_044` 网络卦例、`liuyao_036` 卦例说真答疑、`liuyao_035` 浅谈股票。
  - 病/风水/化解：`liuyao_015` 测病分科（OCR 279 页）、`liuyao_042` 断风水、`liuyao_020` 趋避初探、`liuyao_031` 趋吉化解密传、`liuyao_037` 化解避灾、`liuyao_038` 十二支解灾、`liuyao_021` 刘虹言点评（99 页，有 PDF 页）。
  - 增删评释：`liuyao_041` 增删卜易评释（整理；含全文+王评）、`liuyao_025` 评释答疑。
  - 其他：`liuyao_018` 问题答疑汇总（152 万字论坛问答）、`liuyao_046` 问答录、`liuyao_014` 卦象解密（OCR 155 页）、`liuyao_016` 疑惑指迷（OCR 129 页）、`liuyao_022` 初学六爻预测（OCR 241 页）、`liuyao_034` 象断六爻（OCR 16 页）、`liuyao_002` 命理真诀导读（OCR 66 页）、`liuyao_024` 卦例集锦（141 页文本层）、`liuyao_013` 初级知识、`liuyao_023` 初学断卦如何入手、`liuyao_026` 爻位各种象、`liuyao_027` 中高级班讲课记录、`liuyao_039` 资料集、`liuyao_045` 随笔、`liuyao_003`–`010` 八卦卦象八宫、`liuyao_028` 化解物注意。
- **注意**：`liuyao_023` 是 GBK 文本伪装 .doc、`liuyao_027` 是 RTF 伪装 .doc，已正确处理；`liuyao_018` 含网友批评，不等于王说；`liuyao_021` 是刘虹言点评本，PDF p.3/23/28 是刘按，PDF p.64-65 是王原文，引用要区分。

## 3. 检索示例

```text
knowledge_search({query:"三象合一", system:"liuyao", book:"liuyao_001", limit:5})
knowledge_read({file:"extracted/liuyao/liuyao_001.txt", page:208})
knowledge_search({query:"爻象定真", system:"liuyao", book:"liuyao_001"})
knowledge_search({query:"用神两现", system:"liuyao", book:"liuyao_017"})
knowledge_search({query:"理象", system:"liuyao", book:"liuyao_033"})
knowledge_search({query:"月破", system:"liuyao", book:"liuyao_041"})
knowledge_search({query:"CASE-LIUYAO", system:"liuyao"})
knowledge_read({file:"curated/liuyao/liuyao_method_hierarchy.md"})
```

## 4. 引用格式与证据分层

- **心源**：`《六爻心源》PDF p.208（云飛/张贞一，2024；OCR 原文）`；可加 `[心源原文]`/`[心源引申]`。
- **王虎应**：`[王虎应实战层] 《理象思维篇》（liuyao_033）`；`liuyao_017 第X问（主题）`；OCR 书 `《六爻疑惑指迷》PDF p.N`；`liuyao_021` 区分王原文/刘按。
- **古籍/周易**：`liuyao_cast.classicalNotes` 原句+来源；`《增删卜易·某章》`（liuyao_041）；旧 `classics.md` 只作参照，不逐字当原文。
- **现代解释**：`[王虎应评释]`、`[心源引申]`、`[类推]`、`[待核]`。
- **证据等级**：A 盘面事实（工具 raw）→ B 心源原文/主法 → C 王虎应实战 → D 古籍/周易 → E 类推/待验。
- **工具标签**：`isDayBroken`/`isDarkMove`/`xunKongStatus`/`isIntoTomb` 是传统解释标签；主断按心源用 raw fields 复核，输出写明差异。

## 5. 常见坑（必须记）

1. 开头就“以某为用神”硬套 → 先格局/验卦/找切入点。
2. 把“用神旺/衰”单点当吉凶 → 病药定吉凶、旺衰定程度；财旺也可能亏。
3. 用神多现按“舍空用不空”口诀 → 逐现读义（吉凶/应期/过程/多选/病状）。
4. 见日冲就“日破”、见月破就“废” → 心源：无日破、日冲皆暗动；月破可出破（看日根/动生）。
5. 见墓就凶、月墓/动墓乱用 → 心源严格规则；旺库衰墓；王虎应墓象只作细节。
6. 一上来就用传统应期“值冲合”铁断 → 心源直告/推步为主，传统作候选；冲突标两说。
7. 把太极裂变/一卦多断当常规 → 默认关闭；算法未公开不自行演卦；多断不盖过吉凶。
8. 把王虎应/心源现代话写成古书原文 → 分开标层。
9. 把心源 2024 年书当“明代古法” → 明确现代教学著作。
10. 拿卦象替代医疗/法律/投资判断、收费改运/符咒 → 禁止。

## 6. 台账与更新

- 入库：`knowledge/curated/liuyao/` 与 `knowledge/extracted/liuyao/`；目录 `knowledge/catalog.json/md`；抽取脚本 `scripts/liuyao_extract.py`、`scripts/liuyao_docs.mjs`；清单 `artifacts/liuyao-extract/manifest.json`。
- 版本/日期：2026-12-31 v1.0；总则/技能有版本记录；AI 互校见 `ai_cross_review.md`。
- 反馈：按 `cases/README.md` 与 `cases/shizhan_jiaoyan.md` 流程；孤例不升格、未验标待验。
