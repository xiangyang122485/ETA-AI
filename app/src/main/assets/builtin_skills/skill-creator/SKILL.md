---
name: skill-creator
description: Guide for creating and updating effective skills. Use when the user wants to add a new skill or improve an existing skill for tool workflows or reusable domain knowledge.
---

# Skill Creator

Use this skill when the task is to create, refine, or maintain a skill.

已安装 Skills 位于应用私有目录 `files/skills/<skill-id>/` 下（可参考 `<available_skills>` 中现有条目的父目录路径；待打包草稿也可先放在当前工作区的 `skills/<skill-id>/` 下），Agent 通过 `SKILL.md` 的 frontmatter 以及随附的 `scripts/`、`references/` 或 `assets/` 发现并使用它们。

## Core Rules

1. Keep the frontmatter precise.
2. Keep the body short and procedural.
3. Put detailed reference material into `references/` instead of bloating `SKILL.md`.
4. Prefer reusable scripts or templates when the same steps will be repeated.
5. Design for the real runtime: root shell, workspace files, built-in tools, and Android automation.

## Skill Shape

Every skill needs a `SKILL.md` file.

Recommended layout:

```text
skill-id/
├── SKILL.md
├── scripts/
├── references/
└── assets/
```

Use only the folders that are actually needed.

## Frontmatter

Use YAML frontmatter with only these fields:

```yaml
---
name: my-skill
description: What the skill does and when the agent should use it.
---
```

Write the description as the trigger contract:

- State the task type clearly.
- State the signals that should trigger the skill.
- Mention important environments or tools when they matter.

Bad description:

```text
Helpful utility for many tasks.
```

Good description:

```text
Create or update deployment runbooks for workspaces. Use when the user asks to document setup, workspace paths, scheduled runs, or recovery steps for on-device agents.
```

## Body Guidance

Write the body as instructions for another agent.

Prefer:

- imperative steps
- short heuristics
- references to concrete files or directories
- explicit failure handling

Avoid:

- long product overviews
- repeated basics the model already knows
- user-facing marketing text
- duplicate content that belongs in `references/`

## Resource Choices

Use `scripts/` when:

- a flow is fragile
- the same code would otherwise be rewritten often
- deterministic output matters

Use `references/` when:

- the skill needs schemas, API notes, policy text, or domain documentation
- only part of the material is needed per task

Use `assets/` when:

- the skill needs templates, starter projects, icons, or example files that should be copied or edited

## Creation Workflow

1. Understand the repeated task the skill should help with.
2. Collect a few realistic user requests that should trigger it.
3. Decide which knowledge belongs in `SKILL.md` and which belongs in bundled resources.
4. Create the skill directory under `skills/<skill-id>/`.
5. Write `SKILL.md` with a strong description and compact body.
6. Add any needed `scripts/`, `references/`, or `assets/`.
7. Re-read the result and cut anything that is obvious, duplicated, or too generic.

## Naming Rules

- Use lowercase letters, digits, and hyphens only.
- Keep the id short and descriptive.
- Prefer action-oriented names such as `skill-creator`, `calendar-helper`, or `workspace-audit`.

## Review Checklist

Before finishing, verify:

- the skill id matches the folder name
- `SKILL.md` exists
- the description explains when to use the skill
- the body tells the agent what to do next
- bundled resources are referenced only when needed
- no extra documentation files were added without a clear reason

## Editing Existing Skills

When updating a skill:

1. Preserve the trigger intent unless the user explicitly wants to change it.
2. Tighten the description if the skill is triggering too broadly or too narrowly.
3. Move bulky details out of `SKILL.md` when the file starts becoming hard to scan.
4. Keep examples realistic and aligned with the runtime.

## Output Expectation

1. 明确该 Skill 要解决的重复任务及典型用户请求。
2. 划分哪些内容放进 `SKILL.md`，哪些放进附属资源目录。
3. 在目标 `skills/<skill-id>/` 下创建或更新文件（id 仅使用小写字母、数字与连字符，并与目录名一致）。若直接写入应用私有 `files/skills/` 目录，调用终端时**必须指定 `identity="user"`**，切勿以 `root` 身份写入或从外部目录 `mv` 移入，以免文件属主或 SELinux 标签失配导致应用进程无法读取。
4. 编写清晰的 `description` 与紧凑步骤，必要时补充附属资源。
5. 通读检查，删去显而易见、重复或过于宽泛的内容。
6. 请求创建或修改 Skill 时，直接落盘实际文件，而不是仅作文字说明。
