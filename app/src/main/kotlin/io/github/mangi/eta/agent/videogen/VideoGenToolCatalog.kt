package io.github.mangi.eta.agent.videogen

import io.github.mangi.eta.agent.model.catalog.AgentToolSchema
import org.json.JSONArray
import org.json.JSONObject

/** 文生视频工具 Schema；仅在用户启用视频生成后注入工具列表。 */
internal object VideoGenToolCatalog {
    const val TOOL_NAME = "generate_video"

    val names: Set<String> = setOf(TOOL_NAME)

    fun appendTo(target: JSONArray) {
        val properties = JSONObject()
            .put(
                "prompt",
                JSONObject()
                    .put("type", "string")
                    .put("description", "详细的视频画面描述：主体、动作、镜头运动、场景、光影、风格与节奏。"),
            )
            .put(
                "aspect_ratio",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("16:9", "9:16", "1:1", "4:3", "3:4")))
                    .put("description", "视频画面比例；未指定时沿用用户默认设置。"),
            )
            .put(
                "duration",
                JSONObject()
                    .put("type", "integer")
                    .put("minimum", 2)
                    .put("maximum", 12)
                    .put("description", "视频时长（秒）；未指定时沿用用户默认设置，各服务商支持的时长档位不同。"),
            )
            .put(
                "resolution",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("720p", "1080p")))
                    .put("description", "清晰度（可选），默认 720p。"),
            )
        target.put(
            AgentToolSchema.function(
                name = TOOL_NAME,
                description = "使用用户已配置的视频生成模型根据文字描述生成一段短视频。生成的视频会直接显示在聊天界面中并支持播放、保存与分享，不要在回复中伪造视频链接。",
                parameters = JSONObject()
                    .put("type", "object")
                    .put("properties", properties)
                    .put("required", JSONArray(listOf("prompt"))),
            ),
        )
    }
}