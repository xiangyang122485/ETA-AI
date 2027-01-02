package io.github.mangi.eta.ui.screens.knowledge

import top.yukonga.miuix.kmp.icon.symbol.Document
import android.content.Context
import top.yukonga.miuix.kmp.icon.MiuixIcons
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.knowledge.KnowledgeDocument
import io.github.mangi.eta.agent.knowledge.KnowledgeFormat
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.KnowledgeParsers
import io.github.mangi.eta.ui.components.EtaPreference
import io.github.mangi.eta.ui.components.EtaPreferenceDefaults
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaPreferenceGroupTitle
import io.github.mangi.eta.ui.components.EtaPreferenceIcon
import io.github.mangi.eta.ui.components.EtaSwitchPreference
import io.github.mangi.eta.ui.components.EtaTextButton
import io.github.mangi.eta.ui.components.EtaWindowDialog
import io.github.mangi.eta.ui.components.ListEmptyState
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.FooterHint
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.model.AgentKnowledgeAction
import io.github.mangi.eta.ui.model.AgentKnowledgeUiState
import kotlinx.coroutines.flow.MutableStateFlow
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val CardHorizontalPadding = 16.dp

@Composable
internal fun AgentKnowledgeScreen(
    state: AgentKnowledgeUiState,
    onAction: (AgentKnowledgeAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var pendingDelete by remember { mutableStateOf<KnowledgeDocument?>(null) }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            onAction(
                AgentKnowledgeAction.ImportFile(
                    uri = uri.toString(),
                    displayName = queryDisplayName(context, uri) ?: uri.lastPathSegment.orEmpty(),
                    mime = context.contentResolver.getType(uri),
                ),
            )
        }
    }

    ScaffoldPage(
        title = stringResource(R.string.route_knowledge),
        onBack = { onAction(AgentKnowledgeAction.NavigateBack) },
        modifier = modifier,
        actions = {
            if (state.isImporting) {
                Box(modifier = Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                    InfiniteProgressIndicator(size = 20.dp)
                }
            } else {
                IconButton(onClick = { filePicker.launch(arrayOf("*/*")) }, enabled = !state.isLoading) {
                    Icon(Icons.Rounded.Add, contentDescription = stringResource(R.string.knowledge_import))
                }
            }
            IconButton(onClick = { onAction(AgentKnowledgeAction.Refresh) }, enabled = !state.isLoading) {
                Icon(Icons.Rounded.Refresh, contentDescription = stringResource(R.string.knowledge_refresh))
            }
        },
    ) {
        item(key = "settings") {
            EtaPreferenceGroup(
                modifier = Modifier
                    .padding(horizontal = CardHorizontalPadding)
                    .padding(top = 8.dp),
            ) {
                EtaSwitchPreference(
                    title = stringResource(R.string.knowledge_enable_title),
                    summary = stringResource(R.string.knowledge_enable_summary),
                    checked = state.enabled,
                    enabled = !state.isLoading,
                    startAction = { EtaPreferenceIcon(Icons.AutoMirrored.Rounded.MenuBook, tint = MiuixTheme.colorScheme.primary) },
                    onCheckedChange = { onAction(AgentKnowledgeAction.ToggleEnabled(it)) },
                )
                EtaPreferenceDivider()
                EtaPreference(
                    title = stringResource(R.string.knowledge_usage_title),
                    summary = stringResource(
                        R.string.knowledge_usage_summary,
                        state.documents.size,
                        formatBytes(state.usageBytes),
                        formatBytes(state.maxBytes),
                    ),
                )
            }
        }

        item(key = "parser") {
            KnowledgeParserSection(state = state, onAction = onAction)
        }

        if (state.isLoading && state.documents.isEmpty()) {
            item(key = "loading") {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 40.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    InfiniteProgressIndicator(size = 24.dp)
                }
            }
        } else if (state.documents.isEmpty()) {
            item(key = "empty") {
                ListEmptyState(
                    title = stringResource(R.string.knowledge_empty_title),
                    summary = stringResource(R.string.knowledge_empty_summary),
                    icon = MiuixIcons.Symbol.Document,
                )
            }
        } else {
            if (state.pendingDocuments.isNotEmpty()) {
                item(key = "pending-title") {
                    EtaPreferenceGroupTitle(text = stringResource(R.string.knowledge_pending_title))
                }
                item(key = "pending") {
                    EtaPreferenceGroup(modifier = Modifier.padding(horizontal = CardHorizontalPadding)) {
                        state.pendingDocuments.forEachIndexed { index, document ->
                            if (index > 0) EtaPreferenceDivider()
                            EtaPreference(
                                title = document.title,
                                summary = document.notes.joinToString(" · ").ifBlank { document.sourceLocator },
                                startAction = { EtaPreferenceIcon(formatIcon(document.format)) },
                                bottomAction = {
                                    Box(modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                                        ) {
                                            EtaTextButton(
                                                text = stringResource(R.string.knowledge_ignore),
                                                enabled = !state.isLoading,
                                                onClick = { onAction(AgentKnowledgeAction.Delete(document.id)) },
                                            )
                                            EtaTextButton(
                                                text = stringResource(R.string.knowledge_confirm),
                                                enabled = !state.isLoading,
                                                onClick = { onAction(AgentKnowledgeAction.Confirm(document.id)) },
                                            )
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }

            item(key = "active-title") {
                EtaPreferenceGroupTitle(text = stringResource(R.string.knowledge_active_title))
            }
            if (state.activeDocuments.isEmpty()) {
                item(key = "active-empty") {
                    EtaPreferenceGroup(modifier = Modifier.padding(horizontal = CardHorizontalPadding)) {
                        EtaPreference(summary = stringResource(R.string.knowledge_active_empty))
                    }
                }
            } else {
                item(key = "active") {
                    EtaPreferenceGroup(
                        modifier = Modifier
                            .padding(horizontal = CardHorizontalPadding)
                            .padding(bottom = EtaPreferenceDefaults.GroupSpacing),
                    ) {
                        state.activeDocuments.forEachIndexed { index, document ->
                            if (index > 0) EtaPreferenceDivider()
                            EtaPreference(
                                title = document.title,
                                summary = stringResource(
                                    R.string.knowledge_document_summary,
                                    formatLabel(document.format),
                                    formatBytes(document.sizeBytes),
                                    document.chunkCount,
                                ),
                                startAction = { EtaPreferenceIcon(formatIcon(document.format)) },
                                endActions = {
                                    IconButton(onClick = { pendingDelete = document }, enabled = !state.isLoading) {
                                        Icon(
                                            imageVector = Icons.Rounded.DeleteOutline,
                                            contentDescription = stringResource(R.string.knowledge_delete),
                                            modifier = Modifier.size(18.dp),
                                            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                        )
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    pendingDelete?.let { document ->
        val delete = {
            onAction(AgentKnowledgeAction.Delete(document.id))
            pendingDelete = null
        }
        val cancel = { pendingDelete = null }
        EtaWindowDialog(
            show = true,
            title = stringResource(R.string.knowledge_delete_title),
            summary = stringResource(R.string.knowledge_delete_summary, document.title),
            onDismissRequest = cancel,
        ) {
            DialogActions(
                confirmText = stringResource(R.string.knowledge_delete),
                cancelText = stringResource(R.string.action_cancel),
                destructive = true,
                onCancel = cancel,
                onConfirm = delete,
            )
        }
    }

    state.notice?.let { notice ->
        EtaWindowDialog(
            show = true,
            title = stringResource(R.string.route_knowledge),
            summary = notice,
            onDismissRequest = { onAction(AgentKnowledgeAction.DismissNotice) },
        ) {
            EtaTextButton(
                text = stringResource(R.string.ui_knew_cb63c6),
                onClick = { onAction(AgentKnowledgeAction.DismissNotice) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun KnowledgeParserSection(
    state: AgentKnowledgeUiState,
    onAction: (AgentKnowledgeAction) -> Unit,
) {
    val host = remember { EtaKernel.pluginHost() }
    val revisionFlow = remember(host) { host?.surfaceRevision ?: MutableStateFlow(0L) }
    val revision by revisionFlow.collectAsState()
    val providers = remember(host, revision) { KnowledgeParsers.active() }
    val labels = buildList {
        add(stringResource(R.string.knowledge_parser_none))
        providers.forEach { add(it.label) }
    }
    val selectedIndex = providers.indexOfFirst { it.key == state.parserKey }
        .let { if (it >= 0) it + 1 else 0 }
    Column {
        Card(
            modifier = Modifier
                .padding(horizontal = CardHorizontalPadding)
                .padding(top = 8.dp),
        ) {
            GlassDropdownPreference(
                title = stringResource(R.string.knowledge_parser_title),
                items = labels,
                selectedIndex = selectedIndex,
                backdrop = currentGlassOverlayBackdrop(),
                onSelectedIndexChange = { index ->
                    if (index == 0) {
                        onAction(AgentKnowledgeAction.SetParserKey(""))
                    } else {
                        providers.getOrNull(index - 1)?.let { provider ->
                            onAction(AgentKnowledgeAction.SetParserKey(provider.key))
                        }
                    }
                },
            )
        }
        when {
            providers.isEmpty() -> FooterHint(
                text = stringResource(R.string.knowledge_parser_empty),
                modifier = Modifier.padding(horizontal = CardHorizontalPadding, vertical = 8.dp),
            )
            state.parserKey.isNotBlank() && selectedIndex == 0 -> FooterHint(
                text = stringResource(R.string.knowledge_parser_missing),
                modifier = Modifier.padding(horizontal = CardHorizontalPadding, vertical = 8.dp),
            )
            selectedIndex > 0 -> FooterHint(
                text = stringResource(R.string.knowledge_parser_note),
                modifier = Modifier.padding(horizontal = CardHorizontalPadding, vertical = 8.dp),
            )
        }
    }
}

@Composable
private fun formatLabel(format: KnowledgeFormat): String = stringResource(
    when (format) {
        KnowledgeFormat.Pdf -> R.string.knowledge_format_pdf
        KnowledgeFormat.Word -> R.string.knowledge_format_word
        KnowledgeFormat.Presentation -> R.string.knowledge_format_presentation
        KnowledgeFormat.Spreadsheet -> R.string.knowledge_format_spreadsheet
        KnowledgeFormat.Text -> R.string.knowledge_format_text
        KnowledgeFormat.Webpage -> R.string.knowledge_format_webpage
    },
)

private fun formatIcon(format: KnowledgeFormat) = when (format) {
    KnowledgeFormat.Webpage -> Icons.Rounded.Link
    else -> Icons.AutoMirrored.Rounded.InsertDriveFile
}

private fun queryDisplayName(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
}.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }

private fun formatBytes(bytes: Long): String = when {
    bytes < 1_024 -> "$bytes B"
    bytes < 1_024 * 1_024 -> "%.1f KiB".format(bytes / 1_024.0)
    bytes % (1_024 * 1_024) == 0L -> "${bytes / (1_024 * 1_024)} MiB"
    else -> "%.2f MiB".format(bytes / (1_024.0 * 1_024.0))
}