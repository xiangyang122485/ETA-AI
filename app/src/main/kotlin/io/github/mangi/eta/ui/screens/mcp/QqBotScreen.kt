package io.github.mangi.eta.ui.screens.mcp

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Home
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import android.widget.Toast
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.qq.QqBotGateway
import io.github.mangi.eta.data.model.QqBotSettings
import io.github.mangi.eta.data.repository.QqBotRepository
import io.github.mangi.eta.data.repository.QqTargetType
import io.github.mangi.eta.ui.components.EtaArrowPreference
import io.github.mangi.eta.ui.components.EtaDropdownPreference
import io.github.mangi.eta.ui.components.EtaPreference
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaPreferenceGroupTitle
import io.github.mangi.eta.ui.components.EtaPreferenceIcon
import io.github.mangi.eta.ui.components.EtaSwitchPreference
import io.github.mangi.eta.ui.components.EtaTextButton
import io.github.mangi.eta.ui.components.ScaffoldPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * QQ 机器人管理页：只负责启用、连接检查、网关状态和测试发送。
 *
 * 协议、AppID/Secret、目标配置都在「连接器 → QQ 机器人」的连接表单里维护，
 * 这里不再重复一套凭据输入，保持和其他 MCP 连接器一致的分工。
 */
@Composable
internal fun QqBotScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val settings by QqBotRepository.settingsFlow().collectAsState(initial = null)
    val gatewayState by QqBotGateway.state.collectAsState()
    val events by QqBotGateway.events.collectAsState()
    val scope = rememberCoroutineScope()
    var initialized by remember { mutableStateOf(false) }
    var targetType by remember { mutableStateOf(0) }
    var targetId by remember { mutableStateOf("") }
    var text by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var lastResult by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(settings) {
        val current = settings ?: return@LaunchedEffect
        if (!initialized) {
            initialized = true
            targetType = 0
            targetId = current.groupTargetId
        }
    }

    val current = settings ?: QqBotSettings()
    val targetItems = listOf(
        DropdownItem(text = stringResource(R.string.qq_target_group)),
        DropdownItem(text = stringResource(R.string.qq_target_private)),
        DropdownItem(text = stringResource(R.string.qq_target_channel)),
    )
    val targetTypeOf = { index: Int ->
        when (index) {
            1 -> QqTargetType.PRIVATE
            2 -> QqTargetType.CHANNEL
            else -> QqTargetType.GROUP
        }
    }
    val targetFor = { index: Int ->
        when (index) {
            1 -> current.privateTargetId
            2 -> current.channelTargetId
            else -> current.groupTargetId
        }
    }
    // 官方机器人不会在后台给出群/用户 ID，只能从它收到的消息事件里拿 group_openid / user_openid。
    val discovered = remember(events) {
        events.mapNotNull { event ->
            val type = when (event.kind) {
                "GROUP_AT_MESSAGE_CREATE", "GROUP_MESSAGE_CREATE" -> QqTargetType.GROUP
                "C2C_MESSAGE_CREATE" -> QqTargetType.PRIVATE
                "AT_MESSAGE_CREATE" -> QqTargetType.CHANNEL
                else -> null
            }
            if (type == null || event.target.isBlank()) null
            else Triple(type, event.target, event.sender)
        }.distinctBy { it.first to it.second }.take(6)
    }
    val saveTarget: (QqTargetType, String) -> Unit = { type, id ->
        scope.launch {
            runCatching {
                val latest = QqBotRepository.settings()
                QqBotRepository.save(
                    latest.copy(
                        groupTargetId = if (type == QqTargetType.GROUP) id else latest.groupTargetId,
                        privateTargetId = if (type == QqTargetType.PRIVATE) id else latest.privateTargetId,
                        channelTargetId = if (type == QqTargetType.CHANNEL) id else latest.channelTargetId,
                    ),
                    secret = null,
                )
            }.onSuccess {
                targetType = type.ordinal
                targetId = id
                Toast.makeText(context, R.string.qq_target_saved, Toast.LENGTH_SHORT).show()
            }.onFailure { error = it.message }
        }
    }

    ScaffoldPage(title = stringResource(R.string.qq_title), onBack = onBack) {
        item(key = "connection_hint") {
            Text(
                text = stringResource(R.string.qq_connection_settings_hint),
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(horizontal = 28.dp, vertical = 8.dp),
            )
        }

        item(key = "targets") {
            EtaPreferenceGroupTitle(stringResource(R.string.qq_target_section))
            EtaPreferenceGroup {
                EtaArrowPreference(
                    title = stringResource(R.string.qq_saved_target, stringResource(R.string.qq_target_group)),
                    summary = current.groupTargetId.ifBlank { stringResource(R.string.qq_target_unset) },
                    enabled = !busy,
                    onClick = {
                        targetType = 0
                        targetId = current.groupTargetId
                    },
                )
                EtaPreferenceDivider()
                EtaArrowPreference(
                    title = stringResource(R.string.qq_saved_target, stringResource(R.string.qq_target_private)),
                    summary = current.privateTargetId.ifBlank { stringResource(R.string.qq_target_unset) },
                    enabled = !busy,
                    onClick = {
                        targetType = 1
                        targetId = current.privateTargetId
                    },
                )
                EtaPreferenceDivider()
                EtaArrowPreference(
                    title = stringResource(R.string.qq_saved_target, stringResource(R.string.qq_target_channel)),
                    summary = current.channelTargetId.ifBlank { stringResource(R.string.qq_target_unset) },
                    enabled = !busy,
                    onClick = {
                        targetType = 2
                        targetId = current.channelTargetId
                    },
                )
            }
        }

        if (discovered.isNotEmpty()) {
            item(key = "discovered_title") {
                EtaPreferenceGroupTitle(stringResource(R.string.qq_discovered_targets))
            }
            item(key = "discovered") {
                EtaPreferenceGroup {
                    discovered.forEachIndexed { index, (type, id, sender) ->
                        if (index > 0) EtaPreferenceDivider()
                        EtaPreference(
                            title = stringResource(
                                R.string.qq_saved_target,
                                stringResource(
                                    when (type) {
                                        QqTargetType.GROUP -> R.string.qq_target_group
                                        QqTargetType.PRIVATE -> R.string.qq_target_private
                                        QqTargetType.CHANNEL -> R.string.qq_target_channel
                                    },
                                ),
                            ) + " · " + sender.ifBlank { id },
                            summary = id,
                            endActions = {
                                EtaTextButton(
                                    text = stringResource(R.string.qq_save_target),
                                    onClick = { saveTarget(type, id) },
                                )
                            },
                        )
                    }
                }
            }
        } else if (
            current.groupTargetId.isBlank() &&
            current.privateTargetId.isBlank() &&
            current.channelTargetId.isBlank()
        ) {
            item(key = "target_empty") {
                Text(
                    text = stringResource(R.string.qq_target_empty_hint),
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 28.dp, vertical = 8.dp),
                )
            }
        }

        item(key = "status") {
            EtaPreferenceGroup {
                EtaSwitchPreference(
                    title = stringResource(R.string.qq_enabled),
                    summary = stringResource(R.string.qq_enabled_summary),
                    checked = current.enabled,
                    enabled = !busy,
                    startAction = { EtaPreferenceIcon(Icons.Rounded.Home) },
                    onCheckedChange = { enabled ->
                        scope.launch {
                            runCatching { QqBotRepository.setEnabled(enabled) }
                                .onFailure { error = it.message }
                        }
                    },
                )
                EtaPreferenceDivider()
                EtaArrowPreference(
                    title = stringResource(R.string.qq_test),
                    summary = when {
                        busy -> stringResource(R.string.qq_testing)
                        !current.lastError.isNullOrBlank() -> current.lastError
                        current.status.isNotBlank() -> current.status
                        else -> stringResource(R.string.qq_never_checked)
                    },
                    startAction = { EtaPreferenceIcon(Icons.Rounded.Home) },
                    enabled = !busy,
                    onClick = {
                        scope.launch {
                            busy = true
                            try {
                                lastResult = QqBotRepository.check()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Throwable) {
                                error = failure.message ?: failure.javaClass.simpleName
                            } finally {
                                busy = false
                            }
                        }
                    },
                )
            }
        }

        item(key = "gateway") {
            EtaPreferenceGroup {
                EtaPreference(
                    title = stringResource(R.string.qq_gateway),
                    summary = stringResource(R.string.qq_gateway_summary),
                    endActions = {
                        Text(
                            text = gatewayState,
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    },
                )
            }
        }

        if (events.isNotEmpty()) {
            item(key = "events_title") {
                EtaPreferenceGroupTitle(stringResource(R.string.qq_recent_messages))
            }
            item(key = "events") {
                EtaPreferenceGroup {
                    events.take(10).forEachIndexed { index, event ->
                        if (index > 0) EtaPreferenceDivider()
                        EtaPreference(
                            title = event.sender.ifBlank { event.kind },
                            summary = event.content,
                        )
                    }
                }
            }
        }

        item(key = "send") {
            EtaPreferenceGroupTitle(stringResource(R.string.qq_send_title))
            EtaPreferenceGroup {
                EtaDropdownPreference(
                    title = stringResource(R.string.qq_target_type),
                    items = targetItems,
                    selectedIndex = targetType,
                    enabled = !busy,
                    onSelectedIndexChange = { index ->
                        targetType = index
                        targetId = targetFor(index)
                    },
                )
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp)) {
                TextField(
                    value = targetId,
                    onValueChange = { targetId = it.trim() },
                    label = stringResource(R.string.qq_target_id),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                )
                EtaTextButton(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                    text = stringResource(R.string.qq_save_target),
                    enabled = !busy && targetId.isNotBlank(),
                    onClick = { saveTarget(targetTypeOf(targetType), targetId.trim()) },
                )
                TextField(
                    value = text,
                    onValueChange = { text = it },
                    label = stringResource(R.string.qq_message),
                    modifier = Modifier.fillMaxWidth(),
                )
                EtaTextButton(
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                    text = if (busy) stringResource(R.string.qq_sending) else stringResource(R.string.qq_send),
                    enabled = !busy && targetId.isNotBlank() && text.isNotBlank(),
                    onClick = {
                        val type = targetTypeOf(targetType)
                        val id = targetId.trim()
                        busy = true
                        error = null
                        scope.launch {
                            try {
                                // 这次测试用的目标按类型单独落库，下次切回来还在。
                                val latest = QqBotRepository.settings()
                                QqBotRepository.save(
                                    latest.copy(
                                        groupTargetId = if (type == QqTargetType.GROUP) id else latest.groupTargetId,
                                        privateTargetId = if (type == QqTargetType.PRIVATE) id else latest.privateTargetId,
                                        channelTargetId = if (type == QqTargetType.CHANNEL) id else latest.channelTargetId,
                                    ),
                                    secret = null,
                                )
                                lastResult = QqBotRepository.send(type, id, text)
                                text = ""
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Throwable) {
                                error = failure.message ?: failure.javaClass.simpleName
                            } finally {
                                busy = false
                            }
                        }
                    },
                )
            }
        }

        val shown = error ?: lastResult
        if (!shown.isNullOrBlank()) {
            item(key = "result") {
                Text(
                    text = if (error != null) {
                        stringResource(R.string.qq_send_failed, shown)
                    } else {
                        shown
                    },
                    style = MiuixTheme.textStyles.footnote1,
                    color = if (error != null) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 28.dp, vertical = 8.dp),
                )
            }
        }
    }
}
