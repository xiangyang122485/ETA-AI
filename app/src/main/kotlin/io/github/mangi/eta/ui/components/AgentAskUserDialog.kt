package io.github.mangi.eta.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.askuser.AgentAskUserCenter
import io.github.mangi.eta.agent.askuser.AgentAskUserQuestion
import io.github.mangi.eta.agent.askuser.AgentAskUserRequest
import io.github.mangi.eta.agent.askuser.AgentAskUserResponse
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 阻塞式提问卡：一张卡里可以有多道题，标题行翻页，逐题作答、逐题跳过。
 *
 * 右下角的动作键跟着回答状态走：这一题还没答是「跳过」，答了还有下一题是「继续」，
 * 答完最后一题是「发送」。右上角关闭整张卡＝用户没有作答，按空答复交回运行。
 */
@Composable
internal fun AgentAskUserDialog() {
    val requests by AgentAskUserCenter.pending.collectAsState()
    val request = requests.firstOrNull() ?: return
    var page by remember(request.id) { mutableStateOf(0) }
    val selectedByQuestion = remember(request.id) { mutableStateMapOf<Int, Set<String>>() }
    val textByQuestion = remember(request.id) { mutableStateMapOf<Int, String>() }
    val question = request.questions[page]
    val lastPage = request.questions.lastIndex
    val selected = selectedByQuestion[page].orEmpty()
    val other = textByQuestion[page].orEmpty()
    val answered = selected.isNotEmpty() || other.isNotBlank()
    val colors = MiuixTheme.colorScheme
    val dismiss: () -> Unit = { AgentAskUserCenter.dismiss(request.id) }
    val submit: () -> Unit = {
        AgentAskUserCenter.answer(
            request.id,
            request.questions.indices.mapNotNull { index ->
                val chosen = selectedByQuestion[index].orEmpty()
                val text = textByQuestion[index].orEmpty()
                if (chosen.isEmpty() && text.isBlank()) {
                    null
                } else {
                    AgentAskUserResponse(index, chosen.toList(), text)
                }
            },
        )
    }
    val advance: () -> Unit = {
        if (page < lastPage) page++ else submit()
    }
    val actionText = stringResource(
        when {
            !answered -> R.string.agent_ask_user_skip
            page < lastPage -> R.string.agent_ask_user_next
            else -> R.string.agent_ask_user_submit
        },
    )

    Dialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Column(
                modifier = Modifier
                    .padding(horizontal = 16.dp, vertical = 24.dp)
                    .fillMaxWidth()
                    .background(colors.surface, RoundedCornerShape(28.dp))
                    .padding(horizontal = 20.dp, vertical = 10.dp),
            ) {
                AskUserCardHeader(
                    page = page,
                    pageCount = request.questions.size,
                    onPrevious = { if (page > 0) page-- },
                    onNext = { if (page < lastPage) page++ },
                    onClose = dismiss,
                    closeLabel = stringResource(R.string.agent_ask_user_close),
                    summaryColor = colors.onSurfaceVariantSummary,
                    contentColor = colors.onSurface,
                )
                Text(
                    text = question.question,
                    style = MiuixTheme.textStyles.title2,
                    color = colors.onSurface,
                    modifier = Modifier.padding(top = 4.dp),
                )
                Text(
                    text = stringResource(
                        if (question.multiSelect) {
                            R.string.agent_ask_user_hint_multi
                        } else {
                            R.string.agent_ask_user_hint_single
                        },
                    ),
                    style = MiuixTheme.textStyles.footnote1,
                    color = colors.onSurfaceVariantSummary,
                    modifier = Modifier.padding(top = 2.dp),
                )
                AskUserOptionList(
                    question = question,
                    selected = selected,
                    onToggle = { label ->
                        val current = selectedByQuestion[page].orEmpty()
                        selectedByQuestion[page] = if (question.multiSelect) {
                            if (label in current) current - label else current + label
                        } else {
                            setOf(label)
                        }
                    },
                    modifier = Modifier.padding(top = 8.dp),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp),
                    verticalAlignment = Alignment.Bottom,
                ) {
                    AskUserOtherField(
                        value = other,
                        onValueChange = { textByQuestion[page] = it.take(MAX_OTHER_CHARS) },
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(10.dp))
                    AskUserActionPill(
                        text = actionText,
                        emphasized = answered,
                        onClick = advance,
                    )
                }
                if (requests.size > 1) {
                    Text(
                        text = stringResource(R.string.agent_ask_user_pending_more, requests.size - 1),
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceVariantSummary,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun AskUserCardHeader(
    page: Int,
    pageCount: Int,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
    closeLabel: String,
    summaryColor: Color,
    contentColor: Color,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AskUserIconButton(
            icon = Icons.Rounded.ChevronLeft,
            enabled = page > 0,
            tint = summaryColor,
            onClick = onPrevious,
        )
        Text(
            text = stringResource(R.string.agent_ask_user_page, page + 1, pageCount),
            style = MiuixTheme.textStyles.footnote1,
            color = summaryColor,
        )
        AskUserIconButton(
            icon = Icons.Rounded.ChevronRight,
            enabled = page < pageCount - 1,
            tint = summaryColor,
            onClick = onNext,
        )
        Spacer(Modifier.weight(1f))
        AskUserIconButton(
            icon = Icons.Rounded.Close,
            enabled = true,
            tint = contentColor,
            contentDescription = closeLabel,
            onClick = onClose,
        )
    }
}

@Composable
private fun AskUserIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    enabled: Boolean,
    tint: Color,
    contentDescription: String? = null,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(40.dp)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint.copy(alpha = if (enabled) 1f else 0.25f),
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun AskUserOptionList(
    question: AgentAskUserQuestion,
    selected: Set<String>,
    onToggle: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    Column(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(max = 380.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        question.options.forEachIndexed { index, option ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onToggle(option.label) }
                    .padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = option.label,
                        style = MiuixTheme.textStyles.body1,
                        color = colors.onSurface,
                    )
                    if (option.description.isNotBlank()) {
                        Text(
                            text = option.description,
                            style = MiuixTheme.textStyles.footnote1,
                            color = colors.onSurfaceVariantSummary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                }
                Spacer(Modifier.width(12.dp))
                AskUserChoiceMark(checked = option.label in selected)
            }
            if (index != question.options.lastIndex) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(colors.dividerLine),
                )
            }
        }
    }
}

@Composable
private fun AskUserChoiceMark(checked: Boolean) {
    val colors = MiuixTheme.colorScheme
    Box(
        modifier = Modifier
            .size(22.dp)
            .then(
                if (checked) {
                    Modifier.background(colors.primary, CircleShape)
                } else {
                    Modifier.border(1.5.dp, colors.outline, CircleShape)
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (checked) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = null,
                tint = colors.onPrimary,
                modifier = Modifier.size(14.dp),
            )
        }
    }
}

@Composable
private fun AskUserOtherField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.heightIn(min = 44.dp),
        textStyle = MiuixTheme.textStyles.body1.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.primary),
        maxLines = 3,
        decorationBox = { innerTextField ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.surfaceContainer, RoundedCornerShape(14.dp))
                    .padding(horizontal = 14.dp, vertical = 12.dp),
            ) {
                if (value.isEmpty()) {
                    Text(
                        text = stringResource(R.string.agent_ask_user_other),
                        style = MiuixTheme.textStyles.body1,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
                innerTextField()
            }
        },
    )
}

@Composable
private fun AskUserActionPill(
    text: String,
    emphasized: Boolean,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Box(
        modifier = Modifier
            .heightIn(min = 44.dp)
            .background(
                color = if (emphasized) colors.primary else colors.surfaceContainerHigh,
                shape = CircleShape,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 22.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MiuixTheme.textStyles.body1,
            color = if (emphasized) colors.onPrimary else colors.onSurface,
        )
    }
}

private const val MAX_OTHER_CHARS = 1000
