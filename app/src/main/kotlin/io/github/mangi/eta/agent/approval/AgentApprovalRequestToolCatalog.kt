package io.github.mangi.eta.agent.approval

import io.github.mangi.eta.agent.model.catalog.AgentToolSchema
import org.json.JSONArray
import org.json.JSONObject

/**
 * 代理自报风险的入口：规则判定不可能覆盖全面，模型认为某一步有代价时可以主动问一声。
 *
 * 只在"会问"的两档下声明（见 `AgentRuntimeRunExecutor`）：完全访问那一档不需要这个口子，
 * 多塞一条工具定义等于让所有用户都为用不到的东西付上下文成本。
 */
internal object AgentApprovalRequestToolCatalog {
    const val NAME = "request_approval"

    fun schema(): JSONObject = AgentToolSchema.function(
        name = NAME,
        description = "Ask the user before a step that may carry a cost and is not blocked by system rules. " +
            "The returned allowed is the answer: continue only when true; when false, use another way or state plainly what blocked you. " +
            "Applies to: irreversible changes (deleting data, overwriting other files, changing system settings), actions on the main screen the user is viewing, " +
            "sending content off the device, privacy or payment, and cases where it is unclear the user expects this outcome. " +
            "Not for: screen taps, swipes or typing, reading files, observing the screen, searching and other actions already auto-approved, " +
            "or asking about every normal step - frequent questions burden the user. " +
            "Write action as the operation in words the user reads directly (app name, path, key command details), and reason as the basis for asking; " +
            "both texts appear verbatim in the user's confirmation dialog.",
        parameters = JSONObject().put("type", "object").put("properties", JSONObject()
            .put("action", JSONObject().put("type", "string").put("maxLength", 200))
            .put("reason", JSONObject().put("type", "string").put("maxLength", 200)))
            .put("required", JSONArray(listOf("action"))),
    )
}