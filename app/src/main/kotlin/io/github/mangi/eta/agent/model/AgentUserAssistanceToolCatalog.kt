package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.model.catalog.AgentToolSchema

/** 把只能由用户本人完成的私密步骤交回用户：代理停读，用户完成后继续。 */
internal object AgentUserAssistanceToolCatalog {
    const val NAME = "request_user_assistance"

    fun appendTo(tools: JSONArray) {
        tools.put(
            AgentToolSchema.function(
                name = NAME,
                description = "Hand one private step to the user themselves: signing in, entering a password, an SMS or verification code, " +
                    "two-factor verification, QR confirmation, a payment password, account recovery. The current session's browser page " +
                    "is handed over; once the user accepts, the agent pauses reading on every tool until the user taps that assistance " +
                    "is complete. If the user declines or aborts, do not switch to scripts, requests, the clipboard or any other tool to " +
                    "fill in or read credentials; state the blocked step and end the run, or continue by a path that needs no credentials. " +
                    "reason states only what the user must do and must never contain a password, verification code, cookie, token or key value. " +
                    "The page may have changed once the user is done: re-read it before continuing, and never read or repeat what the user entered.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "reason",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "The exact step the user must complete, e.g. \"Enter the account and password on the current login page and finish verification\". No credential values."),
                            ),
                    )
                    .put("required", JSONArray().put("reason")),
            ),
        )
    }
}
