package io.github.mangi.eta.agent.accessibility

/** 可在 JVM 中验证的节点身份指纹；viewId 不是列表项唯一标识。 */
internal data class AccessibilityNodeIdentity(
    val uniqueId: String,
    val windowId: Int,
    val packageName: String,
    val className: String,
    val viewId: String,
    val text: String,
    val description: String,
    val password: Boolean,
) {
    val strong: Boolean
        get() = uniqueId.isNotBlank() || text.isNotBlank() || description.isNotBlank()

    fun matches(refreshed: AccessibilityNodeIdentity): Boolean {
        if (windowId != refreshed.windowId) return false
        if (packageName != refreshed.packageName) return false
        if (className != refreshed.className) return false
        if (password != refreshed.password) return false
        if (uniqueId != refreshed.uniqueId) return false
        if (viewId.isNotBlank() && viewId != refreshed.viewId) return false
        // uniqueId 只证明还是同一个虚拟节点，不证明它仍表达模型观察时的动作语义。
        if (text != refreshed.text) return false
        if (description != refreshed.description) return false
        return true
    }
}

/**
 * 窗口内容变化后，只有真正稳定且在观察范围内可证明唯一的身份才能继续使用。
 * 截断快照无法证明 text/desc 指纹在窗口其余部分不存在重复项。
 */
internal object AccessibilityIdentityFreshnessPolicy {
    fun canBypassContentChange(
        hasUniqueId: Boolean,
        snapshotTruncated: Boolean,
        identityMatchCount: Int,
    ): Boolean =
        identityMatchCount == 1 && (hasUniqueId || !snapshotTruncated)
}

/**
 * 设置页那种没有文字的整行（LinearLayout 本身可点、文字在子 View 里）在界面里同样很常见：
 * 内容代次一变，语义身份就给不出"还是它"的证据，而这种行往往正是模型要点的那一行。
 *
 * 这一档用几何身份：同窗口、同包、同类、同框，且在整份未截断快照里只有一处。
 * 布局一动框就变、滚动一下框也变，代次变化但框原样时才是用户眼前那一个控件。
 */
internal object AccessibilityGeometryFreshnessPolicy {
    fun canRelocateByGeometry(
        hasStrongIdentity: Boolean,
        snapshotTruncated: Boolean,
        geometryMatchCount: Int,
    ): Boolean = !hasStrongIdentity && !snapshotTruncated && geometryMatchCount == 1
}
