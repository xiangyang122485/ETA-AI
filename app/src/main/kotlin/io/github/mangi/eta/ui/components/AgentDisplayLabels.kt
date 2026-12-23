package io.github.mangi.eta.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.subagent.SubagentProfile
import io.github.mangi.eta.data.model.ReasoningEffort

@Composable
internal fun reasoningEffortLabel(effort: ReasoningEffort): String = when (effort) {
    ReasoningEffort.OFF -> stringResource(R.string.reasoning_effort_off)
    ReasoningEffort.DEFAULT -> stringResource(R.string.reasoning_effort_default)
    ReasoningEffort.MINIMAL -> stringResource(R.string.reasoning_effort_minimal)
    ReasoningEffort.LOW -> stringResource(R.string.reasoning_effort_low)
    ReasoningEffort.MEDIUM -> stringResource(R.string.reasoning_effort_medium)
    ReasoningEffort.HIGH -> stringResource(R.string.reasoning_effort_high)
    ReasoningEffort.XHIGH -> stringResource(R.string.reasoning_effort_xhigh)
    ReasoningEffort.MAX -> stringResource(R.string.reasoning_effort_max)
}

@Composable
internal fun subagentNameLabel(name: String): String = when (name) {
    SubagentProfile.TYPE_EXPLORE -> stringResource(R.string.subagent_name_explore)
    SubagentProfile.TYPE_CODER -> stringResource(R.string.subagent_name_coder)
    SubagentProfile.TYPE_PLAN -> stringResource(R.string.subagent_name_plan)
    SubagentProfile.TYPE_GUI -> stringResource(R.string.subagent_name_gui)
    else -> name
}
