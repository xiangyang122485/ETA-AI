package io.github.mangi.eta.agent.frida

/**
 * 改写在 guest 侧由 apktool 解出的文本 AndroidManifest.xml。
 *
 * 目标 APK 换一个包名才能与原应用共存，因此这里要同时处理三件事：
 * 1. 先展开所有相对组件名——`.MainActivity` 是相对「旧」包名的，改包名之后再展开就指向不存在的类；
 * 2. 旧包名前缀出现在 authorities、自定义权限、taskAffinity 上时一并换掉，否则与原应用抢同一个 authority 会装不上；
 * 3. 强制 `extractNativeLibs=false`、补 INTERNET/ACCESS_LOCAL_NETWORK、挂上引导 ContentProvider。
 *
 * 只做文本替换，不重新序列化 XML：apktool 回编译时会校验 XML 合法性，改坏了会当场报错。
 */
internal object FridaManifest {

    class ManifestException(val code: String, message: String) : Exception(message)

    data class Result(
        val text: String,
        val originalPackage: String,
        val targetPackage: String,
        val expandedNames: Int,
        val providerAuthority: String,
    )

    const val PROVIDER_CLASS = "io.github.mangi.eta.frida.FridaInitProvider"

    private val COMPONENT_ELEMENTS = setOf(
        "application", "activity", "activity-alias", "service", "receiver", "provider", "instrumentation",
    )
    /** 这些属性里的 `.Foo` 相对写法都相对清单的 package 解包名，换包名前必须先展开成全名。 */
    private val CLASS_ATTRIBUTES = listOf(
        "android:name",
        "android:targetActivity",
        "android:parentActivityName",
        "android:backupAgent",
        "android:appComponentFactory",
        "android:manageSpaceActivity",
        "android:zygotePreloadName",
    )
    private val PREFIX_ATTRIBUTES = listOf(
        "android:authorities", "android:permission", "android:readPermission", "android:writePermission",
        "android:taskAffinity",
    )
    private val PERMISSION_ELEMENTS = setOf("permission", "uses-permission", "permission-tree", "permission-group")
    private val TAG = Regex("<(/?)([A-Za-z_][\\w:.\\-]*)((?:[^>\"']|\"[^\"]*\"|'[^']*')*)>")

    /** 注入包名：保留原包名做前缀，便于在应用列表里认出它来自哪一个应用。 */
    fun clonePackage(original: String, suffix: String): String {
        val cleaned = suffix.lowercase().filter { it.isLetterOrDigit() }.take(24).ifEmpty { "default" }
        return "$original.eta.frida.$cleaned"
    }

    /** 取 APK 清单里的原包名；apktool 解出的文本与回编译前都用同一份判断。 */
    fun packageOf(text: String): String? =
        TAG.findAll(text)
            .firstOrNull { it.groupValues[2] == "manifest" && it.groupValues[1].isEmpty() }
            ?.let { attrValue(it.value, "package") }

    fun rewrite(source: String, targetPackage: String): Result {
        if (targetPackage.isBlank() || targetPackage.any { !(it.isLetterOrDigit() || it == '.' || it == '_') }) {
            throw ManifestException("INVALID_PACKAGE", "目标包名不合法：$targetPackage")
        }
        val manifestTag = TAG.findAll(source).firstOrNull { it.groupValues[2] == "manifest" && it.groupValues[1].isEmpty() }
            ?: throw ManifestException("MANIFEST_INVALID", "AndroidManifest.xml 缺少 manifest 元素")
        val original = attrValue(manifestTag.value, "package")
            ?: throw ManifestException("MANIFEST_INVALID", "AndroidManifest.xml 缺少 package 属性")
        if (original == targetPackage) throw ManifestException("PACKAGE_UNCHANGED", "目标包名与原包名相同")
        if (attrValue(manifestTag.value, "android:sharedUserId") != null) {
            throw ManifestException(
                "SHARED_USER_ID_UNSUPPORTED",
                "该应用声明了 android:sharedUserId，换包名会被签名与共享 UID 校验拦下，不能注入",
            )
        }
        val applicationTag = TAG.findAll(source)
            .firstOrNull { it.groupValues[2] == "application" && it.groupValues[1].isEmpty() }
            ?: throw ManifestException("MANIFEST_INVALID", "AndroidManifest.xml 缺少 application 元素")
        if (attrValue(applicationTag.value, "android:hasCode") == "false") {
            throw ManifestException("HAS_CODE_UNSUPPORTED", "该应用声明 android:hasCode=\"false\"，注入的引导 dex 不会被加载")
        }

        var expanded = 0
        val rewritten = TAG.replace(source) { match ->
            val name = match.groupValues[2]
            var tag = match.value
            if (name in COMPONENT_ELEMENTS) {
                for (attribute in CLASS_ATTRIBUTES) {
                    val value = attrValue(tag, attribute)
                    if (value != null && value.startsWith(".")) {
                        tag = replaceAttr(tag, attribute, original + value)
                        expanded++
                    }
                }
            }
            if (name in PERMISSION_ELEMENTS) {
                val value = attrValue(tag, "android:name")
                if (value != null && hasPackagePrefix(value, original)) {
                    tag = replaceAttr(tag, "android:name", renamePrefix(value, original, targetPackage))
                }
            }
            for (attribute in PREFIX_ATTRIBUTES) {
                val value = attrValue(tag, attribute)
                if (value != null && hasPackagePrefix(value, original)) {
                    tag = replaceAttr(tag, attribute, renamePrefix(value, original, targetPackage))
                }
            }
            tag
        }

        var text = usePackage(rewritten, targetPackage)
        text = ensurePermission(text, "android.permission.INTERNET")
        text = ensurePermission(text, "android.permission.ACCESS_LOCAL_NETWORK")
        text = forceExtractNativeLibs(text, false)
        val authority = "$targetPackage.eta.frida"
        text = addProvider(text, authority)

        verify(text, targetPackage, authority)
        return Result(text, original, targetPackage, expanded, authority)
    }

    /** 核对改写结果；缺一项就报错，不把半成品交给 apktool 回编译。 */
    fun verify(text: String, targetPackage: String, authority: String) {
        val manifestTag = TAG.findAll(text).firstOrNull { it.groupValues[2] == "manifest" }
            ?: throw ManifestException("MANIFEST_INVALID", "改写后缺少 manifest 元素")
        if (attrValue(manifestTag.value, "package") != targetPackage) {
            throw ManifestException("MANIFEST_INVALID", "改写后 package 属性不是 $targetPackage")
        }
        val applicationTag = TAG.findAll(text).firstOrNull { it.groupValues[2] == "application" && it.groupValues[1].isEmpty() }
            ?: throw ManifestException("MANIFEST_INVALID", "改写后缺少 application 元素")
        if (attrValue(applicationTag.value, "android:extractNativeLibs") != "false") {
            throw ManifestException("MANIFEST_INVALID", "改写后 android:extractNativeLibs 不是 false")
        }
        val providers = TAG.findAll(text).filter { it.groupValues[2] == "provider" && it.groupValues[1].isEmpty() }
        if (providers.none { attrValue(it.value, "android:authorities") == authority }) {
            throw ManifestException("MANIFEST_INVALID", "改写后缺少引导 provider（authority=$authority）")
        }
        if (TAG.findAll(text).any { match ->
                match.groupValues[2] in COMPONENT_ELEMENTS &&
                    CLASS_ATTRIBUTES.any { attribute -> attrValue(match.value, attribute)?.startsWith(".") == true }
            }
        ) {
            throw ManifestException("MANIFEST_INVALID", "改写后仍有未展开的相对组件名")
        }
    }

    private fun hasPackagePrefix(value: String, prefix: String): Boolean =
        value == prefix || value.startsWith("$prefix.") || value.startsWith("$prefix:")

    private fun renamePrefix(value: String, from: String, to: String): String = to + value.substring(from.length)

    private fun usePackage(text: String, targetPackage: String): String {
        val match = TAG.findAll(text).firstOrNull { it.groupValues[2] == "manifest" && it.groupValues[1].isEmpty() }
            ?: throw ManifestException("MANIFEST_INVALID", "AndroidManifest.xml 缺少 manifest 元素")
        return text.replaceRange(match.range, replaceAttr(match.value, "package", targetPackage))
    }

    private fun ensurePermission(text: String, permission: String): String {
        val present = TAG.findAll(text).any {
            it.groupValues[2] == "uses-permission" && attrValue(it.value, "android:name") == permission
        }
        if (present) return text
        val application = TAG.findAll(text).firstOrNull { it.groupValues[2] == "application" && it.groupValues[1].isEmpty() }
            ?: throw ManifestException("MANIFEST_INVALID", "AndroidManifest.xml 缺少 application 元素")
        return text.substring(0, application.range.first) +
            "<uses-permission android:name=\"$permission\"/>\n    " +
            text.substring(application.range.first)
    }

    private fun forceExtractNativeLibs(text: String, value: Boolean): String {
        val application = TAG.findAll(text).firstOrNull { it.groupValues[2] == "application" && it.groupValues[1].isEmpty() }
            ?: throw ManifestException("MANIFEST_INVALID", "AndroidManifest.xml 缺少 application 元素")
        val tag = application.value
        val replaced = if (attrValue(tag, "android:extractNativeLibs") != null) {
            replaceAttr(tag, "android:extractNativeLibs", value.toString())
        } else {
            appendAttr(tag, "android:extractNativeLibs", value.toString())
        }
        return text.replaceRange(application.range, replaced)
    }

    private fun addProvider(text: String, authority: String): String {
        val application = TAG.findAll(text).firstOrNull { it.groupValues[2] == "application" && it.groupValues[1].isEmpty() }
            ?: throw ManifestException("MANIFEST_INVALID", "AndroidManifest.xml 缺少 application 元素")
        val tag = application.value
        val selfClosing = tag.trimEnd().endsWith("/>")
        if (selfClosing) {
            val opened = tag.trimEnd().removeSuffix("/>") + ">"
            val provider = providerElement(authority)
            return text.replaceRange(
                application.range,
                opened + provider + "</application>",
            )
        }
        val provider = providerElement(authority)
        val insertAt = application.range.last + 1
        return text.substring(0, insertAt) + provider + text.substring(insertAt)
    }

    private fun providerElement(authority: String): String =
        "\n        <provider android:name=\"$PROVIDER_CLASS\" android:authorities=\"$authority\" android:exported=\"false\"/>"

    /** 取属性值；[attribute] 是完整的 `android:name` 或 `package`。 */
    fun attrValue(tag: String, attribute: String): String? {
        val match = Regex("\\s" + Regex.escape(attribute) + "\\s*=\\s*\"([^\"]*)\"").find(tag) ?: return null
        return match.groupValues[1]
    }

    private fun replaceAttr(tag: String, attribute: String, value: String): String {
        val regex = Regex("(\\s" + Regex.escape(attribute) + "\\s*=\\s*)\"[^\"]*\"")
        val escaped = value.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;")
        if (!regex.containsMatchIn(tag)) throw ManifestException("MANIFEST_INVALID", "缺少属性 $attribute")
        return regex.replace(tag) { match -> match.groupValues[1] + "\"$escaped\"" }
    }

    private fun appendAttr(tag: String, attribute: String, value: String): String {
        val trimmed = tag.trimEnd()
        return if (trimmed.endsWith("/>")) {
            trimmed.removeSuffix("/>") + " $attribute=\"$value\"/>"
        } else {
            trimmed.removeSuffix(">") + " $attribute=\"$value\">"
        }
    }
}
