package io.github.mangi.eta.plugin

/** Exact approval consumed immediately before the replacement transaction revokes old state. */
data class EtapUpdateReplacementAuthorization(
    val preflight: EtapUpdatePreflightResult,
    val token: EtapUpdateConfirmationToken,
    val source: EtapSourceProvenance,
    val oldRuntime: EtapRuntimeBinding,
    val candidateRuntime: EtapRuntimeBinding,
    val explicitlyConfirmed: Boolean,
    val ownerId: String = oldRuntime.ownerId,
)

internal object EtapUpdateReplacementAdapter {
    fun validate(
        authorization: EtapUpdateReplacementAuthorization,
        installed: LoadedEtapPackage,
        installedDigest: String,
        candidate: LoadedEtapPackage,
        candidateDigest: String,
        nowEpochMillis: Long,
    ) {
        check(
            EtapUpdatePreflight.validateConfirmation(
                authorization.preflight,
                authorization.token,
                installed,
                installedDigest,
                candidate,
                candidateDigest,
                authorization.source,
                authorization.oldRuntime,
                authorization.candidateRuntime,
                nowEpochMillis,
                authorization.explicitlyConfirmed,
            ),
        ) { "ETAP_UPDATE_CONFIRMATION_INVALID" }
    }
}
