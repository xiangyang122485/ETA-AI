package io.github.mangi.eta.plugin

import java.io.ByteArrayInputStream

internal data class EtapReplacementSnapshot internal constructor(
    val installed: LoadedEtapPackage,
    val installedArchiveSha256: String,
    val candidate: LoadedEtapPackage,
    val candidateArchiveSha256: String,
)

internal class EtapReplacementReview internal constructor(
    val preflight: EtapUpdatePreflightResult,
    val source: EtapSourceProvenance,
    val oldRuntime: EtapRuntimeBinding,
    val candidateRuntime: EtapRuntimeBinding,
    archiveBytes: ByteArray,
    val ownerId: String = oldRuntime.ownerId,
) {
    private val archiveSnapshot = archiveBytes.copyOf()

    internal fun openArchive() = ByteArrayInputStream(archiveSnapshot)

    internal fun authorization(explicitlyConfirmed: Boolean) = EtapUpdateReplacementAuthorization(
        preflight = preflight,
        token = preflight.confirmationToken,
        source = source,
        oldRuntime = oldRuntime,
        candidateRuntime = candidateRuntime,
        explicitlyConfirmed = explicitlyConfirmed,
        ownerId = ownerId,
    )
}
