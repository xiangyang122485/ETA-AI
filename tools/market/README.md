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
