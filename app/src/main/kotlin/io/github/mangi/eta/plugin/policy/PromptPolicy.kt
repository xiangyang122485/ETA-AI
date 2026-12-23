package io.github.mangi.eta.plugin.policy

/**
 * 提示词策略：允许插件整体替换核心系统规则段。
 * 默认实现返回 null，表示沿用宿主内置规则；开发者选项的手工覆盖优先级仍高于插件。
 * 角色扮演与真实任务分开询问，避免一份文本同时服务两种场景。
 */
internal interface PromptPolicy {
    fun overrideCoreBody(roleplay: Boolean): String?
}

internal object DefaultPromptPolicy : PromptPolicy {
    override fun overrideCoreBody(roleplay: Boolean): String? = null
}