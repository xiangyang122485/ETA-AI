package io.github.mangi.eta.plugin

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * ETAP execution-backend contract. The package contributes only this immutable declaration;
 * executable operations are supplied by the host when the owner is enabled.
 */
data class EtapExecutionBackendDeclaration(
    val backendId: String,
    val label: String,
    val aliases: Set<String> = emptySet(),
    val supportsWorkspace: Boolean,
    val fileOperations: Set<String> = emptySet(),
    val supportsCommand: Boolean,
) {
    init {
        require(ID.matches(backendId)) { "invalid execution backend id" }
        require(label.isNotBlank()) { "execution backend label is blank" }
        require(aliases.all(ID::matches) && backendId !in aliases) { "invalid execution backend aliases" }
        require(fileOperations.all(FILE_OPERATIONS::contains)) { "unsupported execution backend file operation" }
        require(supportsWorkspace || fileOperations.isEmpty() && !supportsCommand) {
            "execution backend operations require a workspace contract"
        }
    }

    fun matches(candidate: String): Boolean = candidate == backendId || candidate in aliases

    companion object {
        private val ID = Regex("^[a-z][a-z0-9._-]{1,63}$")
        val FILE_OPERATIONS: Set<String> = setOf("stat", "read", "write", "edit", "list", "glob", "grep")
    }
}

data class EtapExecutionBackendRequest(
    val workspaceId: String,
    val terminalProfileId: String? = null,
    val relativePath: String? = null, 
    val operation: String? = null,
    val command: String? = null,
    val environment: Map<String, String> = emptyMap(),
    val payload: String? = null,
) {
    init {
        require(workspaceId.matches(Regex("^[a-zA-Z0-9._-]{1,128}$"))) { "invalid workspace id" }
        require(relativePath == null || relativePath.length <= 4096) { "workspace path is too long" }
        require(command == null || command.length <= 131072) { "command is too long" }
        require(payload == null || payload.length <= 2 * 1024 * 1024) { "backend payload is too large" }
        require(relativePath == null || !File(relativePath).isAbsolute &&
            !relativePath.matches(Regex("^[A-Za-z]:[/\\\\].*")) &&
            !relativePath.startsWith("\\\\\\\\") && !relativePath.startsWith("//")
        ) { "absolute paths are not allowed" }
        require(relativePath == null || relativePath.split('/', '\\').none { it == ".." }) {
            "workspace path traversal is not allowed"
        }
        require(operation == null || operation in EtapExecutionBackendDeclaration.FILE_OPERATIONS) {
            "unsupported file operation"
        }
    }
}

sealed interface EtapExecutionBackendResult {
    data class Success(val value: String) : EtapExecutionBackendResult
    data class Failure(val code: String, val message: String) : EtapExecutionBackendResult
}

/** Cooperative cancellation token for an in-flight host operation. */
class EtapExecutionBackendCancellation internal constructor() {
    @Volatile private var cancelled = false
    fun cancel() { cancelled = true }
    fun isCancelled(): Boolean = cancelled || Thread.currentThread().isInterrupted
    fun checkActive() {
        if (isCancelled()) throw InterruptedException("execution backend cancelled")
    }
}

/** Host-owned operations. No implementation can be reconstructed from ETAP JSON. */
fun interface EtapExecutionBackendExecutor {
    fun execute(request: EtapExecutionBackendRequest): EtapExecutionBackendResult
    fun execute(request: EtapExecutionBackendRequest, cancellation: EtapExecutionBackendCancellation): EtapExecutionBackendResult {
        cancellation.checkActive()
        return execute(request)
    }
}

fun interface EtapExecutionBackendHostDispatcher {
    fun execute(
        ownerId: String,
        generation: Long,
        declaration: EtapExecutionBackendDeclaration,
        request: EtapExecutionBackendRequest,
    ): EtapExecutionBackendResult
    fun execute(
        ownerId: String,
        generation: Long,
        declaration: EtapExecutionBackendDeclaration,
        request: EtapExecutionBackendRequest,
        cancellation: EtapExecutionBackendCancellation,
    ): EtapExecutionBackendResult {
        cancellation.checkActive()
        return execute(ownerId, generation, declaration, request)
    }
}

data class EtapExecutionBackendBinding(
    val ownerId: String,
    val generation: Long,
    val declaration: EtapExecutionBackendDeclaration,
    internal val executor: EtapExecutionBackendExecutor,
)

/**
 * Small lifecycle-aware backend broker. It intentionally does not expose host File/Process
 * objects to packages and rechecks owner+generation before and after every operation.
 */
class EtapExecutionBackendBroker(
    private val fallback: EtapExecutionBackendExecutor? = null,
) {
    private val bindings = ConcurrentHashMap<String, ConcurrentHashMap<String, EtapExecutionBackendBinding>>()
    private val inFlight = ConcurrentHashMap<EtapExecutionBackendBinding, MutableSet<EtapExecutionBackendCancellation>>()

    @Synchronized
    fun register(ownerId: String, generation: Long, declaration: EtapExecutionBackendDeclaration,
                 executor: EtapExecutionBackendExecutor) {
        require(ownerId.isNotBlank()) { "backend owner is blank" }
        require(generation > 0) { "backend generation must be positive" }
        val binding = EtapExecutionBackendBinding(ownerId, generation, declaration, executor)
        declaration.allIds().forEach { id ->
            check(bindings[id]?.get(ownerId) == null) { "execution backend already registered for owner: $id" }
        }
        declaration.allIds().forEach { id ->
            bindings.computeIfAbsent(id) { ConcurrentHashMap() }[ownerId] = binding
        }
    }

    @Synchronized
    fun revoke(ownerId: String, generation: Long) {
        removeBindings { it.ownerId == ownerId && it.generation == generation }
    }

    @Synchronized
    fun revokeOwner(ownerId: String) {
        removeBindings { it.ownerId == ownerId }
    }

    fun binding(backendId: String, ownerId: String? = null): EtapExecutionBackendBinding? {
        val candidates = bindings[backendId]?.values.orEmpty()
        return if (ownerId == null) candidates.singleOrNull() else candidates.firstOrNull { it.ownerId == ownerId }
    }

    private fun removeBindings(predicate: (EtapExecutionBackendBinding) -> Boolean) {
        val removed = mutableSetOf<EtapExecutionBackendBinding>()
        bindings.entries.toList().forEach { (id, owners) ->
            owners.entries.removeIf { entry -> predicate(entry.value).also { if (it) removed += entry.value } }
            if (owners.isEmpty()) bindings.remove(id, owners)
        }
        removed.forEach { binding ->
            inFlight.remove(binding)?.toList()?.forEach(EtapExecutionBackendCancellation::cancel)
        }
    }

    fun execute(
        backendId: String?,
        request: EtapExecutionBackendRequest,
        isCurrent: (EtapExecutionBackendBinding) -> Boolean = { true },
        ownerId: String? = null,
        generation: Long? = null,
    ): EtapExecutionBackendResult {
        val candidates = backendId?.let { bindings[it]?.values.orEmpty() }.orEmpty()
        val binding = if (ownerId == null) {
            candidates.singleOrNull()
        } else {
            candidates.firstOrNull { it.ownerId == ownerId && (generation == null || it.generation == generation) }
        }
        if (backendId != null && binding == null) {
            val code = if (ownerId == null && candidates.size > 1) "BACKEND_AMBIGUOUS" else "BACKEND_UNAVAILABLE"
            return EtapExecutionBackendResult.Failure(code, "execution backend $backendId is unavailable or ambiguous")
        }
        if (binding == null) return fallback?.execute(request)
            ?: EtapExecutionBackendResult.Failure("BACKEND_NOT_SELECTED", "no execution backend selected")
        val operation = request.operation
        if (request.command != null) {
            return EtapExecutionBackendResult.Failure("BACKEND_COMMAND_DENIED", "commands are not supported by the file-only contract")
        }
        if (operation != null && operation !in binding.declaration.fileOperations) {
            return EtapExecutionBackendResult.Failure("BACKEND_OPERATION_DENIED", "operation $operation is not declared")
        }
        if (!binding.declaration.supportsWorkspace) {
            return EtapExecutionBackendResult.Failure("BACKEND_WORKSPACE_DENIED", "workspace is not declared")
        }
        if (!isCurrent(binding)) {
            return EtapExecutionBackendResult.Failure("BACKEND_REVOKED", "execution backend owner or grant is no longer active")
        }
        if (bindings[backendId]?.get(binding.ownerId) !== binding) {
            return EtapExecutionBackendResult.Failure("BACKEND_REVOKED", "execution backend binding is stale")
        }
        val cancellation = EtapExecutionBackendCancellation()
        val active = synchronized(this) {
            if (bindings[backendId]?.get(binding.ownerId) !== binding) {
                cancellation.cancel()
                return EtapExecutionBackendResult.Failure("BACKEND_REVOKED", "execution backend binding is stale")
            }
            inFlight.computeIfAbsent(binding) { ConcurrentHashMap.newKeySet() }.also { it += cancellation }
        }
        try {
            if (!isCurrent(binding) || bindings[backendId]?.get(binding.ownerId) !== binding) {
                cancellation.cancel()
                return EtapExecutionBackendResult.Failure("BACKEND_REVOKED", "execution backend binding is stale")
            }
            val result = runCatching { binding.executor.execute(request, cancellation) }.getOrElse {
                return if (cancellation.isCancelled()) {
                    EtapExecutionBackendResult.Failure("BACKEND_CANCELLED", "execution backend operation was cancelled")
                } else {
                    EtapExecutionBackendResult.Failure("BACKEND_PROVIDER_FAILED", it.message ?: "backend provider failed")
                }
            }
            if (cancellation.isCancelled() || bindings[backendId]?.get(binding.ownerId) !== binding || !isCurrent(binding)) {
                return EtapExecutionBackendResult.Failure("BACKEND_REVOKED", "execution backend binding was revoked")
            }
            return result
        } finally {
            synchronized(this) {
                active -= cancellation
                if (active.isEmpty()) inFlight.remove(binding, active)
            }
        }
    }

    private fun EtapExecutionBackendDeclaration.allIds(): Set<String> = setOf(backendId) + aliases
}

/** Strict parser for the static executionBackends ETAP declaration. */
object EtapExecutionBackendLoader {
    fun parse(packageJson: JSONObject): List<EtapExecutionBackendDeclaration> {
        val array = packageJson.optJSONArray("executionBackends") ?: JSONArray()
        require(array.length() <= 8) { "ETAP_EXECUTION_BACKEND_COUNT_INVALID" }
        val ids = mutableSetOf<String>()
        return (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            val allowed = setOf("backendId", "label", "aliases", "workspace", "fileOperations", "command")
            item.keys().forEach { key -> require(key in allowed) { "ETAP_EXECUTION_BACKEND_FIELD_INVALID" } }
            val backendId = item.getString("backendId")
            val aliases = item.optJSONArray("aliases").toStringSet()
            require(ids.add(backendId) && aliases.none { !ids.add(it) }) { "ETAP_EXECUTION_BACKEND_ID_INVALID" }
            val workspace = item.optBoolean("workspace", false)
            val operations = item.optJSONArray("fileOperations").toStringSet()
            EtapExecutionBackendDeclaration(
                backendId = backendId,
                label = item.getString("label"),
                aliases = aliases,
                supportsWorkspace = workspace,
                fileOperations = operations,
                supportsCommand = item.optBoolean("command", false),
            )
        }.also { declarations ->
            require(declarations.flatMap { it.aliases }.distinct().size == declarations.sumOf { it.aliases.size }) {
                "ETAP_EXECUTION_BACKEND_ALIAS_INVALID"
            }
        }
    }

    private fun JSONArray?.toStringSet(): Set<String> {
        if (this == null) return emptySet()
        return (0 until length()).map { getString(it) }.toSet().also {
            require(it.size == length()) { "ETAP_EXECUTION_BACKEND_ALIAS_INVALID" }
        }
    }
}
