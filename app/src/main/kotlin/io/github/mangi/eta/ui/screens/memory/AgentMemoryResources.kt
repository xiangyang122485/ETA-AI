package io.github.mangi.eta.ui.screens.memory

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Link
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.memory.MemoryArchiveStore
import io.github.mangi.eta.agent.memory.MemoryResourcePolicy
import io.github.mangi.eta.agent.memory.MemoryResourceType
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.model.AgentMemoryAction
import io.github.mangi.eta.ui.model.AgentMemoryUiState
import io.github.mangi.eta.ui.model.MemoryResourceUi
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog

@Composable
internal fun MemoryResourcesCard(
    state: AgentMemoryUiState,
    onAction: (AgentMemoryAction) -> Unit,
    modifier: Modifier = Modifier,
    maxExpandedHeight: Dp = 340.dp,
) {
    val colors = MiuixTheme.colorScheme
    var expanded by rememberSaveable { mutableStateOf(false) }
    var showForm by rememberSaveable { mutableStateOf(false) }
    var removeTarget by remember { mutableStateOf<MemoryResourceUi?>(null) }
    val total = state.resources.size + state.pendingResources.size

    LaunchedEffect(state.pendingResources.size) {
        if (state.pendingResources.isNotEmpty()) expanded = true
    }

    val body: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit = {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(start = 16.dp, end = 10.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Rounded.AttachFile,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = colors.primary,
            )
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(R.string.memory_resources_title),
                        style = MiuixTheme.textStyles.body2,
                        fontWeight = FontWeight.Medium,
                        color = colors.onSurface,
                    )
                    if (state.pendingResources.isNotEmpty()) {
                        Spacer(Modifier.width(6.dp))
                        Box(
                            modifier = Modifier
                                .squircleSurface(color = colors.primary, cornerRadius = 8.dp)
                                .padding(horizontal = 6.dp, vertical = 1.dp),
                        ) {
                            Text(
                                text = state.pendingResources.size.toString(),
                                style = MiuixTheme.textStyles.footnote2,
                                color = colors.onPrimary,
                            )
                        }
                    }
                }
                Text(
                    text = stringResource(
                        R.string.memory_resources_count,
                        total,
                        formatResourceBytes(state.resourceBytes),
                        formatResourceBytes(state.resourceLimitBytes),
                    ),
                    style = MiuixTheme.textStyles.footnote2,
                    color = colors.onSurfaceVariantSummary,
                )
            }
            if (state.resourcesLoading) {
                InfiniteProgressIndicator(size = 18.dp)
            } else {
                ResourceTextButton(
                    text = stringResource(if (showForm) R.string.memory_resources_cancel else R.string.memory_resources_add),
                    enabled = true,
                    primary = !showForm,
                ) {
                    showForm = !showForm
                    if (showForm) expanded = true
                }
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(0.5.dp)
                .background(colors.dividerLine),
        )
        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = maxExpandedHeight)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.memory_resources_summary),
                    style = MiuixTheme.textStyles.footnote1,
                    color = colors.onSurfaceVariantSummary,
                )
                if (!state.enabled) {
                    Text(
                        text = stringResource(R.string.memory_resources_turn_on_hint),
                        style = MiuixTheme.textStyles.footnote1,
                        color = colors.error,
                    )
                }
                AnimatedVisibility(
                    visible = showForm,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically(),
                ) {
                    MemoryResourceForm(
                        enabled = !state.resourcesLoading,
                        resourceTotal = total,
                        onSubmit = { reason, type, uri, link, name ->
                            onAction(AgentMemoryAction.AddResource(reason, type, uri, link, name))
                        },
                        onAdded = { showForm = false },
                    )
                }
                if (state.pendingResources.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.memory_resources_pending_title),
                        style = MiuixTheme.textStyles.footnote1,
                        fontWeight = FontWeight.Medium,
                        color = colors.onSurface,
                    )
                    Text(
                        text = stringResource(R.string.memory_resources_pending_hint),
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceVariantSummary,
                    )
                    state.pendingResources.forEach { resource ->
                        PendingResourceRow(
                            resource = resource,
                            enabled = !state.resourcesLoading,
                            onConfirm = { onAction(AgentMemoryAction.ConfirmResource(resource.id)) },
                            onIgnore = { onAction(AgentMemoryAction.IgnoreResource(resource.id)) },
                        )
                    }
                }
                if (state.resources.isEmpty() && state.pendingResources.isEmpty()) {
                    Text(
                        text = stringResource(R.string.memory_resources_empty),
                        style = MiuixTheme.textStyles.footnote1,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
                state.resources.forEach { resource ->
                    ActiveResourceRow(
                        resource = resource,
                        enabled = !state.resourcesLoading,
                        onRemove = { removeTarget = resource },
                    )
                }
            }
        }
    }

    Card(modifier = modifier.fillMaxWidth(), insideMargin = PaddingValues(0.dp)) {
        body()
    }

    removeTarget?.let { target ->
        val dismiss = { removeTarget = null }
        WindowDialog(
            show = true,
            title = stringResource(R.string.memory_resources_remove_title),
            summary = stringResource(R.string.memory_resources_remove_message),
            onDismissRequest = dismiss,
        ) {
            DialogActions(
                confirmText = stringResource(R.string.memory_resources_remove),
                destructive = true,
                onCancel = dismiss,
                onConfirm = {
                    removeTarget = null
                    onAction(AgentMemoryAction.RemoveResource(target.id))
                },
            )
        }
    }
}

@Composable
private fun PendingResourceRow(
    resource: MemoryResourceUi,
    enabled: Boolean,
    onConfirm: () -> Unit,
    onIgnore: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .squircleSurface(color = colors.surfaceContainerHigh, cornerRadius = 12.dp)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        ResourceHeading(resource = resource)
        Text(
            text = resource.reason,
            style = MiuixTheme.textStyles.footnote1,
            color = colors.onSurfaceVariantSummary,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ResourceTextButton(
                text = stringResource(R.string.memory_resources_ignore),
                enabled = enabled,
                primary = false,
                onClick = onIgnore,
            )
            ResourceTextButton(
                text = stringResource(R.string.memory_resources_confirm),
                enabled = enabled,
                primary = true,
                onClick = onConfirm,
            )
        }
    }
}

@Composable
private fun ActiveResourceRow(
    resource: MemoryResourceUi,
    enabled: Boolean,
    onRemove: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .squircleSurface(color = colors.surfaceContainerHigh, cornerRadius = 12.dp)
            .padding(start = 12.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ResourceTypeIcon(resource = resource)
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = resource.title.ifBlank { resourceTypeLabel(resource.type) },
                    style = MiuixTheme.textStyles.footnote1,
                    fontWeight = FontWeight.Medium,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (resource.missing) {
                    Spacer(Modifier.width(6.dp))
                    Row(
                        modifier = Modifier
                            .squircleSurface(color = colors.error, cornerRadius = 6.dp)
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ErrorOutline,
                            contentDescription = null,
                            modifier = Modifier.size(10.dp),
                            tint = colors.onPrimary,
                        )
                        Spacer(Modifier.width(2.dp))
                        Text(
                            text = stringResource(R.string.memory_resources_missing),
                            style = MiuixTheme.textStyles.footnote2,
                            color = colors.onPrimary,
                        )
                    }
                }
            }
            Text(
                text = resource.reason,
                style = MiuixTheme.textStyles.footnote2,
                color = colors.onSurfaceVariantSummary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = onRemove, enabled = enabled) {
            Icon(
                imageVector = Icons.Rounded.DeleteOutline,
                contentDescription = stringResource(R.string.memory_resources_remove),
                modifier = Modifier.size(18.dp),
                tint = if (enabled) colors.onSurfaceVariantSummary else colors.disabledOnSurface,
            )
        }
    }
}

@Composable
private fun MemoryResourceForm(
    enabled: Boolean,
    resourceTotal: Int,
    onSubmit: (String, MemoryResourceType, String?, String?, String?) -> Unit,
    onAdded: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val context = LocalContext.current
    var typeName by rememberSaveable { mutableStateOf(MemoryResourceType.Image.name) }
    val type = MemoryResourceType.entries.firstOrNull { it.name == typeName } ?: MemoryResourceType.Image
    var reason by rememberSaveable { mutableStateOf("") }
    var pickedUri by rememberSaveable { mutableStateOf<String?>(null) }
    var pickedName by rememberSaveable { mutableStateOf<String?>(null) }
    var link by rememberSaveable { mutableStateOf("") }
    var submittedTotal by remember { mutableStateOf<Int?>(null) }

    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            pickedUri = uri.toString()
            pickedName = queryDisplayName(context, uri)
        }
    }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            pickedUri = uri.toString()
            pickedName = queryDisplayName(context, uri)
        }
    }

    val resourceReady = if (type == MemoryResourceType.Link) link.isNotBlank() else pickedUri != null
    val reasonReady = reason.count { !it.isWhitespace() } >= MemoryResourcePolicy.MIN_DESCRIPTION_CHARS
    val canSubmit = enabled && reasonReady && resourceReady

    // 添加成功后条目数会变；表单只在此时收起并清空。失败时条目数不变，用户写好的说明还留在框里。
    LaunchedEffect(resourceTotal) {
        val expected = submittedTotal ?: return@LaunchedEffect
        if (resourceTotal != expected) {
            submittedTotal = null
            reason = ""
            pickedUri = null
            pickedName = null
            link = ""
            onAdded()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 2.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier
                .squircleSurface(color = colors.surfaceContainerHigh, cornerRadius = 12.dp)
                .padding(3.dp),
        ) {
            MemoryResourceType.entries.forEach { option ->
                val selected = option == type
                Box(
                    modifier = Modifier
                        .squircleSurface(
                            color = if (selected) colors.surface else colors.surfaceContainerHigh,
                            cornerRadius = 9.dp,
                        )
                        .clickable(enabled = enabled && !selected) {
                            typeName = option.name
                        }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = resourceTypeLabel(option),
                        style = MiuixTheme.textStyles.footnote1,
                        fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                        color = if (selected) colors.onSurface else colors.onSurfaceVariantSummary,
                    )
                }
            }
        }
        FormField(
            value = reason,
            onValueChange = { reason = it.take(MemoryArchiveStore.MAX_ENTRY_TEXT_CHARS) },
            hint = stringResource(R.string.memory_resources_reason_hint),
            label = stringResource(R.string.memory_resources_reason_label),
            enabled = enabled,
            singleLine = false,
        )
        if (type == MemoryResourceType.Link) {
            FormField(
                value = link,
                onValueChange = { link = it },
                hint = stringResource(R.string.memory_resources_link_hint),
                label = null,
                enabled = enabled,
                singleLine = true,
            )
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ResourceTextButton(
                    text = stringResource(
                        if (type == MemoryResourceType.Image) {
                            R.string.memory_resources_pick_image
                        } else {
                            R.string.memory_resources_pick_file
                        },
                    ),
                    enabled = enabled,
                    primary = false,
                ) {
                    if (type == MemoryResourceType.Image) {
                        imagePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    } else {
                        filePicker.launch(arrayOf("*/*"))
                    }
                }
                Text(
                    text = pickedName?.let { stringResource(R.string.memory_resources_chosen, it) }
                        ?: stringResource(R.string.memory_resources_empty_pick),
                    style = MiuixTheme.textStyles.footnote2,
                    color = colors.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            ResourceTextButton(
                text = stringResource(R.string.memory_resources_save),
                enabled = canSubmit,
                primary = true,
            ) {
                submittedTotal = resourceTotal
                onSubmit(
                    reason.trim(),
                    type,
                    pickedUri.takeIf { type != MemoryResourceType.Link },
                    link.trim().takeIf { type == MemoryResourceType.Link && it.isNotEmpty() },
                    pickedName,
                )
            }
        }
    }
}

@Composable
private fun FormField(
    value: String,
    onValueChange: (String) -> Unit,
    hint: String,
    label: String?,
    enabled: Boolean,
    singleLine: Boolean,
) {
    val colors = MiuixTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (label != null) {
            Text(
                text = label,
                style = MiuixTheme.textStyles.footnote2,
                color = colors.onSurfaceVariantSummary,
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .squircleSurface(color = colors.surfaceContainerHigh, cornerRadius = 10.dp)
                .padding(horizontal = 10.dp, vertical = 9.dp),
        ) {
            if (value.isEmpty()) {
                Text(
                    text = hint,
                    style = MiuixTheme.textStyles.footnote1,
                    color = colors.onSurfaceVariantSummary,
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                enabled = enabled,
                textStyle = MiuixTheme.textStyles.footnote1.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                singleLine = singleLine,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun ResourceHeading(resource: MemoryResourceUi) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        ResourceTypeIcon(resource = resource)
        Spacer(Modifier.width(8.dp))
        Text(
            text = resource.title.ifBlank { resourceTypeLabel(resource.type) },
            style = MiuixTheme.textStyles.footnote1,
            fontWeight = FontWeight.Medium,
            color = MiuixTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        resource.sizeBytes?.let { size ->
            Text(
                text = formatResourceBytes(size),
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}

@Composable
private fun ResourceTypeIcon(resource: MemoryResourceUi) {
    val colors = MiuixTheme.colorScheme
    Box(
        modifier = Modifier
            .size(28.dp)
            .background(colors.surface, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = when (resource.type) {
                MemoryResourceType.Image -> Icons.Rounded.Image
                MemoryResourceType.File -> Icons.AutoMirrored.Rounded.InsertDriveFile
                MemoryResourceType.Link -> Icons.Rounded.Link
            },
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = colors.primary,
        )
    }
}

@Composable
private fun ResourceTextButton(
    text: String,
    enabled: Boolean,
    primary: Boolean,
    onClick: () -> Unit,
) {
    TextButton(
        text = text,
        enabled = enabled,
        onClick = onClick,
        minHeight = 32.dp,
        insideMargin = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
        colors = if (primary) ButtonDefaults.textButtonColorsPrimary() else ButtonDefaults.textButtonColors(),
    )
}

@Composable
private fun resourceTypeLabel(type: MemoryResourceType): String = stringResource(
    when (type) {
        MemoryResourceType.Image -> R.string.memory_resources_type_image
        MemoryResourceType.File -> R.string.memory_resources_type_file
        MemoryResourceType.Link -> R.string.memory_resources_type_link
    },
)

private fun queryDisplayName(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
}.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }

private fun formatResourceBytes(bytes: Long): String = when {
    bytes < 1_024 -> "$bytes B"
    bytes < 1_024 * 1_024 -> "%.1f KiB".format(bytes / 1_024.0)
    bytes % (1_024 * 1_024) == 0L -> "${bytes / (1_024 * 1_024)} MiB"
    else -> "%.2f MiB".format(bytes / (1_024.0 * 1_024.0))
}