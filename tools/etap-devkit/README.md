# Eta 插件 / Skill 发布（npm 零服务器流程）

作者不需要 GitHub，也不需要提交 PR；发布到 npm 后由 Eta 市场的定时扫描器自动收录。

## 发布插件

```bash
# 1. 生成并打包 ETAP（已有 .etap 可跳过）
python3 tools/etap-devkit/etap.py init demo.my_plugin "我的插件" --out ./my-plugin
python3 tools/etap-devkit/etap.py pack ./my-plugin --out ./my-plugin.etap

# 2. 生成 npm 包目录；核对无误后加 --publish，或进入目录手动 npm publish
python3 tools/etap-devkit/publish.py plugin ./my-plugin.etap \
  --package demo.my-plugin --summary "插件简介" --tags "工具,效率" --publish
```

发布后的 npm 包会被市场扫描器自动发现，以下任一声明方式都算“Eta 插件”：

- `keywords` 包含 `eta-plugin`、`eta-plugins`、`eta-etap` 或 `etap`；
- `package.json` 带 `eta.etap` / `eta.entry` / `etaPlugin` / `etap` 等字段（入口默认也支持根目录 `eta.etap` 或唯一一个 `.etap` 文件）；
- 包名、描述、 homepage 或作者说明中出现独立的 `Eta` / `ETAP` 字样，并且包内确实带有合法 `.etap`。

扫描器会下载 tarball，校验 `manifest.json`、版本一致性、SHA-256 与包体积，然后写入插件市场索引，安装源使用 npmmirror。

## 发布 Skill

Skill 目录根必须有 `SKILL.md`（可带 `references/`、`scripts/`、`assets/`、`templates/`、`examples/`）：

```bash
python3 tools/etap-devkit/publish.py skill ./my-skill \
  --slug my-skill --scenario productivity --tags "效率,写作" \
  --package eta-skill-my-skill --publish
```

发布后的 npm 包会被自动发现，以下任一方式都算“Eta Skill”：

- `keywords` 包含 `eta-skill`、`eta-skills`、`eta-skill-package`；
- `package.json` 带 `etaSkill` 对象，或 `eta.skill` 字段；
- 包名以 `eta-skill-` 开头、或在名称/描述/README 说明中出现 `Eta` / `eta skill` / `eta 技能` / `ETA X` / `ETA AI` 及其分隔符变体，并且包内有 `SKILL.md`。

GitHub 仓库带 `eta-skill` / `eta-ai` / `eta-x` 等 topic，或名称/描述中出现 `eta skill`、`eta 技能`、`eta-plugin`、`ETA X`、`ETA AI` 等 Eta 专属信号时，会读取仓库中的 `SKILL.md` 目录；纯 ETAP 电气工程软件仓库不会被误收。

扫描器会把文件复制到 `market` 分支的 `skills/community/<slug>/`，并在 `skills/index.json` 中生成逐文件 SHA-256 条目。

## 自动扫描

- 工作流：`.github/workflows/market-scan.yml`（每 2 小时 + 手动 `workflow_dispatch`）。
- 脚本：`tools/market/scan_npm.py`。
- 只收录带对应关键词、通过静态校验且包结构合法的包；移除/下架只需撤销对应 npm 包的 keyword（下一轮扫描自动移除）或下架版本。
- 自动收录标记在插件 `source.publisher = "Eta npm 社区"`；同插件 ID 的官方精选条目优先，不会被社区条目覆盖。
