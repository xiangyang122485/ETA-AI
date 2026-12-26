# Local Compaction Summary Demo

一个最小的 ETAP 外部插件，用 `compaction` 能力接管 Eta 的上下文压缩摘要生成；不依赖网络。

## 行为

- 读取宿主传入的 `args.transcript`、`args.previousSummary`、`args.targetChars` 与 `args.roleplay`，从有界对话记录里提取用户/助手/工具要点，按目标字数生成摘要正文。
- 在「设置 → 扩展 → 插件接管中心」把「上下文压缩摘要」切换到 `demo.compaction.local/local` 即生效；停用、卸载或脚本返回失败/空摘要/超长摘要时自动回退内置摘要模型。
- 宿主仍负责归档头、工具账本、缩小校验、取消与失败回退；插件只接管摘要正文本身。需要调用外部摘要服务时，可另外声明并与宿主配对授予 `network` 后使用 `hostCall("http.request")`。
