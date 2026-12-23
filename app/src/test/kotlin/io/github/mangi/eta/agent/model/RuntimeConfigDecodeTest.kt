package io.github.mangi.eta.agent.model

import io.github.mangi.eta.core.AgentLogger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.mangi.eta.agent.model.provider.AgentModelClient

/**
 * 语音浮层与系统钩子读的是这份落盘的运行配置。
 * 它解析不出来时，旧写法直接换成内置默认配置（空 Key），报错指向服务商认证，看不出真因；
 * 而异常消息会把配置原文片段抄进去，配置里可能带着 API Key。
 */
internal class RuntimeConfigDecodeTest {
    @Test
    fun storedRuntimeConfigStillNamesTheSelectedProvider() {
        val config = AgentModelClient.decodeRuntimeConfig(
            """{"baseUrl":"https://relay.example/v1","apiKey":"sk-local-abcdef","model":"claude-x","systemPrompt":""}""",
            Recorder(),
        )
        assertNotNull(config)
        assertEquals("https://relay.example/v1", config?.baseUrl)
        assertEquals("claude-x", config?.model)
    }

    @Test
    fun unparsableRuntimeConfigFallsBackButRecordsTheReason() {
        val recorder = Recorder()
        assertNull(AgentModelClient.decodeRuntimeConfig("""{"baseUrl":""", recorder))
        assertEquals(1, recorder.warned.size)
        assertTrue(recorder.warned[0], recorder.warned[0].contains("内置默认配置"))
        assertTrue(recorder.warned[0], recorder.warned[0].contains("error="))
    }

    @Test
    fun parseFailureLogDoesNotEchoTheStoredKey() {
        val recorder = Recorder()
        assertNull(
            AgentModelClient.decodeRuntimeConfig(
                """{"baseUrl":"https://relay.example/v1","apiKey":"sk-secret-77""",
                recorder,
            ),
        )
        assertEquals(1, recorder.warned.size)
        assertTrue(recorder.warned[0], "sk-secret-77" !in recorder.warned[0])
        assertTrue(recorder.warned[0], "relay.example" !in recorder.warned[0])
    }

    private class Recorder : AgentLogger {
        val warned = mutableListOf<String>()

        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) {
            warned += message
        }
        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
