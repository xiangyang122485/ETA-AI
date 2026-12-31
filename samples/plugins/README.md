# ETAP 示例插件：Eta Demo Kit

## 包与内容

可导入包：`samples/plugins/eta-demo-kit.etap`。包源码位于同目录的 `eta-demo-kit/`：

- `manifest.json`：插件清单、设置 schema、Skill 文本、工具 schema 和静态 feature 声明。
- `skills/eta-demo-style-guide.md`：内嵌 Skill instructions 的可读副本；该文件本身不作为 Skill 资源打入包内。
- `tools/demo_text_stats.js`：只处理传入文本与声明设置的只读 JS 工具，不访问网络、文件或宿主 API。

## 导入与演示

1. 从首页打开「设置」→「插件」，选择「导入插件」，导入 `eta-demo-kit.etap`。
2. 在插件列表中找到 `eta.demo.kit`，显式授予 **Skills**、**Agent Tools** 和 **UI** 能力；缺少任何声明能力时启用应被拒绝。
3. 启用前点“配置插件设置”，关闭 `Uppercase preview` 并保存；随后手动启用插件。
4. 插件设置页的“功能”列表应出现 **Show reading card**；点击后会显示包内固定阅读卡片文本。在技能索引中应能看到 `eta.demo.style-guide`；读取该 Skill 应返回包内的纯 instructions 文本。
5. Agent 工具目录应出现插件提供的 `demo_text_stats` 工具（对模型暴露时会使用宿主生成的插件前缀名）。调用参数示例：`{"text":"Eta plugins are explicit."}`。关闭设置时结果的 `uppercase` 字段为 `null`；重新停用插件、开启设置并保存后，再启用并调用工具，结果包含 `"uppercase":"ETA PLUGINS ARE EXPLICIT."`；其它统计结果不变。

该 feature 仅返回声明的静态文本，不接收用户输入、不访问宿主对象、不执行包内代码，也不修改用户数据。未启用时贡献不可见；撤销 **UI** 后插件停用，旧代际的 feature 执行 fail-closed。

## 停用、卸载与内容钉扎

在插件列表中关闭开关即停用。停用后 Skill 与 Agent Tool 贡献应从活动扩展点消失，当前代际的 V8 调用和插件所拥有的资源会被撤销/关闭。此示例没有声明 Scheduler 能力，因此不会创建持久化任务。

卸载插件后，安装包及其 `<id>.etap.sha256` sidecar pin 会被删除。相同 ID 的重复导入在卸载前应被拒绝；要导入新版本，先卸载旧包。已安装文件若在 app 私有目录内被替换，启动时 SHA-256 pin 校验应失败关闭并隔离为 `.etap.rejected`，之后可重新导入干净包。

该 SHA-256 pin 仅绑定本地安装时的文件内容，不代表发布者签名或来源认证。

## 验证范围

`EtapDemoPackageLoaderTest` 验证仓库中的二进制包可被真实 `EtapPackageLoader` 加载，与可读源码一致，并声明了可配置的大小写预览开关。`EtapDemoPackageKernelLifecycleTest.real sample install activates skill then revoke rejects old generation and falls back` 使用真实示例档案走 `EtaKernel.installEtapPackage` 安装、缺少 UI grant 时拒绝启用、显式授权后执行静态 feature，并验证撤权后代际失效与执行 fail-closed。该 JVM 测试验证 Kernel 消费路径，不自动等同于 Android 真实屏幕点击验收。`EtapDemoPackageLifecycleTest` 验证 Skill 索引/读取、Agent Tool 扩展与宿主执行接线、停用撤销以及仓库 pin/重复导入边界；工具执行使用注入的测试 executor，不代表 V8 已运行。真实 V8 脚本执行需要 Android 隔离进程；仓库现有 `IsolatedV8DeviceTest` 是该运行时的设备侧测试边界。本示例未在真机或模拟器上执行，不能据此宣称完整端到端验收已通过。


## 其它扩展示例

- `eta-connector-demo/`：贡献 MCP 连接器目录条目与推荐关键词。
- `eta-chat-suggestions-demo/`：向空聊天页贡献快捷建议卡片（仅声明式文案，不执行脚本）。

## Eta 精选插件市场目录

- `registry.json` 是 Eta 插件市场默认使用的 ETAP 注册表（`schemaVersion: 1`），列出精选示例插件及其 `archiveDigest`（包文件 SHA-256）。
- 市场内展示的 `.etap` 包由对应源码目录（如 `eta-pollinations-image/`、`eta-web-search-demo/` 等）重新打包为 V8 运行时，避免旧 JS 运行时包无法被当前内核加载。
- App 不再内置目录或插件包；打开市场时从远程 `registry.json` 拉取并缓存，离线仅使用上次同步的目录缓存，安装前仍会校验远程包摘要、清单与能力声明。
- 更新目录中的包时，需要同步更新 `archiveDigest` 与打包后的 `.etap`，并同步到 `market` 索引分支让远程目录生效。
- 插件包也可以发布到 npm：把 `.etap` 放进 npm 包（推荐路径 `eta.etap`，或使用其他 `*.etap` 路径并在 `entry` 指定），目录条目使用 `"kind": "npm"` 与 `npm+https://registry.npmmirror.com/<包名>/<版本>?entry=<路径>`；`tools/etap-devkit/catalog.py --plugin-npm` 可直接生成对应条目，App 优先从 npmmirror 中国镜像拉取（失败再回退 npm 官方源），并校验 `dist.integrity` 和 `archiveDigest`。
