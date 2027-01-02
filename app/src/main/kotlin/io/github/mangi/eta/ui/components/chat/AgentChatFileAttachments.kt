package io.github.mangi.eta.ui.components.chat

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.captionBar
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Close
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.core.graphics.drawable.toBitmap
import androidx.core.content.FileProvider
import io.github.mangi.eta.R
import io.github.mangi.eta.kernel.EtaSidecarManager
import io.github.mangi.eta.agent.model.AgentControlCatalog
import io.github.mangi.eta.agent.model.AgentFileReference
import io.github.mangi.eta.agent.model.AgentFileReferenceKind
import io.github.mangi.eta.agent.model.AgentPromptReference
import io.github.mangi.eta.agent.model.AgentPresetCatalog
import io.github.mangi.eta.agent.model.AgentPresetProfile
import io.github.mangi.eta.agent.skill.SkillRuntime
import io.github.mangi.eta.plugin.ComposerMenuContribution
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.ui.model.PendingFileReferenceUi
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassBottomSheet
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassPopupDefaults
import top.yukonga.miuix.kmp.glass.GlassPopupItem
import top.yukonga.miuix.kmp.glass.GlassPopupSizing
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRow
import top.yukonga.miuix.kmp.glass.GlassTextField
import top.yukonga.miuix.kmp.glass.GlassTransformPopup
import top.yukonga.miuix.kmp.glass.glassPopupAnchor
import top.yukonga.miuix.kmp.glass.glassPopupAnchorContent
import top.yukonga.miuix.kmp.glass.glassPress
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Add
import top.yukonga.miuix.kmp.icon.symbol.Close
import top.yukonga.miuix.kmp.icon.symbol.Edit
import top.yukonga.miuix.kmp.icon.symbol.File
import top.yukonga.miuix.kmp.icon.symbol.Folder
import top.yukonga.miuix.kmp.icon.symbol.Image
import top.yukonga.miuix.kmp.icon.symbol.Camera
import top.yukonga.miuix.kmp.icon.symbol.Link
import top.yukonga.miuix.kmp.icon.symbol.Widget
import top.yukonga.miuix.kmp.symbol.rememberSymbolPainter
import top.yukonga.miuix.kmp.squircle.squircleBorder
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.app.LocalTopLayer
import io.github.mangi.eta.ui.components.TopLayer
import io.github.mangi.eta.ui.components.EtaSwitch
import io.github.mangi.eta.ui.components.color
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.components.glassOverlayFieldBackgroundColor
import io.github.mangi.eta.ui.components.label
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import java.io.File
import java.util.UUID

private const val CAMERA_CAPTURE_DIR = "camera_captures"
private const val CAMERA_CAPTURE_PREFIX = "capture-"
private const val CAMERA_CAPTURE_STALE_MS = 60L * 60L * 1000L

private fun prepareCameraCaptureFile(context: Context): File? {
    val dir = File(context.cacheDir, CAMERA_CAPTURE_DIR)
    if (!dir.isDirectory && !dir.mkdirs()) return null
    val cutoff = System.currentTimeMillis() - CAMERA_CAPTURE_STALE_MS
    dir.listFiles()?.forEach { candidate ->
        if (candidate.isFile && candidate.name.startsWith(CAMERA_CAPTURE_PREFIX) && candidate.lastModified() < cutoff) {
            candidate.delete()
        }
    }
    val file = File(dir, "$CAMERA_CAPTURE_PREFIX${UUID.randomUUID()}.jpg")
    return if (runCatching { file.createNewFile() }.getOrDefault(false)) file else null
}

private fun cameraCaptureUri(context: Context, file: File) =
    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

internal val ChatInputPopupMargin = 8.dp
internal val ChatInputActionSize = 40.dp
internal val ChatInputActionIconSize = 24.dp

internal data class InputBarPopupLayout(
    val gap: Dp,
    val maxHeight: Dp,
)

/**
 * 输入区弹层采用「原地展开」：面板底边贴着输入容器底边，向上展开时覆盖输入框本身，
 * 而不是刻意悬在输入框上方。`GlassTransformPopup` 的 `gap` 会平移锚点矩形，
 * 因此令 `gap = 目标底边 - 锚点顶边`，展开后的面板底边就落在输入容器底边。
 * 弹层最大高度按目标底边到状态栏的安全空间计算，避免开键盘时被裁切。
 */
internal fun calculateInputBarPopupLayout(
    inputContainerTopPx: Float,
    inputContainerBottomPx: Float,
    anchorTopPx: Float,
    anchorBottomPx: Float,
    measuredHeightPx: Float,
    statusBarTopPx: Float,
    windowBottomPx: Float,
    safeMarginPx: Float,
    marginPx: Float,
    density: Float,
    defaultMaxHeightDp: Dp = GlassPopupDefaults.MaxHeight,
): InputBarPopupLayout {
    if (inputContainerTopPx <= 0f || anchorTopPx <= 0f) {
        val maxHeightDp = if (inputContainerTopPx > statusBarTopPx) {
            ((inputContainerTopPx - statusBarTopPx - marginPx - safeMarginPx) / density).dp
        } else {
            defaultMaxHeightDp
        }.coerceIn(96.dp, defaultMaxHeightDp)
        return InputBarPopupLayout(gap = 0.dp, maxHeight = maxHeightDp)
    }
    val windowSafeBottomPx = windowBottomPx - marginPx
    val targetBottomPx = if (inputContainerBottomPx > inputContainerTopPx) {
        inputContainerBottomPx.coerceAtMost(windowSafeBottomPx)
    } else {
        windowSafeBottomPx
    }
    val maxHeightDp = ((targetBottomPx - statusBarTopPx - safeMarginPx) / density)
        .dp
        .coerceIn(96.dp, defaultMaxHeightDp)
    val gapPx = targetBottomPx - anchorTopPx
    return InputBarPopupLayout(gap = (gapPx / density).dp, maxHeight = maxHeightDp)
}

@Composable
internal fun rememberInputBarPopupLayout(
    inputContainerTopPx: Float,
    inputContainerBottomPx: Float,
    anchorTopPx: Float,
    anchorBottomPx: Float,
    measuredHeightPx: Float,
): InputBarPopupLayout {
    val density = LocalDensity.current
    val statusBarTopPx = WindowInsets.statusBars.getTop(density).toFloat()
    val navBarBottomPx = WindowInsets.navigationBars.getBottom(density).toFloat()
    val captionBarBottomPx = WindowInsets.captionBar.getBottom(density).toFloat()
    val windowBottomPx = LocalWindowInfo.current.containerSize.height - navBarBottomPx - captionBarBottomPx
    return with(density) {
        calculateInputBarPopupLayout(
            inputContainerTopPx = inputContainerTopPx,
            inputContainerBottomPx = inputContainerBottomPx,
            anchorTopPx = anchorTopPx,
            anchorBottomPx = anchorBottomPx,
            measuredHeightPx = measuredHeightPx,
            statusBarTopPx = statusBarTopPx,
            windowBottomPx = windowBottomPx,
            safeMarginPx = GlassPopupDefaults.SafeMargin.toPx(),
            marginPx = ChatInputPopupMargin.toPx(),
            density = this.density,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun AgentAttachmentPickerButton(
    glassBackdrop: Backdrop?,
    inputContainerTopPx: Float,
    inputContainerBottomPx: Float,
    onAttachImage: (String) -> Unit,
    onAttachFiles: (List<String>) -> Unit,
    onAttachFolder: (String) -> Unit,
    onAttachFilePath: (String) -> Unit,
    onTriggerReference: (() -> Unit)? = null,
    onTriggerCommand: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    var showPopup by remember { mutableStateOf(false) }
    var showAppSheet by remember { mutableStateOf(false) }
    var extractingApp by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var menuPage by remember { mutableStateOf(PlusMenuPage.Main) }
    var buttonTopPx by remember { mutableFloatStateOf(0f) }
    var buttonBottomPx by remember { mutableFloatStateOf(0f) }
    var measuredPopupHeightPx by remember { mutableFloatStateOf(0f) }
    val popupAnchor = rememberGlassPopupAnchor()
    var pendingCameraPhotoPath by rememberSaveable { mutableStateOf<String?>(null) }
    val cameraUnavailableMessage = stringResource(R.string.attachment_camera_unavailable)
    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture(),
    ) { success ->
        val path = pendingCameraPhotoPath
        pendingCameraPhotoPath = null
        if (path != null) {
            val file = File(path)
            if (success && file.isFile && file.length() > 0L) {
                runCatching { cameraCaptureUri(context, file) }
                    .onSuccess { uri -> onAttachImage(uri.toString()) }
                    .onFailure { file.delete() }
            } else {
                file.delete()
            }
        }
    }
    val photoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(),
    ) { uris ->
        uris.forEach { uri ->
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            onAttachImage(uri.toString())
        }
    }
    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) onAttachFiles(uris.map { it.toString() })
    }
    val folderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) onAttachFolder(uri.toString())
    }

    val options = listOf(
        stringResource(R.string.attachment_camera),
        stringResource(R.string.attachment_image),
        stringResource(R.string.attachment_file),
        stringResource(R.string.attachment_folder),
        stringResource(R.string.attachment_enter_path),
    )
    val onSelectOption: (Int) -> Unit = { index ->
        when (index) {
            0 -> {
                val photoFile = prepareCameraCaptureFile(context)
                val photoUri = photoFile?.let { file ->
                    runCatching { cameraCaptureUri(context, file) }.getOrNull()
                }
                if (photoFile == null || photoUri == null) {
                    photoFile?.delete()
                    Toast.makeText(context, cameraUnavailableMessage, Toast.LENGTH_SHORT).show()
                } else {
                    pendingCameraPhotoPath = photoFile.absolutePath
                    runCatching { cameraLauncher.launch(photoUri) }.onFailure {
                        pendingCameraPhotoPath = null
                        photoFile.delete()
                        Toast.makeText(context, cameraUnavailableMessage, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            1 -> photoPicker.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
            )
            2 -> filePicker.launch(arrayOf("*/*"))
            3 -> folderPicker.launch(null)
            4 -> {
                pathInputState.clearText()
                showPathDialog = true
            }
        }
    }
    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            launchCameraCapture()
        } else {
            Toast.makeText(context, context.getString(R.string.attachment_camera_permission_denied), Toast.LENGTH_SHORT).show()
        }
    }

    val surfaceRevision by (EtaKernel.pluginHost()?.surfaceRevision ?: flowOf(0L))
        .collectAsStateWithLifecycle(initialValue = 0L)
    val pluginMenuItems = remember(surfaceRevision) {
        EtaKernel.composerMenuContributions()
            .map { (_, item) -> item }
            .sortedWith(compareBy<ComposerMenuContribution> { it.order }.thenBy { it.id })
    }
    val sidecarPresetRevision by EtaSidecarManager.presetRevision.collectAsStateWithLifecycle(initialValue = 0L)
    val agentPresets = remember(surfaceRevision, sidecarPresetRevision) { AgentPresetCatalog.all() }
    val controlProfiles = remember(surfaceRevision) { AgentControlCatalog.all() }
    val controls = controlProfiles.map { c ->
        AgentControlUi(c.id, c.title, c.description, c.id in enabledAgentControlIds)
    }
    val pluginInputItems = pluginMenuItems.filter { it.section == ComposerMenuContribution.Section.INPUT }
    val pluginContextItems = pluginMenuItems.filter { it.section == ComposerMenuContribution.Section.CONTEXT }
    val pluginExtensionItems = pluginMenuItems.filter { it.section == ComposerMenuContribution.Section.EXTENSIONS }

    fun runPluginMenuItem(item: ComposerMenuContribution) {
        closePopup()
        val outcome = runCatching { EtaKernel.runFeature(item.featureId) }.getOrNull()
        val message = outcome?.message?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.attachment_plugin_action_unavailable)
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    val popupLayout = rememberInputBarPopupLayout(
        inputContainerTopPx = inputContainerTopPx,
        inputContainerBottomPx = inputContainerBottomPx,
        anchorTopPx = buttonTopPx,
        anchorBottomPx = buttonBottomPx,
        measuredHeightPx = measuredPopupHeightPx,
    )
    val buttonInteractionSource = remember { MutableInteractionSource() }
    Box(modifier = modifier) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .glassPopupAnchor(
                    anchor = popupAnchor,
                    cornerRadius = 17.dp,
                )
                .onGloballyPositioned {
                    val bounds = it.boundsInWindow()
                    buttonTopPx = bounds.top
                    buttonBottomPx = bounds.bottom
                }
                .clip(CircleShape)
                .glassPress(buttonInteractionSource)
                .combinedClickable(
                    interactionSource = buttonInteractionSource,
                    indication = null,
                    role = Role.Button,
                    onClick = { showPopup = true },
                    onLongClick = if (onTriggerCommand != null) {
                        {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onTriggerCommand()
                        }
                    } else {
                        null
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = MiuixIcons.Glass.Add,
                contentDescription = stringResource(R.string.ui_add_attachment_dba9e8),
                modifier = Modifier
                    .size(23.dp)
                    .glassPopupAnchorContent(popupAnchor),
                tint = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.72f),
            )
        }
        val overlayBackdrop = currentGlassOverlayBackdrop() ?: glassBackdrop
        val optionIcons = listOf(
            rememberSymbolVector(MiuixIcons.Symbol.Camera),
            rememberSymbolVector(MiuixIcons.Symbol.Image),
            rememberSymbolVector(MiuixIcons.Symbol.File),
            rememberSymbolVector(MiuixIcons.Symbol.Folder),
            rememberSymbolVector(MiuixIcons.Symbol.Edit),
        )
        val referenceIcon = rememberSymbolVector(MiuixIcons.Symbol.Link)
        val commandIcon = rememberSymbolVector(MiuixIcons.Symbol.Widget)
        TopLayer {
            GlassTransformPopup(
                show = showPopup,
                onDismissRequest = { closePopup() },
                anchor = popupAnchor,
                backdrop = overlayBackdrop,
                gap = popupLayout.gap,
                sizing = GlassPopupSizing(
                    minWidth = 276.dp,
                    maxWidth = 304.dp,
                    maxHeight = popupLayout.maxHeight,
                ),
                onMeasured = { measuredPopupHeightPx = it.height },
                anchorContent = {
                    Icon(
                        imageVector = MiuixIcons.Glass.Add,
                        contentDescription = null,
                        modifier = Modifier.size(23.dp),
                        tint = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.72f),
                    )
                },
            ) {
                PlusMenuContent(
                    page = menuPage,
                    agentPreset = agentPreset,
                    agentPresets = agentPresets,
                    controls = controls,
                    enabledControlIds = enabledAgentControlIds,
                    selectedReferenceIds = selectedComposerReferenceIds,
                    pluginInputItems = pluginInputItems,
                    pluginContextItems = pluginContextItems,
                    pluginExtensionItems = pluginExtensionItems,
                    onBack = backToMain,
                    onOpenAgentModes = { menuPage = PlusMenuPage.AgentModes },
                    onOpenSkillsPlugins = { menuPage = PlusMenuPage.SkillsPlugins },
                    onOpenAppExtract = {
                        closePopup()
                        showAppSheet = true
                    },
                    onSelectAgentPreset = { id -> onSelectAgentPreset(id) },
                    onToggleControl = { id, enabled -> onToggleAgentControl(id, enabled) },
                    onToggleComposerReference = onToggleComposerReference,
                    onPickImages = {
                        closePopup()
                        photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    },
                    onPickFiles = {
                        closePopup()
                        filePicker.launch(arrayOf("*/*"))
                    },
                    onPickFolder = {
                        closePopup()
                        folderPicker.launch(null)
                    },
                    onOpenCamera = {
                        closePopup()
                        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                            PackageManager.PERMISSION_GRANTED
                        if (granted) launchCameraCapture() else cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                    },
                    onInviteRole = onInviteRole?.let {
                        {
                            closePopup()
                            it()
                        }
                    },
                    onRunPluginItem = ::runPluginMenuItem,
                )
            }
        }
        GlassBottomSheet(
            show = showAppSheet,
            backdrop = overlayBackdrop,
            progressiveBlur = false,
            title = stringResource(R.string.attachment_app_extract_sheet_title),
            onDismissRequest = { if (!extractingApp) showAppSheet = false },
            insideMargin = DpSize(0.dp, 0.dp),
        ) { _ ->
            AppExtractSheetContent(
                extracting = extractingApp,
                backdrop = overlayBackdrop,
                onDismissRequest = { if (!extractingApp) showAppSheet = false },
                onConfirmApp = { item ->
                    if (!extractingApp) {
                        extractingApp = true
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                runCatching { extractInstalledApk(context, item) }
                            }
                            extractingApp = false
                            result.onSuccess { path ->
                                showAppSheet = false
                                onAttachFilePath(path)
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.attachment_app_extract_success, item.label),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }.onFailure { failure ->
                                Toast.makeText(
                                    context,
                                    context.getString(
                                        R.string.attachment_app_extract_failed,
                                        failure.message.orEmpty().take(80),
                                    ),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }
                    }
                },
            )
        }
    }
}

private fun createCameraCaptureUri(context: Context): Uri? = runCatching {
    val dir = File(context.cacheDir, "shared_images").apply { mkdirs() }
    val file = File(dir, "camera_${System.currentTimeMillis()}.jpg")
    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
}.getOrNull()

@Composable
private fun PlusMenuContent(
    page: PlusMenuPage,
    agentPreset: AgentPresetProfile,
    agentPresets: List<AgentPresetProfile>,
    controls: List<AgentControlUi>,
    enabledControlIds: Set<String>,
    selectedReferenceIds: Set<String>,
    pluginInputItems: List<ComposerMenuContribution>,
    pluginContextItems: List<ComposerMenuContribution>,
    pluginExtensionItems: List<ComposerMenuContribution>,
    onBack: () -> Unit,
    onOpenAgentModes: () -> Unit,
    onOpenSkillsPlugins: () -> Unit,
    onOpenAppExtract: () -> Unit,
    onSelectAgentPreset: (String) -> Unit,
    onToggleControl: (String, Boolean) -> Unit,
    onToggleComposerReference: (String, String, String) -> Unit,
    onPickImages: () -> Unit,
    onPickFiles: () -> Unit,
    onPickFolder: () -> Unit,
    onOpenCamera: () -> Unit,
    onInviteRole: (() -> Unit)?,
    onRunPluginItem: (ComposerMenuContribution) -> Unit,
    modifier: Modifier = Modifier,
) {
    AnimatedContent(
        targetState = page,
        transitionSpec = {
            (fadeIn(tween(150)) + scaleIn(initialScale = 0.98f, animationSpec = tween(170))) togetherWith
                (fadeOut(tween(90)) + scaleOut(targetScale = 0.99f, animationSpec = tween(90)))
        },
        label = "plusMenuPage",
        modifier = modifier,
    ) { currentPage ->
        when (currentPage) {
            PlusMenuPage.Main -> PlusMenuMainPage(
                agentPreset = agentPreset,
                pluginInputItems = pluginInputItems,
                pluginContextItems = pluginContextItems,
                pluginExtensionItems = pluginExtensionItems,
                onOpenAgentModes = onOpenAgentModes,
                onOpenSkillsPlugins = onOpenSkillsPlugins,
                onOpenAppExtract = onOpenAppExtract,
                onPickImages = onPickImages,
                onPickFiles = onPickFiles,
                onPickFolder = onPickFolder,
                onOpenCamera = onOpenCamera,
                onInviteRole = onInviteRole,
                onRunPluginItem = onRunPluginItem,
            )
            PlusMenuPage.AgentModes -> AgentModesPage(
                selectedPresetId = agentPreset.id,
                presets = agentPresets,
                controls = controls,
                onSelectPreset = onSelectAgentPreset,
                onToggleControl = onToggleControl,
                onBack = onBack,
            )
            PlusMenuPage.SkillsPlugins -> SkillsPluginsPage(
                selectedReferenceIds = selectedReferenceIds,
                onToggleReference = onToggleComposerReference,
                onBack = onBack,
            )
        }
    }
}

@Composable
private fun PlusMenuMainPage(
    agentPreset: AgentPresetProfile,
    pluginInputItems: List<ComposerMenuContribution>,
    pluginContextItems: List<ComposerMenuContribution>,
    pluginExtensionItems: List<ComposerMenuContribution>,
    onOpenAgentModes: () -> Unit,
    onOpenSkillsPlugins: () -> Unit,
    onOpenAppExtract: () -> Unit,
    onPickImages: () -> Unit,
    onPickFiles: () -> Unit,
    onPickFolder: () -> Unit,
    onOpenCamera: () -> Unit,
    onInviteRole: (() -> Unit)?,
    onRunPluginItem: (ComposerMenuContribution) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(max = 360.dp)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 5.dp, vertical = 3.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        PlusMenuSectionLabel(stringResource(R.string.attachment_section_input))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            PlusMenuTile(
                icon = Icons.Rounded.PhotoLibrary,
                label = stringResource(R.string.attachment_image),
                onClick = onPickImages,
                modifier = Modifier.weight(1f),
            )
            PlusMenuTile(
                icon = Icons.Rounded.Description,
                label = stringResource(R.string.attachment_file),
                onClick = onPickFiles,
                modifier = Modifier.weight(1f),
            )
            PlusMenuTile(
                icon = Icons.Rounded.FolderOpen,
                label = stringResource(R.string.attachment_folder),
                onClick = onPickFolder,
                modifier = Modifier.weight(1f),
            )
            PlusMenuTile(
                icon = Icons.Rounded.PhotoCamera,
                label = stringResource(R.string.attachment_camera),
                onClick = onOpenCamera,
                modifier = Modifier.weight(1f),
            )
        }
        PlusMenuRow(
            icon = Icons.Rounded.Apps,
            title = stringResource(R.string.attachment_app_extract),
            summary = stringResource(R.string.attachment_app_extract_summary),
            onClick = onOpenAppExtract,
        )
        pluginInputItems.forEach { item ->
            PlusMenuRow(
                icon = composerMenuIcon(item.icon),
                title = item.title,
                summary = item.summary.takeIf { it.isNotBlank() },
                onClick = { onRunPluginItem(item) },
            )
        }
        PlusMenuDivider()
        PlusMenuSectionLabel(stringResource(R.string.attachment_section_context))
        PlusMenuRow(
            icon = Icons.Rounded.Extension,
            title = stringResource(R.string.attachment_skills_plugins),
            summary = stringResource(R.string.attachment_skills_plugins_summary),
            onClick = onOpenSkillsPlugins,
        )
        PlusMenuRow(
            icon = Icons.Rounded.AutoAwesome,
            title = stringResource(R.string.attachment_agent_mode),
            summary = agentPreset.name,
            onClick = onOpenAgentModes,
        )
        pluginContextItems.forEach { item ->
            PlusMenuRow(
                icon = composerMenuIcon(item.icon),
                title = item.title,
                summary = item.summary.takeIf { it.isNotBlank() },
                onClick = { onRunPluginItem(item) },
            )
        }
        if (pluginExtensionItems.isNotEmpty() || onInviteRole != null) {
            PlusMenuDivider()
            PlusMenuSectionLabel(stringResource(R.string.attachment_section_extensions))
            pluginExtensionItems.forEach { item ->
                PlusMenuRow(
                    icon = composerMenuIcon(item.icon),
                    title = item.title,
                    summary = item.summary.takeIf { it.isNotBlank() },
                    onClick = { onRunPluginItem(item) },
                )
            }
            onInviteRole?.let { invite ->
                PlusMenuRow(
                    icon = Icons.Rounded.Add,
                    title = stringResource(R.string.role_add_menu_invite),
                    summary = stringResource(R.string.attachment_agent_invite_summary),
                    onClick = invite,
                )
            }
        }
    }
}

@Composable
private fun PlusMenuSectionLabel(text: String) {
    Text(
        text = text,
        style = MiuixTheme.textStyles.footnote1.copy(fontSize = 11.sp, lineHeight = 14.sp),
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        modifier = Modifier.padding(start = 5.dp, top = 2.dp, bottom = 1.dp),
    )
}

@Composable
private fun PlusMenuDivider() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp, horizontal = 4.dp)
            .height(0.5.dp)
            .background(MiuixTheme.colorScheme.outline.copy(alpha = 0.16f)),
    )
}

@Composable
private fun PlusMenuBackHeader(title: String, onBack: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(bottom = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(1.dp),
    ) {
        IconButton(onClick = onBack, minWidth = 28.dp, minHeight = 28.dp) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                contentDescription = stringResource(R.string.attachment_back),
                modifier = Modifier.size(18.dp),
                tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
        Text(
            text = title,
            style = MiuixTheme.textStyles.body1,
            fontWeight = FontWeight.SemiBold,
            color = MiuixTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun PlusMenuTile(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val fill by animateColorAsState(
        targetValue = if (pressed) colors.primary.copy(alpha = 0.16f) else colors.onSurface.copy(alpha = 0.055f),
        animationSpec = tween(120),
        label = "plusMenuTileFill",
    )
    Column(
        modifier = modifier
            .squircleSurface(color = fill, cornerRadius = 12.dp)
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(vertical = 7.dp, horizontal = 3.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(19.dp),
            tint = if (pressed) colors.primary else colors.onSurface.copy(alpha = 0.84f),
        )
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 10.5.sp, lineHeight = 13.sp),
            color = if (pressed) colors.primary else colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PlusMenuRow(
    icon: ImageVector,
    title: String,
    summary: String? = null,
    selected: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val fill by animateColorAsState(
        targetValue = when {
            pressed -> colors.primary.copy(alpha = 0.14f)
            selected -> colors.primary.copy(alpha = 0.09f)
            else -> Color.Transparent
        },
        animationSpec = tween(120),
        label = "plusMenuRowFill",
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .squircleSurface(color = fill, cornerRadius = 11.dp)
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 7.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(25.dp)
                .squircleSurface(color = colors.primary.copy(alpha = 0.12f), cornerRadius = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
                tint = colors.primary,
            )
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(0.5.dp)) {
            Text(
                text = title,
                style = MiuixTheme.textStyles.body1.copy(fontSize = 14.sp, lineHeight = 18.sp),
                color = if (selected) colors.primary else colors.onSurface,
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!summary.isNullOrBlank()) {
                Text(
                    text = summary,
                    style = MiuixTheme.textStyles.footnote1.copy(fontSize = 10.5.sp, lineHeight = 13.sp),
                    color = colors.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Icon(
            imageVector = if (selected) Icons.Rounded.Check else Icons.Rounded.ChevronRight,
            contentDescription = null,
            modifier = Modifier.size(15.dp),
            tint = if (selected) colors.primary else colors.onSurfaceVariantSummary,
        )
    }
}

@Composable
private fun AgentModesPage(
    selectedPresetId: String,
    presets: List<AgentPresetProfile>,
    controls: List<AgentControlUi>,
    onSelectPreset: (String) -> Unit,
    onToggleControl: (String, Boolean) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    Column(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(max = 400.dp)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 4.dp, vertical = 3.dp),
        verticalArrangement = Arrangement.spacedBy(1.dp),
    ) {
        PlusMenuBackHeader(stringResource(R.string.attachment_agent_mode), onBack)
        PlusMenuSectionLabel("Agent 预设")
        presets.forEach { preset ->
            val selected = preset.id == selectedPresetId
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .squircleSurface(
                        color = if (selected) colors.primary.copy(alpha = 0.10f) else Color.Transparent,
                        cornerRadius = 11.dp,
                    )
                    .clickable(role = Role.Button) { onSelectPreset(preset.id) }
                    .padding(horizontal = 9.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = preset.name,
                        style = MiuixTheme.textStyles.body1.copy(fontSize = 14.sp, lineHeight = 18.sp),
                        color = if (selected) colors.primary else colors.onSurface,
                        fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                        modifier = Modifier.weight(1f),
                    )
                    if (selected) {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = null,
                            tint = colors.primary,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                Text(
                    text = preset.description,
                    style = MiuixTheme.textStyles.footnote1.copy(fontSize = 11.sp, lineHeight = 14.sp),
                    color = colors.onSurfaceVariantSummary,
                )
            }
        }
        if (controls.isNotEmpty()) {
            PlusMenuDivider()
            PlusMenuSectionLabel(stringResource(R.string.attachment_section_modes))
            controls.forEach { control ->
                AgentControlToggleRow(
                    title = control.title,
                    description = control.description,
                    checked = control.checked,
                    onCheckedChange = { onToggleControl(control.id, it) },
                )
            }
        }
    }
}

@Composable
private fun AgentControlToggleRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
    selected: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    val colors = MiuixTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .squircleSurface(
                color = if (selected) colors.primary.copy(alpha = 0.08f) else Color.Transparent,
                cornerRadius = 11.dp,
            )
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = 7.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = title,
                    style = MiuixTheme.textStyles.body1.copy(fontSize = 14.sp, lineHeight = 18.sp),
                    color = if (!enabled) colors.onSurfaceVariantSummary else if (selected) colors.primary else colors.onSurface,
                    fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (selected) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = null,
                        tint = colors.primary,
                        modifier = Modifier.size(13.dp),
                    )
                }
            }
            Text(
                text = description,
                style = MiuixTheme.textStyles.footnote1.copy(fontSize = 10.5.sp, lineHeight = 13.sp),
                color = colors.onSurfaceVariantSummary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        EtaSwitch(checked = checked, onCheckedChange = if (enabled) onCheckedChange else null, enabled = enabled)
    }
}

@Composable
private fun SkillsPluginsPage(
    selectedReferenceIds: Set<String>,
    onToggleReference: (String, String, String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val host = remember { EtaKernel.pluginHost() }
    val surfaceRevision by (host?.surfaceRevision ?: flowOf(0L)).collectAsStateWithLifecycle(initialValue = 0L)
    var tab by remember { mutableIntStateOf(0) }
    var skills by remember { mutableStateOf<List<SkillPanelItem>>(emptyList()) }
    var plugins by remember { mutableStateOf<List<PluginHost.PluginSummary>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var refreshToken by remember { mutableIntStateOf(0) }

    LaunchedEffect(surfaceRevision, refreshToken) {
        loading = true
        val loaded = withContext(Dispatchers.IO) {
            val localEntries = runCatching {
                SkillRuntime.createIndexService(context).listSkillsForManagement(forceRefresh = true)
            }.getOrElse { emptyList() }
                .filter { it.installed && !it.source.startsWith("plugin:") }
                .map { entry ->
                    SkillPanelItem(entry.id, entry.name, entry.description.ifBlank { entry.id }, entry.source, entry.enabled, false)
                }
            val pluginEntries = runCatching { EtaKernel.skillEntries(host) }.getOrElse { emptyList() }
                .filter { it.installed && it.enabled && it.source.startsWith("plugin:") }
                .filterNot { entry -> localEntries.any { it.id == entry.id } }
                .map { entry ->
                    SkillPanelItem(entry.id, entry.name, entry.description.ifBlank { entry.id }, entry.source, true, true)
                }
            // 插件页只展示外部 / 用户插件，内置插件（如 core.agent_controls）不在此界面出现。
            val summaries = runCatching { host?.pluginSummaries().orEmpty() }.getOrElse { emptyList() }
                .filter { it.external }
            (localEntries + pluginEntries).sortedWith(compareBy<SkillPanelItem> { it.pluginProvided }.thenBy { it.name.lowercase() }) to summaries
        }
        skills = loaded.first
        plugins = loaded.second
        loading = false
    }

    val enabledPluginCount = plugins.count { it.enabled }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(max = 400.dp)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 4.dp, vertical = 3.dp),
        verticalArrangement = Arrangement.spacedBy(1.dp),
    ) {
        PlusMenuBackHeader(stringResource(R.string.attachment_skills_plugins), onBack)
        GlassSegmentedTabRow(
            tabs = listOf(
                stringResource(R.string.attachment_tab_skills, skills.size),
                stringResource(R.string.attachment_tab_plugins, enabledPluginCount, plugins.size),
            ),
            selectedIndex = tab,
            onSelect = { tab = it },
            backdrop = currentGlassOverlayBackdrop() ?: rememberLayerBackdrop(),
            surfaceAlpha = 0f,
            modifier = Modifier.fillMaxWidth().padding(bottom = 3.dp),
        )
        if (tab == 0) {
            if (!loading && skills.isEmpty()) {
                Text(
                    text = stringResource(R.string.attachment_skills_empty),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 12.dp),
                )
            }
            skills.forEach { item ->
                SkillToggleRow(
                    item = item,
                    selected = item.id in selectedReferenceIds,
                    onSelect = { onToggleReference("skill", item.id, item.name) },
                    onToggle = { enabled ->
                        skills = skills.map { if (it.id == item.id) it.copy(enabled = enabled) else it }
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) {
                                runCatching { SkillRuntime.createIndexService(context).setSkillEnabled(item.id, enabled) }.isSuccess
                            }
                            if (!ok) {
                                skills = skills.map { if (it.id == item.id) it.copy(enabled = !enabled) else it }
                                Toast.makeText(context, context.getString(R.string.attachment_skill_toggle_failed), Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                )
            }
        } else {
            if (!loading && plugins.isEmpty()) {
                Text(
                    text = stringResource(R.string.attachment_plugins_empty),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 12.dp),
                )
            }
            plugins.forEach { plugin ->
                AgentControlToggleRow(
                    title = plugin.name + if (plugin.essential) " · " + stringResource(R.string.attachment_plugin_essential) else "",
                    description = plugin.id + if (plugin.version.isNotBlank()) " · v${plugin.version}" else "",
                    checked = plugin.enabled,
                    enabled = host != null,
                    selected = plugin.id in selectedReferenceIds,
                    onClick = { onToggleReference("plugin", plugin.id, plugin.name) },
                    onCheckedChange = { enabled ->
                        val activeHost = host ?: return@AgentControlToggleRow
                        plugins = plugins.map { if (it.id == plugin.id) it.copy(enabled = enabled) else it }
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                runCatching {
                                    if (enabled) activeHost.enable(plugin.id, manual = true)
                                    else activeHost.disable(plugin.id)
                                }
                            }
                            if (result.isFailure) {
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.attachment_plugin_toggle_failed, result.exceptionOrNull()?.message.orEmpty().take(80)),
                                    Toast.LENGTH_SHORT,
                                ).show()
                                refreshToken += 1
                            } else {
                                plugins = runCatching {
                                    withContext(Dispatchers.IO) { activeHost.pluginSummaries() }
                                }.getOrElse { plugins }.filter { it.external }
                            }
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun SkillToggleRow(
    item: SkillPanelItem,
    selected: Boolean,
    onSelect: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .squircleSurface(
                color = if (selected) colors.primary.copy(alpha = 0.08f) else Color.Transparent,
                cornerRadius = 11.dp,
            )
            .clickable(role = Role.Button, onClick = onSelect)
            .padding(horizontal = 7.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = item.name,
                    style = MiuixTheme.textStyles.body1.copy(fontSize = 14.sp, lineHeight = 18.sp),
                    color = if (selected) colors.primary else colors.onSurface,
                    fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (selected) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = null,
                        tint = colors.primary,
                        modifier = Modifier.size(13.dp),
                    )
                }
            }
            Text(
                text = item.description,
                style = MiuixTheme.textStyles.footnote1.copy(fontSize = 10.5.sp, lineHeight = 13.sp),
                color = colors.onSurfaceVariantSummary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (item.pluginProvided) {
            Text(
                text = stringResource(R.string.attachment_skill_plugin_provided),
                style = MiuixTheme.textStyles.footnote2,
                color = colors.onSurfaceVariantSummary,
            )
        } else {
            EtaSwitch(checked = item.enabled, onCheckedChange = onToggle)
        }
    }
}

@Composable
private fun AppExtractSheetContent(
    extracting: Boolean,
    backdrop: Backdrop?,
    onConfirmApp: (AppExtractItem) -> Unit,
    onDismissRequest: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var catalog by remember { mutableStateOf(AppExtractCatalog(emptyList(), emptyList())) }
    var loading by remember { mutableStateOf(true) }
    var selectedTab by remember { mutableIntStateOf(0) }
    var refreshToken by remember { mutableIntStateOf(0) }
    var selectedPackage by remember { mutableStateOf<String?>(null) }
    var showMoreMenu by remember { mutableStateOf(false) }
    val permissionRequired = remember(context) { installedAppsRuntimePermissionEnabled(context) }
    var installedAppsGranted by remember(context) {
        mutableStateOf(!permissionRequired || hasInstalledAppsPermission(context))
    }
    var permissionDenied by remember { mutableStateOf(false) }
    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        installedAppsGranted = granted
        permissionDenied = !granted
        refreshToken += 1
    }

    LaunchedEffect(permissionRequired) {
        if (permissionRequired && !hasInstalledAppsPermission(context)) {
            permissionLauncher.launch(GET_INSTALLED_APPS_PERMISSION)
        }
    }
    LifecycleResumeEffect(Unit) {
        val grantedNow = !permissionRequired || hasInstalledAppsPermission(context)
        if (grantedNow && !installedAppsGranted) {
            installedAppsGranted = true
            permissionDenied = false
            refreshToken += 1
        }
        onPauseOrDispose { }
    }
    val moreAnchor = rememberGlassPopupAnchor()
    val listState = rememberLazyListState()
    val density = LocalDensity.current
    val sheetHeight = with(density) { LocalWindowInfo.current.containerSize.height.toDp() } * 0.74f

    LaunchedEffect(refreshToken) {
        loading = true
        val loaded = withContext(Dispatchers.IO) { loadExtractCatalog(context) }
        catalog = loaded
        val allPackages = (loaded.userApps + loaded.systemApps).mapTo(HashSet()) { it.packageName }
        selectedPackage = selectedPackage?.takeIf { pkg -> pkg in allPackages }
        loading = false
    }
    val apps = if (selectedTab == 0) catalog.userApps else catalog.systemApps
    val filtered = remember(apps, query) {
        val keyword = query.trim()
        if (keyword.isEmpty()) apps else apps.filter {
            it.label.contains(keyword, ignoreCase = true) || it.packageName.contains(keyword, ignoreCase = true)
        }
    }
    LaunchedEffect(query, selectedTab) {
        if (filtered.isNotEmpty()) listState.scrollToItem(0)
    }
    val selectedApp = remember(catalog, selectedPackage) {
        selectedPackage?.let { pkg ->
            catalog.userApps.firstOrNull { it.packageName == pkg }
                ?: catalog.systemApps.firstOrNull { it.packageName == pkg }
        }
    }
    val canGoTop = filtered.isNotEmpty() &&
        (listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0)

    val fallbackBackdrop = rememberLayerBackdrop()
    val menuBackdrop = backdrop ?: currentGlassOverlayBackdrop() ?: fallbackBackdrop

    CompositionLocalProvider(LocalTopLayer provides null) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(sheetHeight)
                .navigationBarsPadding(),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Text(
                    text = stringResource(R.string.attachment_app_extract_subtitle, filtered.size),
                    style = MiuixTheme.textStyles.body2.copy(fontSize = 14.sp, lineHeight = 19.sp),
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp)
                        .padding(bottom = 12.dp),
                )
                GlassSegmentedTabRow(
                    tabs = listOf(
                        stringResource(R.string.attachment_app_extract_tab_user),
                        stringResource(R.string.attachment_app_extract_tab_system),
                    ),
                    selectedIndex = selectedTab,
                    onSelect = { index ->
                        if (index != selectedTab) {
                            selectedTab = index
                            selectedPackage = null
                        }
                    },
                    backdrop = menuBackdrop,
                    surfaceAlpha = 0f,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 8.dp),
                )
                if (permissionRequired && !installedAppsGranted) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .padding(bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.attachment_app_extract_permission_hint),
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = stringResource(
                                if (permissionDenied) R.string.attachment_app_extract_permission_settings
                                else R.string.attachment_app_extract_permission_grant,
                            ),
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.primary,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .clickable {
                                    if (permissionDenied) {
                                        runCatching {
                                            context.startActivity(
                                                Intent(
                                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                    Uri.parse("package:${context.packageName}"),
                                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                            )
                                        }
                                    } else {
                                        permissionLauncher.launch(GET_INSTALLED_APPS_PERMISSION)
                                    }
                                }
                                .padding(horizontal = 6.dp, vertical = 4.dp),
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 8.dp),
                ) {
                    InputField(
                        query = query,
                        onQueryChange = { query = it },
                        onSearch = {},
                        expanded = false,
                        onExpandedChange = {},
                        label = stringResource(R.string.attachment_app_extract_search),
                        color = glassOverlayFieldBackgroundColor(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(end = 48.dp),
                    )
                    IconButton(
                        onClick = { showMoreMenu = true },
                        minWidth = 42.dp,
                        minHeight = 42.dp,
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .size(42.dp)
                            .glassPopupAnchor(anchor = moreAnchor, cornerRadius = 21.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.MoreVert,
                            contentDescription = stringResource(R.string.attachment_app_extract_menu_more),
                            modifier = Modifier
                                .size(21.dp)
                                .glassPopupAnchorContent(moreAnchor),
                            tint = MiuixTheme.colorScheme.onSurface,
                        )
                    }
                }
                when {
                    loading -> Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        Text(
                            text = stringResource(R.string.attachment_loading),
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                    filtered.isEmpty() -> Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        Text(
                            text = stringResource(R.string.attachment_app_extract_empty),
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                    else -> LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(top = 2.dp, bottom = 8.dp),
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    ) {
                        itemsIndexed(filtered, key = { _, app -> app.packageName }) { _, app ->
                            AppExtractSheetRow(
                                app = app,
                                selected = app.packageName == selectedPackage,
                                enabled = !extracting,
                                onClick = { selectedPackage = app.packageName },
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(top = 6.dp, bottom = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SheetActionButton(
                        text = stringResource(R.string.attachment_app_extract_cancel),
                        primary = false,
                        enabled = !extracting,
                        modifier = Modifier.weight(1f),
                        onClick = { if (!extracting) onDismissRequest() },
                    )
                    SheetActionButton(
                        text = if (extracting) {
                            stringResource(R.string.attachment_app_extract_extracting)
                        } else {
                            stringResource(R.string.attachment_app_extract_confirm)
                        },
                        primary = true,
                        enabled = selectedApp != null && !extracting,
                        modifier = Modifier.weight(1f),
                        onClick = { selectedApp?.let(onConfirmApp) },
                    )
                }
                if (onTriggerReference != null || onTriggerCommand != null) {
                    HorizontalDivider(
                        modifier = Modifier.padding(
                            horizontal = GlassPopupDefaults.DividerPaddingHorizontal,
                            vertical = GlassPopupDefaults.DividerPaddingVertical,
                        ),
                        thickness = GlassPopupDefaults.DividerThickness,
                        color = MiuixTheme.colorScheme.dividerLine,
                    )
                    if (onTriggerReference != null) {
                        GlassPopupItem(
                            text = "引用上下文 (@)",
                            icon = referenceIcon,
                            onClick = {
                                showPopup = false
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onTriggerReference()
                            },
                        )
                    }
                    if (onTriggerCommand != null) {
                        GlassPopupItem(
                            text = "快捷命令 (/)",
                            icon = commandIcon,
                            onClick = {
                                showPopup = false
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onTriggerCommand()
                            },
                        )
                    }
                }
            }
            TopLayer {
                GlassTransformPopup(
                    show = showMoreMenu,
                    onDismissRequest = { showMoreMenu = false },
                    anchor = moreAnchor,
                    backdrop = menuBackdrop,
                    sizing = GlassPopupSizing(
                        minWidth = 176.dp,
                        maxWidth = 236.dp,
                        maxHeight = 240.dp,
                    ),
                    anchorContent = {
                        Icon(
                            imageVector = Icons.Rounded.MoreVert,
                            contentDescription = null,
                            modifier = Modifier.size(21.dp),
                            tint = MiuixTheme.colorScheme.onSurface,
                        )
                    },
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp, vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(1.dp),
                    ) {
                        AppExtractMenuItem(
                            text = stringResource(R.string.attachment_app_extract_menu_top),
                            enabled = canGoTop,
                            onClick = {
                                showMoreMenu = false
                                scope.launch { listState.animateScrollToItem(0) }
                            },
                        )
                        AppExtractMenuItem(
                            text = stringResource(R.string.attachment_app_extract_menu_refresh),
                            enabled = !loading && !extracting,
                            onClick = {
                                showMoreMenu = false
                                refreshToken += 1
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AppExtractMenuItem(
    text: String,
    enabled: Boolean,
    checked: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val fill by animateColorAsState(
        targetValue = if (pressed && enabled) colors.primary.copy(alpha = 0.12f) else Color.Transparent,
        animationSpec = tween(120),
        label = "appExtractMenuItemFill",
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .squircleSurface(color = fill, cornerRadius = 11.dp)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = text,
            style = MiuixTheme.textStyles.body2.copy(fontSize = 14.sp, lineHeight = 18.sp),
            color = if (enabled) colors.onSurface else colors.onSurfaceVariantSummary.copy(alpha = 0.5f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (checked) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = null,
                tint = colors.primary,
                modifier = Modifier.size(15.dp),
            )
        }
    }
}

@Composable
private fun SheetActionButton(
    text: String,
    primary: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val targetFill = when {
        primary && enabled -> colors.primary
        primary -> colors.primary.copy(alpha = 0.35f)
        pressed && enabled -> colors.onSurface.copy(alpha = 0.11f)
        else -> colors.onSurface.copy(alpha = 0.06f)
    }
    val fill by animateColorAsState(targetFill, animationSpec = tween(140), label = "sheetActionFill")
    val contentColor = if (primary) colors.onPrimary.copy(alpha = if (enabled) 1f else 0.75f)
    else colors.onSurface.copy(alpha = if (enabled) 1f else 0.4f)
    Box(
        modifier = modifier
            .height(48.dp)
            .squircleSurface(color = fill, cornerRadius = 24.dp)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MiuixTheme.textStyles.body1.copy(fontSize = 15.sp, lineHeight = 20.sp),
            color = contentColor,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun extractInstalledApk(context: Context, item: AppExtractItem): String {
    val pm = context.packageManager
    val info = pm.getApplicationInfo(item.packageName, 0)
    val source = File(info.sourceDir.orEmpty())
    if (!source.isFile || !source.canRead()) error("无法读取安装包文件")
    val safeLabel = item.label.replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_")
        .trim('_')
        .take(40)
        .ifBlank { item.packageName }
    val safeVersion = item.versionName.replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_").take(24)
    val fileName = buildString {
        append(safeLabel)
        if (safeVersion.isNotBlank()) append("_v").append(safeVersion)
        append(".apk")
    }
    val dir = File(context.cacheDir, "extracted_apks").apply { mkdirs() }
    val target = File(dir, fileName)
    val temp = File(dir, "$fileName.tmp")
    runCatching {
        source.inputStream().use { input ->
            temp.outputStream().use { output -> input.copyTo(output) }
        }
        if (temp.length() <= 0L) error("提取的安装包为空")
        if (target.exists()) target.delete()
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
    }.onFailure { error ->
        temp.delete()
        throw error
    }
    return target.absolutePath
}

private fun appSourceLooksSystem(info: ApplicationInfo): Boolean {
    val dir = info.sourceDir.orEmpty()
    return dir.startsWith("/system/") ||
        dir.startsWith("/system_ext/") ||
        dir.startsWith("/product/") ||
        dir.startsWith("/vendor/") ||
        dir.startsWith("/odm/") ||
        dir.startsWith("/apex/")
}

private fun isSystemAppInfo(info: ApplicationInfo): Boolean {
    val flags = info.flags
    if (flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0) return true
    return appSourceLooksSystem(info)
}

private suspend fun loadExtractCatalog(context: Context): AppExtractCatalog =
    withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val launcherResolves = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(launcherIntent, 0)
            }
        }.getOrNull().orEmpty()
        val launcherByPackage = LinkedHashMap<String, ResolveInfo>()
        launcherResolves.forEach { resolve ->
            val pkg = resolve.activityInfo?.applicationInfo?.packageName ?: return@forEach
            launcherByPackage.putIfAbsent(pkg, resolve)
        }

        val allInfos = LinkedHashMap<String, ApplicationInfo>()
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0)
            }
        }.getOrNull().orEmpty().forEach { info -> allInfos[info.packageName] = info }

        // 某些系统应用没有启动入口，甚至不会出现在应用列表接口里；再用已安装包列表补一层。
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledPackages(0)
            }
        }.getOrNull().orEmpty().forEach { pkgInfo ->
            val info = pkgInfo.applicationInfo ?: return@forEach
            allInfos.putIfAbsent(info.packageName, info)
        }
        launcherByPackage.forEach { (pkg, resolve) ->
            val info = resolve.activityInfo?.applicationInfo ?: return@forEach
            allInfos.putIfAbsent(pkg, info)
        }

        val userApps = ArrayList<AppExtractItem>()
        val systemApps = ArrayList<AppExtractItem>()
        allInfos.forEach { (pkg, info) ->
            val resolve = launcherByPackage[pkg]
            val isSystem = isSystemAppInfo(info)
            val label = runCatching { resolve?.loadLabel(pm)?.toString()?.trim() }.getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: runCatching { info.loadLabel(pm).toString().trim() }.getOrNull()?.takeIf { it.isNotBlank() }
                ?: pkg
            val pkgInfo = runCatching { pm.getPackageInfo(pkg, 0) }.getOrNull()
            val version = pkgInfo?.versionName?.takeIf { it.isNotBlank() }.orEmpty()
            val source = File(info.sourceDir.orEmpty())
            val size = if (source.isFile && source.canRead()) source.length() else 0L
            val icon = runCatching { resolve?.loadIcon(pm)?.toBitmap(96, 96)?.asImageBitmap() }.getOrNull()
                ?: runCatching { info.loadIcon(pm).toBitmap(96, 96).asImageBitmap() }.getOrNull()
            val item = AppExtractItem(label, pkg, version, size, icon, isSystemApp = isSystem)
            if (isSystem) systemApps += item else userApps += item
        }
        val order = compareBy<AppExtractItem> { it.label.lowercase() }
        AppExtractCatalog(
            userApps = userApps.sortedWith(order),
            systemApps = systemApps.sortedWith(order),
        )
    }

@Composable
private fun AppExtractSheetRow(
    app: AppExtractItem,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val fill by animateColorAsState(
        targetValue = when {
            pressed && enabled -> colors.primary.copy(alpha = 0.13f)
            selected -> colors.primary.copy(alpha = 0.08f)
            else -> Color.Transparent
        },
        animationSpec = tween(120),
        label = "appExtractRowFill",
    )
    val subtitle = buildString {
        append(app.packageName)
        if (app.versionName.isNotBlank()) append(" · v").append(app.versionName)
        if (app.sizeBytes > 0L) {
            append(" · ").append(String.format(java.util.Locale.US, "%.1f MB", app.sizeBytes / 1024f / 1024f))
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 2.dp)
            .squircleSurface(color = fill, cornerRadius = 16.dp)
            .then(
                if (selected) {
                    Modifier.squircleBorder(
                        width = 1.dp,
                        color = colors.primary.copy(alpha = 0.45f),
                        cornerRadius = 16.dp,
                    )
                } else Modifier
            )
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (app.icon != null) {
            Image(
                bitmap = app.icon,
                contentDescription = null,
                modifier = Modifier.size(44.dp),
            )
        } else {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .squircleSurface(color = colors.primary.copy(alpha = 0.12f), cornerRadius = 11.dp),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Apps,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                    tint = colors.primary,
                )
            }
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = app.label,
                style = MiuixTheme.textStyles.body1.copy(fontSize = 15.sp, lineHeight = 20.sp),
                color = colors.onSurface,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp, lineHeight = 16.sp),
                color = colors.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (selected) {
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(colors.primary),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = stringResource(R.string.attachment_app_extract_selected),
                    modifier = Modifier.size(14.dp),
                    tint = colors.onPrimary,
                )
            }
        } else {
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .border(1.5.dp, colors.outline.copy(alpha = 0.35f), CircleShape),
            )
        }
    }
}

private fun composerMenuIcon(name: String): ImageVector = when (name.lowercase()) {
    "image", "photo", "gallery" -> Icons.Rounded.PhotoLibrary
    "file", "document" -> Icons.Rounded.Description
    "folder", "directory" -> Icons.Rounded.FolderOpen
    "camera" -> Icons.Rounded.PhotoCamera
    "app", "apps" -> Icons.Rounded.Apps
    "device", "sensor" -> Icons.Rounded.Bolt
    "tool", "build" -> Icons.Rounded.Build
    "terminal", "command" -> Icons.Rounded.Terminal
    "search" -> Icons.Rounded.Search
    "agent", "sparkles" -> Icons.Rounded.AutoAwesome
    else -> Icons.Rounded.Extension
}

@Composable
internal fun PendingFileReferenceStrip(
    references: List<PendingFileReferenceUi>,
    onRemoveReference: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    var previousCount by remember { mutableIntStateOf(references.size) }
    LaunchedEffect(references.size) {
        if (references.size > previousCount && references.isNotEmpty()) {
            listState.animateScrollToItem(references.lastIndex)
        }
        previousCount = references.size
    }
    LazyRow(
        state = listState,
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(
            items = references,
            key = { it.id },
        ) { pending ->
            val reference = pending.reference
            Row(
                modifier = Modifier
                    .animateItem(
                        fadeInSpec = null,
                        placementSpec = spring(
                            dampingRatio = Spring.DampingRatioNoBouncy,
                            stiffness = Spring.StiffnessMediumLow,
                        ),
                        fadeOutSpec = tween(durationMillis = 120),
                    )
                    .attachmentItemEntrance()
                    .height(42.dp)
                    .widthIn(max = 250.dp)
                    .squircleSurface(
                        color = MiuixTheme.colorScheme.surfaceContainer,
                        cornerRadius = 12.dp,
                    )
                    .squircleBorder(
                        width = 0.5.dp,
                        color = MiuixTheme.colorScheme.outline.copy(alpha = 0.5f),
                        cornerRadius = 12.dp,
                    )
                    .padding(start = 12.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = if (reference.kind == AgentFileReferenceKind.Directory) {
                        Icons.Rounded.FolderOpen
                    } else {
                        Icons.Rounded.Description
                    },
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MiuixTheme.colorScheme.primary,
                )
                Text(
                    text = reference.displayName +
                        if (reference.kind == AgentFileReferenceKind.Directory) "/" else "",
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .clickable { onRemoveReference(pending.id) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = rememberSymbolPainter(MiuixIcons.Symbol.Close),
                        contentDescription = stringResource(R.string.ui_remove_file_reference_04bbfc),
                        modifier = Modifier.size(15.dp),
                        tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                    )
                }
            }
        }
    }
}

/**
 * 附件胶囊与缩略图的入场动效：在 graphicsLayer 阶段驱动缩放、纵向微移与透明度，避免引发组合期重组。
 */
internal fun Modifier.attachmentItemEntrance(): Modifier = composed {
    val progress = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        progress.animateTo(
            targetValue = 1f,
            animationSpec = spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = 420f,
            ),
        )
    }
    graphicsLayer {
        val p = progress.value
        alpha = p
        val scale = 0.9f + 0.1f * p
        scaleX = scale
        scaleY = scale
        translationY = (1f - p) * 6.dp.toPx()
    }
}

/**
 * 已发送文件附件与图片附件保持同一排布语言：独立于文字气泡上方右对齐，
 * 避免在宽文字气泡左上角形成卡片套娃与大片留白。
 */
@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun SentComposerReferenceFlow(
    references: List<AgentPromptReference>,
    modifier: Modifier = Modifier,
) {
    if (references.isEmpty()) return
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        references.forEach { reference ->
            Row(
                modifier = Modifier
                    .height(32.dp)
                    .widthIn(max = 260.dp)
                    .squircleSurface(
                        color = MiuixTheme.colorScheme.primary.copy(alpha = 0.10f),
                        cornerRadius = 16.dp,
                    )
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = if (reference.kind == "skill") Icons.Rounded.AutoAwesome else Icons.Rounded.Extension,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = MiuixTheme.colorScheme.primary,
                )
                Text(
                    text = stringResource(
                        if (reference.kind == "skill") R.string.attachment_reference_skill_chip
                        else R.string.attachment_reference_plugin_chip,
                        reference.name,
                    ),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun SentFileReferenceFlow(
    references: List<AgentFileReference>,
    assistantOverlay: Boolean = false,
    overlaySurfaceColor: Color = MiuixTheme.colorScheme.surfaceContainer,
    highlightBorder: Boolean = false,
    highlightColor: Color = MiuixTheme.colorScheme.primary,
    modifier: Modifier = Modifier,
) {
    val cornerRadius = if (assistantOverlay) 10.dp else 14.dp
    val surfaceColor = if (assistantOverlay) {
        overlaySurfaceColor
    } else {
        MiuixTheme.colorScheme.surfaceContainer
    }
    val textColor = if (assistantOverlay) {
        MiuixTheme.colorScheme.onSurface
    } else {
        MiuixTheme.colorScheme.onSurfaceContainer
    }
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        references.forEach { reference ->
            Row(
                modifier = Modifier
                    .height(if (assistantOverlay) 34.dp else 38.dp)
                    .widthIn(max = if (assistantOverlay) 248.dp else 280.dp)
                    .squircleSurface(
                        color = surfaceColor,
                        cornerRadius = cornerRadius,
                    )
                    .then(
                        if (highlightBorder) {
                            Modifier.squircleBorder(
                                width = 1.dp,
                                color = highlightColor,
                                cornerRadius = cornerRadius,
                            )
                        } else {
                            Modifier
                        },
                    )
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = if (reference.kind == AgentFileReferenceKind.Directory) {
                        Icons.Rounded.FolderOpen
                    } else {
                        Icons.Rounded.Description
                    },
                    contentDescription = null,
                    modifier = Modifier.size(17.dp),
                    tint = MiuixTheme.colorScheme.primary,
                )
                Text(
                    text = reference.displayName +
                        if (reference.kind == AgentFileReferenceKind.Directory) "/" else "",
                    style = MiuixTheme.textStyles.body2,
                    color = textColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

internal class InputPopupPositionProvider(
    private val inputContainerTopPx: Int,
    private val windowHorizontalInsetPx: Int? = null,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowBounds: IntRect,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
        popupMargin: IntRect,
        alignment: PopupPositionProvider.Align,
    ): IntOffset {
        val alignToEnd = when (alignment) {
            PopupPositionProvider.Align.End,
            PopupPositionProvider.Align.TopEnd,
            PopupPositionProvider.Align.BottomEnd,
            -> true

            else -> false
        }
        val physicalEnd = if (layoutDirection == LayoutDirection.Ltr) alignToEnd else !alignToEnd
        val requestedX = when {
            windowHorizontalInsetPx != null && physicalEnd ->
                windowBounds.right - popupContentSize.width - popupMargin.right - windowHorizontalInsetPx

            windowHorizontalInsetPx != null ->
                windowBounds.left + popupMargin.left + windowHorizontalInsetPx

            physicalEnd -> anchorBounds.right - popupContentSize.width - popupMargin.right
            else -> anchorBounds.left + popupMargin.left
        }
        val maxX = (windowBounds.right - popupContentSize.width - popupMargin.right)
            .coerceAtLeast(windowBounds.left)
        val requestedY = inputContainerTopPx - popupContentSize.height - popupMargin.bottom
        val maxY = windowBounds.bottom - popupContentSize.height - popupMargin.bottom
        val minY = (windowBounds.top + popupMargin.top).coerceAtMost(maxY)
        return IntOffset(
            x = requestedX.coerceIn(windowBounds.left, maxX),
            y = requestedY.coerceIn(minY, maxY),
        )
    }

    override fun getMargins(): PaddingValues = PaddingValues(vertical = ChatInputPopupMargin)
}
