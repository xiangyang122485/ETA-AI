---
name: ponytail-help
description: Ponytail：查看 Maple Code 中 Ponytail 的等级、七个子 Skill 与直接引用方式，不安装桌面插件界面。
license: MIT
compatibility: 项目文件与终端工具；并行流程需实际可用的 subagent；PR 流程需已登录的 gh
metadata:
  title: Ponytail · 套件使用说明
  scenario: coding
  tags: Ponytail, 工程工作流, 编程
  language: zh-CN
  suite: ponytail
---

<!-- Adapted by Maple Code maintainers, 2026-12-15: localized catalog metadata, resource dependencies and runtime mapping. -->

## Maple Code 调用说明

先读取 [references/maple-runtime.md](references/maple-runtime.md)，按当前工具清单执行原工作流。本包不安装桌面插件或全局模式；伴随 Skill、辅助模板与外部依赖按真实状态处理。套件清单见 [references/suite-index.md](references/suite-index.md)。

# Ponytail in Maple Code

Read [references/suite-index.md](references/suite-index.md) for all seven Skills. Reference `/ponytail lite`, `/ponytail full` or `/ponytail ultra` with the coding task. Full is the default for the referenced task. Stop by omitting the Skill on later tasks; no mode file is created. `/ponytail-review` reviews a diff; `/ponytail-audit` reviews the repo; `/ponytail-debt` gathers shortcuts. `/ponytail-gain` displays the bundled upstream benchmark, not current project measurements. `/ponytail-task-to-pr` is explicit-only and requires Git, authenticated gh and the review workflow. The desktop plugin's band, board, hooks and update commands are not installed by a Markdown Skill package.
