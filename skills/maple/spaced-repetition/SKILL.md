---
name: spaced-repetition
description: 把课程或笔记拆成可核对的问答卡片，避免模糊问题和一张卡塞多个知识点，并导出 UTF-8 TSV。
license: CC0-1.0
compatibility: 学习材料；导出脚本仅需 Python 标准库
metadata:
  title: 知识卡片与复习材料
  scenario: study
  tags: 记忆卡, Anki, 学习
  language: zh-CN
---

# 知识卡片与复习材料

## 选取可回忆知识

先确认学习目标、现有基础与材料范围。每张卡只考一个明确知识点，问题应包含足够上下文但不给出答案。概念卡、比较卡和操作条件分开；对公式写明变量含义与适用范围。只有材料支持的内容才变成确定答案。

避免把长段落拆成脱离语境的填空；对于容易混淆的概念，增加能区分它们的例子或反例。每张卡保留来源定位，便于后续纠错。需要记忆数字时连同单位、条件和有效日期一起保存。

## 导出与试读

先输出列为 `question,answer,tags` 的 CSV，再运行 `python3 "$SKILL_DIR/scripts/cards_to_tsv.py" cards.csv --out cards.tsv`。脚本转义 HTML、换行与制表符，输出带字段头的 UTF-8 TSV；导入时映射三个字段并跳过首行，按目标应用启用 HTML 显示。输出文件已存在时换新名称，不覆盖旧材料。

抽查卡片能否独立回答、答案是否唯一、重复卡是否有价值。将需要推理或长项目实践的目标保留为练习题，不假装重复背诵足以掌握。
