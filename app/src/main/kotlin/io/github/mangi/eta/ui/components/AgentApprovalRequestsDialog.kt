package io.github.mangi.eta.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.approval.AgentApprovalCategory
import io.github.mangi.eta.agent.approval.AgentApprovalCenter
import io.github.mangi.eta.agent.approval.AgentApprovalRequest
import io.github.mangi.eta.agent.approval.affirmedLabelRes
import io.github.mangi.eta.agent.approval.deniedLabelRes
import io.github.mangi.eta.agent.approval.titleRes
import io.github.mangi.eta.agent.overlay.toolDisplayName
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 审批弹窗：一次只摆一条，答复完下一条自己顶上来。挂在 App 根节点，所以用户在设置页、观看页
 * 或角色页都能立刻看到——任务停在两次工具之间等这一声，换页不该让它多等十分钟。
 *
 * 关掉弹窗按"拒绝"处理——默认放行等于用一个取消按钮替用户点了允许。
 */
@Composable
internal fun AgentApprovalRequestsDialog() {
    val requests by AgentApprovalCenter.pending.collectAsState()
    val request = requests.firstOrNull() ?: return
    val context = androidx.compose.ui.platform.LocalContext.current
    val handover = request.category == AgentApprovalCategory.HANDOVER_RESUME
    val assistance = request.category == AgentApprovalCategory.USER_ASSISTANCE
    val title = stringResource(
        when {
            handover -> R.string.agent_approval_handover_dialog_title
            assistance -> R.string.agent_approval_user_assistance_dialog_title
            else -> R.string.agent_approval_dialog_title
        },
    )
    // 协助卡片正文要说明"为什么停"；直接复用类别标题会与上面的标题一字不差。
    val summary = stringResource(
        if (assistance) {
            R.string.agent_approval_user_assistance_dialog_summary
        } else {
            request.category.titleRes()
        },
    )
    val allow: () -> Unit = {
        if (assistance && request.assistanceSessionKey.isNotBlank()) {
            // 答应协助就得把页面真的交到用户手里：只答复不跳转，用户看不见要处理的页面。
            val intent = io.github.mangi.eta.ui.screens.browser.AgentBrowserActivity
                .createIntent(context, request.assistanceSessionKey)
            if (context !is android.app.Activity) {
                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
        }
        AgentApprovalCenter.answer(request.id, allow = true)
    }
    val deny: () -> Unit = { AgentApprovalCenter.answer(request.id, allow = false) }
    // 交接这一张不许"划掉算拒绝"：左边的词是「结束＝这件事做完了」，用一个关闭手势替他说完成，
    // 比审批那种情况更替他做主。不答复就一直等着，通知栏那两颗按钮随时能按。
    val onDismiss: () -> Unit = { if (!handover) deny() }
    EtaWindowDialog(
        show = true,
        title = title,
        summary = summary,
        onDismissRequest = onDismiss,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AgentApprovalRequestBody(
                request = request,
                onAllow = allow,
                onDeny = deny,
            )
            if (requests.size > 1) {
                Text(
                    text = stringResource(R.string.agent_approval_pending_more, requests.size - 1),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
    }
}

/**
 * 卡片上的工具名：类别说的是「动了哪一类能力」，这一行说的才是「哪一个工具」。
 *
 * 终端命令与参数摘要本身已经足够，但便签、短信、日历这些工具的参数名看不出动作，
 * 不点名就会变成一张「读取个人信息 · 未提供参数」的卡。模型自报、交接、协助这三类
 * 本来就不是具体工具，MCP 的正文已经写了服务器与工具，都不再重复。
 */
@Composable
private fun AgentApprovalToolLabel(request: AgentApprovalRequest): String? = when {
    request.category == AgentApprovalCategory.MODEL_RISK ||
        request.category == AgentApprovalCategory.HANDOVER_RESUME ||
        request.category == AgentApprovalCategory.USER_ASSISTANCE ||
        request.category == AgentApprovalCategory.PLUGIN_READ_ONLY ||
        request.category == AgentApprovalCategory.PLUGIN_ACTION ||
        request.category == AgentApprovalCategory.PLUGIN_HIGH_RISK -> null
    request.toolName.startsWith("mcp_") -> null
    else -> stringResource(R.string.agent_approval_tool_label, toolDisplayName(request.toolName))
}

@Composable
private fun AgentApprovalRequestBody(
    request: AgentApprovalRequest,
    onAllow: () -> Unit,
    onDeny: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            AgentApprovalToolLabel(request)?.let { label ->
                Text(
                    text = label,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            Text(
                text = request.detail.ifBlank { stringResource(R.string.agent_approval_no_detail) },
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurface,
            )
        }
    }
    // 两个词做成分面大块、左右平分：这一条停下来等的就是这一下点击，按钮不该比正文更低调。
    // 左否右肯，沿用全 App 弹窗的按钮顺序。
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        AgentApprovalDecisionButton(
            text = stringResource(request.category.deniedLabelRes()),
            background = StatusError,
            onClick = onDeny,
            modifier = Modifier.weight(1f),
        )
        AgentApprovalDecisionButton(
            text = stringResource(request.category.affirmedLabelRes()),
            background = StatusSuccess,
            onClick = onAllow,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun AgentApprovalDecisionButton(
    text: String,
    background: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    EtaTextButton(
        text = text,
        onClick = onClick,
        modifier = modifier.height(56.dp),
        colors = ButtonDefaults.textButtonColorsPrimary(
            color = background,
            textColor = Color.White,
        ),
        textStyle = MiuixTheme.textStyles.title2,
    )
}
