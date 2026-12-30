package io.github.mangi.eta.ui.screens.tools

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.adb.AdbAccess
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.display.VirtualScreenCoordinator
import io.github.mangi.eta.data.model.DEFAULT_VIRTUAL_SCREEN_RESOLUTION_SCALE
import io.github.mangi.eta.data.model.VIRTUAL_SCREEN_IDLE_MINUTES
import io.github.mangi.eta.data.model.VIRTUAL_SCREEN_OPEN_MODE_CAPSULE
import io.github.mangi.eta.data.model.VIRTUAL_SCREEN_OPEN_MODE_MAP
import io.github.mangi.eta.data.model.VIRTUAL_SCREEN_OPEN_MODE_PARK
import io.github.mangi.eta.data.model.VIRTUAL_SCREEN_RESOLUTION_SCALES
import io.github.mangi.eta.data.repository.VirtualScreenSettingsRepository
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaDropdownPreference
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaPreferenceGroupTitle
import io.github.mangi.eta.ui.components.EtaRadioButtonPreference
import io.github.mangi.eta.ui.components.EtaSwitchPreference
import io.github.mangi.eta.ui.components.EtaTextButton
import io.github.mangi.eta.ui.components.ScaffoldPage
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 虚拟屏的设置页。
 *
 * 这一页只管三件由用户定的事：开不开、"打开虚拟屏"那一项走哪条路、代理跑完之后保留多久。
 * 屏的实时状态不在这里念——设备侧账本里那几个状态词（`holding`/`stopped`）不是给人看的说法，
 * 把它们翻成句子只会写出"账本写着……"这种既不准确又没人读的文案（他 2026-10-26 22:00 的要求）。
 * 要看实时状态，走「查看虚拟屏」，那一页顶部的状态胶囊就是它的唯一口径。
 */
@Composable
internal fun VirtualScreenSettingsScreen(onBack: () -> Unit, onOpenViewer: () -> Unit) {
    val scope = rememberCoroutineScope()
    val settings by VirtualScreenCoordinator.settingsState.collectAsState()
    val display by VirtualScreenCoordinator.displayState.collectAsState()
    val notice by VirtualScreenCoordinator.noticeState.collectAsState()
    val rootState by RootAccess.state.collectAsState()
    val adbState by AdbAccess.state.collectAsState()
    val context = LocalContext.current

    // 进页面就敲一次设备侧：看门狗 15 秒才刷新一次，用户点"立即关闭"后要马上看到结果。
    LaunchedEffect(Unit) {
        VirtualScreenCoordinator.refresh()
        RootAccess.refreshOnForeground(context)
    }

    ScaffoldPage(title = stringResource(R.string.virtual_screen_settings_title), onBack = onBack) {
        item(key = "enable") {
            EtaPreferenceGroupTitle(stringResource(R.string.virtual_screen_group_target))
            EtaPreferenceGroup {
                EtaSwitchPreference(
                    title = stringResource(R.string.virtual_screen_enable),
                    summary = stringResource(R.string.virtual_screen_enable_summary),
                    checked = settings.enabled,
                    onCheckedChange = { enabled -> VirtualScreenCoordinator.setFeatureEnabled(enabled) },
                )
                // 「打开虚拟屏」那一项干什么：一对互斥枚举，所以用与「点击链接使用的浏览器」同款的下拉，
                // 不用两个单选行；两档都留着，默认档一个字节都不动任务栈。
                EtaPreferenceDivider(hasLeading = false)
                EtaDropdownPreference(
                    title = stringResource(R.string.virtual_screen_open_mode_title),
                    summary = stringResource(R.string.virtual_screen_open_mode_summary),
                    items = listOf(
                        DropdownItem(text = stringResource(R.string.virtual_screen_open_mode_map)),
                        DropdownItem(text = stringResource(R.string.virtual_screen_open_mode_park)),
                        DropdownItem(text = stringResource(R.string.virtual_screen_open_mode_capsule)),
                    ),
                    selectedIndex = when (settings.openMode) {
                        VIRTUAL_SCREEN_OPEN_MODE_PARK -> 1
                        VIRTUAL_SCREEN_OPEN_MODE_CAPSULE -> 2
                        else -> 0
                    },
                    onSelectedIndexChange = { index ->
                        val picked = when (index) {
                            1 -> VIRTUAL_SCREEN_OPEN_MODE_PARK
                            2 -> VIRTUAL_SCREEN_OPEN_MODE_CAPSULE
                            else -> VIRTUAL_SCREEN_OPEN_MODE_MAP
                        }
                        scope.launch {
                            VirtualScreenSettingsRepository.update { it.copy(openMode = picked) }
                        }
                    },
                )
                // 分辨率：三档都是等比缩像素与密度，dp 尺寸不变、屏内排版不变，变的只有像素多少。
                // 取舍写在选项本身，不再另加一行常驻说明（他 22:00 的口径）。
                EtaPreferenceDivider(hasLeading = false)
                EtaDropdownPreference(
                    title = stringResource(R.string.virtual_screen_resolution_title),
                    summary = stringResource(R.string.virtual_screen_resolution_summary),
                    items = VIRTUAL_SCREEN_RESOLUTION_SCALES.map { scale ->
                        DropdownItem(text = scale.resolutionLabel())
                    },
                    selectedIndex = VIRTUAL_SCREEN_RESOLUTION_SCALES
                        .indexOf(settings.resolutionScalePercent)
                        .coerceAtLeast(0),
                    onSelectedIndexChange = { index ->
                        val picked = VIRTUAL_SCREEN_RESOLUTION_SCALES.getOrNull(index)
                            ?: DEFAULT_VIRTUAL_SCREEN_RESOLUTION_SCALE
                        scope.launch {
                            VirtualScreenSettingsRepository.update { it.copy(resolutionScalePercent = picked) }
                        }
                    },
                )
                // 参考版那一页有这一行，照抄成开关。它管的是代理的工具调用，不是用户自己的搬运。
                EtaPreferenceDivider(hasLeading = false)
                EtaSwitchPreference(
                    title = stringResource(R.string.virtual_screen_allow_return_title),
                    summary = stringResource(R.string.virtual_screen_allow_return_summary),
                    checked = settings.allowMainScreenReturn,
                    onCheckedChange = { allowed ->
                        scope.launch {
                            VirtualScreenSettingsRepository.update { it.copy(allowMainScreenReturn = allowed) }
                        }
                    },
                )
                // Root 息屏执行：只有 Root 执行身份可用。ADB 模式与普通 User 模式下保留这一行并置灰，
                // 让用户一眼看到"为什么现在不能开"，而不是开关凭空消失。
                EtaPreferenceDivider(hasLeading = false)
                val rootMode = rootState.isGranted
                EtaSwitchPreference(
                    title = stringResource(R.string.virtual_screen_allow_screen_off_title),
                    summary = stringResource(
                        when {
                            rootMode -> R.string.virtual_screen_allow_screen_off_summary
                            adbState.enabled -> R.string.virtual_screen_allow_screen_off_adb
                            else -> R.string.virtual_screen_allow_screen_off_user
                        },
                    ),
                    checked = rootMode && settings.allowScreenOffExecution,
                    enabled = rootMode,
                    onCheckedChange = { allowed ->
                        if (!rootMode) return@EtaSwitchPreference
                        scope.launch {
                            VirtualScreenSettingsRepository.update { it.copy(allowScreenOffExecution = allowed) }
                        }
                    },
                )
            }
        }
        item(key = "hold") {
            Column {
                EtaPreferenceGroupTitle(stringResource(R.string.virtual_screen_group_hold))
                EtaPreferenceGroup {
                    VIRTUAL_SCREEN_IDLE_MINUTES.forEachIndexed { index, minutes ->
                        if (index > 0) EtaPreferenceDivider(hasLeading = false)
                        EtaRadioButtonPreference(
                            title = minutes.label(),
                            summary = minutes.summary(),
                            selected = settings.idleTimeoutMinutes == minutes,
                            onClick = {
                                scope.launch {
                                    VirtualScreenSettingsRepository.update { it.copy(idleTimeoutMinutes = minutes) }
                                }
                            },
                        )
                    }
                }
                VirtualScreenNote(stringResource(R.string.virtual_screen_hold_note))
            }
        }
        item(key = "status") {
            Column {
                EtaPreferenceGroupTitle(stringResource(R.string.virtual_screen_group_status))
                EtaPreferenceGroup {
                    if (display?.isHolding == true) {
                        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                            EtaTextButton(
                                text = stringResource(R.string.virtual_screen_close_now),
                                onClick = { scope.launch { VirtualScreenCoordinator.closeNow() } },
                            )
                        }
                        EtaPreferenceDivider()
                    }
                    // 观看页在有没有屏的时候都要点得进去：没屏时它负责说清楚"现在没屏、为什么"，
                    // 而不是把一个按了没反应的入口藏起来。
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                        EtaTextButton(
                            text = stringResource(R.string.virtual_screen_open_viewer),
                            onClick = onOpenViewer,
                        )
                    }
                }
                if (notice.isNotBlank()) {
                    VirtualScreenNote(notice)
                }
            }
        }
    }
}

@Composable
private fun Int.label(): String = if (this <= 0) {
    stringResource(R.string.virtual_screen_hold_discard)
} else {
    stringResource(R.string.virtual_screen_hold_minutes, this)
}

@Composable
private fun Int.summary(): String = stringResource(
    when (this) {
        0 -> R.string.virtual_screen_hold_summary_discard
        10 -> R.string.virtual_screen_hold_summary_10
        20 -> R.string.virtual_screen_hold_summary_20
        else -> R.string.virtual_screen_hold_summary_60
    },
)

/** 分辨率档的说法：只说这一档换来什么、付出什么，不写像素数——像素是主屏决定的，每台手机不一样。 */
@Composable
private fun Int.resolutionLabel(): String = stringResource(
    when (this) {
        100 -> R.string.virtual_screen_resolution_full
        75 -> R.string.virtual_screen_resolution_medium
        else -> R.string.virtual_screen_resolution_small
    },
)

@Composable
private fun VirtualScreenNote(text: String) {
    val modifier = Modifier.padding(horizontal = 32.dp, vertical = 8.dp)
    Text(
        text = text,
        style = MiuixTheme.textStyles.footnote2,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        modifier = modifier,
    )
}

