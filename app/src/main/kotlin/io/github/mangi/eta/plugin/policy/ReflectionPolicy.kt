package io.github.mangi.eta.plugin.policy

import io.github.mangi.eta.agent.model.AgentReflectionGuard
import io.github.mangi.eta.agent.model.provider.AgentModelClient

/**
 * 反思注入策略。默认实现就是宿主原有行为；
 * 内置插件可以提供自己的实现，禁用插件后内核自动回落到这里，行为与没有插件时一致。
 */
internal interface ReflectionPolicy {
    val maxInjections: Int
    val failureStreakThreshold: Int

    fun participates(call: AgentModelClient.ToolCall): Boolean
    fun isSameAction(first: AgentModelClient.ToolCall, second: AgentModelClient.ToolCall): Boolean
    fun isIneffective(result: AgentModelClient.ToolResult): Boolean
    fun reflectionMessage(attempt: Int, toolName: String): String
    fun failureReminderMessage(attempt: Int, toolName: String, failures: Int): String
}

internal object DefaultReflectionPolicy : ReflectionPolicy {
    override val maxInjections: Int = AgentReflectionGuard.MAX_INJECTIONS
    override val failureStreakThreshold: Int = AgentReflectionGuard.FAILURE_STREAK_THRESHOLD

    override fun participates(call: AgentModelClient.ToolCall): Boolean =
        AgentReflectionGuard.participates(call)

    override fun isSameAction(first: AgentModelClient.ToolCall, second: AgentModelClient.ToolCall): Boolean =
        AgentReflectionGuard.isSameAction(first, second)

    override fun isIneffective(result: AgentModelClient.ToolResult): Boolean =
        AgentReflectionGuard.isIneffective(result)

    override fun reflectionMessage(attempt: Int, toolName: String): String =
        AgentReflectionGuard.reflectionMessage(attempt, toolName)

    override fun failureReminderMessage(attempt: Int, toolName: String, failures: Int): String =
        AgentReflectionGuard.failureReminderMessage(attempt, toolName, failures)
}
