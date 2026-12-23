package io.github.mangi.eta.data.model

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class SpeechBroadcastSettingsTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test fun legacyToggleBecomesMasterWithoutRewritingOldFields() {
        val legacy = json.decodeFromString<SpeechSettings>("""{"tts":"EDGE","chatAutoSpeak":true}""")
        assertNull(legacy.broadcasts)
        assertTrue(legacy.broadcastMaster)
        assertTrue(legacy.broadcastActive(SpeechBroadcastType.REPLY))
        // 旧字段原样保留，迁移只在显式保存时发生。
        assertTrue(legacy.chatAutoSpeak)
        val migrated = legacy.migrateLegacyBroadcasts()
        assertEquals(SpeechBroadcastSettings(master = true), migrated.broadcasts)
        assertFalse(migrated.autoSpeak)
        assertFalse(migrated.chatAutoSpeak)
    }

    @Test fun otherBroadcastTypesStayOffUntilEnabled() {
        val settings = SpeechSettings(tts = TtsProvider.SYSTEM, broadcasts = SpeechBroadcastSettings(master = true))
        assertTrue(settings.broadcastActive(SpeechBroadcastType.REPLY))
        for (type in SpeechBroadcastType.entries - SpeechBroadcastType.REPLY) {
            assertFalse(type.name, settings.broadcastActive(type))
        }
    }

    @Test fun activeRequiresMasterTypeAndService() {
        val disabled = SpeechSettings(tts = TtsProvider.SYSTEM, broadcasts = SpeechBroadcastSettings(master = false))
        assertFalse(disabled.broadcastActive(SpeechBroadcastType.REPLY))
        val noService = SpeechSettings(tts = TtsProvider.NONE, broadcasts = SpeechBroadcastSettings(master = true))
        assertFalse(noService.broadcastActive(SpeechBroadcastType.REPLY))
        val override = noService.withBroadcastConfig(
            SpeechBroadcastType.REPLY,
            SpeechBroadcastConfig(enabled = true, tts = TtsProvider.EDGE),
        )
        assertTrue(override.broadcastActive(SpeechBroadcastType.REPLY))
    }

    @Test fun configRoundTripSurvivesJson() {
        val settings = SpeechSettings(
            tts = TtsProvider.EDGE,
            broadcasts = SpeechBroadcastSettings(
                master = true,
                types = mapOf(
                    SpeechBroadcastType.REPLY to SpeechBroadcastConfig(enabled = true, summaryOnly = true),
                    SpeechBroadcastType.NOTIFICATION to SpeechBroadcastConfig(
                        enabled = true,
                        tts = TtsProvider.SYSTEM,
                        voice = "com.vivo.tts.voice",
                        speed = 1.25f,
                    ),
                ),
            ),
        )
        val decoded = json.decodeFromString<SpeechSettings>(json.encodeToString(settings))
        assertEquals(settings.broadcasts, decoded.broadcasts)
        assertTrue(decoded.broadcastActive(SpeechBroadcastType.NOTIFICATION))
    }
}
