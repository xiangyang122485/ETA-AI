# V8 Node Modules Demo

演示 `v8ModuleRoots` + V8 Node 兼容层的包内多文件模块解析：

- `tools/brief.js`（入口脚本）`require("./lib/format")` 加载包内相对模块，`require("eta-mini-slug")` 加载打包在 `node_modules/` 下的纯 JS 包。
- `lib/format.js` 再 `require("node:path")` 与 `./labels.json`，验证内置模块与 JSON 模块。
- `eta-mini-slug` 通过 `package.json` 的 `main` 解析入口，并在包内 `require("eta-mini-utils")`，验证嵌套依赖解析。

打包时把 `manifest.json`、`tools/`、`lib/`、`node_modules/` 一起放入 ETAP zip。只支持同步 `.js/.cjs/.json` 模块与纯 JS 包；`fs/http/crypto/child_process` 等仍需宿主授权能力。
