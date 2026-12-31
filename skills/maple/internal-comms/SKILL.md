---
name: internal-comms
description: 根据真实项目材料起草进度通报、内部公告与 FAQ，按沟通类型选用随包模板。
license: Apache-2.0
compatibility: 读取用户提供的材料；无需外部账户
metadata:
  title: 团队沟通与项目通报
  scenario: writing
  tags: 团队沟通, 项目通报, FAQ
  language: zh-CN
  upstream: anthropics/skills
---

<!-- Adapted by Maple Code maintainers, 2026-12-15: localized discovery metadata and installed-resource paths. -->

## Maple Code 运行方式

- 所需环境：读取用户提供的材料；无需外部账户。先检查任务实际需要的依赖，不把安装 Skill 当作已配置外部服务。
- 通过 `skills_read` 返回的资源目录确定本 Skill 的安装位置；下文 `$SKILL_DIR` 指该目录。用 `skills_read_resource` 按需读取随包资料，通过现有终端或已启用的 MCP 执行命令。
- 使用本轮真实可用的工具，不照搬桌面客户端的工具名或固定目录。输出写入用户指定位置；涉及外部发布或写入时沿用用户指定的范围与确认。

## When to use this skill
To write internal communications, use this skill for:
- 3P updates (Progress, Plans, Problems)
- Company newsletters
- FAQ responses
- Status reports
- Leadership updates
- Project updates
- Incident reports

## How to use this skill

To write any internal communication:

1. **Identify the communication type** from the request
2. **Load the appropriate guideline file** from the `examples/` directory:
    - `examples/3p-updates.md` - For Progress/Plans/Problems team updates
    - `examples/company-newsletter.md` - For company-wide newsletters
    - `examples/faq-answers.md` - For answering frequently asked questions
    - `examples/general-comms.md` - For anything else that doesn't explicitly match one of the above
3. **Follow the specific instructions** in that file for formatting, tone, and content gathering

If the communication type doesn't match any existing guideline, ask for clarification or more context about the desired format.

## Keywords
3P updates, company newsletter, company comms, weekly update, faqs, common questions, updates, internal comms
