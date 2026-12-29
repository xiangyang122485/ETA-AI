package io.github.mangi.eta.ui.components

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.subagent.SubagentProfile
import io.github.mangi.eta.data.model.ReasoningEffort

@StringRes
internal fun reasoningEffortLabelRes(effort: ReasoningEffort): Int = when (effort) {
    ReasoningEffort.OFF -> R.string.reasoning_effort_off
    ReasoningEffort.DEFAULT -> R.string.reasoning_effort_default
    ReasoningEffort.MINIMAL -> R.string.reasoning_effort_minimal
    ReasoningEffort.LOW -> R.string.reasoning_effort_low
    ReasoningEffort.MEDIUM -> R.string.reasoning_effort_medium
    ReasoningEffort.HIGH -> R.string.reasoning_effort_high
    ReasoningEffort.XHIGH -> R.string.reasoning_effort_xhigh
    ReasoningEffort.MAX -> R.string.reasoning_effort_max
}

@Composable
internal fun reasoningEffortLabel(effort: ReasoningEffort): String =
    stringResource(reasoningEffortLabelRes(effort))

@Composable
internal fun reasoningEffortDescription(effort: ReasoningEffort): String = when (effort) {
    ReasoningEffort.OFF -> stringResource(R.string.reasoning_effort_desc_off)
    ReasoningEffort.DEFAULT -> stringResource(R.string.reasoning_effort_desc_default)
    ReasoningEffort.MINIMAL -> stringResource(R.string.reasoning_effort_desc_minimal)
    ReasoningEffort.LOW -> stringResource(R.string.reasoning_effort_desc_low)
    ReasoningEffort.MEDIUM -> stringResource(R.string.reasoning_effort_desc_medium)
    ReasoningEffort.HIGH -> stringResource(R.string.reasoning_effort_desc_high)
    ReasoningEffort.XHIGH -> stringResource(R.string.reasoning_effort_desc_xhigh)
    ReasoningEffort.MAX -> stringResource(R.string.reasoning_effort_desc_max)
}

@Composable
internal fun subagentNameLabel(name: String): String = when (name) {
    SubagentProfile.TYPE_EXPLORE -> stringResource(R.string.subagent_name_explore)
    SubagentProfile.TYPE_CODER -> stringResource(R.string.subagent_name_coder)
    SubagentProfile.TYPE_PLAN -> stringResource(R.string.subagent_name_plan)
    SubagentProfile.TYPE_GUI -> stringResource(R.string.subagent_name_gui)
    SubagentProfile.TYPE_RESEARCHER -> stringResource(R.string.subagent_name_researcher)
    SubagentProfile.TYPE_REVIEWER -> stringResource(R.string.subagent_name_reviewer)
    SubagentProfile.TYPE_TESTER -> stringResource(R.string.subagent_name_tester)
    SubagentProfile.TYPE_WRITER -> stringResource(R.string.subagent_name_writer)
    SubagentProfile.TYPE_MEDIA -> stringResource(R.string.subagent_name_media)
    SubagentProfile.TYPE_ANALYST -> stringResource(R.string.subagent_name_analyst)
    SubagentProfile.TYPE_DEBUGGER -> stringResource(R.string.subagent_name_debugger)
    SubagentProfile.TYPE_SECURITY -> stringResource(R.string.subagent_name_security)
    else -> name
}
