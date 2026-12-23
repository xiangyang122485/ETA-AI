package io.github.mangi.eta.ui.components

import androidx.compose.runtime.staticCompositionLocalOf
import io.github.mangi.eta.agent.browser.BrowserSession

internal val LocalAgentBrowserSession = staticCompositionLocalOf<BrowserSession?> { null }
