package io.github.mangi.eta.agent.adb

/**
 * ADB 线上协议常量。消息头为 24 字节小端结构，认证与 TLS 升级都走同一套头。
 *
 * 协议本身来自 Android 的 system/core/adb 实现，此处按 Eta 的命名空间重写。
 */
internal object AdbProtocol {
    const val A_SYNC = 0x434e5953
    const val A_CNXN = 0x4e584e43
    const val A_AUTH = 0x48545541
    const val A_OPEN = 0x4e45504f
    const val A_OKAY = 0x59414b4f
    const val A_CLSE = 0x45534c43
    const val A_WRTE = 0x45545257
    const val A_STLS = 0x534C5453

    /** 客户端声明的协议版本；服务端在 A_CNXN.arg0 回送它自己的版本。 */
    const val A_VERSION = 0x01000001

    /** 首版协商前的保守值，连接后必须用服务端 A_CNXN.arg1 覆盖。 */
    const val A_MAXDATA_DEFAULT = 4096

    /** 服务端可能回更大的上限，发送时按协商值切分，接收时拒绝超限帧。 */
    const val A_MAXDATA_LIMIT = 1024 * 1024

    const val A_STLS_VERSION = 0x01000000

    const val ADB_AUTH_TOKEN = 1
    const val ADB_AUTH_SIGNATURE = 2
    const val ADB_AUTH_RSAPUBLICKEY = 3

    /** shell 服务名：v1 是裸字节，v2 家族（含 pty）都要按 id+长度 分包。 */
    const val SHELL_V2_FAMILY_PREFIX = "shell,"
    const val SHELL_V2_RAW_PREFIX = "shell,v2,raw:"

    /**
     * 设备侧 abstract unix socket。adbd 收到 `localabstract:<名字>` 就直接去连那个 socket，
     * 负载两头都是裸字节，没有 shell v2 那层包。
     *
     * 这是 scrcpy 那类工具的标准入口（它们还要 `adb forward` 把 tcp 转到这里，我们自己说协议，
     * 不需要那层中转）。
     */
    const val LOCAL_ABSTRACT_PREFIX = "localabstract:"

    const val STLS_SERVICE_SUFFIX = "_tls_connect"

    /** 认证 token 固定 20 字节（SHA-1 长度），签名走 RSA/ECB/NoPadding 手拼 PKCS#1 v1.5。 */
    const val AUTH_TOKEN_LENGTH = 20
}
