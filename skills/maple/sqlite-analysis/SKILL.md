---
name: sqlite-analysis
description: 只读检查 SQLite 表结构、索引与视图，再用有界查询回答数据问题，适用于本地数据库分析而非迁移执行。
license: CC0-1.0
compatibility: Python 标准库；可读取的未加密 SQLite 数据库
metadata:
  title: SQLite 只读分析
  scenario: productivity
  tags: SQLite, SQL, 数据分析
  language: zh-CN
---

# SQLite 只读分析

## 从结构开始

运行 `python3 "$SKILL_DIR/scripts/inspect_sqlite.py" data.sqlite`。脚本以 `mode=ro` 打开现有文件并启用 `query_only`，列出表、索引、视图及创建语句；路径不存在时返回错误而不是新建空数据库。正在运行的应用数据库应通过它自己的备份或导出流程取得一致副本，尤其注意 WAL 中尚未合并的事务。

## 设计查询

1. 确定要回答的问题、粒度、时间范围和单位。检查主键、外键与索引，不用列名相似直接推断关联关系。
2. 先用 `EXPLAIN QUERY PLAN` 与 `LIMIT` 做小范围探查。过滤值走绑定参数，标识符只取已枚举的表与列。
3. 聚合时说明空值处理、去重键和时区；连接前后比较行数以发现一对多重复计算。用户要求写入或迁移时单独明确该动作，不把它夹在分析查询里。
4. 给出 SQL、参数、返回行数和关键结果；大结果写入指定文件，聊天里展示摘要。

验证同一问题的总量与分组之和是否吻合；数据不足时明确范围，不把样本统计写成全量结论。
