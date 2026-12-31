---
name: logcat-triage
description: 分析 Android 崩溃日志、ANR 和 logcat 输出，定位最可能的原因并给出修复步骤。用户贴出崩溃堆栈、日志片段或描述应用闪退、卡死时使用。
metadata:
  title: Logcat 崩溃分析
  scenario: coding
  tags: Android, 崩溃, 日志
---

# Logcat 崩溃分析

## 步骤

1. 找到关键行：`FATAL EXCEPTION`、`AndroidRuntime`、`ANR in`、`signal 11`、`Caused by:`。异常有多层 `Caused by:` 时，最后一层通常是根因。
2. 在堆栈里找第一行属于应用自身包名的帧，这是最可能出问题的代码位置；系统框架的帧只用来判断调用场景。
3. 对照 [references/exceptions.md](references/exceptions.md) 里的常见异常，判断属于哪一类。
4. 日志不够时，明确说还需要什么：完整堆栈、崩溃前几秒的日志、设备的 Android 版本，或复现步骤。能运行命令时，可以用 `logcat -d -b crash` 读取崩溃缓冲区。

## 输出

- **原因**：一两句话说明最可能的原因，以及依据的是哪一行日志。
- **位置**：类名、方法名与行号。
- **修复**：具体的修改步骤，必要时给出代码。
- **验证**：怎样确认问题已经解决。

拿不准时列出两三个可能的原因，按可能性从高到低排列，并说明怎样逐一排除。
