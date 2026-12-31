---
name: json-transform
description: 验证 JSON 或 JSONL 的结构，明确字段映射后做筛选、展开、合并与格式转换，并核对记录数量。
license: CC0-1.0
compatibility: Python 标准库；可选 jq
metadata:
  title: JSON 与 JSONL 转换核验
  scenario: productivity
  tags: JSON, JSONL, 数据转换
  language: zh-CN
---

# JSON 与 JSONL 转换核验

## 判定格式与结构

单个 JSON 文档用标准解析器读取；JSONL 运行 `python3 "$SKILL_DIR/scripts/validate_jsonl.py" input.jsonl`。脚本逐行验证并返回记录类型、空行数和错误行号，遇到非法行返回非零状态。整份文件检查完毕才称为验证通过，避免只检查前几行。JSONL 的每条非空行应是完整 JSON 值。

## 写出显式映射

先列输入路径、输出字段、目标类型、缺失规则和数组处理方式。区分字段不存在、`null`、空数组、空字符串和零。嵌套数组展开前算清行数增长；连接数据先确定唯一键与重复键处理。金额、大整数与标识符避免无意转为浮点。

转换写新文件；使用迭代器处理大 JSONL，不把全部数据加载进内存。失败记录按原行号输出到单独清单，不静默跳过。输出必须是标准 JSON，拒绝 NaN 或 Infinity；CSV 输出同时处理换行、引号和编码。

## 验收

重新解析输出，检查记录数、必填字段、类型分布和唯一键。提供映射说明、输入输出数量、异常数量与文件路径；不要用“文件已生成”代替语义核验。
