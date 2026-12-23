package io.github.mangi.eta.agent.voice.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalSpeechModelCatalogTest {
    @Test fun modelIdsAreUniqueAndArtifactsArePinned() {
        val all = LocalSpeechModelCatalog.all
        assertEquals(all.size, all.map { it.id }.toSet().size)
        for (spec in all) {
            assertTrue(spec.id.isNotBlank())
            assertTrue(spec.files.isNotEmpty())
            val artifact = requireNotNull(spec.artifact)
            assertTrue(artifact.archive.sha256.length == 64)
            assertTrue(artifact.archive.sizeBytes > 0)
            assertTrue(spec.downloadBytes >= artifact.archive.sizeBytes)
            assertEquals(spec.kind, LocalSpeechModelCatalog.spec(spec.id, spec.kind)?.kind)
        }
    }

    @Test fun everyArtifactHasVerifiedProxyFallback() {
        for (spec in LocalSpeechModelCatalog.all) {
            val artifact = requireNotNull(spec.artifact)
            val artifacts = listOfNotNull(artifact.archive, artifact.extraFile)
            for (artifact in artifacts) {
                assertTrue(artifact.url.startsWith("https://github.com/k2-fsa/sherpa-onnx/releases/download/"))
                assertTrue(artifact.preferredUrls.isNotEmpty())
                assertTrue(artifact.preferredUrls.first().startsWith("https://gh-proxy.com/https://github.com/"))
            }
        }
    }

    @Test fun multiVoiceFamiliesDeclareSpeakerCount() {
        for (spec in LocalSpeechModelCatalog.tts) {
            assertTrue(spec.voices >= 1)
        }
        assertEquals(103, LocalSpeechModelCatalog.byId("kokoro-int8-multi-lang-v1_1").voices)
    }
}
