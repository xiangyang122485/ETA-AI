package io.github.mangi.eta.ui.screens.tools

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.data.model.WebHttpMethod
import io.github.mangi.eta.data.model.WebToolBackend
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.WebFetchProviders
import io.github.mangi.eta.plugin.WebSearchProviders
import kotlinx.coroutines.flow.MutableStateFlow
import io.github.mangi.eta.ui.components.FooterHint
import io.github.mangi.eta.ui.components.ListEmptyState
import io.github.mangi.eta.ui.components.SettingsTextField
import io.github.mangi.eta.ui.components.StatusError
import io.github.mangi.eta.ui.components.StatusSuccess
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 「联网与搜索」页内嵌的网页工具配置：服务选择、DeepSeek、自定义搜索/抓取与保存。
 *
 * 原本是独立的二级页面，与「联网与搜索」的链接设置重复占两个入口；现在直接并进一页。
 */
internal fun LazyListScope.webToolsSettingsItems(store: WebToolsSettingsStore) {
    val settings = store.settings
    val usesDeepSeek = settings.searchBackend == WebToolBackend.DEEPSEEK ||
        settings.fetchBackend == WebToolBackend.DEEPSEEK

    if (!store.loaded) {
        item(key = "web_tools_loading") { WebToolsLoadingState(store.message) }
        return
    }
    item(key = "web_tools_service") {
        val usesRemote = settings.searchBackend != WebToolBackend.BUILTIN ||
            settings.fetchBackend != WebToolBackend.BUILTIN
        val searchBackendLabels = WebToolBackend.entries.map { it.searchLabel() }
        val fetchBackendLabels = WebToolBackend.entries.map { it.fetchLabel() }
        Column {
            SmallTitle(stringResource(R.string.web_tools_group_service))
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                val backdrop = currentGlassOverlayBackdrop()
                GlassDropdownPreference(
                    title = stringResource(R.string.web_tools_search_service),
                    items = searchBackendLabels,
                    selectedIndex = settings.searchBackend.ordinal,
                    backdrop = backdrop,
                    onSelectedIndexChange = { index ->
                        WebToolBackend.entries.getOrNull(index)?.let {
                            store.edit(settings.copy(searchBackend = it))
                        }
                    },
                )
                GlassDropdownPreference(
                    title = stringResource(R.string.web_tools_fetch_service),
                    items = fetchBackendLabels,
                    selectedIndex = settings.fetchBackend.ordinal,
                    backdrop = backdrop,
                    onSelectedIndexChange = { index ->
                        WebToolBackend.entries.getOrNull(index)?.let {
                            store.edit(settings.copy(fetchBackend = it))
                        }
                    },
                )
            }
            if (usesRemote) {
                WebToolsNote(stringResource(R.string.web_tools_overview_remote_note))
            }
            WebToolsSearchPluginSection(store)
            WebToolsFetchPluginSection(store)
        }
    }
    if (usesDeepSeek) {
        item(key = "web_tools_deepseek") {
            DeepSeekWebSection(store)
        }
    }
    if (settings.searchBackend == WebToolBackend.CUSTOM) {
        item(key = "web_tools_custom_search") {
            CustomSearchSection(store)
        }
    }
    if (settings.fetchBackend == WebToolBackend.CUSTOM) {
        item(key = "web_tools_custom_fetch") {
            CustomFetchSection(store)
        }
    }
    item(key = "web_tools_save") {
        WebToolsSaveBlock(store)
    }
}

@Composable
private fun WebToolsFetchPluginSection(store: WebToolsSettingsStore) {
    val settings = store.settings
    val host = remember { EtaKernel.pluginHost() }
    val revisionFlow = remember(host) { host?.surfaceRevision ?: MutableStateFlow(0L) }
    val revision by revisionFlow.collectAsState()
    val providers = remember(host, revision) { WebFetchProviders.active() }
    val labels = buildList {
        add(stringResource(R.string.web_tools_fetch_plugin_none))
        providers.forEach { add(it.label) }
    }
    val selectedIndex = providers.indexOfFirst { it.key == settings.fetchPluginKey }
        .let { if (it >= 0) it + 1 else 0 }
    Column {
        Card(
            modifier = Modifier
                .padding(horizontal = 12.dp)
                .padding(bottom = 12.dp),
        ) {
            GlassDropdownPreference(
                title = stringResource(R.string.web_tools_fetch_plugin),
                items = labels,
                selectedIndex = selectedIndex,
                backdrop = currentGlassOverlayBackdrop(),
                onSelectedIndexChange = { index ->
                    if (index == 0) {
                        store.edit(settings.copy(fetchPluginKey = ""))
                    } else {
                        providers.getOrNull(index - 1)?.let { provider ->
                            store.edit(settings.copy(fetchPluginKey = provider.key))
                        }
                    }
                },
            )
        }
        when {
            providers.isEmpty() -> WebToolsNote(stringResource(R.string.web_tools_fetch_plugin_empty))
            settings.fetchPluginKey.isNotBlank() && selectedIndex == 0 ->
                WebToolsNote(stringResource(R.string.web_tools_fetch_plugin_missing))
            selectedIndex > 0 -> WebToolsNote(stringResource(R.string.web_tools_fetch_plugin_note))
        }
    }
}

@Composable
private fun WebToolsSearchPluginSection(store: WebToolsSettingsStore) {
    val settings = store.settings
    val host = remember { EtaKernel.pluginHost() }
    val revisionFlow = remember(host) { host?.surfaceRevision ?: MutableStateFlow(0L) }
    val revision by revisionFlow.collectAsState()
    val providers = remember(host, revision) { WebSearchProviders.active() }
    val labels = buildList {
        add(stringResource(R.string.web_tools_search_plugin_none))
        providers.forEach { add(it.label) }
    }
    val selectedIndex = providers.indexOfFirst { it.key == settings.searchPluginKey }
        .let { if (it >= 0) it + 1 else 0 }
    Column {
        Card(
            modifier = Modifier
                .padding(horizontal = 12.dp)
                .padding(bottom = 12.dp),
        ) {
            GlassDropdownPreference(
                title = stringResource(R.string.web_tools_search_plugin),
                items = labels,
                selectedIndex = selectedIndex,
                backdrop = currentGlassOverlayBackdrop(),
                onSelectedIndexChange = { index ->
                    if (index == 0) {
                        store.edit(settings.copy(searchPluginKey = ""))
                    } else {
                        providers.getOrNull(index - 1)?.let { provider ->
                            store.edit(settings.copy(searchPluginKey = provider.key))
                        }
                    }
                },
            )
        }
        when {
            providers.isEmpty() -> WebToolsNote(stringResource(R.string.web_tools_search_plugin_empty))
            settings.searchPluginKey.isNotBlank() && selectedIndex == 0 ->
                WebToolsNote(stringResource(R.string.web_tools_search_plugin_missing))
            selectedIndex > 0 -> WebToolsNote(stringResource(R.string.web_tools_search_plugin_note))
        }
    }
}

@Composable
internal fun rememberWebToolsSettingsStore(): WebToolsSettingsStore {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    return remember { WebToolsSettingsStore(context, scope) }
}

@Composable
private fun DeepSeekWebSection(store: WebToolsSettingsStore) {
    val settings = store.settings
    val credentials = store.credentials
    var advanced by rememberSaveable { mutableStateOf(false) }
    val chevronRotation by animateFloatAsState(if (advanced) 180f else 0f)
    val linked = store.hasProviderDeepSeekKey && credentials.deepSeekApiKey.isBlank()

    Column {
        WebSectionGroup(title = stringResource(R.string.web_tools_backend_deepseek)) {
            WebToolsFieldColumn {
                SettingsTextField(
                    label = if (store.hasProviderDeepSeekKey) {
                        stringResource(R.string.web_tools_api_key_optional)
                    } else {
                        "API Key"
                    },
                    value = credentials.deepSeekApiKey,
                    secret = true,
                    onChange = { store.editCredentials(credentials.copy(deepSeekApiKey = it.trim())) },
                )
            }
            ExpandableHeaderRow(
                title = stringResource(R.string.speech_advanced),
                expanded = advanced,
                chevronRotation = chevronRotation,
                onClick = { advanced = !advanced },
            )
            AnimatedVisibility(visible = advanced) {
                WebToolsFieldColumn {
                    SettingsTextField(
                        label = "Base URL",
                        value = settings.deepSeek.baseUrl,
                        onChange = {
                            store.edit(settings.copy(deepSeek = settings.deepSeek.copy(baseUrl = it.trim())))
                        },
                    )
                }
            }
        }
        WebToolsNote(
            stringResource(
                if (linked) R.string.web_tools_deepseek_linked_note
                else R.string.web_tools_deepseek_note,
            ),
        )
    }
}

@Composable
private fun CustomSearchSection(store: WebToolsSettingsStore) {
    val settings = store.settings
    val config = settings.customSearch
    val credentials = store.credentials
    var advanced by rememberSaveable { mutableStateOf(false) }
    val chevronRotation by animateFloatAsState(if (advanced) 180f else 0f)

    Column {
        WebSectionGroup(title = stringResource(R.string.web_tools_group_custom_search)) {
            GlassDropdownPreference(
                title = stringResource(R.string.web_tools_http_method),
                items = WebHttpMethod.entries.map { it.name },
                selectedIndex = config.method.ordinal,
                backdrop = currentGlassOverlayBackdrop(),
                onSelectedIndexChange = { index ->
                    WebHttpMethod.entries.getOrNull(index)?.let {
                        store.edit(settings.copy(customSearch = config.copy(method = it)))
                    }
                },
            )
            WebToolsFieldColumn {
                SettingsTextField(
                    label = stringResource(R.string.web_tools_endpoint_url),
                    value = config.url,
                    onChange = { store.edit(settings.copy(customSearch = config.copy(url = it.trim()))) },
                )
                SettingsTextField(
                    label = stringResource(R.string.web_tools_api_key_optional),
                    value = credentials.customSearchApiKey,
                    secret = true,
                    onChange = { store.editCredentials(credentials.copy(customSearchApiKey = it.trim())) },
                )
            }
            ExpandableHeaderRow(
                title = stringResource(R.string.web_tools_mapping_and_template),
                expanded = advanced,
                chevronRotation = chevronRotation,
                onClick = { advanced = !advanced },
            )
            AnimatedVisibility(visible = advanced) {
                WebToolsFieldColumn {
                    if (config.method == WebHttpMethod.POST) {
                        SettingsTextField(
                            label = stringResource(R.string.web_tools_body_template),
                            value = config.bodyTemplate,
                            singleLine = false,
                            onChange = {
                                store.edit(settings.copy(customSearch = config.copy(bodyTemplate = it)))
                            },
                        )
                    }
                    SettingsTextField(
                        label = stringResource(R.string.web_tools_results_path),
                        value = config.resultsPath,
                        onChange = {
                            store.edit(settings.copy(customSearch = config.copy(resultsPath = it.trim())))
                        },
                    )
                    SettingsTextField(
                        label = stringResource(R.string.web_tools_title_field),
                        value = config.titleField,
                        onChange = {
                            store.edit(settings.copy(customSearch = config.copy(titleField = it.trim())))
                        },
                    )
                    SettingsTextField(
                        label = stringResource(R.string.web_tools_url_field),
                        value = config.urlField,
                        onChange = {
                            store.edit(settings.copy(customSearch = config.copy(urlField = it.trim())))
                        },
                    )
                    SettingsTextField(
                        label = stringResource(R.string.web_tools_snippet_field),
                        value = config.snippetField,
                        onChange = {
                            store.edit(settings.copy(customSearch = config.copy(snippetField = it.trim())))
                        },
                    )
                    SettingsTextField(
                        label = stringResource(R.string.web_tools_custom_headers),
                        value = config.headersText,
                        singleLine = false,
                        onChange = {
                            store.edit(settings.copy(customSearch = config.copy(headersText = it)))
                        },
                    )
                }
            }
        }
        WebToolsNote(stringResource(R.string.web_tools_custom_search_note))
    }
}

@Composable
private fun CustomFetchSection(store: WebToolsSettingsStore) {
    val settings = store.settings
    val config = settings.customFetch
    val credentials = store.credentials
    var advanced by rememberSaveable { mutableStateOf(false) }
    val chevronRotation by animateFloatAsState(if (advanced) 180f else 0f)

    Column {
        WebSectionGroup(title = stringResource(R.string.web_tools_group_custom_fetch)) {
            GlassDropdownPreference(
                title = stringResource(R.string.web_tools_http_method),
                items = WebHttpMethod.entries.map { it.name },
                selectedIndex = config.method.ordinal,
                backdrop = currentGlassOverlayBackdrop(),
                onSelectedIndexChange = { index ->
                    WebHttpMethod.entries.getOrNull(index)?.let {
                        store.edit(settings.copy(customFetch = config.copy(method = it)))
                    }
                },
            )
            WebToolsFieldColumn {
                SettingsTextField(
                    label = stringResource(R.string.web_tools_endpoint_url),
                    value = config.url,
                    onChange = { store.edit(settings.copy(customFetch = config.copy(url = it.trim()))) },
                )
                SettingsTextField(
                    label = stringResource(R.string.web_tools_api_key_optional),
                    value = credentials.customFetchApiKey,
                    secret = true,
                    onChange = { store.editCredentials(credentials.copy(customFetchApiKey = it.trim())) },
                )
            }
            ExpandableHeaderRow(
                title = stringResource(R.string.web_tools_mapping_and_template),
                expanded = advanced,
                chevronRotation = chevronRotation,
                onClick = { advanced = !advanced },
            )
            AnimatedVisibility(visible = advanced) {
                WebToolsFieldColumn {
                    if (config.method == WebHttpMethod.POST) {
                        SettingsTextField(
                            label = stringResource(R.string.web_tools_body_template),
                            value = config.bodyTemplate,
                            singleLine = false,
                            onChange = {
                                store.edit(settings.copy(customFetch = config.copy(bodyTemplate = it)))
                            },
                        )
                    }
                    SettingsTextField(
                        label = stringResource(R.string.web_tools_content_field),
                        value = config.contentField,
                        onChange = {
                            store.edit(settings.copy(customFetch = config.copy(contentField = it.trim())))
                        },
                    )
                    SettingsTextField(
                        label = stringResource(R.string.web_tools_title_field),
                        value = config.titleField,
                        onChange = {
                            store.edit(settings.copy(customFetch = config.copy(titleField = it.trim())))
                        },
                    )
                    SettingsTextField(
                        label = stringResource(R.string.web_tools_custom_headers),
                        value = config.headersText,
                        singleLine = false,
                        onChange = {
                            store.edit(settings.copy(customFetch = config.copy(headersText = it)))
                        },
                    )
                }
            }
        }
        WebToolsNote(stringResource(R.string.web_tools_custom_fetch_note))
    }
}

@Composable
private fun WebSectionGroup(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    SmallTitle(title)
    Card(
        modifier = Modifier
            .padding(horizontal = 12.dp)
            .padding(bottom = 12.dp),
    ) {
        content()
    }
}

@Composable
private fun ExpandableHeaderRow(
    title: String,
    expanded: Boolean,
    chevronRotation: Float,
    onClick: () -> Unit,
) {
    BasicComponent(
        title = title,
        endActions = {
            Icon(
                imageVector = Icons.Rounded.ExpandMore,
                contentDescription = stringResource(
                    if (expanded) R.string.speech_collapse else R.string.speech_expand,
                ),
                tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                modifier = Modifier.rotate(chevronRotation),
            )
        },
        onClick = onClick,
    )
}

@Composable
private fun WebToolBackend.searchLabel(): String = when (this) {
    WebToolBackend.BUILTIN -> "DuckDuckGo"
    WebToolBackend.DEEPSEEK -> stringResource(R.string.web_tools_backend_deepseek)
    WebToolBackend.CUSTOM -> stringResource(R.string.web_tools_backend_custom)
}

@Composable
private fun WebToolBackend.fetchLabel(): String = stringResource(
    when (this) {
        WebToolBackend.BUILTIN -> R.string.web_tools_backend_builtin
        WebToolBackend.DEEPSEEK -> R.string.web_tools_backend_deepseek
        WebToolBackend.CUSTOM -> R.string.web_tools_backend_custom
    },
)

@Composable
private fun WebToolsNote(text: String, modifier: Modifier = Modifier) {
    FooterHint(text = text, modifier = modifier)
}

@Composable
private fun WebToolsLoadingState(failure: String?) {
    if (failure != null) {
        ListEmptyState(title = failure, icon = Icons.Rounded.ErrorOutline)
    } else {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 48.dp),
            contentAlignment = Alignment.Center,
        ) {
            InfiniteProgressIndicator(size = 24.dp)
        }
    }
}

@Composable
private fun WebToolsFieldColumn(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier.padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

@Composable
private fun WebToolsSaveBlock(store: WebToolsSettingsStore) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .padding(top = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val text = stringResource(if (store.saving) R.string.speech_saving else R.string.speech_save)
        TextButton(
            text = text,
            enabled = store.loaded && !store.saving,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.textButtonColorsPrimary(),
            onClick = store::save,
        )
        store.message?.let { message ->
            Text(
                text = message,
                style = MiuixTheme.textStyles.footnote2,
                color = if (store.messageIsError) StatusError else StatusSuccess,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}
