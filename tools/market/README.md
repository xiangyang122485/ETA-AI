# Eta 市场自动扫描

`scan_npm.py` 会检索 npm（默认 `registry.npmmirror.com`，失败回退 `registry.npmjs.org`）中带 `eta-plugin` 和 `eta-skill` 关键词的包：

- 插件：下载 tarball，取出 `eta.etap`/`package.json` 声明的 `.etap`，校验 zip 路径、大小、manifest、版本后计算 SHA-256，生成 `kind: "npm"` 市场条目。
- Skill：要求包内有 `SKILL.md`，限制文件数量和总大小，将文件同步到 `skills/community/<slug>/` 并生成逐文件 SHA-256 条目。
- 结果直接写入 `market` 分支的 `samples/plugins/registry.json` 和 `skills/index.json`；不需要服务器或 PR。

`scan_github.py` 通过 GitHub Search API 发现仓库（topics / 名称 / 描述 / README，含 `ETA X`、`ETA AI` 及大小写、空格、`-`、`_`、`.`、`/` 变体），读取 Release `.etap` 或仓库内 `.etap` / `SKILL.md`，每次扫描都更新版本号与摘要。需要 `GITHUB_TOKEN`（Actions 内置的 `github.token` 即可，读取公开仓库不需要用户登录）。

本地试运行：

```bash
git fetch origin market
git worktree add /tmp/eta-market origin/market
python3 tools/market/scan_npm.py --repo-dir /tmp/eta-market
```

## Eta 内上传与 PR 投稿

插件页上传图标和聊天里的“帮我上传一下这个插件 / Skill”走同一条投稿通道：

- App 只在本地校验文件，把文件与 `submission.json` 暂存为 `submissions/plugins/<pluginId>/` 或 `submissions/skills/<slug>/` 目录，然后交给聊天里的模型。
- 模型复用用户在连接器页面配置好的 GitHub 远程 MCP 连接器（凭证由 MCP 的 Keystore 安全存储管理）fork/建分支、提交文件并发起 PR；App 不保存 GitHub 令牌，也不再硬编码拦截聊天口令。
- `.github/workflows/market-submit.yml` 在 PR 上运行 `submit_import.py validate` 并评论校验结果；合并到 `main` 后运行 `submit_import.py import`，将条目写入 `market` 分支的 `plugins/community/`、`samples/plugins/registry.json`、`skills/submissions/` 与 `skills/index.json`。
- npm / GitHub 扫描器会保留 `Eta 社区投稿` 与 `submissions/` 条目，不会被后续自动扫描删除。
- 人工 PR 通道照常保留：直接按相同目录结构提交到 `submissions/` 即可。

## 可信来源与审核治理

- 只有显式声明（`eta-plugin` / `eta-skill` 等专属关键词，或 `eta` / `etaPlugin` / `etaSkill` / `etap` 等结构化字段）才允许自动收录；包名、描述、README 中的模糊字样只用于搜索召回。
- `samples/plugins/blocklist.json` 支持 `blockedPackages`（npm 包名或 GitHub 仓库全名）与 `blockedPluginIds`（插件 ID），用于误收纠正与举报下架；下一轮扫描会移除对应自动条目。
- 发布者签名：npm 包可在 `package.json` 中带 `etaPublisher` 与 `etaPublisherProof`（Ed25519，详见 `docs/PUBLISHER_SIGNING.md`）。扫描器从 `samples/plugins/publisher_keys.json` 读取并校验公钥，只有验证通过才在索引保留 `publisherProof`。
- PR 投稿可在 `submission.json` 填写 `publisher` 与 `publisherProof`；导入时同样用 `publisher_keys.json` 验签，公钥未登记/已吊销/签名错误都会拒绝。
