package io.github.mangi.eta.plugin

import org.junit.Assert.*
import org.junit.Test

class EtapUpdatePreflightTest {
    private val digest = "a".repeat(64)
    private val source = EtapSourceProvenance("local:content-uri:opaque")

    private fun loaded(version: String, capabilities: Set<String>, id: String = "sample.plugin") = LoadedEtapPackage(
        manifest = PluginManifest(id, id, version, PluginRuntime.V8, capabilities = capabilities),
        tools = emptyList(),
    )

    private fun evaluate(old: LoadedEtapPackage, candidate: LoadedEtapPackage, hash: String = digest, installedHash: String = "c".repeat(64)) =
        EtapUpdatePreflight.evaluate(EtapUpdatePreflightInput(old, installedHash, candidate, hash, source, PluginCapability.all, nowEpochMillis = 100))

    @Test fun legalUpdateWithoutCapabilityChangesProducesBoundPreview() {
        val old = loaded("1.0.0", setOf(PluginCapability.UI))
        val next = loaded("1.2.0", setOf(PluginCapability.UI))
        val result = (evaluate(old, next) as EtapUpdatePreflightDecision.Ready).result
        assertEquals(EtapVersionRelation.NEWER, result.version.relation)
        assertTrue(result.capabilities.added.isEmpty())
        assertTrue(result.capabilities.removed.isEmpty())
        assertEquals(EtapUpdatePreflight.HOST_API_VERSION_UNDECLARED, result.hostApiStatus)
        assertFalse(EtapUpdatePreflight.validateConfirmation(result, result.confirmationToken, old, "c".repeat(64), next, digest, source, nowEpochMillis = 101, explicitlyConfirmed = false))
        assertTrue(EtapUpdatePreflight.validateConfirmation(result, result.confirmationToken, old, "c".repeat(64), next, digest, source, nowEpochMillis = 101, explicitlyConfirmed = true))
    }

    @Test fun addedCapabilityIsExplicitlyConfirmationRequired() {
        val old = loaded("1.0.0", setOf(PluginCapability.UI))
        val next = loaded("1.1.0", setOf(PluginCapability.UI, PluginCapability.NETWORK))
        val result = (evaluate(old, next) as EtapUpdatePreflightDecision.Ready).result
        assertEquals(setOf(PluginCapability.NETWORK), result.capabilities.added)
        assertTrue(result.capabilities.requiresExplicitConfirmation)
        assertTrue(result.risks.any { it.contains("ADDED_CAPABILITIES_REQUIRE_CONFIRMATION") })
        assertFalse(EtapUpdatePreflight.validateConfirmation(result, result.confirmationToken, old, "c".repeat(64), next, digest, source, nowEpochMillis = 101, explicitlyConfirmed = false))
    }

    @Test fun unsupportedHostCapabilityRejectsCandidate() {
        val decision = EtapUpdatePreflight.evaluate(EtapUpdatePreflightInput(
            loaded("1.0.0", emptySet()), "c".repeat(64), loaded("1.1.0", setOf(PluginCapability.NETWORK)), digest, source,
            emptySet(), nowEpochMillis = 100,
        ))
        assertTrue(decision is EtapUpdatePreflightDecision.Rejected)
        assertEquals("ETAP_HOST_CAPABILITY_UNSUPPORTED:network", (decision as EtapUpdatePreflightDecision.Rejected).code)
    }

    @Test fun mismatchedManifestIdRejectsCandidate() {
        val decision = evaluate(loaded("1.0.0", emptySet()), loaded("1.1.0", emptySet(), "other.plugin"))
        assertEquals("ETAP_UPDATE_MANIFEST_ID_MISMATCH", (decision as EtapUpdatePreflightDecision.Rejected).code)
    }

    @Test fun digestSourceManifestAndExpiryMakeTokenStale() {
        val old = loaded("1.0.0", emptySet())
        val next = loaded("1.1.0", emptySet())
        val result = (evaluate(old, next) as EtapUpdatePreflightDecision.Ready).result
        val currentInstalledHash = "c".repeat(64)
        assertFalse(EtapUpdatePreflight.validateConfirmation(result, result.confirmationToken, old, currentInstalledHash, next, "b".repeat(64), source, nowEpochMillis = 101, explicitlyConfirmed = true))
        assertFalse(EtapUpdatePreflight.validateConfirmation(result, result.confirmationToken, old, currentInstalledHash, next, digest, EtapSourceProvenance("local:other"), nowEpochMillis = 101, explicitlyConfirmed = true))
        assertFalse(EtapUpdatePreflight.validateConfirmation(result, result.confirmationToken, old, currentInstalledHash, loaded("1.2.0", emptySet()), digest, source, nowEpochMillis = 101, explicitlyConfirmed = true))
        assertFalse(EtapUpdatePreflight.validateConfirmation(result, result.confirmationToken, old, currentInstalledHash, next, digest, source, nowEpochMillis = result.confirmationToken.expiresAtEpochMillis, explicitlyConfirmed = true))
        assertFalse(EtapUpdatePreflight.validateConfirmation(result, EtapUpdateConfirmationToken("forged", "", Long.MAX_VALUE), old, currentInstalledHash, next, digest, source, nowEpochMillis = 101, explicitlyConfirmed = true))
    }

    @Test fun sameCapabilityDeltaRejectsChangedInstalledDigestOrVersion() {
        val old = loaded("1.0.0", setOf(PluginCapability.UI))
        val candidate = loaded("1.1.0", setOf(PluginCapability.UI))
        val result = (evaluate(old, candidate) as EtapUpdatePreflightDecision.Ready).result
        assertFalse(EtapUpdatePreflight.validateConfirmation(result, result.confirmationToken, old, "d".repeat(64), candidate, digest, source, nowEpochMillis = 101, explicitlyConfirmed = true))
        assertFalse(EtapUpdatePreflight.validateConfirmation(result, result.confirmationToken, loaded("1.0.1", setOf(PluginCapability.UI)), "c".repeat(64), candidate, digest, source, nowEpochMillis = 101, explicitlyConfirmed = true))
    }

    @Test fun runtimeBindingChangeMakesConfirmationStale() {
        val old = loaded("1.0.0", emptySet())
        val next = loaded("1.1.0", emptySet())
        val result = (EtapUpdatePreflight.evaluate(EtapUpdatePreflightInput(
            old,
            "c".repeat(64),
            next,
            digest,
            source,
            PluginCapability.all,
            oldRuntime = EtapRuntimeBinding("old.owner", "old.instance", 4),
            candidateRuntime = EtapRuntimeBinding("new.owner", "new.instance", 5),
            nowEpochMillis = 100,
        )) as EtapUpdatePreflightDecision.Ready).result
        assertFalse(EtapUpdatePreflight.validateConfirmation(
            result,
            result.confirmationToken,
            old,
            "c".repeat(64),
            next,
            digest,
            source,
            currentOldRuntime = EtapRuntimeBinding("old.owner", "old.instance", 3),
            nowEpochMillis = 101,
            explicitlyConfirmed = true,
        ))
    }

    @Test fun validStrictSemverComparesAndInvalidPrereleaseSegmentsAreUncomparable() {
        val valid = (evaluate(loaded("1.0.0-rc.1", emptySet()), loaded("1.0.0-rc.2", emptySet())) as EtapUpdatePreflightDecision.Ready).result
        assertEquals(EtapVersionRelation.NEWER, valid.version.relation)
        for (invalid in listOf("1..0", "1.0.", "1.0.0-", "1.0.0-rc..1", "1.0.0-01")) {
            val result = (evaluate(loaded("1.0.0", emptySet()), loaded(invalid, emptySet())) as EtapUpdatePreflightDecision.Ready).result
            assertEquals(invalid, EtapVersionRelation.UNCOMPARABLE, result.version.relation)
        }
    }

    @Test fun validConfirmationIsConsumedOnceAndInvalidAttemptDoesNotConsume() {
        val old = loaded("1.0.0", emptySet())
        val candidate = loaded("1.1.0", emptySet())
        val result = (evaluate(old, candidate) as EtapUpdatePreflightDecision.Ready).result
        val currentInstalledHash = "c".repeat(64)
        assertFalse(EtapUpdatePreflight.validateConfirmation(result, result.confirmationToken, old, currentInstalledHash, candidate, digest, source, nowEpochMillis = 101, explicitlyConfirmed = false))
        assertTrue(EtapUpdatePreflight.validateConfirmation(result, result.confirmationToken, old, currentInstalledHash, candidate, digest, source, nowEpochMillis = 101, explicitlyConfirmed = true))
        assertFalse(EtapUpdatePreflight.validateConfirmation(result, result.confirmationToken, old, currentInstalledHash, candidate, digest, source, nowEpochMillis = 101, explicitlyConfirmed = true))
    }

    @Test fun evaluationIsReadOnlyAndRequiresNoKernelOrInstallationState() {
        val installed = loaded("1.0.0", setOf(PluginCapability.UI))
        val candidate = loaded("1.1.0", setOf(PluginCapability.UI))
        val beforeInstalled = installed.copy()
        val beforeCandidate = candidate.copy()
        repeat(2) { assertTrue(evaluate(installed, candidate) is EtapUpdatePreflightDecision.Ready) }
        assertEquals(beforeInstalled, installed)
        assertEquals(beforeCandidate, candidate)
    }
}
