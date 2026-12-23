package io.github.mangi.eta.data.repository.migration

import java.security.Security

/**
 * Robolectric 会把 Conscrypt 插到 JCE 提供者首位；这个 JVM 里它的 jar 签名校验会抛
 * SecurityException，把 Cipher.getInstance 整个带崩（与业务代码无关）。测试里摘掉它，
 * 退回 JDK 自带的 SunJCE 即可。
 */
internal fun dropConscryptProvider() {
    Security.getProviders()
        .filter { it.name == "Conscrypt" || it.javaClass.name.startsWith("org.conscrypt") }
        .forEach { Security.removeProvider(it.name) }
}
