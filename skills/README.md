# Eta 官方 Skill 市场

索引文件：`skills/index.json`，当前收录 **117** 个 Skill，覆盖 12 个分类。

## 来源与许可

- **Maple Skills**（`FengQiuFQ/Maple_Skills` @ `c78d05024f`）：82 个中文/双语文 Skill；原创内容 CC0-1.0，导入内容保留原许可证与 `NOTICE.md` / `ORIGIN.json`。
- **Anthropic 官方 skills**（`anthropics/skills` @ `719bc4d770`）：Apache-2.0，每个包内保留 `LICENSE.txt`；另附 `THIRD_PARTY_NOTICES-anthropic.md`。
- **OpenAI 官方 skills**（`openai/skills` @ `49f948faa9`）：每个包内保留各自 `LICENSE` 文件。

与上游同名的 Skill 只保留一份（优先保留中文版或 Anthropic 官方版本），避免市场里出现重复条目。
所有文件按 `sha256` 写入索引，Eta 客户端下载时会逐文件校验后交给本地 Skill 安装器，不在下载阶段执行任何脚本。

## 重新生成

由 Eta 仓库的维护脚本 `scripts/build-skill-market.py` 从上述三个上游仓库重新抓取、去重、校验并生成索引。
