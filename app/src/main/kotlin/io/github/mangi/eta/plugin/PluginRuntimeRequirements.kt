package io.github.mangi.eta.plugin

data class PluginRuntimeResolutionContext(
    val platform: String,
    val architecture: String,
    val available: Collection<PluginRuntimeAvailability>,
    val bundled: Collection<PluginRuntimeAvailability> = emptyList(),
    val etaRuntimes: Collection<PluginRuntimeAvailability> = emptyList(),
    val etaRuntimesByProfile: Map<String, Collection<PluginRuntimeAvailability>> = emptyMap(),
    val profileProviders: Map<String, String> = emptyMap(),
    val external: Collection<PluginRuntimeAvailability> = emptyList(),
    val remoteAvailable: Set<String> = emptySet(),
)

internal object PluginRuntimeRequirements {
    fun evaluate(
        requirements: Collection<PluginRuntimeRequirement>,
        context: PluginRuntimeResolutionContext,
    ): List<PluginRuntimeRequirementResult> = requirements.map { requirement ->
        val sourceAvailable = when (requirement.source) {
            "host" -> context.available
            "bundled" -> context.bundled
            "eta_runtime" -> if (requirement.terminalProfileId == null) {
                context.etaRuntimes
            } else {
                context.etaRuntimesByProfile[requirement.terminalProfileId].orEmpty()
            }
            "external" -> context.external
            "remote" -> emptyList()
            else -> emptyList()
        }
        when {
            requirement.source == "remote" && requirement.id !in context.remoteAvailable ->
                PluginRuntimeRequirementResult(requirement, PluginRuntimeRequirementState.REMOTE_UNAVAILABLE)
            requirement.platform != null &&
                platformFor(requirement, sourceAvailable, context) != requirement.platform ->
                PluginRuntimeRequirementResult(requirement, PluginRuntimeRequirementState.PLATFORM_MISMATCH)
            requirement.architecture != null &&
                architectureFor(requirement, sourceAvailable, context) != requirement.architecture ->
                PluginRuntimeRequirementResult(requirement, PluginRuntimeRequirementState.PLATFORM_MISMATCH)
            requirement.source == "bundled" && requirement.bundlePath == null ->
                PluginRuntimeRequirementResult(requirement, PluginRuntimeRequirementState.BUNDLE_INVALID)
            else -> evaluateAvailable(requirement, sourceAvailable)
        }
    }

    private fun platformFor(
        requirement: PluginRuntimeRequirement,
        available: Collection<PluginRuntimeAvailability>,
        context: PluginRuntimeResolutionContext,
    ): String? = available.firstOrNull { it.id == requirement.id }?.platform
        ?: if (requirement.source == "eta_runtime") "linux" else context.platform

    private fun architectureFor(
        requirement: PluginRuntimeRequirement,
        available: Collection<PluginRuntimeAvailability>,
        context: PluginRuntimeResolutionContext,
    ): String? = available.firstOrNull { it.id == requirement.id }?.architecture
        ?: if (requirement.source == "eta_runtime") "aarch64" else context.architecture

    private fun evaluateAvailable(
        requirement: PluginRuntimeRequirement,
        available: Collection<PluginRuntimeAvailability>,
    ): PluginRuntimeRequirementResult {
        val match = available.firstOrNull {
            it.id == requirement.id && (requirement.executable == null || it.executable == requirement.executable)
        }
        return when {
            match == null -> PluginRuntimeRequirementResult(requirement, PluginRuntimeRequirementState.MISSING)
            requirement.version == null -> PluginRuntimeRequirementResult(requirement, PluginRuntimeRequirementState.SATISFIED, match)
            versionSatisfies(match.version, requirement.version) ->
                PluginRuntimeRequirementResult(requirement, PluginRuntimeRequirementState.SATISFIED, match)
            else -> PluginRuntimeRequirementResult(requirement, PluginRuntimeRequirementState.VERSION_MISMATCH, match)
        }
    }

    private fun versionSatisfies(actual: String?, constraint: String): Boolean {
        if (actual == null) return false
        val normalized = constraint.trim()
        val operator = when {
            normalized.startsWith(">=") -> ">="
            normalized.startsWith("<=") -> "<="
            normalized.startsWith(">") -> ">"
            normalized.startsWith("<") -> "<"
            normalized.startsWith("=") -> "="
            else -> "="
        }
        val expected = normalized.removePrefix(operator).trim()
        val actualParts = numericVersion(actual)
        val expectedParts = numericVersion(expected)
        if (actualParts == null || expectedParts == null) return actual == expected
        val comparison = compare(actualParts, expectedParts)
        return when (operator) {
            ">=" -> comparison >= 0
            "<=" -> comparison <= 0
            ">" -> comparison > 0
            "<" -> comparison < 0
            else -> comparison == 0
        }
    }

    private fun numericVersion(value: String): List<Int>? {
        val normalized = value.trim()
        if (!Regex("[0-9]+(?:\\.[0-9]+){0,2}(?:\\+[0-9A-Za-z.-]+)?").matches(normalized)) return null
        val parts = normalized.substringBefore('+').split('.').map { it.toIntOrNull() ?: return null }
        return parts + List(3 - parts.size) { 0 }
    }

    private fun compare(left: List<Int>, right: List<Int>): Int = (0..2).firstNotNullOfOrNull { index ->
        left[index].compareTo(right[index]).takeIf { it != 0 }
    } ?: 0
}
