package io.github.mangi.eta.config

/**
 * 设备安全保护档位：独立于「访问审批」，只管会伤害手机本身的操作。
 *
 * 访问审批决定是否把工具调用交给用户确认；安全保护在它之前执行，即使开了自动审批审查
 * 或完全访问，破坏系统分区、改 DNS/网络配置、清空系统目录这类动作仍会按本档位被拦截或确认。
 */
internal enum class DeviceSecurityMode(
    val persistedValue: String,
) {
    /** 保守：高风险及以上直接拦截，中风险确认。 */
    CONSERVATIVE("conservative"),

    /** 均衡（默认）：不可逆破坏直接拦截，可能断网/破坏系统的高风险操作让用户确认。 */
    BALANCED("balanced"),

    /** 激进：不直接拦截高风险操作，只把不可逆与高风险动作交给用户确认后放行。 */
    AGGRESSIVE("aggressive"),
    ;

    companion object {
        val DEFAULT: DeviceSecurityMode = BALANCED

        fun resolve(persistedValue: String?): DeviceSecurityMode =
            entries.firstOrNull { it.persistedValue == persistedValue } ?: DEFAULT
    }
}
