package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.ExtensionPoints
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginCrashGuard
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.plugin.PromptPresetContribution
import io.github.mangi.eta.plugin.PromptSegment
import io.github.mangi.eta.plugin.policy.CompactionPolicy
import io.github.mangi.eta.plugin.policy.DefaultCompactionPolicy
import io.github.mangi.eta.plugin.policy.DefaultPromptPolicy
import io.github.mangi.eta.plugin.policy.DefaultReflectionPolicy
import io.github.mangi.eta.plugin.policy.PromptPolicy
import io.github.mangi.eta.plugin.policy.ReflectionPolicy

/** Agent consumers bind policy values to the active service owner and its activation generation. */
internal object AgentPluginPolicyAccess {
    private const val REFLECTION_IMPLEMENTATION = "core.reflection"
    private const val COMPACTION_IMPLEMENTATION = "core.compaction"
    private const val PROMPT_IMPLEMENTATION = "core.prompt"

    internal class InvocationResult<R>(val value: R)

    internal data class SidecarPromptBinding(
        val ownerId: String,
        val generation: Long,
        val pluginId: String,
        val name: String,
        val text: String,
    )

    internal class PolicySnapshot<T : Any> internal constructor(
        private val host: PluginHost?,
        val ownerId: String?,
        val generation: Long?,
        val value: T,
        private val fallback: T,
        private val serviceBinding: PluginHost.ServiceBinding<T>?,
    ) {
        private var fellBack = false
        val key: String get() = serviceBinding?.let { "${it.ownerId}:${it.activationGeneration}" } ?: "default"
        val effectiveKey: String get() = if (fellBack || !isCurrent()) "default" else key

        fun isCurrent(): Boolean {
            val binding = serviceBinding ?: return ownerId == null
            val activeHost = host ?: return false
            return synchronized(activeHost) {
                !activeHost.safeModeActive && activeHost.isCurrentServiceBinding(binding)
            }
        }

        fun <R> invoke(block: (T) -> R): R {
            val binding = serviceBinding
            val activeHost = host
            if (binding != null && activeHost != null) {
                val result = synchronized(activeHost) {
                    if (!isCurrent()) null else try {
                        InvocationResult(PluginCrashGuard.run(binding.ownerId) { block(binding.instance) })
                            .takeIf { isCurrent() }
                    } catch (failure: Throwable) {
                        if (isCurrent()) activeHost.recordCrash(binding.ownerId, binding.activationGeneration, failure)
                        null
                    }
                }
                if (result != null) return result.value
            }
            fellBack = true
            return block(fallback)
        }

        fun <R> withCurrent(block: () -> R): InvocationResult<R>? {
            val activeHost = host ?: return InvocationResult(block())
            val binding = serviceBinding ?: return InvocationResult(block())
            return synchronized(activeHost) {
                if (!isCurrent()) null else InvocationResult(block())
            }
        }

        fun fallbackValue(): T = fallback
    }

    internal data class PromptPresetBinding(
        val ownerId: String,
        val generation: Long,
        val preset: PromptPresetContribution,
        private val host: PluginHost,
    ) {
        fun isCurrent(): Boolean = synchronized(host) {
            !host.safeModeActive &&
                io.github.mangi.eta.plugin.PluginCapability.PROMPT_OVERRIDE in host.grantedCapabilities(ownerId) &&
                host.isActiveContribution(ownerId, generation, ExtensionPoints.PROMPT_PRESETS, preset)
        }
    }

    internal data class PromptSegmentBinding(
        val ownerId: String,
        val generation: Long,
        val segment: PromptSegment,
        private val host: PluginHost,
    ) {
        fun isCurrent(): Boolean = synchronized(host) {
            !host.safeModeActive &&
                io.github.mangi.eta.plugin.PluginCapability.PROMPT in host.grantedCapabilities(ownerId) &&
                host.isActiveContribution(ownerId, generation, ExtensionPoints.PROMPT_SEGMENTS, segment)
        }
    }

    internal fun isCurrentAgentToolBinding(
        binding: EtaKernel.AgentToolBinding,
        host: PluginHost? = EtaKernel.pluginHost(),
    ): Boolean {
        val activeHost = host ?: return false
        return synchronized(activeHost) {
            !activeHost.safeModeActive &&
                io.github.mangi.eta.plugin.PluginCapability.AGENT_TOOLS in activeHost.grantedCapabilities(binding.ownerId) &&
                activeHost.isActiveContribution(
                    binding.ownerId,
                    binding.activationGeneration,
                    ExtensionPoints.AGENT_TOOLS,
                    binding.contribution,
                )
        }
    }

    internal class CompactionSettings internal constructor(
        private val pluginValues: List<Int>,
        val binding: PolicySnapshot<CompactionPolicy>,
    ) {
        fun isCurrent(): Boolean = binding.isCurrent()

        fun <R> withCurrentOrFallback(block: () -> R, fallback: () -> R): R {
            if (binding.ownerId == null) return block()
            val result = binding.withCurrent(block)
            return if (result == null) fallback() else result.value
        }

        private fun value(index: Int, fallback: Int): Int = if (isCurrent()) pluginValues[index] else fallback

        val toolLedgerMaxEntries: Int get() = value(0, DefaultCompactionPolicy.toolLedgerMaxEntries)
        val toolLedgerBudgetChars: Int get() = value(1, DefaultCompactionPolicy.toolLedgerBudgetChars)
        val compactLedgerMaxEntries: Int get() = value(2, DefaultCompactionPolicy.compactLedgerMaxEntries)
        val compactLedgerBudgetChars: Int get() = value(3, DefaultCompactionPolicy.compactLedgerBudgetChars)
        val maxSummaryChars: Int get() = value(4, DefaultCompactionPolicy.maxSummaryChars)
    }

    fun reflection(source: PluginHost? = EtaKernel.pluginHost()): PolicySnapshot<ReflectionPolicy> =
        bind(source, REFLECTION_IMPLEMENTATION, ReflectionPolicy::class.java, DefaultReflectionPolicy)

    fun prompt(source: PluginHost? = EtaKernel.pluginHost()): PolicySnapshot<PromptPolicy> =
        bind(source, PROMPT_IMPLEMENTATION, PromptPolicy::class.java, DefaultPromptPolicy)

    fun compaction(source: PluginHost? = EtaKernel.pluginHost()): CompactionSettings {
        val binding = bind(source, COMPACTION_IMPLEMENTATION, CompactionPolicy::class.java, DefaultCompactionPolicy)
        val values = binding.invoke { policy ->
            require(policy.toolLedgerMaxEntries in 1..10_000)
            require(policy.toolLedgerBudgetChars in 1..1_000_000)
            require(policy.compactLedgerMaxEntries in 1..10_000)
            require(policy.compactLedgerBudgetChars in 1..1_000_000)
            require(policy.maxSummaryChars in 1..1_000_000)
            listOf(
                policy.toolLedgerMaxEntries,
                policy.toolLedgerBudgetChars,
                policy.compactLedgerMaxEntries,
                policy.compactLedgerBudgetChars,
                policy.maxSummaryChars,
            )
        }
        val fallback = listOf(
            DefaultCompactionPolicy.toolLedgerMaxEntries,
            DefaultCompactionPolicy.toolLedgerBudgetChars,
            DefaultCompactionPolicy.compactLedgerMaxEntries,
            DefaultCompactionPolicy.compactLedgerBudgetChars,
            DefaultCompactionPolicy.maxSummaryChars,
        )
        val effective = if (binding.isCurrent()) values else fallback
        return CompactionSettings(effective, binding)
    }

    fun promptPreset(
        roleplay: Boolean,
        source: PluginHost? = EtaKernel.pluginHost(),
    ): PromptPresetBinding? {
        val host = source ?: return null
        return synchronized(host) {
            if (host.safeModeActive) return@synchronized null
            host.activeExtensionsWithOwner(ExtensionPoints.PROMPT_PRESETS)
                .mapNotNull { (ownerId, preset) ->
                    if (roleplay && preset.realTasksOnly || !roleplay && preset.roleplayOnly) return@mapNotNull null
                    val generation = host.activationGeneration(ownerId) ?: return@mapNotNull null
                    PromptPresetBinding(ownerId, generation, preset, host)
                }
                .filter(PromptPresetBinding::isCurrent)
                .sortedWith(compareBy<PromptPresetBinding> { it.preset.priority }.thenBy { it.ownerId }.thenBy { it.preset.id })
                .firstOrNull()
        }
    }

    fun promptSegments(
        roleplay: Boolean,
        source: PluginHost? = EtaKernel.pluginHost(),
    ): List<PromptSegmentBinding> {
        val host = source ?: return emptyList()
        return synchronized(host) {
            if (host.safeModeActive) return@synchronized emptyList()
            host.activeExtensionsWithOwner(ExtensionPoints.PROMPT_SEGMENTS)
                .mapNotNull { (ownerId, segment) ->
                    if (roleplay && segment.realTasksOnly || !roleplay && segment.roleplayOnly) return@mapNotNull null
                    val generation = host.activationGeneration(ownerId) ?: return@mapNotNull null
                    PromptSegmentBinding(ownerId, generation, segment, host)
                }
                .sortedBy { it.segment.priority }
        }
    }

    fun sidecarPromptSegments(
        source: PluginHost? = EtaKernel.pluginHost(),
    ): List<SidecarPromptBinding> {
        val host = source ?: return emptyList()
        val sections = io.github.mangi.eta.kernel.EtaSidecarManager.promptSections()
        if (sections.isEmpty()) return emptyList()
        return synchronized(host) {
            if (host.safeModeActive) return@synchronized emptyList()
            val enabledOwners = host.status()
                .filter { it.external && it.state == PluginHost.PluginState.ENABLED }
                .map { it.ownerId }
                .toSet()
            sections.mapNotNull { section ->
                if (section.ownerId !in enabledOwners) return@mapNotNull null
                if (PluginCapability.SIDECAR_PLUGIN !in host.grantedCapabilities(section.ownerId)) return@mapNotNull null
                val generation = host.activationGeneration(section.ownerId) ?: return@mapNotNull null
                SidecarPromptBinding(
                    ownerId = section.ownerId,
                    generation = generation,
                    pluginId = section.pluginId,
                    name = section.name,
                    text = section.text,
                )
            }
        }
    }

    private fun <T : Any> bind(
        host: PluginHost?,
        implementationId: String,
        type: Class<T>,
        fallback: T,
    ): PolicySnapshot<T> {
        if (host == null) return PolicySnapshot(null, null, null, fallback, fallback, null)
        val binding = host.serviceBinding(type, implementationId)
            ?.takeIf(host::isCurrentServiceBinding)
            ?: return PolicySnapshot(host, null, null, fallback, fallback, null)
        return PolicySnapshot(
            host = host,
            ownerId = binding.ownerId,
            generation = binding.activationGeneration,
            value = binding.instance,
            fallback = fallback,
            serviceBinding = binding,
        )
    }
}
