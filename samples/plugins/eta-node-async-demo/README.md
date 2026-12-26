# V8 Node Async Demo

演示 V8 Node 兼容层的异步执行泵：

- 入口 `tools/async.js` 导出 `async function (args)`，直接返回 Promise；V8 侧 `__etaFinish` 识别 Promise 后进入异步泵。
- `lib/tasks.js` 使用 `Promise`、`async`/`await`、`setTimeout`、`setImmediate` 与 `queueMicrotask`，在虚拟时钟内推进，不为 50ms/10s 延迟真实阻塞。
- 工具调用仍受 30 秒服务看门狗与 25 秒异步泵预算限制；Promise 永久不结束会报 `ASYNC_UNSETTLED`，超时 `ASYNC_TIMEOUT`，reject 报 `ASYNC_REJECTED`。
- 定时器按虚拟时钟立即推进；`setInterval` 必须在回调里 `clearInterval` 或 Promise 结算前清掉，否则会持续到预算耗尽。`hostCall` 仍为同步调用，可在 async 函数内直接使用。
