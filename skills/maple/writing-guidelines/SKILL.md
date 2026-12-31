---
name: writing-guidelines
description: 按随包写作规则审查文档的清晰度、语气、术语和步骤，结合目标项目风格给出可执行修改。
license: MIT
compatibility: 文件工具；写作规范已随包固定版本，无需联网获取规则
metadata:
  title: 技术文档语言与风格检查
  scenario: writing
  tags: 技术文档, 文风, 编辑
  language: zh-CN
  upstream: vercel-labs/agent-skills
---

<!-- Adapted by Maple Code maintainers, 2026-12-15: localized discovery metadata and installed-resource paths. -->

## Maple Code 运行方式

- 所需环境：文件工具；写作规范已随包固定版本，无需联网获取规则。先检查任务实际需要的依赖，不把安装 Skill 当作已配置外部服务。
- 通过 `skills_read` 返回的资源目录确定本 Skill 的安装位置；下文 `$SKILL_DIR` 指该目录。用 `skills_read_resource` 按需读取随包资料，通过现有终端或已启用的 MCP 执行命令。
- 使用本轮真实可用的工具，不照搬桌面客户端的工具名或固定目录。输出写入用户指定位置；涉及外部发布或写入时沿用用户指定的范围与确认。

# Writing Guidelines

Read [references/command.md](references/command.md), the bundled fixed-revision writing guidelines, before reviewing the requested files. Apply the target project's terminology and house style before platform-specific examples. Report actionable findings as `file:line`, including the wording, reason and proposed edit. Do not fetch a mutable rules file or require a particular network tool.
