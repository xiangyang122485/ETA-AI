---
name: superpowers-request-review
description: Superpowers：使用随包评审模板检查需求符合性和代码质量，将评审范围绑定到真实提交差异。
license: MIT
compatibility: 项目文件与终端工具；并行流程需实际可用的 subagent；PR 流程需已登录的 gh
metadata:
  title: Superpowers · 发起代码评审
  scenario: coding
  tags: Superpowers, 工程工作流, 编程
  language: zh-CN
  suite: superpowers
---

<!-- Adapted by Maple Code maintainers, 2026-12-15: localized catalog metadata, resource dependencies and runtime mapping. -->

## Maple Code 调用说明

先读取 [references/maple-runtime.md](references/maple-runtime.md)，按当前工具清单执行原工作流。本包不安装桌面插件或全局模式；伴随 Skill、辅助模板与外部依赖按真实状态处理。套件清单见 [references/suite-index.md](references/suite-index.md)。

# Requesting Code Review

Dispatch a code reviewer subagent to catch issues before they cascade. The reviewer gets precisely crafted context for evaluation — never your session's history.

**Core principle:** Review early, review often.

## When to Request Review

**Mandatory:**
- After completing major feature
- Before merge to main

**Optional but valuable:**
- When stuck (fresh perspective)
- Before refactoring (baseline check)
- After fixing complex bug

**Executing a plan?** /superpowers-subagent-development reviews each task with its own task reviewer, and both it and /superpowers-executing-plans end with one whole-branch review using [code-reviewer.md](code-reviewer.md). Follow their review steps; don't add a review of your own after each task.

## How to Request

**1. Get git SHAs:**
```bash
BASE_SHA=$(git rev-parse HEAD~1)  # or: git merge-base origin/main HEAD
HEAD_SHA=$(git rev-parse HEAD)
```

**2. Dispatch code reviewer subagent:**

Dispatch a `general-purpose` subagent, filling the template at [code-reviewer.md](code-reviewer.md)

**Placeholders:**
- `[DESCRIPTION]` - Brief summary of what you built
- `[PLAN_OR_REQUIREMENTS]` - What it should do
- `[BASE_SHA]` - Starting commit
- `[HEAD_SHA]` - Ending commit

**3. Act on feedback:**
- Fix Critical issues immediately
- Fix Important issues before proceeding
- Note Minor issues for later
- Push back if reviewer is wrong (with reasoning)

## Common Rationalizations

| Excuse | Reality |
|--------|---------|
| "I'll just review the diff myself instead of dispatching a reviewer" | You're the coordinator — reviewing the diff inline burns the context window you need to keep driving the work. Dispatch a reviewer subagent: the diff and the evaluation live in its context, and only the findings come back to you. |
| "The reviewer needs my whole session history to understand the change" | Hand it precisely crafted context, never your session's history. That keeps the reviewer on the work product, not your thought process. |

## Red Flags

**Never:**
- Skip review because "it's simple"
- Ignore Critical issues
- Proceed with unfixed Important issues
- Argue with valid technical feedback

**If reviewer wrong:**
- Push back with technical reasoning
- Show code/tests that prove it works
- Request clarification

See template at: [code-reviewer.md](code-reviewer.md)
