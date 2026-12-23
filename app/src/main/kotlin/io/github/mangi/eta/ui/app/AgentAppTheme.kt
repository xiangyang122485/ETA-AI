package io.github.mangi.eta.ui.app

import android.annotation.SuppressLint
import android.util.DisplayMetrics
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import android.graphics.BitmapFactory
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import io.github.mangi.eta.data.model.AppearanceAccentColor
import io.github.mangi.eta.data.model.AppearancePaletteStyle
import io.github.mangi.eta.data.model.AppearanceSettings
import io.github.mangi.eta.data.model.AppearanceThemeMode
import io.github.mangi.eta.data.model.DEFAULT_INTERFACE_SCALE
import io.github.mangi.eta.data.model.DEFAULT_TEXT_SCALE
import io.github.mangi.eta.data.model.normalizeInterfaceScale
import io.github.mangi.eta.data.model.normalizeTextScale
import io.github.mangi.eta.ui.components.DemandSceneBackdrop
import io.github.mangi.eta.ui.components.TopLayerHost
import io.github.mangi.eta.ui.components.TopLayerState
import io.github.mangi.eta.ui.components.captureGlassBackdrop
import io.github.mangi.eta.ui.components.rememberGlassBackdrop
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.LocalContentColor
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeColorSpec
import top.yukonga.miuix.kmp.theme.ThemeController
import top.yukonga.miuix.kmp.theme.ThemePaletteStyle
import top.yukonga.miuix.kmp.theme.platformDynamicColors
import top.yukonga.miuix.kmp.utils.MiuixPopupUtils.Companion.MiuixPopupHost

// 这里读写 platform configuration 是刻意为之：独立窗口（Dialog / Popup）不读 LocalDensity，
// 只能把用户缩放写回宿主 Context 的配置，让新窗口也拿到同一套密度与字号。
@SuppressLint("LocalContextConfigurationRead")
@Composable
fun AgentAppTheme(
    appearance: AppearanceSettings,
    applyInterfaceScale: Boolean = true,
    provideGlassHost: Boolean = false,
    onResolvedDarkModeChange: (Boolean) -> Unit = {},
    pluginThemeColors: Map<String, Long> = emptyMap(),
    pluginThemeBackground: ByteArray? = null,
    pluginThemeBackgroundAlpha: Float = 0.22f,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val systemDark = isSystemInDarkTheme()
    val isDark = when (appearance.themeMode) {
        AppearanceThemeMode.SYSTEM -> systemDark
        AppearanceThemeMode.LIGHT -> false
        AppearanceThemeMode.DARK -> true
    }
    val colorSchemeMode = when {
        !appearance.monetEnabled && appearance.themeMode == AppearanceThemeMode.LIGHT -> ColorSchemeMode.Light
        !appearance.monetEnabled && appearance.themeMode == AppearanceThemeMode.DARK -> ColorSchemeMode.Dark
        !appearance.monetEnabled -> ColorSchemeMode.System
        appearance.themeMode == AppearanceThemeMode.LIGHT -> ColorSchemeMode.MonetLight
        appearance.themeMode == AppearanceThemeMode.DARK -> ColorSchemeMode.MonetDark
        else -> ColorSchemeMode.MonetSystem
    }
    val systemSeedColor = if (
        appearance.monetEnabled &&
        appearance.accentColor == AppearanceAccentColor.SYSTEM &&
        appearance.paletteStyle != AppearancePaletteStyle.TONAL_SPOT
    ) {
        platformDynamicColors(isDark).primary
    } else {
        null
    }
    val keyColor = when {
        !appearance.monetEnabled -> null
        appearance.accentColor == AppearanceAccentColor.SYSTEM -> systemSeedColor
        else -> appearance.accentColor.seedColor()
    }
    val controller = remember(appearance, colorSchemeMode, keyColor, isDark) {
        ThemeController(
            colorSchemeMode = colorSchemeMode,
            keyColor = keyColor,
            colorSpec = ThemeColorSpec.Spec2025,
            paletteStyle = appearance.paletteStyle.toMiuixPaletteStyle(),
            isDark = isDark,
        )
    }

    LaunchedEffect(isDark) { onResolvedDarkModeChange(isDark) }

    val initialDisplayDensity = remember(context) { context.resources.displayMetrics.density }
    val baseDensity = if (configuration.densityDpi > 0) {
        configuration.densityDpi.toFloat() / DisplayMetrics.DENSITY_DEFAULT
    } else {
        initialDisplayDensity
    }
    val effectiveScale = if (applyInterfaceScale) {
        normalizeInterfaceScale(appearance.interfaceScale)
    } else {
        DEFAULT_INTERFACE_SCALE
    }
    // 系统字体比例：下面会把「系统比例 × 用户字体缩放」写回平台配置，
    // 所以进入主题时先记住系统原值，之后组合时都用它做基数，避免自己乘自己。
    val systemFontScale = remember(context) { context.resources.configuration.fontScale }
    // 字体缩放只改 sp→px 的比例，不动 dp 尺寸：滑块放大时正文变大，布局骨架不跟着撑开。
    val effectiveTextScale = if (applyInterfaceScale) {
        normalizeTextScale(appearance.textScale)
    } else {
        DEFAULT_TEXT_SCALE
    }
    val fontScale = systemFontScale * effectiveTextScale
    val targetDensity = baseDensity * effectiveScale
    val platformDensity = remember(context, baseDensity, systemFontScale) {
        val saved = context.resources.displayMetrics.density
        context.resources.displayMetrics.density = baseDensity
        Density(context).also { context.resources.displayMetrics.density = saved }
    }
    if (applyInterfaceScale) {
        // 独立窗口（Dialog / Popup）的新 AndroidComposeView 从宿主 Context.resources 读取密度；
        // 以 configuration.densityDpi / 160f 为 100% 尺寸基准同步写入，保证页面与独立窗口缩放一致。
        context.resources.displayMetrics.density = targetDensity
        @Suppress("DEPRECATION")
        context.resources.displayMetrics.scaledDensity = targetDensity * fontScale
        // 对话框的字体比例取自平台配置而非 LocalDensity，这里同步写回，字号设置才能进独立窗口。
        context.resources.configuration.fontScale = fontScale
    }
    DisposableEffect(context, applyInterfaceScale, baseDensity, systemFontScale) {
        onDispose {
            if (applyInterfaceScale) {
                context.resources.displayMetrics.density = baseDensity
                @Suppress("DEPRECATION")
                context.resources.displayMetrics.scaledDensity = baseDensity * systemFontScale
                context.resources.configuration.fontScale = systemFontScale
            }
        }
    }
    val pluginThemeImage by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, pluginThemeBackground) {
        value = kotlinx.coroutines.withContext(Dispatchers.IO) {
            pluginThemeBackground?.let { bytes ->
                runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }.getOrNull()
            }
        }
    }
    val appDensity = remember(
        context,
        targetDensity,
        systemFontScale,
        effectiveTextScale,
        applyInterfaceScale,
    ) {
        if (applyInterfaceScale) {
            Density(density = targetDensity, fontScale = systemFontScale * effectiveTextScale)
        } else {
            platformDensity
        }
    }

    MiuixTheme(controller = controller) {
        val baseColors = MiuixTheme.colorScheme
        val pureBlack = appearance.monetEnabled && appearance.pureBlackEnabled && isDark
        val themedColors = remember(baseColors, pureBlack, pluginThemeColors) {
            val base = if (pureBlack) baseColors.copy(background = Color.Black, surface = Color.Black) else baseColors
            base.copy(
                primary = pluginThemeColors["primary"]?.let(::Color) ?: base.primary,
                onPrimary = pluginThemeColors["onPrimary"]?.let(::Color) ?: base.onPrimary,
                primaryVariant = pluginThemeColors["primaryVariant"]?.let(::Color) ?: base.primaryVariant,
                onPrimaryVariant = pluginThemeColors["onPrimaryVariant"]?.let(::Color) ?: base.onPrimaryVariant,
                primaryContainer = pluginThemeColors["primaryContainer"]?.let(::Color) ?: base.primaryContainer,
                onPrimaryContainer = pluginThemeColors["onPrimaryContainer"]?.let(::Color) ?: base.onPrimaryContainer,
                secondary = pluginThemeColors["secondary"]?.let(::Color) ?: base.secondary,
                onSecondary = pluginThemeColors["onSecondary"]?.let(::Color) ?: base.onSecondary,
                secondaryVariant = pluginThemeColors["secondaryVariant"]?.let(::Color) ?: base.secondaryVariant,
                onSecondaryVariant = pluginThemeColors["onSecondaryVariant"]?.let(::Color) ?: base.onSecondaryVariant,
                secondaryContainer = pluginThemeColors["secondaryContainer"]?.let(::Color) ?: base.secondaryContainer,
                onSecondaryContainer = pluginThemeColors["onSecondaryContainer"]?.let(::Color) ?: base.onSecondaryContainer,
                tertiaryContainer = pluginThemeColors["tertiaryContainer"]?.let(::Color) ?: base.tertiaryContainer,
                onTertiaryContainer = pluginThemeColors["onTertiaryContainer"]?.let(::Color) ?: base.onTertiaryContainer,
                background = pluginThemeColors["background"]?.let(::Color) ?: base.background,
                onBackground = pluginThemeColors["onBackground"]?.let(::Color) ?: base.onBackground,
                onBackgroundVariant = pluginThemeColors["onBackgroundVariant"]?.let(::Color) ?: base.onBackgroundVariant,
                surface = pluginThemeColors["surface"]?.let(::Color) ?: base.surface,
                onSurface = pluginThemeColors["onSurface"]?.let(::Color) ?: base.onSurface,
                surfaceVariant = pluginThemeColors["surfaceVariant"]?.let(::Color) ?: base.surfaceVariant,
                onSurfaceSecondary = pluginThemeColors["onSurfaceSecondary"]?.let(::Color) ?: base.onSurfaceSecondary,
                onSurfaceVariantSummary = pluginThemeColors["onSurfaceVariantSummary"]?.let(::Color) ?: base.onSurfaceVariantSummary,
                onSurfaceContainerVariant = pluginThemeColors["onSurfaceContainerVariant"]?.let(::Color) ?: base.onSurfaceContainerVariant,
                surfaceContainer = pluginThemeColors["surfaceContainer"]?.let(::Color) ?: base.surfaceContainer,
                onSurfaceContainer = pluginThemeColors["onSurfaceContainer"]?.let(::Color) ?: base.onSurfaceContainer,
                surfaceContainerHigh = pluginThemeColors["surfaceContainerHigh"]?.let(::Color) ?: base.surfaceContainerHigh,
                onSurfaceContainerHigh = pluginThemeColors["onSurfaceContainerHigh"]?.let(::Color) ?: base.onSurfaceContainerHigh,
                surfaceContainerHighest = pluginThemeColors["surfaceContainerHighest"]?.let(::Color) ?: base.surfaceContainerHighest,
                onSurfaceContainerHighest = pluginThemeColors["onSurfaceContainerHighest"]?.let(::Color) ?: base.onSurfaceContainerHighest,
                error = pluginThemeColors["error"]?.let(::Color) ?: base.error,
                onError = pluginThemeColors["onError"]?.let(::Color) ?: base.onError,
                errorContainer = pluginThemeColors["errorContainer"]?.let(::Color) ?: base.errorContainer,
                onErrorContainer = pluginThemeColors["onErrorContainer"]?.let(::Color) ?: base.onErrorContainer,
                outline = pluginThemeColors["outline"]?.let(::Color) ?: base.outline,
                dividerLine = pluginThemeColors["dividerLine"]?.let(::Color) ?: base.dividerLine,
                disabledPrimary = pluginThemeColors["disabledPrimary"]?.let(::Color) ?: base.disabledPrimary,
                disabledOnPrimary = pluginThemeColors["disabledOnPrimary"]?.let(::Color) ?: base.disabledOnPrimary,
            )
        }

        MiuixTheme(colors = themedColors) {
            CompositionLocalProvider(
                LocalContentColor provides themedColors.onBackground,
                LocalAppearanceSettings provides appearance,
                LocalDensity provides appDensity,
            ) {
                if (provideGlassHost) {
                    val surfaceColor = themedColors.surface
                    val delegateBackdrop = rememberGlassBackdrop(surfaceColor)
                    val sceneBackdrop = remember(delegateBackdrop, surfaceColor) {
                        delegateBackdrop?.let { DemandSceneBackdrop(it, fallbackColor = surfaceColor) }
                    }
                    val topLayer = remember { TopLayerState() }
                    var hasActiveMiuixPopup by remember { mutableStateOf(false) }
                    var hasActiveTopLayerOverlay by remember { mutableStateOf(false) }
                    val hasActiveOverlay = hasActiveMiuixPopup || hasActiveTopLayerOverlay
                    val captureActive = hasActiveOverlay || sceneBackdrop?.isActive == true
                    if (sceneBackdrop != null) {
                        SideEffect {
                            sceneBackdrop.setDelegateAttached(captureActive)
                        }
                        LaunchedEffect(sceneBackdrop.isActive, hasActiveOverlay) {
                            if (!sceneBackdrop.isActive || hasActiveOverlay) return@LaunchedEffect
                            while (sceneBackdrop.isActive && !hasActiveOverlay) {
                                delay(250L)
                                sceneBackdrop.refreshIdleState()
                            }
                        }
                    }
                    Scaffold(
                        modifier = Modifier.fillMaxSize(),
                        containerColor = Color.Transparent,
                        contentWindowInsets = WindowInsets(0),
                        popupHost = {
                            Box(
                                modifier = Modifier.onSizeChanged { size ->
                                    hasActiveMiuixPopup = size.width > 0 && size.height > 0
                                },
                            ) {
                                MiuixPopupHost()
                            }
                        },
                    ) {
                        CompositionLocalProvider(
                            LocalGlassSceneBackdrop provides sceneBackdrop,
                            LocalTopLayer provides topLayer,
                        ) {
                            Box(modifier = Modifier.fillMaxSize()) {
                                pluginThemeImage?.let { image ->
                                    Image(
                                        bitmap = image,
                                        contentDescription = null,
                                        contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize(),
                                        alpha = pluginThemeBackgroundAlpha,
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .captureGlassBackdrop(
                                            if (captureActive) delegateBackdrop else null,
                                        ),
                                ) {
                                    content()
                                }
                                TopLayerHost(
                                    state = topLayer,
                                    onActiveOverlayChanged = { hasActiveTopLayerOverlay = it },
                                )
                            }
                        }
                    }
                } else {
                    content()
                }
            }
        }
    }
}

private fun AppearancePaletteStyle.toMiuixPaletteStyle(): ThemePaletteStyle = when (this) {
    AppearancePaletteStyle.TONAL_SPOT -> ThemePaletteStyle.TonalSpot
    AppearancePaletteStyle.NEUTRAL -> ThemePaletteStyle.Neutral
    AppearancePaletteStyle.VIBRANT -> ThemePaletteStyle.Vibrant
    AppearancePaletteStyle.EXPRESSIVE -> ThemePaletteStyle.Expressive
    AppearancePaletteStyle.RAINBOW -> ThemePaletteStyle.Rainbow
    AppearancePaletteStyle.FRUIT_SALAD -> ThemePaletteStyle.FruitSalad
    AppearancePaletteStyle.MONOCHROME -> ThemePaletteStyle.Monochrome
    AppearancePaletteStyle.FIDELITY -> ThemePaletteStyle.Fidelity
    AppearancePaletteStyle.CONTENT -> ThemePaletteStyle.Content
    AppearancePaletteStyle.CMF -> ThemePaletteStyle.Cmf
}

private fun AppearanceAccentColor.seedColor(): Color = when (this) {
    AppearanceAccentColor.SYSTEM, AppearanceAccentColor.BLUE -> Color(0xFF4285F4)
    AppearanceAccentColor.PURPLE -> Color(0xFF7C4DFF)
    AppearanceAccentColor.PINK -> Color(0xFFE91E63)
    AppearanceAccentColor.RED -> Color(0xFFEA4335)
    AppearanceAccentColor.ORANGE -> Color(0xFFFF5722)
    AppearanceAccentColor.YELLOW -> Color(0xFFFBBC04)
    AppearanceAccentColor.GREEN -> Color(0xFF34A853)
    AppearanceAccentColor.TEAL -> Color(0xFF00BCD4)
}
