package io.github.mangi.eta.agent.voice.tts

import io.github.mangi.eta.plugin.PluginTtsRequest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EtapTtsScriptProviderTest {
    @Test fun factoryBindsOwnerGenerationAndStreamsOnlyBoundedPcmChunks() = runBlocking {
        val observed = mutableListOf<ByteArray>()
        var observedOwner = ""
        var observedGeneration = 0L
        var observedScript = ""
        val contribution = EtapTtsScriptProviderFactory.contribution(
            id = "test.tts",
            ownerId = "test.owner",
            generation = 9L,
            script = "emitPcm(new Uint8Array([1, 2]));",
            executor = EtapTtsStreamExecutor { owner, generation, script, request, cancelled, emit ->
                observedOwner = owner
                observedGeneration = generation
                observedScript = script
                assertEquals("hello", request.text)
                assertFalse(cancelled())
                emit(byteArrayOf(1, 2))
            },
        )
        val session = contribution.provider.openSession()
        session.synthesize(PluginTtsRequest("hello", "en", "voice", 1f)) { observed += it }
        assertEquals("test.owner", observedOwner)
        assertEquals(9L, observedGeneration)
        assertTrue(observedScript.contains("emitPcm"))
        assertEquals(1, observed.size)
        assertEquals(listOf<Byte>(1, 2), observed.single().toList())
        session.close()
        session.close()
    }
}
