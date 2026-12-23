package io.github.mangi.eta.agent.frida

/**
 * apktool 3.x 把 `resourcesInfo.packageName` 原样交给 aapt2 的 `--rename-resources-package`。
 * 没有资源表的 APK 解出来这一项是空串，aapt2 会以「所有资源包都必须有名字」断言失败直接 abort
 * （exit 134，apktool 只报一句 exit code）。没有资源包就没有可改名的对象，整块去掉即可。
 */
internal object FridaApktoolMetadata {

    data class Normalized(val yaml: String, val resourcesPackage: String?)

    /**
     * 资源包名为空或缺失时删掉 `resourcesInfo` 块；有名字时原样返回（名字里的引号会被去掉，
     * 因为 aapt2 认的是裸值，而 apktool 写 YAML 时可能加引号）。
     */
    fun normalizeResourcesInfo(yaml: String): Normalized {
        val lines = yaml.split('\n')
        val start = lines.indexOfFirst { it.trimEnd() == RESOURCES_INFO }
        if (start < 0) return Normalized(yaml, null)
        var end = start + 1
        while (end < lines.size && (lines[end].startsWith(" ") || lines[end].startsWith("\t"))) end++
        val declared = lines.subList(start + 1, end)
            .firstOrNull { it.trimStart().startsWith(PACKAGE_NAME) }
            ?.substringAfter(PACKAGE_NAME)
            ?.trim()
            ?.trim('"', '\'')
            .orEmpty()
        if (declared.isNotEmpty()) return Normalized(yaml, declared)
        val kept = lines.subList(0, start) + lines.subList(end, lines.size)
        return Normalized(kept.joinToString("\n"), null)
    }

    private const val RESOURCES_INFO = "resourcesInfo:"
    private const val PACKAGE_NAME = "packageName:"
}
