package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.model.catalog.AgentToolSchema

/**
 * 「请求回主屏」这一条正规工具。
 *
 * 在这之前，代理要把应用从虚拟屏搬回主屏只有终端 `am display move-stack` 那条野路：它得自己猜任务号，
 * 搬完也不告诉任何人，还顺手把自己屏上的画面抽走。这条工具走的是用户点「打开虚拟屏」已经跑通的那套
 * 搬运（同一批回读校验），并且必过审批门——用户拒绝或没人答复，一下都不动。
 */
internal object AgentMainScreenReturnToolCatalog {

    const val NAME = "return_to_main_screen"

    /**
     * 同一件事的两个名字，闸门必须同时认。
     *
     * 上游 3.4.0 的 `present_to_user` 与这条工具后果完全一样——把该屏里的应用搬到用户正在看的
     * 物理主屏、由用户接手（两条实现调的是同一个 `openFromMenu(forceMove = true)`）。审批档、
     * 「允许请求回退主屏」开关和能力门原先只钉住 [NAME] 一个字面量，于是换用上游那条名字
     * 就等于绕开用户明确要的那道同意。凡按"这条工具会不会动到主屏"分派的判据，都从这里取集合。
     */
    val names: Set<String> = setOf(NAME, PRESENT_TO_USER)

    /** 上游那一条的字面量；schema 由 `AgentContextAppToolCatalog` 声明，这里只用于闸门对账。 */
    const val PRESENT_TO_USER = "present_to_user"

    fun appendTo(tools: JSONArray) {
        tools.put(
            AgentToolSchema.function(
                name = NAME,
                description = "Move the top app on the agent's virtual display to the user's main screen so the user can operate it directly " +
                    "(enter a password or verification code, or confirm one step personally). " +
                    "Call it only when user action is needed; the step asks for consent first and nothing moves when the user declines or nobody answers. " +
                    "After the move that display is empty, and every previously observed coordinate and node index is void. " +
                    "Do not stop on your own afterwards: the run pauses between two actions until the user answers on the card, " +
                    "where continuing means the app returns to the virtual display and execution resumes, and finishing means the task closes as done. " +
                    "reason is shown verbatim in the user's confirmation dialog, so state the action the user must perform.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "reason",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", MAX_REASON_CHARS)
                                    .put("description", "One-line reason shown to the user, e.g. \"Please enter your payment password\".")
                            ),
                    )
                    .put("required", JSONArray().put("reason")),
            ),
        )
    }

    const val MAX_REASON_CHARS = 200
}
