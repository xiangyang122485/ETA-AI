# 大六壬扩展知识库（2026-12-27 全量补全）· 使用说明

本插件仓库自带 `knowledge/`：三书库 254 件书的 OCR/全文、校读笔记与总目录，随 GitHub 仓库一起分发。优先通过 MCP 工具 **`knowledge_search`**（关键词/正则检索，返回文件、PDF 页、行号、片段）和 **`knowledge_read`**（按文件+页码读原文）调用；本地开发也可在工作区根目录运行 `scripts/kb_search.py`。解课引用其中的校读笔记与全文时，视为**比旧 `classics.md` 更高优先级的原文依据**。

> **质量提醒**：全量 OCR 同时包含现代横排书与古籍竖排/刻本；Windows OCR 对现代横排效果较好，对繁体竖排、手稿、古刻本会有较多错字和串行。检索到竖排/古本内容时，只能作线索，逐字引用前必须回看原书页或 `classics.md`/校读笔记；不要把乱码当原文。

## 1. 校读笔记（`knowledge/curated/daliuren/`，优先读）

| 文件 | 内容 |
|---|---|
| `rngui_core.md` | 郭子晟《壬归》真本核心：四课益气/脱气/损气/制气、用神内外与应期、三传递生递克/全财全鬼/朝日夹定、天将类神、八煞；PDF 页 = 于公《〈壬归〉校译释论》199 页本 |
| `cuiyan_jiuzongmen_bianfei.md` | 《六壬粹言》九宗门原文（p.16–21）、**辨非十则**（p.10–11）、八门归属校勘 |
| `bifafu_100.md` | 《毕法赋》全 50 偶句/百法原文（逐句编号、原书页） |
| `README.md` | 本系统知识库总说明与全部书目范围 |

全文在 `knowledge/extracted/daliuren/`：除原有的 12 篇外，新收《大六壬指南》《御定六壬直指》上下册、三本《图解六壬大全》、《六壬大全》《大六壬断案新编》《壬占汇选》《袖里乾坤》《壬归精校本》《六壬寻源编》《大六壬集应钤》等 113 件（共约 1.47 万页 OCR/抽取）；完整清单见 `knowledge/catalog.md`。

## 2. 三条必须知道的校勘

1. **「占断八门」不是《壬归》原文**：本库《壬归》无“先锋门、值事门……”段落；它是后世通行教学口诀（出处待考）。引用时只能写“通行八门说”，不能写“《壬归》云”。
2. **旧 `classics.md` 的九宗门/毕法“原句”多为整理转述**，且「三传递克」应为「三传**互克**」。九宗门以 `cuiyan_jiuzongmen_bianfei.md` 为准；毕法以 `bifafu_100.md` 为准；壬归以 `rngui_core.md` 为准。
3. **工具口径**：中气换将、甲戊庚牛羊、归家计克涉害 = 与《六壬粹言·辨非十则》相近的通行取法；遇到“土墓用辰还是戌”“行年按丙寅还是按旬首”“昼夜贵人按卯酉还是按日出”等分歧，先说明采用《六壬粹言》/当前工具配置，不混用。
4. **`daliuren_cast.classicalNotes` 的来源标记**：来源带「（通行整理，非原文逐字）」的是旧版归纳，只能当课义/白话参考，不能作原句引用；来源为《壬归》校译释论或 `knowledge/curated/daliuren/` 原文块的，才可按原文引用。工具已将旧误归的“八门”改为《壬归》卷一日课/辰课主客原句。

## 3. 检索

优先用 MCP 工具（对话中直接让 Agent 调）：

```js
knowledge_search({ query: "三传递生", system: "daliuren", limit: 8 })
knowledge_read({ file: "extracted/daliuren/liuren_cuiyan.txt", page: 20 })
```

也保留本地脚本：在工作区根目录 `python scripts/kb_search.py --query "三传递生" --system daliuren`。输出 `[文件] p.页码：…`；页码是 PDF 页（见文件头 source_pdf）。

## 4. 在解课中的用法（推荐顺序）

1. 先照主规程调用 `daliuren_cast`（或 `mcp__divination__daliuren_cast`），拿盘面数据（有 `show_html`/`show_widget` 时渲染 `widgetHtml`，否则展示 `plainTextBoard`）与 `fourLessons`、`jiuZongMen`、`patterns`、`classicalNotes`、`nianMing`；
2. 四课主客看 `rngui_core.md` 的益气/脱气/损气/制气/交克/互合/覆墓；
3. 九宗门看 `cuiyan_jiuzongmen_bianfei.md` 的定义 + tool 的 `derivation`；不要背错课名；
4. 三传初终、递生递克、全财全鬼、朝日夹定，照《壬归》原文讲；
5. 毕法/课体只作“附加证据”，引 `bifafu_100.md` 原句；不脱离四课三传、天将、年命单独断；
6. 现代白话与行动建议仍按旧规程（2–3 条可执行、不恐吓）。

> 引用规范：原文块带「《壬归》校译释论 PDF p.X」「《六壬粹言》PDF p.X」「《毕法赋》第 N 偶句」；现代“白话/要义”只能转述，不能说成原句。生时课（如 1996 男命）只作出生瞬间的式盘取象，不是命盘。
