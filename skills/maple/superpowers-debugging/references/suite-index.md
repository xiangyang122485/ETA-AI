# superpowers 套件

- `/superpowers`：工作流入口。按任务选择 Superpowers 的需求澄清、计划、实现、调试和评审流程；用户指定使用这套工程工作流时引用。
- `/superpowers-brainstorming`：需求澄清与方案设计。在实现前澄清目标、约束与取舍，形成可评审设计；适用于用户要求用 Superpowers 讨论新功能或方案。
- `/superpowers-writing-plans`：实施计划。把已确认的设计拆成带文件位置、具体步骤、测试和验收标准的可执行计划。
- `/superpowers-executing-plans`：逐项执行计划。在当前会话逐项执行既定计划，维护进度与证据，并在完成后做整分支核验。
- `/superpowers-subagent-development`：子代理驱动开发。按已确认计划分派独立实现与评审任务，管理工作区、进度和验收；需要当前运行环境提供子代理工具。
- `/superpowers-parallel-agents`：独立任务并行调度。将互不依赖的问题拆给独立子代理，明确写入边界、上下文和验收，最后整合结果。
- `/superpowers-tdd`：测试驱动开发。以失败测试、最小实现和重构循环驱动功能与修复，保留随包测试设计指南。
- `/superpowers-debugging`：系统化调试。先收集证据和追踪数据流，再验证根因并实施最小修复，适用于测试失败和运行异常。
- `/superpowers-request-review`：发起代码评审。使用随包评审模板检查需求符合性和代码质量，将评审范围绑定到真实提交差异。
- `/superpowers-receive-review`：处理评审反馈。逐项核实评审建议，区分有效问题、误报和设计决策，以代码证据决定修改。
- `/superpowers-verification`：交付前证据核验。在声称完成、修复或通过之前执行对应检查，依据真实结果报告，而非根据先前状态推断。
- `/superpowers-worktrees`：隔离工作区。识别现有隔离状态，按项目约定建立或复用 Git worktree，并核对基线与工作区位置。
- `/superpowers-finish-branch`：开发分支收尾。在测试与验收通过后整理分支，依据用户选择处理合并、PR 或保留工作区。
- `/superpowers-writing-skills`：编写与验证 Skill。以行为场景、基线与复测改进 Skill 的触发描述、步骤和参考资料，而不是仅检查文档格式。
- `/superpowers-session-diagnostics`：工作流会话复盘。在用户要求时分析指定会话导出与工程过程，定位重复工作、计划偏离、证据缺口和时间开销。
