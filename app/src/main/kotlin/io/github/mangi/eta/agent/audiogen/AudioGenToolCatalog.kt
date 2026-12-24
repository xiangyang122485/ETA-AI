package io.github.mangi.eta.agent.audiogen

import io.github.mangi.eta.agent.model.catalog.AgentToolSchema
import org.json.JSONArray
import org.json.JSONObject

/** 文本转音频（语音 / 旁白 / 配乐描述）工具；启用多模态生成后注入工具列表。 */
internal object AudioGenToolCatalog {
    const val TOOL_NAME = "generate_audio"

    val names: Set<String> = setOf(TOOL_NAME)

    fun appendTo(target: JSONArray) {
        val properties = JSONObject()
            .put(
                "prompt",
                JSONObject()
                    .put("type", "string")
                    .put("description", "要合成的文本内容或声音描述：台词、旁白、播报，或带语气、语速、情绪、配器与时长要求的音频描述。"),
            )
            .put(
                "voice",
                JSONObject()
                    .put("type", "string")
                    .put("description", "音色名称（可选）；不同服务商支持的音色不同，不填沿用默认设置。"),
            )
            .put(
                "speed",
                JSONObject()
                    .put("type", "number")
                    .put("minimum", 0.5)
                    .put("maximum", 2.0)
                    .put("description", "语速倍率（可选），0.5～2.0，默认 1.0。"),
            )
        target.put(
            AgentToolSchema.function(
                name = TOOL_NAME,
                description = "使用用户已配置的音频生成模型把文字合成为可播放音频。生成的音频会直接显示在聊天界面中并支持播放、保存与分享，不要在回复中伪造音频链接。",
                parameters = JSONObject()
                    .put("type", "object")
                    .put("properties", properties)
                    .put("required", JSONArray(listOf("prompt"))),
            ),
        )
    }
}
