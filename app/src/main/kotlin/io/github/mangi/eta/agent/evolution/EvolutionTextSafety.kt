package io.github.mangi.eta.agent.evolution

import io.github.mangi.eta.core.SensitiveText

/**
 * 提炼输出与落盘预检共用的敏感内容判据。
 *
 * 两处各判一次不是重复：解析器挡住模型输出，预检挡住任何绕过解析器直接落盘的路径。
 */
internal object EvolutionTextSafety {
    fun isSensitive(text: String): Boolean = SensitiveText.isSensitive(text)
}
