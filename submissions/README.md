# Eta 投稿目录

这里是 Eta 插件 / Skill 的上传与 PR 投稿目录。Eta App 的插件市场“上传”图标和聊天口令（“帮我上传一下这个插件 / Skill”）会自动向这里提交文件并创建 Pull Request；也可以手动按下面结构提 PR。

## 结构

```
submissions/
  plugins/<pluginId>/
    eta.etap
    submission.json
  skills/<slug>/
    SKILL.md
    submission.json
```

`submission.json` 示例：

```json
{
  "schemaVersion": 1,
  "type": "plugin",
  "name": "插件名称",
  "version": "1.0.0",
  "summary": "一句话简介",
  "author": "作者",
  "tags": ["标签"]
}
```

Skill 的 `type` 为 `skill`，目录里的 `SKILL.md` 及 `references/`、`scripts/`、`assets/`、`templates/`、`examples/` 会随投稿一起同步。

## 流程

1. 提 PR 到 `main` 后，`market-submit` 工作流会校验并在 PR 下评论结果。
2. 合并到 `main` 后，工作流自动将投稿同步到 `market` 分支的插件注册表与 Skill 索引。
3. npm / GitHub 自动扫描照常运行，人工 PR 通道也始终保留。
