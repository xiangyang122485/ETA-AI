# V8 Node ESM Demo

演示 V8 Node 兼容层的 ESM 模块支持：

- 入口 `tools/brief.js` 仍为 CommonJS，通过 `require("./lib/format.mjs")` 加载包内 ESM 模块。
- `lib/format.mjs` 使用 `import path from "node:path"`、命名导入、`export function` / `export { title }` / `export default`。
- `node_modules/eta-esm-kit/package.json` 声明 `"type": "module"`，其 `lib/index.mjs` 导入同包的 `lib/normalize.js`（按 `type: module` 作为 ESM 解析），并默认导出 `slugify`。
- 通过 `require("eta-esm-kit")` 获取 ESM 命名空间（默认导出在 `esmKit.default`）。

打包时把 `manifest.json`、`tools/`、`lib/`、`node_modules/` 一起放入 ETAP zip。仅支持同步 ESM 语法子集；不支持动态 `import()`、`import.meta`、顶层 `await` 与异步 Promise 结果。
