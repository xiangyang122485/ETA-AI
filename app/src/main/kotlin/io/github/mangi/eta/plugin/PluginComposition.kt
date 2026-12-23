package io.github.mangi.eta.plugin

/** Stable identity for a declared base plugin or layer; distinct layers may use the same implementation. */
@JvmInline
value class PluginCompositionId(val value: String) {
    init {
        require(value.isNotBlank()) { "composition id is blank" }
    }
}

/** Runtime owner and implementation identity are separate even when legacy registrations use the same value. */
data class PluginInstanceIdentity(
    val ownerId: String,
    val implementationId: String,
) {
    init {
        require(OWNER_ID_PATTERN.matches(ownerId)) { "invalid plugin owner ID: $ownerId" }
        require(implementationId.isNotBlank()) { "plugin implementation ID is blank" }
    }

    private companion object {
        val OWNER_ID_PATTERN = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")
    }
}

/** A registered implementation and the default configuration selected by composition. */
data class PluginCompositionEntry(
    val instanceId: PluginCompositionId,
    val implementationId: String,
    val manifest: PluginManifest,
    val enabled: Boolean = manifest.defaultEnabled,
    val config: Map<String, Any?> = emptyMap(),
    /** Optional implementation-to-instance bindings for dependency selection. */
    val dependencyBindings: Map<String, PluginCompositionId> = emptyMap(),
) {
    val identity: PluginInstanceIdentity
        get() = PluginInstanceIdentity(instanceId.value, implementationId)
}

/** An explicitly ordered layer operation. Patch replaces, rather than merges, the complete config. */
sealed interface PluginCompositionOperation {
    data class Insert(val entry: PluginCompositionEntry) : PluginCompositionOperation
    data class Patch(
        val target: PluginCompositionId,
        val config: Map<String, Any?>,
        val enabled: Boolean? = null,
    ) : PluginCompositionOperation
    data class Remove(val target: PluginCompositionId) : PluginCompositionOperation
}

data class PluginCompositionLayer(
    val id: String,
    val operations: List<PluginCompositionOperation>,
)

data class PluginCompositionSpec(
    val base: List<PluginCompositionEntry>,
    val layers: List<PluginCompositionLayer> = emptyList(),
)

data class PluginCompositionDiagnostic(val code: Code, val subject: String, val detail: String) {
    enum class Code {
        DUPLICATE_ID,
        IMPLEMENTATION_UNKNOWN,
        TARGET_UNKNOWN,
        DEPENDENCY_CYCLE,
        DEPENDENCY_MISSING,
        DEPENDENCY_DISABLED,
        DEPENDENCY_AMBIGUOUS,
        DEPENDENCY_BINDING_INVALID,
    }
}

data class PluginCompositionResult(
    val entries: List<PluginCompositionEntry>,
    val diagnostics: List<PluginCompositionDiagnostic>,
) {
    val valid: Boolean get() = diagnostics.isEmpty()
}

/**
 * The host's single registration boundary for built-in composition entries and external packages.
 * Lifecycle authority remains in PluginHost; this plan only carries the validated identity and
 * ownership metadata into registration.
 */
internal data class EtapRegistrationCandidate(
    val packageDefinition: LoadedEtapPackage,
    val identity: PluginInstanceIdentity,
    val imported: Boolean = false,
)

internal data class PluginRegistrationPlan(
    val identity: PluginInstanceIdentity,
    val manifest: PluginManifest,
    val plugin: EtaPlugin,
    val defaultConfig: Map<String, Any?> = emptyMap(),
    val dependencyOwners: Map<String, String> = emptyMap(),
    val external: Boolean = false,
    val runtimeRequired: Boolean = true,
    val externalUiGrantEligible: Boolean = false,
    val externalDefinition: LoadedEtapPackage? = null,
) {
    init {
        require(identity.implementationId == manifest.id) { "PLUGIN_IMPLEMENTATION_ID_MISMATCH" }
        require(dependencyOwners.keys.all { it in manifest.requires }) {
            "PLUGIN_DEPENDENCY_BINDING_INVALID"
        }
    }
}

/** Resolves ordered declarations without executing plugins or interpreting configuration as authority. */
object PluginComposition {
    fun requireValid(
        spec: PluginCompositionSpec,
        implementations: Map<String, PluginManifest>,
    ): List<PluginCompositionEntry> {
        val result = resolve(spec, implementations)
        require(result.valid) {
            "invalid plugin composition: ${result.diagnostics.joinToString { "${it.code}:${it.subject}" }}"
        }
        return result.entries
    }

    /** Resolve a base and its ordered layers against implementation manifests keyed by implementation ID. */
    fun resolve(
        spec: PluginCompositionSpec,
        implementations: Map<String, PluginManifest>,
    ): PluginCompositionResult {
        val entries = linkedMapOf<PluginCompositionId, PluginCompositionEntry>()
        val diagnostics = mutableListOf<PluginCompositionDiagnostic>()
        val declared = mutableSetOf<PluginCompositionId>()

        fun add(entry: PluginCompositionEntry) {
            if (!declared.add(entry.instanceId)) {
                diagnostics += PluginCompositionDiagnostic(
                    PluginCompositionDiagnostic.Code.DUPLICATE_ID, entry.instanceId.value, "instance ID is repeated",
                )
                return
            }
            val manifest = implementations[entry.implementationId]
            if (manifest == null || manifest.id != entry.implementationId) {
                diagnostics += PluginCompositionDiagnostic(
                    PluginCompositionDiagnostic.Code.IMPLEMENTATION_UNKNOWN, entry.instanceId.value,
                    "unknown implementation ${entry.implementationId}",
                )
                return
            }
            val unknownBindings = entry.dependencyBindings.keys - manifest.requires
            if (unknownBindings.isNotEmpty()) {
                diagnostics += PluginCompositionDiagnostic(
                    PluginCompositionDiagnostic.Code.DEPENDENCY_BINDING_INVALID,
                    entry.instanceId.value,
                    "dependency bindings include undeclared implementations: ${unknownBindings.sorted()}",
                )
            }
            entries[entry.instanceId] = entry.copy(manifest = manifest)
        }

        spec.base.forEach(::add)
        for (layer in spec.layers) for (operation in layer.operations) when (operation) {
            is PluginCompositionOperation.Insert -> add(operation.entry)
            is PluginCompositionOperation.Patch -> {
                val old = entries[operation.target]
                if (old == null) diagnostics += PluginCompositionDiagnostic(
                    PluginCompositionDiagnostic.Code.TARGET_UNKNOWN, operation.target.value,
                    "patch target is missing or removed",
                ) else entries[operation.target] = old.copy(
                    config = operation.config.toMap(), enabled = operation.enabled ?: old.enabled,
                )
            }
            is PluginCompositionOperation.Remove -> {
                if (entries.remove(operation.target) == null) diagnostics += PluginCompositionDiagnostic(
                    PluginCompositionDiagnostic.Code.TARGET_UNKNOWN, operation.target.value,
                    "remove target is missing or already removed",
                )
            }
        }

        val implementationsInComposition = entries.values.map { it.implementationId }.toSet()
        val activeByImplementation = entries.values.filter { it.enabled }.groupBy { it.implementationId }
        val marks = mutableMapOf<PluginCompositionId, Int>()
        val cyclic = mutableSetOf<PluginCompositionId>()
        val reportedCycles = mutableSetOf<String>()
        fun visit(instanceId: PluginCompositionId, path: MutableList<PluginCompositionId>) {
            when (marks[instanceId]) {
                1 -> {
                    val start = path.indexOf(instanceId).coerceAtLeast(0)
                    val cycle = path.subList(start, path.size).toList()
                    cyclic += cycle
                    val key = cycle.map { it.value }.sorted().joinToString("|")
                    if (reportedCycles.add(key)) diagnostics += PluginCompositionDiagnostic(
                        PluginCompositionDiagnostic.Code.DEPENDENCY_CYCLE, cycle.joinToString(" -> ") { it.value },
                        "dependency cycle: ${(cycle + instanceId).joinToString(" -> ") { it.value }}",
                    )
                    return
                }
                2 -> return
            }
            marks[instanceId] = 1
            path.add(instanceId)
            val entry = entries.getValue(instanceId)
            for (dependency in entry.manifest.requires.sorted()) {
                val candidates = activeByImplementation[dependency].orEmpty()
                val boundInstanceId = entry.dependencyBindings[dependency]
                if (boundInstanceId == null && candidates.size > 1) {
                    diagnostics += PluginCompositionDiagnostic(
                        PluginCompositionDiagnostic.Code.DEPENDENCY_AMBIGUOUS,
                        entry.instanceId.value,
                        "dependency $dependency has multiple enabled instances: " +
                            candidates.joinToString { it.instanceId.value },
                    )
                    continue
                }
                val target = boundInstanceId?.let(entries::get)
                if (boundInstanceId != null &&
                    (target == null || !target.enabled || target.implementationId != dependency)
                ) {
                    diagnostics += PluginCompositionDiagnostic(
                        PluginCompositionDiagnostic.Code.DEPENDENCY_BINDING_INVALID,
                        entry.instanceId.value,
                        "dependency $dependency is not bound to an enabled matching instance",
                    )
                    continue
                }
                if (dependency !in implementations) {
                    diagnostics += PluginCompositionDiagnostic(
                        PluginCompositionDiagnostic.Code.DEPENDENCY_MISSING, entry.instanceId.value,
                        "required implementation $dependency is unknown",
                    )
                } else if (dependency !in implementationsInComposition) {
                    diagnostics += PluginCompositionDiagnostic(
                        PluginCompositionDiagnostic.Code.DEPENDENCY_MISSING, entry.instanceId.value,
                        "required implementation $dependency is not composed",
                    )
                } else if (candidates.isEmpty()) {
                    diagnostics += PluginCompositionDiagnostic(
                        PluginCompositionDiagnostic.Code.DEPENDENCY_DISABLED, entry.instanceId.value,
                        "required implementation $dependency is disabled",
                    )
                } else {
                    val selected = target ?: candidates.single()
                    visit(selected.instanceId, path)
                }
            }
            path.removeAt(path.lastIndex)
            marks[instanceId] = 2
        }
        entries.values.filter { it.enabled }.forEach { visit(it.instanceId, mutableListOf()) }
        for (instanceId in cyclic) {
            val entry = entries.getValue(instanceId)
            diagnostics += PluginCompositionDiagnostic(
                PluginCompositionDiagnostic.Code.DEPENDENCY_DISABLED, entry.instanceId.value,
                "required dependency chain contains a cycle",
            )
        }
        return PluginCompositionResult(entries.values.toList(), diagnostics.toList())
    }
}
