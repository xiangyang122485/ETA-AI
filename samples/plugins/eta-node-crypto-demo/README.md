# V8 Node Crypto Demo

演示 V8 Node 兼容层 v1.5 的纯 JS `node:crypto` 子集：

- `createHash` 支持 `md5`、`sha1`、`sha256`、`sha384`、`sha512`（含 `sha-256` 等别名），`update` 支持字符串/Buffer/Uint8Array/ArrayBuffer，`digest` 支持 `hex`/`base64`/`latin1` 或返回 Buffer，并支持 `copy()`。
- `createHmac`、`hash`、`timingSafeEqual` 与同步 `pbkdf2Sync`（迭代次数上限 100 万，避免沙箱长时间阻塞）；`getHashes()` 返回支持的算法。
- 不伪造安全随机数：`randomBytes`/`randomFillSync`/`randomUUID`/`webcrypto.getRandomValues` 明确抛出 `ERR_CRYPTO_RANDOM_UNAVAILABLE`；对称加密、签名和密钥生成抛出 `ERR_CRYPTO_UNSUPPORTED`，需要时走获授权宿主能力。
