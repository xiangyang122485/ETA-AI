package io.github.mangi.eta.ui.screens.terminal

import androidx.annotation.StringRes
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.terminal.LinuxDistribution

/**
 * 高级直装的常用包清单：包名固定在这里，界面只按这份清单拼命令。
 *
 * 校验直接用包管理器自己的数据：Debian 逐包 `dpkg --verify` 比对 md5sums；Alpine 先
 * `apk fetch` 取回包，再逐个 `apk verify` 校验签名与内容，最后只从这些已校验的包离线安装。
 * 仓库索引与包哈希在下载阶段也由 APT/APK 按签名索引核对。校验不通过用专用退出码回传，
 * 界面据此区分“装上了但校验没过”。
 */
internal object PackageCatalog {
    const val MAX_PACKAGES = 12
    const val VERIFY_FAILED_EXIT_CODE = 76

    private const val NOT_INSTALLED_EXIT_CODE = 74

    val packageNamePattern = Regex("[A-Za-z0-9][A-Za-z0-9+._-]*")

    internal data class Entry(val name: String, @StringRes val summary: Int)

    internal data class PackageState(val installedVersion: String?, val candidateVersion: String?)

    fun entries(distribution: LinuxDistribution): List<Entry> = when (distribution) {
        LinuxDistribution.DEBIAN -> DEBIAN_ENTRIES
        LinuxDistribution.ALPINE -> ALPINE_ENTRIES
    }

    /** 一次问清整份清单的已装版本与仓库候选版本；输出每行 `包名|已装|候选`。 */
    fun probeCommand(distribution: LinuxDistribution, names: List<String>): String {
        require(names.isNotEmpty()) { "探测清单不能为空" }
        val args = names.joinToString(" ")
        return when (distribution) {
            LinuxDistribution.DEBIAN -> """
                for eta_pkg in $args; do
                  eta_installed=`dpkg-query -W -f='${'$'}{Version}' "${'$'}eta_pkg" 2>/dev/null` || eta_installed=
                  eta_candidate=`apt-cache policy "${'$'}eta_pkg" 2>/dev/null | awk '/^  Candidate:/{print ${'$'}2; exit}'`
                  [ "${'$'}eta_candidate" = "(none)" ] && eta_candidate=
                  printf '%s|%s|%s\n' "${'$'}eta_pkg" "${'$'}eta_installed" "${'$'}eta_candidate"
                done
            """.trimIndent()
            LinuxDistribution.ALPINE -> """
                for eta_pkg in $args; do
                  eta_version=`apk list --installed "${'$'}eta_pkg" 2>/dev/null | head -n 1 | awk '{print ${'$'}1}'`
                  printf '%s|%s\n' "${'$'}eta_pkg" "${'$'}eta_version"
                done
            """.trimIndent()
        }
    }

    fun parseProbe(
        distribution: LinuxDistribution,
        output: String,
    ): Map<String, PackageState> = buildMap {
        output.lineSequence().forEach { line ->
            val fields = line.trim().split('|')
            if (fields.isEmpty()) return@forEach
            val name = fields[0].trim()
            if (name.isEmpty()) return@forEach
            when (distribution) {
                LinuxDistribution.DEBIAN -> {
                    val installed = fields.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
                    val candidate = fields.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() }
                    put(name, PackageState(installed, candidate))
                }
                LinuxDistribution.ALPINE -> {
                    val installed = fields.getOrNull(1)?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?.removePrefix("$name-")
                    put(name, PackageState(installed, candidateVersion = null))
                }
            }
        }
    }

    /**
     * 安装后立刻用包数据库复核：包必须在、版本读得到、文件内容与安装时记录一致。
     * 任何一项不满足都以 [VERIFY_FAILED_EXIT_CODE] 退出，不再把“装完即成功”当结论。
     */
    fun installCommand(distribution: LinuxDistribution, names: List<String>): String {
        require(names.isNotEmpty()) { "至少一个包" }
        require(names.size <= MAX_PACKAGES) { "一次最多 $MAX_PACKAGES 个包" }
        require(names.all { it.matches(packageNamePattern) }) { "包名不合法" }
        val args = names.joinToString(" ")
        return when (distribution) {
            LinuxDistribution.DEBIAN -> """
                eta_pkgs="$args"
                /usr/local/bin/eta-apt install ${'$'}eta_pkgs || exit ${'$'}?
                eta_versions=`dpkg-query -W -f='${'$'}{Package} ${'$'}{Version}\n' ${'$'}eta_pkgs` || exit $NOT_INSTALLED_EXIT_CODE
                eta_changed=`dpkg --verify ${'$'}eta_pkgs` || exit $NOT_INSTALLED_EXIT_CODE
                [ -z "${'$'}eta_changed" ] || { printf '%s\n' "${'$'}eta_changed" >&2; exit $VERIFY_FAILED_EXIT_CODE; }
                printf '%s\n' "${'$'}eta_versions"
            """.trimIndent()
            LinuxDistribution.ALPINE -> """
                eta_pkgs="$args"
                rm -f /var/cache/apk/*.apk
                /usr/local/bin/eta-apk download ${'$'}eta_pkgs || exit ${'$'}?
                for eta_apk in /var/cache/apk/*.apk; do
                  [ -e "${'$'}eta_apk" ] || { printf 'no cached package\n' >&2; exit $VERIFY_FAILED_EXIT_CODE; }
                  apk verify "${'$'}eta_apk" >/dev/null || exit $VERIFY_FAILED_EXIT_CODE
                done
                apk add --no-network /var/cache/apk/*.apk || exit ${'$'}?
                for eta_pkg in ${'$'}eta_pkgs; do apk info -e "${'$'}eta_pkg" >/dev/null 2>&1 || exit $NOT_INSTALLED_EXIT_CODE; done
                for eta_pkg in ${'$'}eta_pkgs; do apk list --installed "${'$'}eta_pkg" | head -n 1; done
            """.trimIndent()
        }
    }

    private val DEBIAN_ENTRIES = listOf(
        Entry("git", R.string.linux_market_pkg_git),
        Entry("curl", R.string.linux_market_pkg_curl),
        Entry("wget", R.string.linux_market_pkg_wget),
        Entry("jq", R.string.linux_market_pkg_jq),
        Entry("ripgrep", R.string.linux_market_pkg_ripgrep),
        Entry("tmux", R.string.linux_market_pkg_tmux),
        Entry("htop", R.string.linux_market_pkg_htop),
        Entry("vim", R.string.linux_market_pkg_vim),
        Entry("python3", R.string.linux_market_pkg_python3),
        Entry("nodejs", R.string.linux_market_pkg_nodejs),
        Entry("build-essential", R.string.linux_market_pkg_build_tools),
        Entry("cmake", R.string.linux_market_pkg_cmake),
    )

    private val ALPINE_ENTRIES = listOf(
        Entry("git", R.string.linux_market_pkg_git),
        Entry("curl", R.string.linux_market_pkg_curl),
        Entry("wget", R.string.linux_market_pkg_wget),
        Entry("jq", R.string.linux_market_pkg_jq),
        Entry("ripgrep", R.string.linux_market_pkg_ripgrep),
        Entry("tmux", R.string.linux_market_pkg_tmux),
        Entry("htop", R.string.linux_market_pkg_htop),
        Entry("vim", R.string.linux_market_pkg_vim),
        Entry("python3", R.string.linux_market_pkg_python3),
        Entry("nodejs", R.string.linux_market_pkg_nodejs),
        Entry("build-base", R.string.linux_market_pkg_build_tools),
        Entry("cmake", R.string.linux_market_pkg_cmake),
    )
}
