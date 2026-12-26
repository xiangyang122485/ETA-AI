# V8 Node Package Exports Demo

演示 V8 Node 兼容层 v1.5 的包解析与 ESM 补全：

- `package.json` 的 `exports` 支持字符串、条件对象（`import` / `require` / `node` / `default`，按声明顺序匹配）、子路径映射 `"./feature"` 与通配模式 `"./utils/*"`；未导出子路径明确抛出 `ERR_PACKAGE_PATH_NOT_EXPORTED`，非法目标抛出 `ERR_INVALID_PACKAGE_TARGET`。
- 支持 `package.json` 的 `imports`（`#` 开头）映射，以及包名自引用；CommonJS `require` 走 `require` 条件，ESM 静态/动态 `import` 走 `import` 条件。
- ESM 支持 `import.meta.url`（返回虚拟 `eta://plugin/<path>`）与动态 `import()`（返回 Promise，可由异步泵等待）；仍保持同步模块图，不支持顶层 `await`。
