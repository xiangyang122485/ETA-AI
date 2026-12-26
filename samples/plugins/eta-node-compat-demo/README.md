# V8 Node Compat Demo

一个 Node 风格的 ETAP V8 插件：脚本用 `require("node:path")`、`Buffer`、`util.format` 和 `module.exports = function (args)` 编写，直接跑在 V8 隔离运行时里，不依赖辅内核。

## 兼容范围（v1）

- CommonJS 壳：`module`、`exports`、`require`、`__filename`、`__dirname`；既兼容原有 IIFE 返回值的 ETAP 脚本，也支持 `module.exports = ...` 或导出函数 `(args) => ...`。
- 同步内置模块：`assert`、`buffer`、`events`、`module`、`os`、`path`、`process`、`querystring`、`stream`（基础）、`string_decoder`、`url`、`util`。
- 全局：`process`（最小同步子集）、`Buffer`、`TextEncoder`/`TextDecoder`、`atob`/`btoa`、`console`（静默）。
- 暂不支持：异步 Promise/定时器、`fs`/`http`/`https`/`net`/`child_process`/`crypto` 等原生模块，以及包内多文件模块与未打包的 npm 依赖；网络请求继续通过获授权的 `hostCall("http.request")`。
