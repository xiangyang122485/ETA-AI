package io.github.mangi.eta.plugin

import io.github.mangi.eta.plugin.builtin.BuiltinPlugins
import org.json.JSONArray
import org.json.JSONObject

/** Internal, authority-free persistence format for the built-in composition. */
internal object PluginCompositionCodec {
    private const val MAX_JSON_LENGTH = 16_384
    private const val MAX_JSON_DEPTH = 8
    private val implementations get() = BuiltinPlugins.implementations
    val compactionConfigRanges = mapOf(
        "toolLedgerMaxEntries" to 1..10_000,
        "toolLedgerBudgetChars" to 1..1_000_000,
        "compactLedgerMaxEntries" to 1..10_000,
        "compactLedgerBudgetChars" to 1..1_000_000,
        "maxSummaryChars" to 1..1_000_000,
    )

    fun encode(spec: PluginCompositionSpec, pretty: Boolean = false): String {
        validate(spec)
        val root = JSONObject()
        root.put("base", JSONArray().also { array -> spec.base.forEach { array.put(encodeEntry(it)) } })
        root.put("layers", JSONArray().also { array -> spec.layers.forEach { layer ->
            val value = JSONObject().put("id", layer.id)
            value.put("operations", JSONArray().also { operations -> layer.operations.forEach { operation ->
                operations.put(when (operation) {
                    is PluginCompositionOperation.Insert -> JSONObject().put("type", "insert").put("entry", encodeEntry(operation.entry))
                    is PluginCompositionOperation.Patch -> JSONObject().put("type", "patch")
                        .put("target", operation.target.value).put("config", JSONObject(operation.config))
                        .put("enabled", operation.enabled ?: JSONObject.NULL)
                    is PluginCompositionOperation.Remove -> JSONObject().put("type", "remove").put("target", operation.target.value)
                })
            } })
            array.put(value)
        } })
        return if (pretty) root.toString(2) else root.toString()
    }

    fun decode(json: String): PluginCompositionSpec {
        require(json.length <= MAX_JSON_LENGTH) { "composition is too large" }
        require(hasSafeDepth(json)) { "composition JSON is too deep" }
        val root = JSONObject(json)
        requireKeys(root, setOf("base", "layers"))
        val spec = PluginCompositionSpec(
            base = root.getJSONArray("base").toEntries(),
            layers = root.getJSONArray("layers").let { layers ->
                (0 until layers.length()).map { index ->
                    val layer = layers.getJSONObject(index)
                    requireKeys(layer, setOf("id", "operations"))
                    val operations = layer.getJSONArray("operations")
                    PluginCompositionLayer(layer.getString("id"), (0 until operations.length()).map { opIndex ->
                        val operation = operations.getJSONObject(opIndex)
                        when (operation.getString("type")) {
                            "insert" -> {
                                requireKeys(operation, setOf("type", "entry"))
                                PluginCompositionOperation.Insert(decodeEntry(operation.getJSONObject("entry")))
                            }
                            "patch" -> {
                                requireKeys(operation, setOf("type", "target", "config", "enabled"))
                                val enabledValue = operation.get("enabled")
                                val enabled = if (enabledValue === JSONObject.NULL) null else enabledValue as? Boolean
                                    ?: error("invalid composition enabled value")
                                PluginCompositionOperation.Patch(
                                    PluginCompositionId(operation.getString("target")),
                                    operation.getJSONObject("config").toMap(), enabled,
                                )
                            }
                            "remove" -> {
                                requireKeys(operation, setOf("type", "target"))
                                PluginCompositionOperation.Remove(PluginCompositionId(operation.getString("target")))
                            }
                            else -> error("unknown composition operation")
                        }
                    })
                }
            },
        )
        validate(spec)
        return spec
    }

    internal fun validate(spec: PluginCompositionSpec) {
        val resolved = BuiltinPlugins.validateComposition(spec)
        resolved.forEach { entry ->
            validateConfig(entry.config)
            if (entry.implementationId == "core.compaction") {
                entry.config.forEach { (key, value) ->
                    val range = compactionConfigRanges[key] ?: error("unknown compaction config key")
                    require(value is Number && value.toDouble() % 1.0 == 0.0 && value.toInt() in range) {
                        "invalid compaction config value"
                    }
                }
            }
        }
    }

    private fun validateConfig(config: Map<String, Any?>) {
        fun visit(value: Any?, depth: Int) {
            require(depth <= MAX_JSON_DEPTH) { "composition config is too deep" }
            when (value) {
                is Map<*, *> -> value.forEach { (key, child) ->
                    require(key is String && key.lowercase() !in AUTHORITY_FIELDS) { "composition config contains an authority field" }
                    visit(child, depth + 1)
                }
                is Iterable<*> -> value.forEach { visit(it, depth + 1) }
                is Number, is String, is Boolean, null -> Unit
                else -> error("unsupported composition config value")
            }
        }
        visit(config, 0)
    }

    private fun hasSafeDepth(json: String): Boolean {
        var depth = 0
        var quoted = false
        var escaped = false
        for (character in json) {
            if (quoted) {
                if (escaped) escaped = false
                else if (character == '\\') escaped = true
                else if (character == '"') quoted = false
                continue
            }
            when (character) {
                '"' -> quoted = true
                '{', '[' -> if (++depth > MAX_JSON_DEPTH) return false
                '}', ']' -> depth--
            }
            if (depth < 0) return false
        }
        return !quoted && depth == 0
    }

    private val AUTHORITY_FIELDS = setOf(
        "capability", "capabilities", "grant", "grants", "runtime", "manifest", "permissions",
        "trustedcapabilities", "explicitlygrantedcapabilities", "grantedcapabilities",
    )

    private fun encodeEntry(entry: PluginCompositionEntry): JSONObject = JSONObject()
        .put("instanceId", entry.instanceId.value)
        .put("implementationId", entry.implementationId)
        .put("enabled", entry.enabled)
        .put("config", JSONObject(entry.config))
        .put("dependencyBindings", JSONObject().also { bindings ->
            entry.dependencyBindings.forEach { (implementation, instance) -> bindings.put(implementation, instance.value) }
        })

    private fun decodeEntry(value: JSONObject): PluginCompositionEntry {
        requireKeys(value, setOf("instanceId", "implementationId", "enabled", "config", "dependencyBindings"))
        val implementationId = value.getString("implementationId")
        val manifest = implementations[implementationId] ?: error("unknown builtin implementation")
        val bindings = value.getJSONObject("dependencyBindings")
        return PluginCompositionEntry(
            PluginCompositionId(value.getString("instanceId")), implementationId, manifest,
            value.getBoolean("enabled"), value.getJSONObject("config").toMap(),
            buildMap { bindings.keys().forEach { put(it, PluginCompositionId(bindings.getString(it))) } },
        )
    }

    private fun JSONArray.toEntries(): List<PluginCompositionEntry> =
        (0 until length()).map { decodeEntry(getJSONObject(it)) }

    private fun JSONObject.toMap(): Map<String, Any?> =
        keys().asSequence().associateWith { key -> get(key).toValue() }

    private fun Any?.toValue(): Any? = when (this) {
        JSONObject.NULL -> null
        is JSONObject -> toMap()
        is JSONArray -> (0 until length()).map { get(it).toValue() }
        else -> this
    }

    private fun requireKeys(value: JSONObject, expected: Set<String>) {
        require(value.keys().asSequence().toSet() == expected) { "invalid composition fields" }
    }
}
