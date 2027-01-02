package io.github.mangi.eta.agent.terminal.linux

import io.github.mangi.eta.agent.terminal.LinuxDistribution

/** 在 Alpine / Debian rootfs 里按需安装包，并确认关键可执行文件已就位。 */
internal fun linuxEnsurePackagesCommand(
    distribution: LinuxDistribution,
    packages: List<String>,
    requiredExecutables: List<String>,
): String {
    val install = when (distribution) {
        LinuxDistribution.ALPINE -> "/usr/local/bin/eta-apk install ${packages.joinToString(" ")}"
        LinuxDistribution.DEBIAN -> "/usr/local/bin/eta-apt install ${packages.joinToString(" ")}"
    }
    val check = requiredExecutables.joinToString(" && ") { "test -x ${io.github.mangi.eta.agent.terminal.shellQuote(it)}" }
    return if (check.isBlank()) install else "($check) || $install"
}
