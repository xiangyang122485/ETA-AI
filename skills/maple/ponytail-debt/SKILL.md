---
name: ponytail-debt
description: Ponytail：提取 shortcut 与历史 ponytail 注释，汇总有证据的技术债、适用上限和升级条件。
license: MIT
compatibility: 项目文件与终端工具；并行流程需实际可用的 subagent；PR 流程需已登录的 gh
metadata:
  title: Ponytail · 技术债台账
  scenario: coding
  tags: Ponytail, 工程工作流, 编程
  language: zh-CN
  suite: ponytail
---

<!-- Adapted by Maple Code maintainers, 2026-12-15: localized catalog metadata, resource dependencies and runtime mapping. -->

## Maple Code 调用说明

先读取 [references/maple-runtime.md](references/maple-runtime.md)，按当前工具清单执行原工作流。本包不安装桌面插件或全局模式；伴随 Skill、辅助模板与外部依赖按真实状态处理。套件清单见 [references/suite-index.md](references/suite-index.md)。

Every deliberate ponytail shortcut is marked with a `shortcut:` comment naming
its ceiling and upgrade path (older code may say `ponytail:`). This collects them into one ledger so a deferral
can't quietly become permanent.

## Scan

Grep the repo for comment markers, skipping `.git` and everything the
`.gitignore` files ignore (dependencies, build output, caches, in any stack):

`git grep --no-index --exclude-standard -nE '(#|//|/[*]) ?(shortcut|ponytail):'`  (add other comment prefixes if your stack uses them)

If the user names their own marker word (`/ponytail-debt TODO`), grep for that word instead.

Each hit is one ledger row. The comment prefix keeps prose that merely mentions
the convention out of the ledger. Skip hits that are not a deferral, like a note
about a keyboard shortcut.

## Output

One row per marker, grouped by file:

`<file>:<line>, <what was simplified>. ceiling: <the limit named>. upgrade: <the trigger to revisit>.`

The convention is `shortcut: <ceiling>, <upgrade path>`, so pull the ceiling
and the trigger straight from the comment. Want an owner per row too? add
`git blame -L<line>,<line>`.

Flag the rot risk: any marker comment that names no upgrade path or
trigger gets a `no-trigger` tag, those are the ones that silently rot.

End with `<N> markers, <M> with no trigger.` Nothing found: `No shortcut debt. Clean ledger.`

## Boundaries

Reads and reports only, changes nothing. To persist it, ask and it writes the
ledger to a file (e.g. `PONYTAIL-DEBT.md`). One-shot.
