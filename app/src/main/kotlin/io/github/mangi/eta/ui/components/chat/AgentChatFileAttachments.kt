package io.github.mangi.eta.ui.components.chat

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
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
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.model.AgentFileReference
import io.github.mangi.eta.agent.model.AgentFileReferenceKind
import io.github.mangi.eta.agent.model.AgentPresetCatalog
import io.github.mangi.eta.agent.model.AgentPresetProfile
import io.github.mangi.eta.plugin.ComposerMenuContribution
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.ui.model.PendingFileReferenceUi
import java.io.File
import kotlinx.coroutines.flow.flowOf
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassPopupDefaults
import top.yukonga.miuix.kmp.glass.GlassPopupItem
import top.yukonga.miuix.kmp.glass.GlassPopupSizing
import top.yukonga.miuix.kmp.glass.GlassTextField
import top.yukonga.miuix.kmp.glass.GlassTransformPopup
import top.yukonga.miuix.kmp.glass.glassPopupAnchor
import top.yukonga.miuix.kmp.glass.glassPopupAnchorContent
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.glass.Add
import top.yukonga.miuix.kmp.icon.glass.Contacts
import top.yukonga.miuix.kmp.squircle.squircleBorder
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.TopLayer
import io.github.mangi.eta.ui.components.color
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.components.label
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

internal val ChatInputPopupMargin = 8.dp
internal val ChatInputActionSize = 40.dp
internal val ChatInputActionIconSize = 24.dp

internal data class InputBarPopupLayout(
    val gap: Dp,
    val maxHeight: Dp,
)

/**
 * 底部输入区弹窗需悬浮在整块输入容器上方，避免回退向上展开时压住按钮与输入栏本身。
 *
 * `GlassTransformPopup` 内部按无 `ime` 的窗口底边判断是否向下展开；当软键盘抬高输入栏时，
 * 下方看似空余极大而触发向下对齐，导致菜单压回输入框并被键盘裁切。这里按相同的窗口底边
 * 提前判定实际对齐方向，并在向下对齐分支反推 `gap`，让菜单底边始终停在输入栏上方 [ChatInputPopupMargin]。
 */
internal fun calculateInputBarPopupLayout(
    inputContainerTopPx: Float,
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
    val maxHeightDp = if (inputContainerTopPx > statusBarTopPx) {
        ((inputContainerTopPx - statusBarTopPx - marginPx - safeMarginPx) / density).dp
    } else {
        defaultMaxHeightDp
    }.coerceIn(96.dp, defaultMaxHeightDp)

    if (inputContainerTopPx <= 0f || anchorBottomPx <= 0f) {
        return InputBarPopupLayout(gap = 0.dp, maxHeight = maxHeightDp)
    }

    val targetBottomPx = inputContainerTopPx - marginPx
    val baseGapPx = (targetBottomPx - anchorBottomPx).coerceAtMost(0f)
    val gapPx = if (measuredHeightPx > 0f && anchorTopPx > 0f) {
        val minTopPx = statusBarTopPx + safeMarginPx
        val shiftedTop = anchorTopPx + baseGapPx
        val below = windowBottomPx - safeMarginPx - shiftedTop
        val above = targetBottomPx - minTopPx
        val willAlignTop = measuredHeightPx <= below || below >= above
        if (willAlignTop) {
            ((targetBottomPx - measuredHeightPx) - anchorTopPx).coerceAtMost(0f)
        } else {
            baseGapPx
        }
    } else {
        baseGapPx
    }
    return InputBarPopupLayout(gap = (gapPx / density).dp, maxHeight = maxHeightDp)
}

@Composable
internal fun rememberInputBarPopupLayout(
    inputContainerTopPx: Float,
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

private enum class PlusMenuPage {
    Main,
    AgentModes,
}

@Composable
internal fun AgentAttachmentPickerButton(
    glassBackdrop: Backdrop?,
    inputContainerTopPx: Float,
    onAttachImage: (String) -> Unit,
    onAttachFiles: (List<String>) -> Unit,
    onAttachFolder: (String) -> Unit,
    onAttachFilePath: (String) -> Unit,
    onInviteRole: (() -> Unit)? = null,
    agentPreset: AgentPresetProfile = AgentPresetCatalog.find(null),
    onSelectAgentPreset: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var showPopup by remember { mutableStateOf(false) }
    var showPathDialog by remember { mutableStateOf(false) }
    var menuPage by remember { mutableStateOf(PlusMenuPage.Main) }
    val agentQueryState = remember { TextFieldState() }
    val pathInputState = remember { TextFieldState() }
    var buttonTopPx by remember { mutableFloatStateOf(0f) }
    var buttonBottomPx by remember { mutableFloatStateOf(0f) }
    var measuredPopupHeightPx by remember { mutableFloatStateOf(0f) }
    val popupAnchor = rememberGlassPopupAnchor()
    var pendingCameraUri by remember { mutableStateOf<Uri?>(null) }

    val closePopup = {
        showPopup = false
        menuPage = PlusMenuPage.Main
        agentQueryState.clearText()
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
    val apkPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) onAttachFiles(listOf(uri.toString()))
    }
    val folderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) onAttachFolder(uri.toString())
    }
    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture(),
    ) { success ->
        val uri = pendingCameraUri
        pendingCameraUri = null
        if (success && uri != null) onAttachImage(uri.toString())
    }
    val launchCameraCapture: () -> Unit = {
        val uri = createCameraCaptureUri(context)
        if (uri == null) {
            Toast.makeText(
                context,
                context.getString(R.string.attachment_camera_unavailable),
                Toast.LENGTH_SHORT,
            ).show()
        } else {
            pendingCameraUri = uri
            runCatching { cameraLauncher.launch(uri) }.onFailure {
                pendingCameraUri = null
                Toast.makeText(
                    context,
                    context.getString(R.string.attachment_camera_unavailable),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }
    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            launchCameraCapture()
        } else {
            Toast.makeText(
                context,
                context.getString(R.string.attachment_camera_permission_denied),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    val surfaceRevision by (EtaKernel.pluginHost()?.surfaceRevision ?: flowOf(0L))
        .collectAsStateWithLifecycle(initialValue = 0L)
    val pluginMenuItems = remember(surfaceRevision) {
        EtaKernel.composerMenuContributions()
            .map { (_, item) -> item }
            .sortedWith(compareBy<ComposerMenuContribution> { it.order }.thenBy { it.id })
    }
    val agentPresets = remember(surfaceRevision) { AgentPresetCatalog.all() }

    fun runPluginMenuItem(item: ComposerMenuContribution) {
        closePopup()
        val outcome = runCatching { EtaKernel.runFeature(item.featureId) }.getOrNull()
        val message = outcome?.message?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.attachment_plugin_action_unavailable)
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    val popupLayout = rememberInputBarPopupLayout(
        inputContainerTopPx = inputContainerTopPx,
        anchorTopPx = buttonTopPx,
        anchorBottomPx = buttonBottomPx,
        measuredHeightPx = measuredPopupHeightPx,
    )
    Box(modifier = modifier) {
        IconButton(
            onClick = {
                menuPage = PlusMenuPage.Main
                agentQueryState.clearText()
                showPopup = true
            },
            minWidth = 34.dp,
            minHeight = 34.dp,
            modifier = Modifier
                .glassPopupAnchor(
                    anchor = popupAnchor,
                    cornerRadius = 17.dp,
                )
                .onGloballyPositioned {
                    val bounds = it.boundsInWindow()
                    buttonTopPx = bounds.top
                    buttonBottomPx = bounds.bottom
                },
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
        TopLayer {
            GlassTransformPopup(
                show = showPopup,
                onDismissRequest = { closePopup() },
                anchor = popupAnchor,
                backdrop = overlayBackdrop,
                gap = popupLayout.gap,
                sizing = GlassPopupSizing(
                    minWidth = 292.dp,
                    maxWidth = 340.dp,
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
                if (menuPage == PlusMenuPage.AgentModes) {
                    AgentModePickerPage(
                        selectedPresetId = agentPreset.id,
                        presets = agentPresets,
                        queryState = agentQueryState,
                        onBack = {
                            menuPage = PlusMenuPage.Main
                            agentQueryState.clearText()
                        },
                        onSelect = { presetId ->
                            closePopup()
                            onSelectAgentPreset(presetId)
                        },
                    )
                } else {
                    PlusMenuContent(
                        inputContributions = pluginMenuItems.filter { it.section == ComposerMenuContribution.Section.INPUT },
                        contextContributions = pluginMenuItems.filter { it.section == ComposerMenuContribution.Section.CONTEXT },
                        extensionContributions = pluginMenuItems.filter { it.section == ComposerMenuContribution.Section.EXTENSIONS },
                        agentPresetName = agentPreset.name,
                        onPickImage = {
                            closePopup()
                            photoPicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                            )
                        },
                        onPickFiles = {
                            closePopup()
                            filePicker.launch(arrayOf("*/*"))
                        },
                        onPickFolder = {
                            closePopup()
                            folderPicker.launch(null)
                        },
                        onTakePhoto = {
                            closePopup()
                            if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                                PackageManager.PERMISSION_GRANTED
                            ) {
                                launchCameraCapture()
                            } else {
                                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                            }
                        },
                        onPickApp = {
                            closePopup()
                            runCatching {
                                apkPicker.launch(arrayOf("application/vnd.android.package-archive"))
                            }.onFailure {
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.attachment_picker_unavailable),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        },
                        onEnterPath = {
                            closePopup()
                            pathInputState.clearText()
                            showPathDialog = true
                        },
                        onOpenAgentModes = {
                            agentQueryState.clearText()
                            menuPage = PlusMenuPage.AgentModes
                        },
                        onRunPluginItem = { item -> runPluginMenuItem(item) },
                        onInviteRole = onInviteRole?.let { invite ->
                            {
                                closePopup()
                                invite()
                            }
                        },
                    )
                }
            }
        }
    }

    GlassDialog(
        show = showPathDialog,
        backdrop = currentGlassOverlayBackdrop() ?: glassBackdrop,
        title = stringResource(R.string.ui_input_file_path_36d474),
        summary = stringResource(R.string.ui_supports_files_and_folders_under_internal_storage_or_520786),
        onDismissRequest = { showPathDialog = false },
    ) {
        Column {
            GlassTextField(
                state = pathInputState,
                lineLimits = TextFieldLineLimits.SingleLine,
                label = stringResource(R.string.ui_absolute_path_9ac6fc),
                useLabelAsPlaceholder = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
            DialogActions(
                confirmText = stringResource(R.string.attachment_add),
                confirmEnabled = pathInputState.text.toString().trim().startsWith('/'),
                onCancel = { showPathDialog = false },
                onConfirm = {
                    val path = pathInputState.text.toString().trim()
                    showPathDialog = false
                    onAttachFilePath(path)
                },
                modifier = Modifier.padding(top = 16.dp),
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
    inputContributions: List<ComposerMenuContribution>,
    contextContributions: List<ComposerMenuContribution>,
    extensionContributions: List<ComposerMenuContribution>,
    agentPresetName: String,
    onPickImage: () -> Unit,
    onPickFiles: () -> Unit,
    onPickFolder: () -> Unit,
    onTakePhoto: () -> Unit,
    onPickApp: () -> Unit,
    onEnterPath: () -> Unit,
    onOpenAgentModes: () -> Unit,
    onRunPluginItem: (ComposerMenuContribution) -> Unit,
    onInviteRole: (() -> Unit)?,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 420.dp)
            .verticalScroll(rememberScrollState())
            .padding(4.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        PlusMenuSectionLabel(stringResource(R.string.attachment_section_input))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            PlusMenuTile(
                label = stringResource(R.string.attachment_image),
                icon = Icons.Rounded.PhotoLibrary,
                onClick = onPickImage,
                modifier = Modifier.weight(1f),
            )
            PlusMenuTile(
                label = stringResource(R.string.attachment_file),
                icon = Icons.Rounded.Description,
                onClick = onPickFiles,
                modifier = Modifier.weight(1f),
            )
            PlusMenuTile(
                label = stringResource(R.string.attachment_folder),
                icon = Icons.Rounded.FolderOpen,
                onClick = onPickFolder,
                modifier = Modifier.weight(1f),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            PlusMenuTile(
                label = stringResource(R.string.attachment_camera),
                icon = Icons.Rounded.PhotoCamera,
                onClick = onTakePhoto,
                modifier = Modifier.weight(1f),
            )
            PlusMenuTile(
                label = stringResource(R.string.attachment_app),
                icon = Icons.Rounded.Apps,
                onClick = onPickApp,
                modifier = Modifier.weight(1f),
            )
            PlusMenuTile(
                label = stringResource(R.string.attachment_enter_path),
                icon = Icons.Rounded.Terminal,
                onClick = onEnterPath,
                modifier = Modifier.weight(1f),
            )
        }
        inputContributions.forEach { item ->
            PlusMenuRow(
                icon = composerMenuIcon(item.icon),
                title = item.title,
                summary = item.summary,
                onClick = { onRunPluginItem(item) },
            )
        }

        PlusMenuDivider()
        PlusMenuSectionLabel(stringResource(R.string.attachment_section_context))
        PlusMenuRow(
            icon = Icons.Rounded.AutoAwesome,
            title = stringResource(R.string.attachment_agent_mode),
            summary = agentPresetName,
            onClick = onOpenAgentModes,
        )
        contextContributions.forEach { item ->
            PlusMenuRow(
                icon = composerMenuIcon(item.icon),
                title = item.title,
                summary = item.summary,
                onClick = { onRunPluginItem(item) },
            )
        }

        if (extensionContributions.isNotEmpty() || onInviteRole != null) {
            PlusMenuDivider()
            PlusMenuSectionLabel(stringResource(R.string.attachment_section_extensions))
            extensionContributions.forEach { item ->
                PlusMenuRow(
                    icon = composerMenuIcon(item.icon),
                    title = item.title,
                    summary = item.summary,
                    onClick = { onRunPluginItem(item) },
                )
            }
            if (onInviteRole != null) {
                PlusMenuRow(
                    icon = MiuixIcons.Glass.Contacts,
                    title = stringResource(R.string.role_add_menu_invite),
                    onClick = onInviteRole,
                )
            }
        }
    }
}

@Composable
private fun AgentModePickerPage(
    selectedPresetId: String,
    presets: List<AgentPresetProfile>,
    queryState: TextFieldState,
    onBack: () -> Unit,
    onSelect: (String) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val query = queryState.text.toString()
    val filtered = remember(presets, query) {
        val needle = query.trim()
        if (needle.isEmpty()) {
            presets
        } else {
            presets.filter { preset ->
                preset.name.contains(needle, ignoreCase = true) ||
                    preset.description.contains(needle, ignoreCase = true) ||
                    preset.id.contains(needle, ignoreCase = true)
            }
        }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 420.dp)
            .padding(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = onBack,
                minWidth = 32.dp,
                minHeight = 32.dp,
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = stringResource(R.string.attachment_back),
                    modifier = Modifier.size(20.dp),
                    tint = colors.onSurface,
                )
            }
            Text(
                text = stringResource(R.string.attachment_agent_mode),
                style = MiuixTheme.textStyles.body1,
                fontWeight = FontWeight.Medium,
                color = colors.onSurface,
                modifier = Modifier.weight(1f),
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(colors.onSurface.copy(alpha = 0.06f))
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Search,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = colors.onSurfaceVariantSummary,
            )
            Box(modifier = Modifier.weight(1f)) {
                if (query.isEmpty()) {
                    Text(
                        text = stringResource(R.string.attachment_agent_mode_search),
                        style = MiuixTheme.textStyles.footnote1,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
                BasicTextField(
                    state = queryState,
                    lineLimits = TextFieldLineLimits.SingleLine,
                    textStyle = MiuixTheme.textStyles.footnote1.copy(color = colors.onSurface),
                    cursorBrush = SolidColor(colors.primary),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (query.isNotEmpty()) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.ui_cancel_edit_c698df),
                    modifier = Modifier
                        .size(18.dp)
                        .clickable(role = Role.Button) { queryState.clearText() },
                    tint = colors.onSurfaceVariantSummary,
                )
            }
        }
        if (filtered.isEmpty()) {
            Text(
                text = stringResource(R.string.attachment_agent_mode_empty),
                style = MiuixTheme.textStyles.footnote1,
                color = colors.onSurfaceVariantSummary,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 18.dp),
            )
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                filtered.forEach { preset ->
                    val selected = preset.id == selectedPresetId
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (selected) colors.primary.copy(alpha = 0.10f) else Color.Transparent)
                            .clickable(role = Role.Button) { onSelect(preset.id) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = preset.name,
                                style = MiuixTheme.textStyles.body1,
                                color = if (selected) colors.primary else colors.onSurface,
                                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                                modifier = Modifier.weight(1f),
                            )
                            if (selected) {
                                Icon(
                                    imageVector = Icons.Rounded.Check,
                                    contentDescription = null,
                                    tint = colors.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                        if (preset.description.isNotBlank()) {
                            Text(
                                text = preset.description,
                                style = MiuixTheme.textStyles.footnote1,
                                color = colors.onSurfaceVariantSummary,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlusMenuSectionLabel(text: String) {
    Text(
        text = text,
        style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.Medium),
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
    )
}

@Composable
private fun PlusMenuDivider() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .height(0.5.dp)
            .background(MiuixTheme.colorScheme.dividerLine),
    )
}

@Composable
private fun PlusMenuTile(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(colors.onSurface.copy(alpha = 0.06f))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 10.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(21.dp),
            tint = colors.onSurface.copy(alpha = 0.82f),
        )
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
            color = colors.onSurface,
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
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(colors.onSurface.copy(alpha = 0.06f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = colors.onSurface.copy(alpha = 0.82f),
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MiuixTheme.textStyles.body1,
                color = colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!summary.isNullOrBlank()) {
                Text(
                    text = summary,
                    style = MiuixTheme.textStyles.footnote1,
                    color = colors.onSurfaceVariantSummary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Icon(
            imageVector = Icons.Rounded.ChevronRight,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = colors.onSurfaceVariantSummary,
        )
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
                        color = MiuixTheme.colorScheme.surfaceContainerHigh,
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
                        imageVector = Icons.Rounded.Close,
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

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun SentFileReferenceFlow(
    references: List<AgentFileReference>,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        references.forEach { reference ->
            Row(
                modifier = Modifier
                    .height(38.dp)
                    .widthIn(max = 280.dp)
                    .squircleSurface(
                        color = MiuixTheme.colorScheme.surface,
                        cornerRadius = 12.dp,
                    )
                    .squircleBorder(
                        width = 0.5.dp,
                        color = MiuixTheme.colorScheme.outline.copy(alpha = 0.45f),
                        cornerRadius = 12.dp,
                    )
                    .padding(horizontal = 11.dp),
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
                    color = MiuixTheme.colorScheme.onSurface,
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
