---
name: git-conflict-resolution
description: 根据当前 merge 或 rebase 状态理解冲突两侧意图，做最小合并并核对测试与最终差异。
license: CC0-1.0
compatibility: Git；目标仓库；现有测试环境
metadata:
  title: Git 合并冲突处理
  scenario: coding
  tags: Git, 合并, 冲突
  language: zh-CN
---

# Git 合并冲突处理

## 识别正在进行的操作

先看 `git status`、未合并文件和相关提交，确认是 merge、rebase 还是 cherry-pick。rebase 中 ours/theirs 的含义与直觉可能不同，依据提交身份和共同基线判断，不仅凭标签选边。保留用户已有未提交修改。

对每个冲突比较共同基线和两侧目标：是在修改同一逻辑、移动代码，还是一侧修复了另一侧仍依赖的行为。先合并语义，再处理格式；不整仓覆盖一侧，也不顺手做无关重构。锁文件优先按项目包管理器和最终清单再生成，而不是拼接文本。

## 验证合并结果

检查冲突标记、`git diff --check`、暂存差异和相关测试，特别验证两侧分别要求的行为。删除与重命名冲突检查实际引用和构建注册。生成文件按项目流程核对，不手写猜测结果。

只暂存此次已核验的文件。继续 merge/rebase、提交或推送按用户请求与现有操作状态执行；报告解决的冲突、验证结果和保留的未解决事项。
