package io.github.mangi.eta.plugin

import java.security.MessageDigest
import java.util.UUID

/** Provenance supplied by the local candidate picker; this is descriptive, not publisher authentication. */
data class EtapSourceProvenance(val value: String) {
    init { require(value.isNotBlank()) { "ETAP_SOURCE_PROVENANCE_REQUIRED" } }
}

data class EtapRuntimeBinding(
    val ownerId: String,
    val instanceId: String,
    val generation: Long,
) {
    init {
        require(ownerId.isNotBlank() && instanceId.isNotBlank() && generation >= 0) {
            "ETAP_RUNTIME_BINDING_INVALID"
        }
    }
}

internal data class EtapUpdatePreflightInput(
    val installed: LoadedEtapPackage,
    val installedArchiveSha256: String,
    val candidate: LoadedEtapPackage,
    val candidateArchiveSha256: String,
    val source: EtapSourceProvenance,
    val hostCapabilities: Set<String>,
    val sourceChanged: Boolean = false,
    val oldRuntime: EtapRuntimeBinding = EtapRuntimeBinding(installed.manifest.id, installed.manifest.id, 0),
    val candidateRuntime: EtapRuntimeBinding = EtapRuntimeBinding(candidate.manifest.id, candidate.manifest.id, 0),
    val nowEpochMillis: Long = System.currentTimeMillis(),
    val tokenLifetimeMillis: Long = EtapUpdatePreflight.DEFAULT_TOKEN_LIFETIME_MILLIS,
)

enum class EtapVersionRelation { OLDER, SAME, NEWER, UNCOMPARABLE }

data class EtapVersionComparison(
    val relation: EtapVersionRelation,
    val explanation: String? = null,
)

data class EtapCapabilityDelta(
    val added: Set<String>,
    val removed: Set<String>,
) {
    val requiresExplicitConfirmation: Boolean get() = added.isNotEmpty()
}

class EtapUpdateConfirmationToken internal constructor(
    internal val nonce: String,
    internal val binding: String,
    val expiresAtEpochMillis: Long,
) {
    private val consumed = java.util.concurrent.atomic.AtomicBoolean(false)
    internal fun consume(): Boolean = consumed.compareAndSet(false, true)
}

data class EtapUpdatePreflightResult(
    val manifestId: String,
    val oldVersion: String,
    val candidateVersion: String,
    val version: EtapVersionComparison,
    val candidateArchiveSha256: String,
    val installedArchiveSha256: String,
    val source: EtapSourceProvenance,
    val sourceChanged: Boolean,
    val oldRuntime: EtapRuntimeBinding,
    val candidateRuntime: EtapRuntimeBinding,
    val capabilities: EtapCapabilityDelta,
    val hostApiStatus: String = EtapUpdatePreflight.HOST_API_VERSION_UNDECLARED,
    val hostUnsupportedCapabilities: Set<String>,
    val risks: List<String>,
    val confirmationToken: EtapUpdateConfirmationToken,
) {
    val requiresExplicitConfirmation: Boolean get() = true
}

sealed interface EtapUpdatePreflightDecision {
    data class Ready(val result: EtapUpdatePreflightResult) : EtapUpdatePreflightDecision
    data class Rejected(val code: String) : EtapUpdatePreflightDecision
}

/** Pure in-memory compatibility preview. It never accesses installation state or invokes the host/kernel. */
object EtapUpdatePreflight {
    const val HOST_API_VERSION_UNDECLARED = "HOST_API_VERSION_UNDECLARED"
    const val DEFAULT_TOKEN_LIFETIME_MILLIS = 5 * 60 * 1000L
    private val digestPattern = Regex("^[0-9a-f]{64}$")

    internal fun evaluate(input: EtapUpdatePreflightInput): EtapUpdatePreflightDecision {
        if (!digestPattern.matches(input.candidateArchiveSha256)) return EtapUpdatePreflightDecision.Rejected("ETAP_CANDIDATE_DIGEST_INVALID")
        if (!digestPattern.matches(input.installedArchiveSha256)) return EtapUpdatePreflightDecision.Rejected("ETAP_INSTALLED_DIGEST_INVALID")
        if (input.tokenLifetimeMillis <= 0 || input.nowEpochMillis > Long.MAX_VALUE - input.tokenLifetimeMillis) {
            return EtapUpdatePreflightDecision.Rejected("ETAP_CONFIRMATION_TOKEN_LIFETIME_INVALID")
        }
        val old = input.installed.manifest
        val candidate = input.candidate.manifest
        if (old.id != candidate.id) return EtapUpdatePreflightDecision.Rejected("ETAP_UPDATE_MANIFEST_ID_MISMATCH")
        val delta = EtapCapabilityDelta(candidate.capabilities - old.capabilities, old.capabilities - candidate.capabilities)
        val unsupported = candidate.capabilities - input.hostCapabilities
        if (unsupported.isNotEmpty()) return EtapUpdatePreflightDecision.Rejected("ETAP_HOST_CAPABILITY_UNSUPPORTED:${unsupported.sorted().joinToString(",")}")
        val version = compareVersions(old.version, candidate.version)
        val risks = buildList {
            if (delta.added.isNotEmpty()) add("ADDED_CAPABILITIES_REQUIRE_CONFIRMATION:${delta.added.sorted().joinToString(",")}")
            if (delta.removed.isNotEmpty()) add("CAPABILITIES_REMOVED:${delta.removed.sorted().joinToString(",")}")
            if (input.sourceChanged) add("SOURCE_PROVENANCE_CHANGED")
            add(HOST_API_VERSION_UNDECLARED)
            if (version.relation == EtapVersionRelation.UNCOMPARABLE) add("VERSION_UNCOMPARABLE:${version.explanation}")
        }
        val expires = input.nowEpochMillis + input.tokenLifetimeMillis
        val binding = binding(candidate.id, old.version, input.installedArchiveSha256, candidate.version, input.candidateArchiveSha256, input.source, delta, input.sourceChanged, input.oldRuntime, input.candidateRuntime)
        val token = EtapUpdateConfirmationToken(UUID.randomUUID().toString(), binding, expires)
        return EtapUpdatePreflightDecision.Ready(
            EtapUpdatePreflightResult(candidate.id, old.version, candidate.version, version,
                input.candidateArchiveSha256, input.installedArchiveSha256, input.source, input.sourceChanged, input.oldRuntime, input.candidateRuntime, delta, hostUnsupportedCapabilities = unsupported,
                risks = risks, confirmationToken = token),
        )
    }

    /** Verify the approval against the exact candidate and context that were shown to the user. */
    internal fun validateConfirmation(
        result: EtapUpdatePreflightResult,
        token: EtapUpdateConfirmationToken,
        installed: LoadedEtapPackage,
        currentInstalledArchiveSha256: String,
        candidate: LoadedEtapPackage,
        currentArchiveSha256: String,
        currentSource: EtapSourceProvenance,
        currentOldRuntime: EtapRuntimeBinding = result.oldRuntime,
        currentCandidateRuntime: EtapRuntimeBinding = result.candidateRuntime,
        nowEpochMillis: Long = System.currentTimeMillis(),
        explicitlyConfirmed: Boolean,
    ): Boolean {
        if (token !== result.confirmationToken || nowEpochMillis >= token.expiresAtEpochMillis) return false
        val manifest = candidate.manifest
        val oldManifest = installed.manifest
        if (oldManifest.id != result.manifestId || manifest.id != result.manifestId || manifest.version != result.candidateVersion) return false
        if (currentInstalledArchiveSha256 != result.installedArchiveSha256 || oldManifest.version != result.oldVersion) return false
        if (currentArchiveSha256 != result.candidateArchiveSha256 || currentSource != result.source) return false
        val currentDelta = EtapCapabilityDelta(manifest.capabilities - oldManifest.capabilities, oldManifest.capabilities - manifest.capabilities)
        if (currentDelta != result.capabilities) return false
        if (currentOldRuntime != result.oldRuntime || currentCandidateRuntime != result.candidateRuntime) return false
        if (!explicitlyConfirmed) return false
        if (token.binding != binding(manifest.id, oldManifest.version, currentInstalledArchiveSha256, manifest.version, currentArchiveSha256, currentSource, currentDelta, result.sourceChanged, currentOldRuntime, currentCandidateRuntime)) return false
        return token.consume()
    }

    private fun compareVersions(old: String, candidate: String): EtapVersionComparison {
        val pattern = Regex("^(0|[1-9]\\d*)\\.(0|[1-9]\\d*)\\.(0|[1-9]\\d*)(?:-([0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*))?(?:\\+([0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*))?$")
        val oldMatch = pattern.matchEntire(old)?.takeIf(::hasValidNumericIdentifiers)
            ?: return EtapVersionComparison(EtapVersionRelation.UNCOMPARABLE, "installed version is not strict SemVer: $old")
        val newMatch = pattern.matchEntire(candidate)?.takeIf(::hasValidNumericIdentifiers)
            ?: return EtapVersionComparison(EtapVersionRelation.UNCOMPARABLE, "candidate version is not strict SemVer: $candidate")
        fun parts(match: MatchResult) = (1..3).map { match.groupValues[it].toBigInteger() }
        val numeric = compareValuesBy(parts(oldMatch), parts(newMatch), { it[0] }, { it[1] }, { it[2] })
        val order = if (numeric != 0) numeric else comparePrerelease(oldMatch.groupValues[4], newMatch.groupValues[4])
        return EtapVersionComparison(when { order < 0 -> EtapVersionRelation.NEWER; order > 0 -> EtapVersionRelation.OLDER; else -> EtapVersionRelation.SAME })
    }

    private fun hasValidNumericIdentifiers(match: MatchResult): Boolean {
        val prerelease = match.groupValues[4]
        if (prerelease.isEmpty()) return true
        return prerelease.split('.').all { identifier ->
            !identifier.all(Char::isDigit) || identifier == "0" || !identifier.startsWith('0')
        }
    }

    private fun comparePrerelease(old: String, candidate: String): Int {
        if (old.isEmpty() || candidate.isEmpty()) return when { old.isEmpty() && candidate.isEmpty() -> 0; old.isEmpty() -> 1; else -> -1 }
        val a = old.split('.'); val b = candidate.split('.')
        for (index in 0 until minOf(a.size, b.size)) {
            val left = a[index]; val right = b[index]
            val cmp = if (left.all(Char::isDigit) && right.all(Char::isDigit)) left.toBigInteger().compareTo(right.toBigInteger())
            else if (left.all(Char::isDigit)) -1 else if (right.all(Char::isDigit)) 1 else left.compareTo(right)
            if (cmp != 0) return cmp
        }
        return a.size.compareTo(b.size)
    }

    private fun binding(id: String, oldVersion: String, oldDigest: String, version: String, digest: String, source: EtapSourceProvenance, delta: EtapCapabilityDelta, sourceChanged: Boolean, oldRuntime: EtapRuntimeBinding, candidateRuntime: EtapRuntimeBinding): String {
        val canonical = listOf(id, oldVersion, oldDigest, version, digest, source.value, sourceChanged.toString(), delta.added.sorted().joinToString(","), delta.removed.sorted().joinToString(","), oldRuntime.ownerId, oldRuntime.instanceId, oldRuntime.generation.toString(), candidateRuntime.ownerId, candidateRuntime.instanceId, candidateRuntime.generation.toString()).joinToString("\u0000")
        return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
