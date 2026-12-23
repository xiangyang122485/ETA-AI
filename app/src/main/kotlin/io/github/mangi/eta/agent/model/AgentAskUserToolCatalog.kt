package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.askuser.AgentAskUserCenter
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.model.catalog.AgentToolSchema

/**
 * 阻塞式提问：模型在一次运行中需要用户做选择时，停下来等用户回答，再带着答复继续。
 *
 * 一次调用可以带多道题，用户在同一张卡上逐题作答、逐题跳过。选项用对象而不是裸字符串，
 * 是为了让每个选项能带一句适用范围；2~4 个选项覆盖常见决策，自由输入始终开放。
 */
internal object AgentAskUserToolCatalog {
    const val NAME = "ask_user"

    fun schema(): JSONObject = AgentToolSchema.function(
        name = NAME,
        description = "Ask the user up to ${AgentAskUserCenter.MAX_QUESTIONS} questions at once and wait for the answers " +
            "before continuing this run. Use it when the next step depends on choices only the user can make: which of " +
            "several approaches, which file/account to use, whether to proceed with a costly or irreversible action, or " +
            "when required information is missing and guessing would be wrong. Put every question of the same decision " +
            "point in one call instead of several blocking calls. Do not use it for ordinary conversation, for confirmation " +
            "that a plan is correct when the user already stated it, or repeatedly for the same question. " +
            "Each question has 2 to 4 options; set multi_select=true only when more than one option can be chosen. " +
            "The user may always add free text instead of or in addition to the options, and may skip any question. " +
            "The call blocks until the user answers, closes the card, or the wait expires; inspect answered and answers in " +
            "the result, where unanswered questions are marked skipped.",
        parameters = JSONObject()
            .put("type", "object")
            .put(
                "properties",
                JSONObject()
                    .put(
                        "questions",
                        JSONObject()
                            .put("type", "array")
                            .put("minItems", 1)
                            .put("maxItems", AgentAskUserCenter.MAX_QUESTIONS)
                            .put(
                                "items",
                                JSONObject()
                                    .put("type", "object")
                                    .put(
                                        "properties",
                                        JSONObject()
                                            .put(
                                                "question",
                                                JSONObject()
                                                    .put("type", "string")
                                                    .put("maxLength", 500)
                                                    .put(
                                                        "description",
                                                        "The question, in the user's language, with enough context to answer.",
                                                    ),
                                            )
                                            .put(
                                                "options",
                                                JSONObject()
                                                    .put("type", "array")
                                                    .put("minItems", 2)
                                                    .put("maxItems", 4)
                                                    .put(
                                                        "items",
                                                        JSONObject()
                                                            .put("type", "object")
                                                            .put(
                                                                "properties",
                                                                JSONObject()
                                                                    .put(
                                                                        "label",
                                                                        JSONObject().put("type", "string").put("maxLength", 80),
                                                                    )
                                                                    .put(
                                                                        "description",
                                                                        JSONObject().put("type", "string").put("maxLength", 200),
                                                                    ),
                                                            )
                                                            .put("required", JSONArray().put("label")),
                                                    )
                                                    .put("description", "Two to four choices for this question."),
                                            )
                                            .put(
                                                "multi_select",
                                                JSONObject()
                                                    .put("type", "boolean")
                                                    .put(
                                                        "description",
                                                        "true when the user may choose more than one option; default false.",
                                                    ),
                                            ),
                                    )
                                    .put("required", JSONArray().put("question").put("options")),
                            )
                            .put(
                                "description",
                                "One to ${AgentAskUserCenter.MAX_QUESTIONS} questions shown as pages of a single card.",
                            ),
                    ),
            )
            .put("required", JSONArray().put("questions")),
    )
}
