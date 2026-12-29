@file:android.annotation.SuppressLint("LocalContextGetResourceValueCall")

package io.github.mangi.eta.ui.screens.providers

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.auth.ProviderAuthException
import io.github.mangi.eta.data.model.ApiProtocol
import io.github.mangi.eta.data.model.GeminiProviderSetting
import io.github.mangi.eta.agent.model.provider.CustomBodyFilter
import io.github.mangi.eta.agent.model.provider.ProviderUrls
import io.github.mangi.eta.data.model.Model
import io.github.mangi.eta.data.model.ModelMetadataCatalog
import io.github.mangi.eta.data.model.ModelReasoningCapabilities
import io.github.mangi.eta.data.model.ProviderAuthModes
import io.github.mangi.eta.data.model.ProviderSetting
import io.github.mangi.eta.data.model.ReasoningEffort
import io.github.mangi.eta.data.model.isFreeModelId
import io.github.mangi.eta.data.provider.GeminiModelCapabilities
import io.github.mangi.eta.data.provider.effectiveProtocol
import io.github.mangi.eta.data.provider.supportsModelProtocolOverride
import io.github.mangi.eta.data.repository.ModelRepository
import io.github.mangi.eta.data.repository.catalog.RemoteModelFetcher
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import io.github.mangi.eta.ui.components.ChoiceChip
import io.github.mangi.eta.ui.components.DecimalDigits
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.PreferenceGroupItem
import io.github.mangi.eta.ui.components.StatusError
import io.github.mangi.eta.ui.components.StatusSuccess
import io.github.mangi.eta.ui.components.captureGlassBackdrop
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.components.rememberGlassBackdrop
import io.github.mangi.eta.ui.model.ModelSearchQuery
import io.github.mangi.eta.ui.model.formatCompactTokenCount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.InputField
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassFloatingToolbar
import top.yukonga.miuix.kmp.glass.GlassFloatingToolbarDefaults
import top.yukonga.miuix.kmp.glass.GlassTextField
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.glass.Tune
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

private val editableReasoningEfforts = listOf(
    ReasoningEffort.OFF,
    ReasoningEffort.MINIMAL,
    ReasoningEffort.LOW,
    ReasoningEffort.MEDIUM,
    ReasoningEffort.HIGH,
    ReasoningEffort.XHIGH,
    ReasoningEffort.MAX,
)

/**
 * 常见上下文窗口档位。取十进制整数：标称 262,144、1,048,576 的模型按 256K、1M 填写只会略早压缩，
 * 不会越过真实上限。
 */
internal val contextWindowPresets = listOf(128_000, 200_000, 256_000, 512_000, 1_000_000)

private val modelDialogBodyMaxHeight = 520.dp
private val modelDialogChromeHeight = 112.dp

private fun Modifier.modelDialogScrollableBody(): Modifier = layout { measurable, constraints ->
    // 从弹窗实际约束中为标题、间距和操作栏让出空间，避免横屏时底部按钮被内容挤出边界。
    val fallbackMaxHeight = modelDialogBodyMaxHeight.roundToPx()
    val reservedHeight = modelDialogChromeHeight.roundToPx()
    val maxHeight = if (constraints.hasBoundedHeight) {
        (constraints.maxHeight - reservedHeight)
            .coerceAtLeast(1)
            .coerceAtMost(fallbackMaxHeight)
    } else {
        fallbackMaxHeight
    }
    val placeable = measurable.measure(
        constraints.copy(
            minHeight = constraints.minHeight.coerceAtMost(maxHeight),
            maxHeight = maxHeight,
        ),
    )
    layout(placeable.width, placeable.height) {
        placeable.place(0, 0)
    }
}

internal fun contextWindowInputError(
    value: String,
    errorMessage: String = "Context window must be a positive integer",
): String? {
    val normalized = value.trim()
    return if (normalized.toIntOrNull()?.let { it > 0 } == true) {
        null
    } else {
        errorMessage
    }
}

internal fun filterProviderModels(models: List<Model>, query: String): List<Model> {
    val search = ModelSearchQuery(query)
    return models
        .sortedBy { it.sortOrder }
        .filter { model -> search.matches(model.displayName, model.modelId) }
}

@Composable
internal fun ProviderModelsTab(
    provider: ProviderSetting,
    scope: CoroutineScope,
    scrollBehavior: ScrollBehavior? = null,
    contentSidePadding: Dp,
    contentTopPadding: Dp = 0.dp,
    listState: LazyListState = rememberLazyListState(),
) {
    val context = LocalContext.current
    val fetchScope = rememberCoroutineScope()
    val selectedModelId by RuntimeConfigRepository.selectedModelIdFlow().collectAsStateWithLifecycle(initialValue = null)
    var isFetching by remember { mutableStateOf(false) }
    var isMutatingModel by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var editingModel by remember { mutableStateOf<Model?>(null) }
    var retainedEditingModel by remember { mutableStateOf<Model?>(null) }
    if (editingModel != null) retainedEditingModel = editingModel
    var isCreatingModel by remember { mutableStateOf(false) }
    var editorError by remember { mutableStateOf<String?>(null) }
    var modelPendingDelete by remember { mutableStateOf<Model?>(null) }
    var retainedModelPendingDelete by remember { mutableStateOf<Model?>(null) }
    if (modelPendingDelete != null) retainedModelPendingDelete = modelPendingDelete
    var selectionMode by remember(provider.id) { mutableStateOf(false) }
    // 退出多选时不清空已选集合：编辑栏和删除按钮还在退场动画里，清空会让数量闪成 0。
    // 下次进入多选会整体替换为当次长按的模型，旧集合不会带进新一轮选择。
    var selectedModelIds by remember(provider.id) { mutableStateOf(setOf<String>()) }
    var showBatchDeleteDialog by remember { mutableStateOf(false) }
    var modelSearchQuery by remember(provider.id) { mutableStateOf("") }
    var pendingImport by remember(provider.id) { mutableStateOf<RemoteModelImport?>(null) }
    val normalizedModelSearchQuery = modelSearchQuery.trim()
    val filteredModels = remember(provider.models, modelSearchQuery) {
        filterProviderModels(provider.models, modelSearchQuery)
    }

    val selectionBackState = rememberNavigationEventState(NavigationEventInfo.None)
    NavigationBackHandler(
        state = selectionBackState,
        isBackEnabled = selectionMode,
        onBackCompleted = {
            selectionMode = false
        },
    )

    val onPullRemoteModels: () -> Unit = {
        fetchScope.launch {
            isFetching = true
            message = null
            try {
                val catalog = RemoteModelFetcher.fetchCatalog(provider).getOrElse { throwable ->
                    message = context.getString(
                        R.string.provider_error,
                        throwable.message ?: throwable.javaClass.simpleName,
                    )
                    return@launch
                }
                if (ProviderAuthModes.isOAuth(provider.authMode)) {
                    val sync = ModelRepository.syncRemoteCatalog(catalog)
                    RuntimeConfigRepository.syncToRemotePreferences(EtaApp.serviceInstance)
                    message = context.resources.getQuantityString(
                        R.plurals.provider_i18n_synced_remote_models,
                        sync.fetchedCount,
                        sync.fetchedCount,
                    ) + removedModelsNotice(context, sync)
                    return@launch
                }
                val candidates = ModelRepository.newRemoteModels(provider.id, catalog.models)
                if (candidates.isNotEmpty()) {
                    pendingImport = RemoteModelImport(catalog, candidates)
                    return@launch
                }
                val sync = ModelRepository.syncRemoteCatalog(catalog, emptySet())
                if (sync.applied) {
                    RuntimeConfigRepository.syncToRemotePreferences(EtaApp.serviceInstance)
                }
                message = if (sync.applied) {
                    context.getString(R.string.provider_models_up_to_date) + removedModelsNotice(context, sync)
                } else {
                    context.getString(R.string.page_the_remote_end_did_not_return_a_usable_conversation__781487)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (throwable: Throwable) {
                message = context.getString(
                    R.string.provider_error,
                    throwable.message ?: context.getString(R.string.provider_sync_failed),
                )
            } finally {
                isFetching = false
            }
        }
    }
    val onOpenAddCustomModel: () -> Unit = {
        editorError = null
        isCreatingModel = true
        editingModel = Model(
            id = "",
            modelId = "",
            displayName = context.getString(R.string.page_custom_model_25be0f),
        )
    }

    val tabBackdrop = rememberGlassBackdrop()
    val scrollState = scrollBehavior?.state
    val nestedScrollConnection = scrollBehavior?.nestedScrollConnection
    val onOverscrollChanged: (Float) -> Unit = remember(scrollState) {
        { scrollState?.overscrollOffset = it }
    }

    val modelListTitle = if (normalizedModelSearchQuery.isBlank()) {
        stringResource(R.string.provider_model_list_count, provider.models.size)
    } else {
        stringResource(
            R.string.provider_model_list_matches,
            filteredModels.size,
            provider.models.size,
        )
    }

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .captureGlassBackdrop(tabBackdrop)
                .scrollEndHaptic()
                .overScrollVertical(onOffsetChanged = onOverscrollChanged)
                .then(if (nestedScrollConnection != null) Modifier.nestedScroll(nestedScrollConnection) else Modifier),
            contentPadding = PaddingValues(
                start = contentSidePadding,
                top = contentTopPadding,
                end = contentSidePadding,
            ),
            overscrollEffect = null,
        ) {
            item(key = "actions", contentType = "section") {
                AnimatedVisibility(
                    visible = !selectionMode,
                    enter = expandVertically(selectionMotion(), expandFrom = Alignment.Top) +
                        fadeIn(selectionFade(delayMillis = SelectionMotionMillis / 3)),
                    exit = shrinkVertically(selectionMotion(), shrinkTowards = Alignment.Top) +
                        fadeOut(selectionFade()),
                ) {
                    ProviderSection(title = stringResource(R.string.ui_model_management_183414)) {
                        val pullTitle = stringResource(
                            if (isFetching) R.string.page_retrieving_a880c9 else R.string.page_automatically_pull_from_remote_f883d0,
                        )
                        val pullSummary = stringResource(R.string.provider_models_endpoint_summary, provider.baseUrl)
                        val customTitle = stringResource(R.string.ui_add_custom_model_a5ddc0)
                        val customSummary = stringResource(R.string.ui_manually_fill_in_the_display_name_and_model_id_077a7b)
                        ArrowPreference(
                            title = pullTitle,
                            summary = pullSummary,
                            enabled = !isFetching,
                            onClick = onPullRemoteModels,
                        )
                        ArrowPreference(
                            title = customTitle,
                            summary = customSummary,
                            enabled = !isFetching,
                            onClick = onOpenAddCustomModel,
                        )
                        val failPrefix = stringResource(R.string.page_fail_3e3c80)
                        message?.let {
                            Text(
                                text = it,
                                style = MiuixTheme.textStyles.footnote2,
                                color = if (it.startsWith(failPrefix)) StatusError else StatusSuccess,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            )
                        }
                    }
                }
            }

            item(key = "model_search", contentType = "search") {
                InputField(
                    query = modelSearchQuery,
                    onQueryChange = { modelSearchQuery = it },
                    onSearch = {},
                    expanded = false,
                    onExpandedChange = {},
                    label = stringResource(R.string.ui_search_model_df5586),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                        .padding(top = 4.dp, bottom = 8.dp),
                )
            }

            if (provider.models.isEmpty() || filteredModels.isEmpty()) {
                item(key = "models_empty", contentType = "empty") {
                    ProviderSection(
                        title = modelListTitle,
                    ) {
                        Box(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = stringResource(
                                    if (provider.models.isEmpty()) {
                                        R.string.page_there_is_no_model_yet_please_pull_it_from_the_remote_ced865
                                    } else {
                                        R.string.page_no_matching_model_found_ae7e96
                                    },
                                ),
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                    }
                }
            } else {
                item(key = "models_title", contentType = "section_title") {
                    if (selectionMode) {
                        val visibleIds = filteredModels.mapTo(mutableSetOf()) { it.id }
                        val allVisibleSelected = visibleIds.isNotEmpty() && selectedModelIds.containsAll(visibleIds)
                        val selectedTitle = pluralStringResource(
                            R.plurals.provider_models_selected,
                            selectedModelIds.size,
                            selectedModelIds.size,
                        )
                        val actionLabel = stringResource(
                            if (allVisibleSelected) R.string.page_select_none_ba20eb else R.string.page_select_all_3e44b2,
                        )
                        val onToggleSelectAll: () -> Unit = {
                            selectedModelIds = if (allVisibleSelected) {
                                selectedModelIds - visibleIds
                            } else {
                                selectedModelIds + visibleIds
                            }
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = 20.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            SmallTitle(
                                text = selectedTitle,
                                modifier = Modifier.weight(1f),
                            )
                            SelectionHeaderAction(
                                text = actionLabel,
                                color = MiuixTheme.colorScheme.primary,
                                enabled = !isFetching && visibleIds.isNotEmpty(),
                                onClick = onToggleSelectAll,
                            )
                        }
                    } else {
                        SmallTitle(modelListTitle)
                    }
                }
                itemsIndexed(
                    items = filteredModels,
                    key = { _, model -> "model:${model.id}" },
                    contentType = { _, _ -> "model" },
                ) { index, model ->
                    PreferenceGroupItem(
                        isFirst = index == 0,
                        isLast = index == filteredModels.lastIndex,
                    ) {
                        ModelListItem(
                            model = model,
                            enabled = !isFetching,
                            isSelected = model.id == selectedModelId,
                            selectionMode = selectionMode,
                            checked = model.id in selectedModelIds,
                            onToggleChecked = {
                                selectedModelIds = if (model.id in selectedModelIds) {
                                    selectedModelIds - model.id
                                } else {
                                    selectedModelIds + model.id
                                }
                            },
                            onEnterSelection = {
                                selectionMode = true
                                selectedModelIds = setOf(model.id)
                            },
                            onEdit = {
                                editorError = null
                                isCreatingModel = false
                                editingModel = model
                            },
                            onSetCurrent = {
                                scope.launch {
                                    try {
                                        RuntimeConfigRepository.setSelectedModelId(model.id)
                                        RuntimeConfigRepository.syncToRemotePreferences(EtaApp.serviceInstance)
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (failure: ProviderAuthException) {
                                        message = context.getString(
                                            R.string.provider_error,
                                            failure.message ?: context.getString(R.string.state_ui_model_switching_failed_please_try_again_later_4af439),
                                        )
                                    } catch (_: Exception) {
                                        message = context.getString(
                                            R.string.provider_error,
                                            context.getString(R.string.state_ui_model_switching_failed_please_try_again_later_4af439),
                                        )
                                    }
                                }
                            },
                        )
                    }
                }
                item(key = "models_section_gap", contentType = "spacer") {
                    Spacer(modifier = Modifier.height(24.dp))
                }
            }

            item(key = "bottom_spacer", contentType = "spacer") {
                // 多选操作栏悬浮在底部时，预留高度避免遮挡最后一个列表项；其余情况与大圆角屏幕下沿保持间距
                Spacer(
                    modifier = Modifier
                        .height(if (selectionMode) 88.dp else 24.dp)
                        .navigationBarsPadding(),
                )
            }
        }

        AnimatedVisibility(
            visible = selectionMode,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(selectionMotion()) { it } + fadeIn(selectionFade()),
            exit = slideOutVertically(selectionMotion()) { it } + fadeOut(selectionFade()),
        ) {
            ModelDeleteBar(
                selectedCount = selectedModelIds.size,
                enabled = !isFetching,
                backdrop = tabBackdrop,
                onCancel = { selectionMode = false },
                onDelete = { showBatchDeleteDialog = true },
            )
        }
    }

    val activeEditingModel = editingModel ?: retainedEditingModel
    if (activeEditingModel != null) {
        ModelEditDialog(
            provider = provider,
            show = editingModel != null,
            model = activeEditingModel,
            isNew = isCreatingModel,
            isSaving = isMutatingModel,
            error = editorError,
            onDismiss = {
                if (!isMutatingModel) editingModel = null
            },
            onDismissFinished = {
                if (editingModel == null) retainedEditingModel = null
            },
            onSubmit = { updated ->
                if (isMutatingModel) return@ModelEditDialog
                scope.launch {
                    isMutatingModel = true
                    editorError = null
                    try {
                        val saved = ModelRepository.saveModel(provider.id, updated)
                        RuntimeConfigRepository.syncToRemotePreferences(EtaApp.serviceInstance)
                        editingModel = null
                        message = context.getString(R.string.provider_model_saved, saved.displayName)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (throwable: Throwable) {
                        editorError = throwable.message ?: context.getString(R.string.page_save_failed_40525a)
                    } finally {
                        isMutatingModel = false
                    }
                }
            },
            onDelete = if (isCreatingModel) null else {
                {
                    modelPendingDelete = activeEditingModel
                    editingModel = null
                }
            },
        )
    }

    val activeDeleteModel = modelPendingDelete ?: retainedModelPendingDelete
    val deleteConfirmText = stringResource(if (isMutatingModel) R.string.page_deleting_6f941d else R.string.page_delete_3755f5)
    val onConfirmDeleteModel: (Model) -> Unit = { model ->
        scope.launch {
            isMutatingModel = true
            try {
                ModelRepository.deleteModel(provider.id, model.id)
                RuntimeConfigRepository.syncToRemotePreferences(EtaApp.serviceInstance)
                message = context.getString(R.string.provider_model_deleted, model.displayName)
                modelPendingDelete = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (throwable: Throwable) {
                message = context.getString(
                    R.string.provider_error,
                    throwable.message ?: context.getString(R.string.provider_delete_failed),
                )
                modelPendingDelete = null
            } finally {
                isMutatingModel = false
            }
        }
    }

    val batchConfirmText = stringResource(if (isMutatingModel) R.string.page_deleting_6f941d else R.string.page_delete_3755f5)
    val batchSummary = pluralStringResource(
        R.plurals.provider_selected_delete_summary,
        selectedModelIds.size,
        selectedModelIds.size,
    )
    val onConfirmBatchDelete: () -> Unit = {
        scope.launch {
            val deletedCount = selectedModelIds.size
            isMutatingModel = true
            try {
                ModelRepository.deleteModels(provider.id, selectedModelIds)
                RuntimeConfigRepository.syncToRemotePreferences(EtaApp.serviceInstance)
                message = context.resources.getQuantityString(
                    R.plurals.provider_models_deleted,
                    deletedCount,
                    deletedCount,
                )
                showBatchDeleteDialog = false
                selectionMode = false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (throwable: Throwable) {
                message = context.getString(
                    R.string.provider_error,
                    throwable.message ?: context.getString(R.string.provider_delete_failed),
                )
                showBatchDeleteDialog = false
            } finally {
                isMutatingModel = false
            }
        }
    }

    val overlayBackdrop = currentGlassOverlayBackdrop() ?: tabBackdrop
    GlassDialog(
        show = modelPendingDelete != null,
        backdrop = overlayBackdrop,
        title = stringResource(R.string.ui_delete_model_cf24da),
        summary = stringResource(R.string.provider_model_delete_summary, activeDeleteModel?.displayName.orEmpty()),
        onDismissRequest = { if (!isMutatingModel) modelPendingDelete = null },
        onDismissFinished = { if (modelPendingDelete == null) retainedModelPendingDelete = null },
    ) {
        DialogActions(
            confirmText = deleteConfirmText,
            cancelEnabled = !isMutatingModel,
            confirmEnabled = !isMutatingModel && activeDeleteModel != null,
            destructive = true,
            onCancel = { modelPendingDelete = null },
            onConfirm = { activeDeleteModel?.let(onConfirmDeleteModel) },
        )
    }
    GlassDialog(
        show = showBatchDeleteDialog,
        backdrop = overlayBackdrop,
        title = stringResource(R.string.ui_delete_model_cf24da),
        summary = batchSummary,
        onDismissRequest = { if (!isMutatingModel) showBatchDeleteDialog = false },
    ) {
        DialogActions(
            confirmText = batchConfirmText,
            cancelEnabled = !isMutatingModel,
            confirmEnabled = !isMutatingModel,
            destructive = true,
            onCancel = { showBatchDeleteDialog = false },
            onConfirm = onConfirmBatchDelete,
        )
    }

    RemoteModelImportSheet(
        pending = pendingImport,
        onDismissRequest = { pendingImport = null },
        onConfirm = { pending, adopted ->
            pendingImport = null
            scope.launch {
                isMutatingModel = true
                try {
                    val sync = ModelRepository.syncRemoteCatalog(pending.catalog, adopted)
                    if (sync.applied) {
                        RuntimeConfigRepository.syncToRemotePreferences(EtaApp.serviceInstance)
                    }
                    message = when {
                        !sync.applied -> context.getString(R.string.page_the_remote_end_did_not_return_a_usable_conversation__781487)
                        adopted.isEmpty() -> context.getString(R.string.provider_models_up_to_date) +
                            removedModelsNotice(context, sync)
                        else -> context.resources.getQuantityString(
                            R.plurals.provider_models_added,
                            sync.addedCount,
                            sync.addedCount,
                        ) + removedModelsNotice(context, sync)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (throwable: Throwable) {
                    message = context.getString(
                        R.string.provider_error,
                        throwable.message ?: context.getString(R.string.provider_sync_failed),
                    )
                } finally {
                    isMutatingModel = false
                }
            }
        },
    )
}

/** 进出多选的统一节奏：强调型减速曲线，起步干脆、收尾柔和，几处动画共用同一时长。 */
private const val SelectionMotionMillis = 360
private val SelectionEasing = CubicBezierEasing(0.2f, 0f, 0f, 1f)

private fun <T> selectionMotion() = tween<T>(SelectionMotionMillis, easing = SelectionEasing)

private fun selectionFade(delayMillis: Int = 0) =
    tween<Float>(SelectionMotionMillis / 2, delayMillis = delayMillis, easing = LinearEasing)

@Composable
private fun SelectionHeaderAction(
    text: String,
    color: Color,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Text(
        text = text,
        style = MiuixTheme.textStyles.subtitle,
        color = if (enabled) color else MiuixTheme.colorScheme.disabledOnSecondaryVariant,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
    )
}

/** 多选模式底部操作栏：使用 OS4 GlassFloatingToolbar，避开屏幕底部圆角裁切区。 */
@Composable
private fun ModelDeleteBar(
    selectedCount: Int,
    enabled: Boolean,
    backdrop: Backdrop?,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
) {
    val active = enabled && selectedCount > 0
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val bottomPadding = if (navBarBottom > 0.dp) 20.dp + navBarBottom else 28.dp
    val outSidePadding = PaddingValues(
        start = 24.dp,
        top = 8.dp,
        end = 24.dp,
        bottom = bottomPadding,
    )
    val cornerRadius = GlassFloatingToolbarDefaults.CornerRadius
    GlassFloatingToolbar(
        backdrop = backdrop,
        outSidePadding = outSidePadding,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                text = stringResource(R.string.action_cancel),
                onClick = onCancel,
                cornerRadius = cornerRadius,
                minHeight = 38.dp,
                insideMargin = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
            )
            TextButton(
                text = if (selectedCount > 0) {
                    pluralStringResource(R.plurals.provider_delete_models_action, selectedCount, selectedCount)
                } else {
                    stringResource(R.string.page_delete_3755f5)
                },
                enabled = active,
                onClick = onDelete,
                cornerRadius = cornerRadius,
                minHeight = 38.dp,
                insideMargin = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
                colors = ButtonDefaults.textButtonColorsPrimary(
                    color = MiuixTheme.colorScheme.error,
                    textColor = MiuixTheme.colorScheme.onError,
                ),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ModelListItem(
    model: Model,
    enabled: Boolean,
    isSelected: Boolean,
    selectionMode: Boolean,
    checked: Boolean,
    onToggleChecked: () -> Unit,
    onEnterSelection: () -> Unit,
    onEdit: () -> Unit,
    onSetCurrent: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .combinedClickable(
                enabled = enabled,
                onClick = if (selectionMode) onToggleChecked else onSetCurrent,
                onLongClick = {
                    if (selectionMode) onToggleChecked() else onEnterSelection()
                },
            )
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = model.displayName,
                fontSize = MiuixTheme.textStyles.headline1.fontSize,
                fontWeight = FontWeight.Medium,
                color = if (isSelected && !selectionMode) {
                    MiuixTheme.colorScheme.primary
                } else {
                    MiuixTheme.colorScheme.onSurface
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = model.modelId,
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(top = 6.dp),
            ) {
                capabilityTags(model).forEach { tag ->
                    TagChip(text = tag)
                }
                if (isSelected) {
                    TagChip(text = stringResource(R.string.ui_current_25e74d), tone = TagChipTone.Emphasized)
                }
            }
        }
        Spacer(modifier = Modifier.width(8.dp))
        if (selectionMode) {
            Checkbox(
                state = if (checked) ToggleableState.On else ToggleableState.Off,
                onClick = onToggleChecked,
                enabled = enabled,
            )
        } else {
            IconButton(onClick = onEdit, enabled = enabled) {
                Icon(
                    imageVector = MiuixIcons.Glass.Tune,
                    contentDescription = stringResource(R.string.ui_edit_model_parameters_ba4864),
                    modifier = Modifier.size(22.dp),
                    tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                )
            }
        }
    }
}

@Composable
private fun ModelEditDialog(
    provider: ProviderSetting,
    show: Boolean,
    model: Model,
    isNew: Boolean,
    isSaving: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onDismissFinished: () -> Unit,
    onSubmit: (Model) -> Unit,
    onDelete: (() -> Unit)?,
) {
    val providerProtocol = provider.effectiveProtocol()
    val defaultDisplayName = stringResource(R.string.page_custom_model_25be0f)
    val allowProtocolOverride = provider.supportsModelProtocolOverride()
    var protocolOverrideWire by remember(model.id, isNew) {
        mutableStateOf(model.effectiveApiProtocolOverride?.wireId)
    }
    val protocolOverride = protocolOverrideWire?.let(ApiProtocol::fromWire)
    val effectiveModelProtocol = if (allowProtocolOverride) (protocolOverride ?: providerProtocol) else providerProtocol
    val vertexGemini = effectiveModelProtocol.isVertexAi
    val nativeGemini = effectiveModelProtocol == ApiProtocol.GEMINI_INTERACTIONS || vertexGemini
    val generateContentGemini = effectiveModelProtocol == ApiProtocol.GEMINI_GENERATE_CONTENT
    val initialCapabilities = when {
        vertexGemini -> GeminiModelCapabilities.resolveVertexReasoning(model)
        nativeGemini -> GeminiModelCapabilities.resolveReasoning(model)
        generateContentGemini -> GeminiModelCapabilities.resolveGenerateContentReasoning(model)
        else -> RuntimeConfigRepository.reasoningCapabilities(provider, model)
    }
    val displayNameState = remember(model.id, isNew) { TextFieldState(model.displayName) }
    val modelIdState = remember(model.id, isNew) { TextFieldState(model.modelId) }
    val baseUrlOverrideState = remember(model.id, isNew) {
        TextFieldState(model.normalizedBaseUrlOverride.orEmpty())
    }
    val availableEfforts = when {
        vertexGemini -> GeminiModelCapabilities.requestReasoningCapabilities(modelIdState.text.toString()).supportedEfforts
        nativeGemini -> GeminiModelCapabilities.configurableEfforts
        else -> editableReasoningEfforts
    }
    val contextWindowOverrideTextState = remember(model.id, isNew) {
        // 早先拉取、未写入窗口的模型也带着远端标注，打开编辑时直接预填。
        TextFieldState(
            (model.contextWindowOverride
                ?: model.contextWindow
                ?: ModelMetadataCatalog.resolve(model.modelId)?.contextWindow)
                ?.toString()
                .orEmpty()
        )
    }
    val maxOutputTokensState = remember(model.id, isNew) {
        TextFieldState(model.effectiveMaxOutputTokens?.toString().orEmpty())
    }
    val reasoningFieldState = remember(model.id, isNew) {
        TextFieldState(model.normalizedReasoningField.orEmpty())
    }
    var customBodyJson by remember(model.id, isNew) {
        mutableStateOf(CustomBodyFilter.formatJsonObject(model.customBody))
    }
    var customBodyExpanded by remember(model.id, isNew) {
        mutableStateOf(model.customBody.isNotEmpty())
    }
    val customBodyParsed = remember(customBodyJson) { CustomBodyFilter.parseJsonObject(customBodyJson) }
    var reasoningOverrideActive by remember(model.id, isNew) {
        mutableStateOf(
            model.reasoningOverride != null || model.reasoningCapabilitiesOverride != null
        )
    }
    // 是否免费档由「用户显式标记」优先；没标过就按模型 ID 约定推断，两者都只影响展示与筛选。
    val autoFree = remember(model.id) { model.modelId.isFreeModelId() }
    var markedFree by remember(model.id, isNew) { mutableStateOf(model.freeTier ?: autoFree) }
    var reasoningEnabled by remember(model.id, isNew) {
        mutableStateOf(
            if (nativeGemini) model.reasoningOverride ?: initialCapabilities?.supportedEfforts.orEmpty().isNotEmpty()
            else initialCapabilities != null
        )
    }
    var selectedReasoningEfforts by remember(model.id, isNew) {
        mutableStateOf(
            initialCapabilities
                ?.selectableEfforts
                ?.toSet()
                .orEmpty() + ReasoningEffort.DEFAULT
        )
    }

    val currentModelId = modelIdState.text.toString().trim()
    val detectedMetadata = remember(currentModelId) { ModelMetadataCatalog.resolve(currentModelId) }
    var autoDisplayName by remember(model.id, isNew) { mutableStateOf<String?>(null) }
    var autoFillInitialized by remember(model.id, isNew) { mutableStateOf(false) }
    var autoContextText by remember(model.id, isNew) {
        mutableStateOf(
            if (!isNew && model.contextWindowOverride == null) {
                (model.contextWindow
                    ?: ModelMetadataCatalog.resolve(model.modelId)?.contextWindow)
                    ?.toString()
            } else {
                null
            }
        )
    }
    var autoMaxOutputText by remember(model.id, isNew) {
        mutableStateOf(
            if (!isNew && model.maxOutputTokensOverride == null) {
                model.effectiveMaxOutputTokens?.toString()
            } else {
                null
            }
        )
    }

    fun detectedReasoningCapabilities(): ModelReasoningCapabilities? {
        val id = modelIdState.text.toString().trim()
        if (id.isBlank()) return null
        val idChanged = isNew || id != model.modelId
        val probe = model.copy(
            modelId = id,
            apiProtocolOverride = if (allowProtocolOverride) {
                protocolOverride?.wireId ?: model.apiProtocolOverride
            } else {
                model.apiProtocolOverride
            },
            reasoning = if (idChanged) null else model.reasoning,
            reasoningCapabilities = if (idChanged) null else model.reasoningCapabilities,
            reasoningOverride = null,
            reasoningCapabilitiesOverride = null,
        )
        return RuntimeConfigRepository.reasoningCapabilities(provider, probe)
    }

    LaunchedEffect(currentModelId, effectiveModelProtocol) {
        if (!autoFillInitialized) {
            autoFillInitialized = true
            if (!isNew) return@LaunchedEffect
        }
        val matchesOriginalModel = !isNew && currentModelId == model.modelId

        val suggestedName = if (matchesOriginalModel) {
            model.displayName.takeIf { it.isNotBlank() && it != model.modelId }
        } else {
            detectedMetadata?.displayName?.takeIf { it.isNotBlank() }
        }
        if (suggestedName != null) {
            val currentDisplayName = displayNameState.text.toString()
            if (currentDisplayName.isBlank() || currentDisplayName == defaultDisplayName ||
                currentDisplayName == autoDisplayName
            ) {
                if (currentDisplayName != suggestedName) {
                    displayNameState.setTextAndPlaceCursorAtEnd(suggestedName)
                }
                autoDisplayName = suggestedName
            }
        }

        val suggestedContext = if (matchesOriginalModel) {
            (model.contextWindowOverride
                ?: model.contextWindow
                ?: detectedMetadata?.contextWindow)
                ?.toString()
                .orEmpty()
        } else {
            detectedMetadata?.contextWindow?.toString().orEmpty()
        }
        if (contextWindowOverrideTextState.text.toString().isBlank() ||
            contextWindowOverrideTextState.text.toString() == autoContextText
        ) {
            if (contextWindowOverrideTextState.text.toString() != suggestedContext) {
                contextWindowOverrideTextState.setTextAndPlaceCursorAtEnd(suggestedContext)
            }
            autoContextText = suggestedContext
        }

        val suggestedMaxOutput = if (matchesOriginalModel) {
            model.effectiveMaxOutputTokens?.toString().orEmpty()
        } else {
            detectedMetadata?.maxOutputTokens?.toString().orEmpty()
        }
        if (maxOutputTokensState.text.toString().isBlank() ||
            maxOutputTokensState.text.toString() == autoMaxOutputText
        ) {
            if (maxOutputTokensState.text.toString() != suggestedMaxOutput) {
                maxOutputTokensState.setTextAndPlaceCursorAtEnd(suggestedMaxOutput)
            }
            autoMaxOutputText = suggestedMaxOutput
        }

        if (!reasoningOverrideActive) {
            val capabilities = detectedReasoningCapabilities()
            reasoningEnabled = capabilities != null
            selectedReasoningEfforts = capabilities
                ?.selectableEfforts
                ?.toSet()
                .orEmpty() + ReasoningEffort.DEFAULT
        }
    }

    val reasoningFieldText = reasoningFieldState.text.toString().trim().lowercase()
    val reasoningFieldError = reasoningFieldText.isNotEmpty() &&
        reasoningFieldText !in Model.KNOWN_REASONING_FIELDS
    val contextError = contextWindowInputError(contextWindowOverrideTextState.text.toString())
    val maxOutputText = maxOutputTokensState.text.toString()
    val maxOutputValue = maxOutputText.trim().takeIf(String::isNotEmpty)?.toIntOrNull()
    val maxOutputError = if (maxOutputText.isNotBlank() && (maxOutputValue == null || maxOutputValue <= 0)) {
        stringResource(R.string.provider_i18n_max_output_tokens_invalid)
    } else {
        null
    }
    val rawBaseUrlOverride = baseUrlOverrideState.text.toString().trim()
    val showBaseUrlOverride = protocolOverride != null || rawBaseUrlOverride.isNotEmpty()
    val baseUrlOverrideError = if (
        allowProtocolOverride &&
        rawBaseUrlOverride.isNotEmpty() &&
        !ProviderUrls.isValidHttpBaseUrl(rawBaseUrlOverride)
    ) {
        stringResource(R.string.page_base_url_must_be_a_valid_http_s_address_0e7d58)
    } else {
        null
    }
    val overrideEndpointPreview = if (allowProtocolOverride && showBaseUrlOverride) {
        ProviderUrls.previewInferenceUrl(
            protocol = protocolOverride ?: providerProtocol,
            baseUrl = rawBaseUrlOverride.ifEmpty { provider.baseUrl },
            model = modelIdState.text.toString().trim().ifEmpty { "{model}" },
        )
    } else {
        null
    }

    fun resetAutomaticReasoning() {
        reasoningOverrideActive = false
        val automaticCapabilities = detectedReasoningCapabilities()
        reasoningEnabled = automaticCapabilities != null
        selectedReasoningEfforts = automaticCapabilities
            ?.selectableEfforts
            ?.toSet()
            .orEmpty() + ReasoningEffort.DEFAULT
    }

    fun updated(): Model {
        val savingModelId = modelIdState.text.toString().trim()
        val unchangedExisting = !isNew && savingModelId == model.modelId
        val resolvedMetadata = ModelMetadataCatalog.resolve(savingModelId)
        val contextText = contextWindowOverrideTextState.text.toString().trim()
        val contextInputValue = contextText.takeIf(String::isNotEmpty)?.toInt()
        val baselineContext = if (unchangedExisting) {
            model.contextWindowOverride ?: model.contextWindow ?: resolvedMetadata?.contextWindow
        } else {
            resolvedMetadata?.contextWindow
        }
        val contextOverrideToSave = when {
            contextInputValue == null -> null
            unchangedExisting && model.contextWindowOverride != null -> contextInputValue
            else -> contextInputValue.takeIf { it != baselineContext }
        }
        val baselineMaxOutput = if (unchangedExisting) {
            model.maxOutputTokensOverride ?: model.maxOutputTokens ?: resolvedMetadata?.maxOutputTokens
        } else {
            resolvedMetadata?.maxOutputTokens
        }
        val maxOutputOverrideToSave = when {
            maxOutputValue == null -> null
            unchangedExisting && model.maxOutputTokensOverride != null -> maxOutputValue
            else -> maxOutputValue.takeIf { it != baselineMaxOutput }
        }
        val automaticCapabilities = detectedReasoningCapabilities()
        val baselineCapabilities = automaticCapabilities ?: ModelMetadataCatalog.defaultReasoningCapabilities()
        return model.copy(
            displayName = displayNameState.text.toString().trim(),
            modelId = savingModelId,
            freeTier = when {
                markedFree -> true
                savingModelId.isFreeModelId() -> false
                else -> null
            },
            apiProtocolOverride = if (allowProtocolOverride) protocolOverride?.wireId else model.apiProtocolOverride,
            baseUrlOverride = if (allowProtocolOverride) {
                rawBaseUrlOverride.takeIf(String::isNotEmpty)
            } else {
                model.baseUrlOverride
            },
            contextWindowOverride = contextOverrideToSave,
            maxOutputTokensOverride = maxOutputOverrideToSave,
            reasoningField = reasoningFieldState.text.toString().trim().lowercase()
                .takeIf { it in Model.KNOWN_REASONING_FIELDS },
            reasoningOverride = reasoningEnabled.takeIf { reasoningOverrideActive },
            reasoningCapabilitiesOverride = if (reasoningOverrideActive && reasoningEnabled) {
                val canDisable = !nativeGemini && ReasoningEffort.OFF in selectedReasoningEfforts
                baselineCapabilities.copy(
                    supportedEfforts = availableEfforts.filter { effort ->
                        effort != ReasoningEffort.OFF && effort in selectedReasoningEfforts
                    },
                    defaultEffort = baselineCapabilities.defaultEffort
                        ?.takeIf { it in selectedReasoningEfforts },
                    defaultEnabled = true,
                    mandatory = !canDisable,
                    canDisable = canDisable,
                )
            } else {
                null
            },
            customBody = (customBodyParsed as? CustomBodyFilter.ParseResult.Valid)?.entries ?: model.customBody,
        )
    }

    fun ensureReasoningEffortsSelected() {
        if (selectedReasoningEfforts.none { it != ReasoningEffort.DEFAULT && it != ReasoningEffort.OFF }) {
            val capabilities = detectedReasoningCapabilities()
                ?: ModelMetadataCatalog.defaultReasoningCapabilities()
            selectedReasoningEfforts = capabilities.selectableEfforts.toSet() + ReasoningEffort.DEFAULT
        }
    }

    val dialogTitle = stringResource(if (isNew) R.string.page_add_model_532a64 else R.string.page_edit_model_29e31e)
    val confirmText = stringResource(if (isSaving) R.string.page_saving_d70d42 else R.string.page_save_fadf24)
    val modelIdError = if (vertexGemini && modelIdState.text.isNotBlank() && !GeminiModelCapabilities.isGemini4(modelIdState.text.toString())) {
        stringResource(R.string.provider_i18n_vertex_gemini4_only)
    } else null
    val confirmEnabled = !isSaving &&
        displayNameState.text.isNotBlank() &&
        modelIdState.text.isNotBlank() &&
        modelIdError == null &&
        baseUrlOverrideError == null &&
        contextError == null &&
        maxOutputError == null &&
        !reasoningFieldError &&
        customBodyParsed is CustomBodyFilter.ParseResult.Valid
    val contextValue = contextWindowOverrideTextState.text.toString().toIntOrNull()
    val thinkingTitle = stringResource(
        if (nativeGemini) R.string.provider_i18n_gemini_thinking_levels else R.string.ui_support_thinking_5b9e4c,
    )
    val thinkingSummary = if (nativeGemini) {
        stringResource(R.string.provider_i18n_gemini_thinking_summary)
    } else if (reasoningOverrideActive) {
        stringResource(R.string.page_covered_model_automatic_capabilities_3fa7d4)
    } else {
        stringResource(if (detectedReasoningCapabilities() != null) R.string.provider_auto_reasoning_detected
            else R.string.provider_auto_reasoning_unknown)
    }
    val effortHelp = stringResource(
        when {
            vertexGemini -> R.string.provider_i18n_vertex_effort_help
            nativeGemini -> R.string.provider_i18n_gemini_effort_help
            else -> R.string.ui_only_check_the_ranges_actually_supported_by_the_mode_2c343d
        },
    )

    GlassDialog(
        show = show,
        backdrop = currentGlassOverlayBackdrop(),
        title = dialogTitle,
        onDismissRequest = { if (!isSaving) onDismiss() },
        onDismissFinished = onDismissFinished,
    ) {
        Column {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .modelDialogScrollableBody()
                    .scrollEndHaptic()
                    .verticalScroll(rememberScrollState()),
            ) {
                GlassTextField(
                    state = displayNameState,
                    lineLimits = TextFieldLineLimits.SingleLine,
                    label = stringResource(R.string.ui_display_name_ed16be),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(12.dp))
                GlassTextField(
                    state = modelIdState,
                    lineLimits = TextFieldLineLimits.SingleLine,
                    label = "Model ID",
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Ascii,
                        imeAction = ImeAction.Next,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(12.dp))
                GlassTextField(
                    state = maxOutputTokensState,
                    lineLimits = TextFieldLineLimits.SingleLine,
                    inputTransformation = DecimalDigits,
                    label = stringResource(R.string.provider_i18n_max_output_tokens_label),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Next,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                val maxOutputFootnote = maxOutputError ?: if (maxOutputText.isBlank() && model.maxOutputTokens != null) {
                    stringResource(
                        R.string.provider_i18n_max_output_tokens_fallback,
                        formatCompactTokenCount(model.maxOutputTokens),
                    )
                } else {
                    null
                }
                if (maxOutputFootnote != null) {
                    Text(
                        text = maxOutputFootnote,
                        style = MiuixTheme.textStyles.footnote2,
                        color = if (maxOutputError != null) {
                            StatusError
                        } else {
                            MiuixTheme.colorScheme.onSurfaceVariantSummary
                        },
                        modifier = Modifier.padding(start = 4.dp, top = 8.dp),
                    )
                }
                Spacer(modifier = Modifier.height(12.dp))
                GlassTextField(
                    state = contextWindowOverrideTextState,
                    lineLimits = TextFieldLineLimits.SingleLine,
                    inputTransformation = DecimalDigits,
                    label = stringResource(R.string.ui_context_length_tokens_227860),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Done,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(top = 10.dp),
                ) {
                    contextWindowPresets.forEach { preset ->
                        ChoiceChip(
                            text = formatCompactTokenCount(preset),
                            selected = contextValue == preset,
                            onClick = { contextWindowOverrideTextState.setTextAndPlaceCursorAtEnd(preset.toString()) },
                            enabled = !isSaving,
                        )
                    }
                }
                Text(
                    text = when {
                        contextWindowOverrideTextState.text.isBlank() ->
                            stringResource(R.string.provider_context_window_hint)
                        contextError != null ->
                            stringResource(R.string.provider_context_window_invalid)
                        contextValue != null && contextValue !in contextWindowPresets ->
                            stringResource(R.string.provider_context_window_value, formatCompactTokenCount(contextValue))
                        else -> stringResource(R.string.provider_context_window_usage)
                    },
                    style = MiuixTheme.textStyles.footnote2,
                    color = if (contextError != null && contextWindowOverrideTextState.text.isNotBlank()) {
                        StatusError
                    } else {
                        MiuixTheme.colorScheme.onSurfaceVariantSummary
                    },
                    modifier = Modifier.padding(start = 4.dp, top = 8.dp),
                )
                if (allowProtocolOverride) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = stringResource(R.string.provider_i18n_model_protocol_title),
                        style = MiuixTheme.textStyles.body1,
                        color = MiuixTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(top = 8.dp),
                    ) {
                        ChoiceChip(
                            text = stringResource(R.string.provider_i18n_model_protocol_inherit),
                            selected = protocolOverride == null,
                            onClick = {
                                protocolOverrideWire = null
                                baseUrlOverrideState.setTextAndPlaceCursorAtEnd("")
                            },
                            enabled = !isSaving,
                        )
                        ApiProtocol.MODEL_OVERRIDABLE.forEach { protocol ->
                            ChoiceChip(
                                text = protocol.shortLabel,
                                selected = protocolOverride == protocol,
                                onClick = { protocolOverrideWire = protocol.wireId },
                                enabled = !isSaving,
                            )
                        }
                    }
                    if (showBaseUrlOverride) {
                        Spacer(modifier = Modifier.height(12.dp))
                        GlassTextField(
                            state = baseUrlOverrideState,
                            lineLimits = TextFieldLineLimits.SingleLine,
                            label = stringResource(R.string.provider_i18n_model_base_url_override_label),
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Uri,
                                imeAction = ImeAction.Done,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (baseUrlOverrideError != null) {
                            Text(
                                text = baseUrlOverrideError,
                                style = MiuixTheme.textStyles.footnote2,
                                color = StatusError,
                                modifier = Modifier.padding(start = 4.dp, top = 8.dp),
                            )
                        } else {
                            overrideEndpointPreview?.let { preview ->
                                Text(
                                    text = "POST $preview",
                                    style = MiuixTheme.textStyles.footnote2.copy(fontFamily = FontFamily.Monospace),
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    softWrap = true,
                                    modifier = Modifier.padding(start = 4.dp, top = 8.dp),
                                )
                            }
                        }
                    } else {
                        Text(
                            text = stringResource(
                                R.string.provider_i18n_model_protocol_inherit_hint,
                                providerProtocol.displayName,
                            ),
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.padding(start = 4.dp, top = 8.dp),
                        )
                    }
                }
                if (reasoningEnabled) {
                    Spacer(modifier = Modifier.height(12.dp))
                    GlassTextField(
                        state = reasoningFieldState,
                        lineLimits = TextFieldLineLimits.SingleLine,
                        label = stringResource(R.string.provider_i18n_reasoning_field_label),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Ascii,
                            imeAction = ImeAction.Next,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (reasoningFieldError) {
                        Text(
                            text = stringResource(R.string.provider_i18n_reasoning_field_invalid),
                            style = MiuixTheme.textStyles.footnote2,
                            color = StatusError,
                            modifier = Modifier.padding(start = 4.dp, top = 8.dp),
                        )
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
                ProviderCustomBodySection(
                    customBodyJson = customBodyJson,
                    onCustomBodyJsonChange = { customBodyJson = it },
                    expanded = customBodyExpanded,
                    onExpandedChange = { customBodyExpanded = it },
                    summary = stringResource(R.string.provider_i18n_custom_body_model_summary),
                    thinkingEnabled = reasoningEnabled,
                    enabled = !isSaving,
                )
                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(enabled = !isSaving) { markedFree = !markedFree }
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.provider_free_tier_toggle),
                            style = MiuixTheme.textStyles.body1,
                            color = MiuixTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = stringResource(R.string.provider_free_tier_summary),
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Switch(
                        checked = markedFree,
                        onCheckedChange = { markedFree = it },
                        enabled = !isSaving,
                    )
                }
                Spacer(modifier = Modifier.height(16.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(enabled = !isSaving) {
                            reasoningOverrideActive = true
                            reasoningEnabled = !reasoningEnabled
                            if (reasoningEnabled) ensureReasoningEffortsSelected()
                        }
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = thinkingTitle,
                            style = MiuixTheme.textStyles.body1,
                            color = MiuixTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = thinkingSummary,
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Switch(
                        checked = reasoningEnabled,
                        onCheckedChange = { enabled ->
                            reasoningOverrideActive = true
                            reasoningEnabled = enabled
                            if (enabled) ensureReasoningEffortsSelected()
                        },
                        enabled = !isSaving,
                    )
                }
                if (reasoningEnabled) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(top = 10.dp),
                    ) {
                        availableEfforts.forEach { effort ->
                            val checked = effort in selectedReasoningEfforts
                            ChoiceChip(
                                text = effort.displayName,
                                selected = checked,
                                onClick = {
                                    reasoningOverrideActive = true
                                    selectedReasoningEfforts = if (checked) {
                                        selectedReasoningEfforts - effort
                                    } else {
                                        selectedReasoningEfforts + effort
                                    }
                                },
                                enabled = !isSaving,
                            )
                        }
                    }
                }
                Text(
                    text = effortHelp,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(start = 4.dp, top = 8.dp),
                )
                (modelIdError ?: error)?.let { message ->
                    Text(
                        text = message,
                        style = MiuixTheme.textStyles.footnote2,
                        color = StatusError,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                if (reasoningOverrideActive || onDelete != null) {
                    Row(
                        modifier = Modifier.padding(top = 4.dp).offset(x = (-4).dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (reasoningOverrideActive) {
                            Text(
                                text = stringResource(R.string.ui_restore_automatic_8d4e1e),
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.primary,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable(
                                        enabled = !isSaving,
                                        onClick = ::resetAutomaticReasoning,
                                    )
                                    .padding(horizontal = 8.dp, vertical = 10.dp),
                            )
                        }
                        onDelete?.let { delete ->
                            Text(
                                text = stringResource(R.string.ui_delete_model_cf24da),
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.error,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable(enabled = !isSaving, onClick = delete)
                                    .padding(horizontal = 8.dp, vertical = 10.dp),
                            )
                        }
                    }
                }
            }
            DialogActions(
                confirmText = confirmText,
                confirmEnabled = confirmEnabled,
                cancelEnabled = !isSaving,
                onCancel = onDismiss,
                onConfirm = { onSubmit(updated()) },
                modifier = Modifier.padding(top = 16.dp),
            )
        }
    }
}

@Composable
private fun capabilityTags(model: Model): List<String> = buildList {
    add(
        model.effectiveContextWindow?.let { contextWindow ->
            stringResource(
                R.string.provider_context_tag,
                formatCompactTokenCount(contextWindow),
            )
        } ?: stringResource(R.string.page_context_unknown_b6ae7b)
    )
    if (model.supportsReasoning) add(stringResource(R.string.page_support_thinking_5b9e4c))
}

/**
 * 远端同步把本地模型删掉时，在结果提示后面补一行条数：只显示"已同步"会让用户以为模型凭空消失。
 */
private fun removedModelsNotice(
    context: android.content.Context,
    sync: io.github.mangi.eta.data.repository.RemoteModelSyncResult,
): String = if (sync.applied && sync.removedCount > 0) {
    "\n" + context.getString(R.string.provider_models_removed_notice, sync.removedCount)
} else {
    ""
}
