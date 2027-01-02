package io.github.mangi.eta.ui.screens.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.data.model.AppearanceAccentColor
import io.github.mangi.eta.data.model.AppearancePaletteStyle
import io.github.mangi.eta.data.model.AppearanceSettings
import io.github.mangi.eta.data.model.AppearanceThemeMode
import io.github.mangi.eta.data.repository.AppearanceSettingsRepository
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.EtapThemeContribution
import io.github.mangi.eta.plugin.EtapStartupAnimationContribution
import io.github.mangi.eta.plugin.ExtensionPoints
import io.github.mangi.eta.ui.app.LocalAppearanceSettings
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import io.github.mangi.eta.data.model.MAX_INTERFACE_SCALE
import io.github.mangi.eta.data.model.MAX_TEXT_SCALE
import io.github.mangi.eta.data.model.MIN_INTERFACE_SCALE
import io.github.mangi.eta.data.model.MIN_TEXT_SCALE
import io.github.mangi.eta.data.model.normalizeInterfaceScale
import io.github.mangi.eta.data.model.normalizeTextScale
import io.github.mangi.eta.data.repository.ChatBackgroundRepository
import io.github.mangi.eta.ui.components.DialogActions
import top.yukonga.miuix.kmp.basic.SliderDefaults
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SliderPreference
import top.yukonga.miuix.kmp.window.WindowDialog
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.preference.SwitchPreference

@Composable
internal fun AppearanceSettingsScreen(onBack: () -> Unit) {
    val appearance = LocalAppearanceSettings.current
    val coroutineScope = rememberCoroutineScope()

    fun update(transform: (AppearanceSettings) -> AppearanceSettings) {
        coroutineScope.launch {
            AppearanceSettingsRepository.update(transform)
        }
    }

    val context = LocalContext.current
    val pluginHost = remember { EtaKernel.pluginHost() }
    val surfaceRevision by (pluginHost?.surfaceRevision ?: kotlinx.coroutines.flow.flowOf(0L)).collectAsState(initial = 0L)
    val pluginThemes = remember(surfaceRevision) { pluginHost?.activeExtensionsWithOwner(ExtensionPoints.THEMES).orEmpty() }
    val startupAnimations = remember(surfaceRevision) { pluginHost?.activeExtensionsWithOwner(ExtensionPoints.STARTUP_ANIMATIONS).orEmpty() }
    var scaleDraft by remember(appearance.interfaceScale) {
        mutableFloatStateOf(appearance.interfaceScale * 100f)
    }
    var textScaleDraft by remember(appearance.textScale) {
        mutableFloatStateOf(appearance.textScale * 100f)
    }
    var scaleInput by remember { mutableStateOf("") }
    var showScaleDialog by remember { mutableStateOf(false) }
    val parsedScale = scaleInput.toIntOrNull()
    var importingBackground by remember { mutableStateOf(false) }
    val hasChatBackground = !appearance.chatBackgroundPath.isNullOrBlank()
    val chatBackgroundFailed = stringResource(R.string.appearance_chat_background_failed)
    val chatBackgroundPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        importingBackground = true
        coroutineScope.launch {
            val path = ChatBackgroundRepository.importImage(context, uri)
            importingBackground = false
            if (path == null) {
                Toast.makeText(context, chatBackgroundFailed, Toast.LENGTH_SHORT).show()
            } else {
                update { current -> current.copy(chatBackgroundPath = path) }
            }
        }
    }

    fun pickChatBackground() {
        chatBackgroundPicker.launch(
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
        )
    }

    fun clearChatBackground() {
        ChatBackgroundRepository.clear(context)
        update { current -> current.copy(chatBackgroundPath = null) }
    }

    fun commitScale(percent: Float) {
        val scale = normalizeInterfaceScale(percent.roundToInt() / 100f)
        scaleDraft = scale * 100f
        update { current -> current.copy(interfaceScale = scale) }
    }

    fun commitTextScale(percent: Float) {
        val scale = normalizeTextScale(percent.roundToInt() / 100f)
        textScaleDraft = scale * 100f
        update { current -> current.copy(textScale = scale) }
    }

    val themeModes = AppearanceThemeMode.entries
    val themeModeLabels = listOf(
        stringResource(R.string.appearance_theme_system),
        stringResource(R.string.appearance_theme_light),
        stringResource(R.string.appearance_theme_dark),
    )
    val paletteStyles = AppearancePaletteStyle.entries
    val paletteLabels = listOf(
        stringResource(R.string.appearance_palette_tonal_spot),
        stringResource(R.string.appearance_palette_neutral),
        stringResource(R.string.appearance_palette_vibrant),
        stringResource(R.string.appearance_palette_expressive),
        stringResource(R.string.appearance_palette_rainbow),
        stringResource(R.string.appearance_palette_fruit_salad),
        stringResource(R.string.appearance_palette_monochrome),
        stringResource(R.string.appearance_palette_fidelity),
        stringResource(R.string.appearance_palette_content),
        stringResource(R.string.appearance_palette_cmf),
    )
    val accentColors = AppearanceAccentColor.entries
    val accentLabels = listOf(
        stringResource(R.string.appearance_accent_system),
        stringResource(R.string.appearance_accent_blue),
        stringResource(R.string.appearance_accent_purple),
        stringResource(R.string.appearance_accent_pink),
        stringResource(R.string.appearance_accent_red),
        stringResource(R.string.appearance_accent_orange),
        stringResource(R.string.appearance_accent_yellow),
        stringResource(R.string.appearance_accent_green),
        stringResource(R.string.appearance_accent_teal),
    )

    ScaffoldPage(
        title = stringResource(R.string.appearance_title),
        onBack = onBack,
    ) {
        item(key = "appearance_color") {
            val backdrop = currentGlassOverlayBackdrop()
            SmallTitle(text = stringResource(R.string.appearance_group_color))
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                GlassDropdownPreference(
                    title = stringResource(R.string.appearance_theme_mode),
                    items = themeModeLabels,
                    selectedIndex = appearance.themeMode.ordinal,
                    backdrop = backdrop,
                    onSelectedIndexChange = { index ->
                        themeModes.getOrNull(index)?.let { mode ->
                            update { current -> current.copy(themeMode = mode) }
                        }
                    },
                )
                val selectedThemeIndex = pluginThemes.indexOfFirst { (owner, theme) ->
                    owner == appearance.selectedPluginThemeOwner && theme.id == appearance.selectedPluginThemeId
                }.let { index -> if (index < 0) 0 else index + 1 }
                GlassDropdownPreference(
                    title = stringResource(R.string.appearance_plugin_theme),
                    items = listOf(stringResource(R.string.appearance_plugin_theme_default)) + pluginThemes.map { it.second.label },
                    selectedIndex = selectedThemeIndex,
                    backdrop = backdrop,
                    onSelectedIndexChange = { index ->
                        val item = pluginThemes.getOrNull(index - 1)
                        update { current -> current.copy(selectedPluginThemeOwner = item?.first, selectedPluginThemeId = item?.second?.id) }
                    },
                )
                val selectedAnimationIndex = startupAnimations.indexOfFirst { (owner, animation) ->
                    owner == appearance.selectedStartupAnimationOwner && animation.id == appearance.selectedStartupAnimationId
                }.let { index -> if (index < 0) 0 else index + 1 }
                GlassDropdownPreference(
                    title = stringResource(R.string.appearance_startup_animation),
                    items = listOf(stringResource(R.string.appearance_plugin_theme_default)) + startupAnimations.map { it.second.label },
                    selectedIndex = selectedAnimationIndex,
                    backdrop = backdrop,
                    onSelectedIndexChange = { index ->
                        val item = startupAnimations.getOrNull(index - 1)
                        update { current -> current.copy(selectedStartupAnimationOwner = item?.first, selectedStartupAnimationId = item?.second?.id) }
                    },
                )
                SwitchPreference(
                    title = stringResource(R.string.appearance_monet),
                    checked = appearance.monetEnabled,
                    onCheckedChange = { enabled ->
                        update { current -> current.copy(monetEnabled = enabled) }
                    },
                )
                AnimatedVisibility(
                    visible = appearance.monetEnabled,
                    enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
                    exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(),
                ) {
                    Column {
                        GlassDropdownPreference(
                            title = stringResource(R.string.appearance_palette_style),
                            items = paletteLabels,
                            selectedIndex = appearance.paletteStyle.ordinal,
                            backdrop = backdrop,
                            onSelectedIndexChange = { index ->
                                paletteStyles.getOrNull(index)?.let { style ->
                                    update { current -> current.copy(paletteStyle = style) }
                                }
                            },
                        )
                        GlassDropdownPreference(
                            title = stringResource(R.string.appearance_accent_color),
                            items = accentLabels,
                            selectedIndex = appearance.accentColor.ordinal,
                            backdrop = backdrop,
                            onSelectedIndexChange = { index ->
                                accentColors.getOrNull(index)?.let { accent ->
                                    update { current -> current.copy(accentColor = accent) }
                                }
                            },
                        )
                        SwitchPreference(
                            title = stringResource(R.string.appearance_pure_black),
                            checked = appearance.pureBlackEnabled,
                            onCheckedChange = { enabled ->
                                update { current -> current.copy(pureBlackEnabled = enabled) }
                            },
                        )
                    }
                }
            }
        }

        item(key = "appearance_interface") {
            SmallTitle(text = stringResource(R.string.appearance_group_interface))
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                SwitchPreference(
                    title = stringResource(R.string.appearance_swipe_dismiss),
                    checked = appearance.swipeDismissEnabled,
                    onCheckedChange = { enabled ->
                        update { current -> current.copy(swipeDismissEnabled = enabled) }
                    },
                )
                SwitchPreference(
                    title = stringResource(R.string.appearance_predictive_back),
                    checked = appearance.predictiveBackEnabled,
                    onCheckedChange = { enabled ->
                        update { current -> current.copy(predictiveBackEnabled = enabled) }
                    },
                )
                if (isRuntimeShaderSupported()) {
                    SwitchPreference(
                        title = stringResource(R.string.appearance_progressive_blur),
                        summary = stringResource(R.string.appearance_progressive_blur_summary),
                        checked = appearance.progressiveBlurEnabled,
                        onCheckedChange = { enabled ->
                            update { current -> current.copy(progressiveBlurEnabled = enabled) }
                        },
                    )
                }
                SliderPreference(
                    title = stringResource(R.string.appearance_interface_scale),
                    summary = stringResource(R.string.appearance_interface_scale_summary),
                    value = scaleDraft.coerceIn(
                        MIN_INTERFACE_SCALE * 100f,
                        MAX_INTERFACE_SCALE * 100f,
                    ),
                    onValueChange = { scaleDraft = it },
                    valueRange = (MIN_INTERFACE_SCALE * 100f)..(MAX_INTERFACE_SCALE * 100f),
                    onValueChangeFinished = { commitScale(scaleDraft) },
                    valueText = "${scaleDraft.roundToInt()}%",
                    showKeyPoints = true,
                    keyPoints = listOf(80f, 90f, 100f, 110f),
                    magnetThreshold = 0.01f,
                    hapticEffect = SliderDefaults.SliderHapticEffect.Step,
                    onClick = {
                        scaleInput = scaleDraft.roundToInt().toString()
                        showScaleDialog = true
                    },
                    holdDownState = showScaleDialog,
                )
            }
        }

        item(key = "appearance_personalize") {
            SmallTitle(text = stringResource(R.string.appearance_group_personalize))
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                // 字号缩放与聊天背景都属于个人化，放在独立分组，不跟主题/配色混在一起。
                SliderPreference(
                    title = stringResource(R.string.appearance_text_scale),
                    summary = stringResource(R.string.appearance_text_scale_summary),
                    value = textScaleDraft.coerceIn(
                        MIN_TEXT_SCALE * 100f,
                        MAX_TEXT_SCALE * 100f,
                    ),
                    onValueChange = { textScaleDraft = it },
                    valueRange = (MIN_TEXT_SCALE * 100f)..(MAX_TEXT_SCALE * 100f),
                    onValueChangeFinished = { commitTextScale(textScaleDraft) },
                    valueText = "${textScaleDraft.roundToInt()}%",
                    showKeyPoints = true,
                    keyPoints = listOf(100f),
                    magnetThreshold = 0.01f,
                    hapticEffect = SliderDefaults.SliderHapticEffect.Step,
                )
                ArrowPreference(
                    title = stringResource(R.string.appearance_chat_background),
                    summary = stringResource(
                        if (hasChatBackground) {
                            R.string.appearance_chat_background_set
                        } else {
                            R.string.appearance_chat_background_empty
                        },
                    ),
                    enabled = !importingBackground,
                    onClick = { if (!importingBackground) pickChatBackground() },
                )
                if (hasChatBackground) {
                    ArrowPreference(
                        title = stringResource(R.string.appearance_chat_background_clear),
                        onClick = { clearChatBackground() },
                    )
                }
            }
        }
    }

    WindowDialog(
        show = showScaleDialog,
        title = stringResource(R.string.appearance_interface_scale_dialog_title),
        summary = stringResource(R.string.appearance_interface_scale_dialog_summary),
        onDismissRequest = { showScaleDialog = false },
    ) {
        Column {
            TextField(
                value = scaleInput,
                onValueChange = { value -> scaleInput = value.filter(Char::isDigit).take(3) },
                label = stringResource(R.string.appearance_interface_scale_input_label),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 16.dp),
            )
            DialogActions(
                confirmText = stringResource(R.string.action_confirm),
                confirmEnabled = parsedScale != null && parsedScale in 80..110,
                onCancel = { showScaleDialog = false },
                onConfirm = {
                    parsedScale?.let { commitScale(it.toFloat()) }
                    showScaleDialog = false
                },
            )
        }
    }
}
