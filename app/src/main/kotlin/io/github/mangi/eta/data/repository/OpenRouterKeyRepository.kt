package io.github.mangi.eta.data.repository

import io.github.mangi.eta.agent.auth.OpenRouterBrowserKeyLogin
import io.github.mangi.eta.agent.auth.ProviderLoginPrompt
import io.github.mangi.eta.agent.runtime.AgentRunController

internal object OpenRouterKeyRepository {
    private val client = OpenRouterBrowserKeyLogin()

    fun login(controller: AgentRunController, onPrompt: (ProviderLoginPrompt) -> Unit): String =
        client.login(controller, onPrompt)
}