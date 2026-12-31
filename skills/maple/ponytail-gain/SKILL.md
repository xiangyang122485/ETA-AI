---
name: ponytail-gain
description: Ponytail：展示随包固定版本的 Ponytail 上游基准及其测量范围，不把它当作当前项目的实测收益。
license: MIT
compatibility: 项目文件与终端工具；并行流程需实际可用的 subagent；PR 流程需已登录的 gh
metadata:
  title: Ponytail · 上游基准说明
  scenario: coding
  tags: Ponytail, 工程工作流, 编程
  language: zh-CN
  suite: ponytail
---

<!-- Adapted by Maple Code maintainers, 2026-12-15: localized catalog metadata, resource dependencies and runtime mapping. -->

## Maple Code 调用说明

先读取 [references/maple-runtime.md](references/maple-runtime.md)，按当前工具清单执行原工作流。本包不安装桌面插件或全局模式；伴随 Skill、辅助模板与外部依赖按真实状态处理。套件清单见 [references/suite-index.md](references/suite-index.md)。

# Ponytail Gain

Display this scoreboard when invoked. One-shot: do NOT change mode, write flag
files, or persist anything.

The figures are the published agentic benchmark of Ponytail 5: headless Claude
Code (Opus 5.5, default effort) on 39 tasks (feature tickets in a real FastAPI +
React repo, bug fixes, security and privacy cases, small apps), 5 runs each,
against the same agent without the skill. 18 of the tasks have hidden checks
for correctness and safety. Each figure is the geometric mean of the per-task
medians. They are measured, not computed from the current repo.
Source: `references/benchmark.md` and the README.

## Scoreboard

Render plain ASCII bars. The bar length shows ponytail as a share of the
no-skill baseline; the label carries the exact figure:

```
  ponytail gain           benchmark · 39 tasks × 5 runs · Opus 5.5

  no-skill        ████████████████████  100%
  Lines of code   █████████···········   47%   ▼ 53%
  Output tokens   ███████████·········   55%   ▼ 45%
  Cost            ███████████████·····   74%   ▼ 26%
  Time            ████████████········   59%   ▼ 41%
  Hidden checks passed   97%  (no-skill 96%)
  Tests where the logic needs one   98%  (no-skill 68%)

  This repo:  /ponytail-debt  (shortcuts you deferred)
              /ponytail-audit (what's still cuttable)
```

## Honesty boundary

These are benchmark averages, not this repo. NEVER print a per-repo savings
number ("you saved X lines/tokens here"): the unbuilt version was never
written, so there is no real baseline to subtract from in a live repo. The
only real per-repo figures come from `/ponytail-debt` (a counted ledger), and
this card points there instead of inventing one.

## Boundaries

One-shot display. Edits nothing, changes no mode.
