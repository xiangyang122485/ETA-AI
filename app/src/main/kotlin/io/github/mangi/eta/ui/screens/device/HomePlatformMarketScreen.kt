package io.github.mangi.eta.ui.screens.device

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.device.LocalNetworkPermission
import io.github.mangi.eta.agent.home.HomeAssistantDiscovery
import io.github.mangi.eta.agent.home.HomeAssistantProvider
import io.github.mangi.eta.agent.home.HomePlatformException
import io.github.mangi.eta.data.model.HomePlatform
import io.github.mangi.eta.data.model.HomePlatformAccount
import io.github.mangi.eta.data.repository.HomeDeviceRepository
import io.github.mangi.eta.ui.components.CatalogBrandTile
import io.github.mangi.eta.ui.components.CatalogChip
import io.github.mangi.eta.ui.components.CatalogListRow
import io.github.mangi.eta.ui.components.CatalogRowAccessory
import io.github.mangi.eta.ui.components.EtaArrowPreference
import io.github.mangi.eta.ui.components.EtaDropdownPreference
import io.github.mangi.eta.ui.components.EtaPreference
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaPreferenceGroupTitle
import io.github.mangi.eta.ui.components.EtaSwitchPreference
import io.github.mangi.eta.ui.components.EtaTextButton
import io.github.mangi.eta.ui.components.PreferenceGroupItem
import io.github.mangi.eta.ui.components.ScaffoldPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 连接第三方平台：与连接器目录同一套结构——搜索框、分类胶囊、品牌列表。
 *
 * 列表只放有公开、可复现接入路径的品牌（Home Assistant 内置 / 厂商官方 / HACS 社区 /
 * 涂鸦云）。点进去是各品牌自己的接入页，不再用同一个弹窗套所有品牌。
 */
@Composable
internal fun HomePlatformMarketScreen(
    onOpenAccount: (String) -> Unit,
    onOpenBrand: (String) -> Unit,
    onBack: () -> Unit,
) {
    val accounts by HomeDeviceRepository.accountsFlow().collectAsState(initial = emptyList())
    val devices by HomeDeviceRepository.devicesFlow().collectAsState(initial = emptyList())
    var query by remember { mutableStateOf("") }
    var path by remember { mutableStateOf<HomeAccessPath?>(null) }
    var domesticOnly by remember { mutableStateOf(false) }
    var useCase by remember { mutableStateOf(HomeUseCase.ALL) }
    var localOnly by remember { mutableStateOf(false) }

    val needle = query.trim()
    val filtered = HomePlatformCatalog.brands.filter { brand ->
        val productText = brand.products
            .map { stringResource(it.labelRes) }
            .joinToString(" ")
        (path == null || brand.path == path) &&
            (!domesticOnly || brand.domestic) &&
            (!localOnly || brand.localFirst) &&
            brand.inUseCase(useCase) &&
            (needle.isEmpty() ||
                brand.name.contains(needle, ignoreCase = true) ||
                brand.integrationName.contains(needle, ignoreCase = true) ||
                productText.contains(needle, ignoreCase = true))
    }
    val groupTitle = when {
        localOnly -> stringResource(R.string.home_platform_local_first)
        domesticOnly -> stringResource(R.string.home_platform_domestic)
        else -> stringResource(path?.labelRes ?: R.string.home_platform_all)
    }

    ScaffoldPage(
        title = stringResource(R.string.home_platform_market_title),
        onBack = onBack,
    ) {
        item(key = "intro") {
            Text(
                text = stringResource(R.string.home_platform_market_subtitle),
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(horizontal = 28.dp, vertical = 12.dp),
            )
        }
        item(key = "header") {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            ) {
                TextField(
                    value = query,
                    onValueChange = { query = it },
                    label = stringResource(R.string.home_platform_search),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                ) {
                    CatalogChip(
                        label = stringResource(R.string.home_platform_all),
                        selected = path == null && !domesticOnly,
                        onClick = {
                            path = null
                            domesticOnly = false
                        },
                    )
                    CatalogChip(
                        label = stringResource(R.string.home_platform_domestic),
                        selected = domesticOnly,
                        onClick = {
                            domesticOnly = !domesticOnly
                            if (domesticOnly) path = null
                        },
                    )
                    HomeAccessPath.entries.forEach { item ->
                        CatalogChip(
                            label = stringResource(item.labelRes),
                            selected = path == item,
                            onClick = {
                                domesticOnly = false
                                path = if (path == item) null else item
                            },
                        )
                    }
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                ) {
                    CatalogChip(
                        label = stringResource(R.string.home_platform_local_first),
                        selected = localOnly,
                        onClick = { localOnly = !localOnly },
                    )
                    HomeUseCase.entries.forEach { item ->
                        CatalogChip(
                            label = stringResource(item.labelRes),
                            selected = useCase == item,
                            onClick = { useCase = item },
                        )
                    }
                }
            }
        }
        item(key = "group_title") {
            Text(
                text = groupTitle,
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(start = 28.dp, top = 14.dp, bottom = 6.dp),
            )
        }
        if (filtered.isEmpty()) {
            item(key = "empty") {
                Text(
                    text = stringResource(R.string.home_platform_empty),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.fillMaxWidth().padding(24.dp),
                )
            }
        }
        itemsIndexed(
            items = filtered,
            key = { _, brand -> brand.id },
        ) { index, brand ->
            val account = directAccount(brand, accounts)
            val count = account?.let { acc -> devices.count { it.accountId == acc.id } }
            val status = when {
                account != null && brand.path == HomeAccessPath.DIRECT_HA ->
                    stringResource(R.string.home_guide_ha_connected)
                account != null -> stringResource(R.string.home_device_count, count ?: 0)
                brand.path == HomeAccessPath.DIRECT_TUYA ||
                    brand.path == HomeAccessPath.DIRECT_HA ->
                    stringResource(R.string.home_platform_go_connect)
                else -> stringResource(brand.path.labelRes)
            }
            val productSummary = brand.products
                .map { stringResource(it.labelRes) }
                .joinToString(" · ")
                .ifEmpty { stringResource(R.string.home_product_all) }
            val summary = buildString {
                if (brand.recommended) {
                    append(stringResource(R.string.home_platform_recommended))
                    append(" · ")
                }
                append(productSummary)
                if (brand.localFirst) {
                    append(" · ")
                    append(stringResource(R.string.home_platform_local_badge))
                }
            }
            PreferenceGroupItem(
                isFirst = index == 0,
                isLast = index == filtered.lastIndex,
            ) {
                CatalogListRow(
                    title = brand.name,
                    subtitle = summary,
                    trailing = status,
                    accessory = if (account != null) {
                        CatalogRowAccessory.CHECK
                    } else {
                        CatalogRowAccessory.ARROW
                    },
                    startAction = { BrandBadge(brand) },
                    onClick = {
                        if (account != null) onOpenAccount(account.id) else onOpenBrand(brand.id)
                    },
                )
            }
        }
        item(key = "hint") {
            Text(
                text = stringResource(R.string.home_platform_source_note),
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(horizontal = 28.dp, vertical = 12.dp),
            )
            Text(
                text = stringResource(R.string.home_platform_legal_note),
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(horizontal = 28.dp, vertical = 4.dp),
            )
        }
    }
}

@Composable
internal fun HomePlatformAuthScreen(
    brandId: String,
    onOpenAccount: (String) -> Unit,
    onOpenBrand: (String) -> Unit,
    onBack: () -> Unit,
    initialUrl: String? = null,
) {
    val brand = HomePlatformCatalog.brand(brandId)
    if (brand == null) {
        ScaffoldPage(title = stringResource(R.string.home_platform_market_title), onBack = onBack) {
            item(key = "missing") {
                Text(
                    text = stringResource(R.string.home_platform_brand_missing),
                    modifier = Modifier.padding(28.dp),
                )
            }
        }
        return
    }
    when (brand.path) {
        HomeAccessPath.DIRECT_TUYA -> TuyaAuthPage(brand, onOpenAccount, onBack)
        HomeAccessPath.DIRECT_HA -> HomeAssistantAuthPage(brand, onOpenAccount, onBack, initialUrl)
        else -> HaIntegrationPage(brand, onOpenAccount, onOpenBrand, onBack)
    }
}

/**
 * 经 Home Assistant 接入的品牌页。
 *
 * 官方内置的只教用户在 HA 里搜集成；HACS 的给出可用仓库地址、复制按钮和安装步骤；
 * 需要令牌的（LG ThinQ）直接给令牌页。所有链接都是各项目公开的真实地址。
 */
@Composable
private fun HaIntegrationPage(
    brand: HomePlatformBrand,
    onOpenAccount: (String) -> Unit,
    onOpenBrand: (String) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val accounts by HomeDeviceRepository.accountsFlow().collectAsState(initial = emptyList())
    val haAccount = accounts.firstOrNull { it.platform == HomePlatform.HOME_ASSISTANT }
    val productText = brand.products
        .map { stringResource(it.labelRes) }
        .joinToString(" · ")
        .ifEmpty { stringResource(R.string.home_product_all) }

    ScaffoldPage(title = brand.name, onBack = onBack) {
        item(key = "header") {
            Column(Modifier.padding(horizontal = 24.dp, vertical = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    BrandBadge(brand, size = 52.dp)
                    Column(Modifier.padding(start = 14.dp)) {
                        Text(brand.name, style = MiuixTheme.textStyles.body1)
                        Text(
                            text = productText,
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    PathPill(brand.path)
                    Spacer(Modifier.weight(1f))
                }
                brand.noteRes?.let { note ->
                    Text(
                        text = stringResource(note),
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }
            }
        }
        item(key = "setup") {
            val prerequisites = buildList {
                add("Home Assistant")
                if (brand.repoUrl.isNotBlank()) add("HACS")
            }.joinToString(" + ")
            EtaPreferenceGroupTitle(
                if (brand.recommended) {
                    stringResource(R.string.home_setup_title) + " · " +
                        stringResource(R.string.home_platform_recommended)
                } else {
                    stringResource(R.string.home_setup_title)
                },
            )
            EtaPreferenceGroup {
                EtaPreference(
                    title = stringResource(R.string.home_setup_path),
                    summary = stringResource(brand.path.labelRes),
                )
                EtaPreferenceDivider()
                EtaPreference(
                    title = stringResource(R.string.home_setup_data),
                    summary = stringResource(
                        if (brand.localFirst) {
                            R.string.home_setup_local
                        } else {
                            R.string.home_setup_cloud
                        },
                    ),
                )
                EtaPreferenceDivider()
                EtaPreference(
                    title = stringResource(R.string.home_setup_requires),
                    summary = prerequisites,
                )
                EtaPreferenceDivider()
                EtaPreference(
                    title = stringResource(R.string.home_setup_integration),
                    summary = brand.integrationName,
                )
            }
            if (haAccount != null) {
                val dashboard = haAccount.endpoint.trimEnd('/') + "/config/integrations/dashboard"
                EtaTextButton(
                    text = stringResource(R.string.home_setup_open_ha),
                    onClick = { openBrowser(context, dashboard) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
                )
            } else {
                EtaTextButton(
                    text = stringResource(R.string.home_setup_connect_ha),
                    onClick = { onOpenBrand("home_assistant") },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
                )
            }
        }
        item(key = "install") {
            EtaPreferenceGroupTitle(stringResource(R.string.home_guide_install))
            EtaPreferenceGroup {
                EtaPreference(
                    title = brand.integrationName,
                    summary = if (brand.repoUrl.isBlank()) {
                        stringResource(R.string.home_guide_core_steps, brand.integrationName)
                    } else {
                        stringResource(R.string.home_guide_hacs_steps)
                    },
                )
            }
            if (brand.minHaVersion.isNotBlank()) {
                Text(
                    text = stringResource(R.string.home_guide_min_version, brand.minHaVersion),
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(start = 28.dp, top = 8.dp),
                )
            }
            if (brand.integrationName.isNotBlank()) {
                EtaTextButton(
                    text = stringResource(R.string.home_guide_copy_integration),
                    onClick = {
                        clipboard.setText(AnnotatedString(brand.integrationName))
                        Toast.makeText(
                            context,
                            context.getString(R.string.home_guide_copied),
                            Toast.LENGTH_SHORT,
                        ).show()
                    },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
                )
            }
            if (brand.repoUrl.isNotBlank()) {
                EtaTextButton(
                    text = stringResource(R.string.home_guide_copy_repo),
                    onClick = {
                        clipboard.setText(AnnotatedString(brand.repoUrl))
                        Toast.makeText(
                            context,
                            context.getString(R.string.home_guide_copied),
                            Toast.LENGTH_SHORT,
                        ).show()
                    },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
                )
            }
            if (brand.docsUrl.isNotBlank()) {
                EtaTextButton(
                    text = stringResource(R.string.home_guide_open_docs),
                    onClick = { openBrowser(context, brand.docsUrl) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
                )
            }
        }
        if (brand.tokenUrl.isNotBlank()) {
            item(key = "token") {
                EtaTextButton(
                    text = stringResource(R.string.home_guide_token),
                    onClick = { openBrowser(context, brand.tokenUrl) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                )
            }
        }
    }
}

@Composable
private fun TuyaAuthPage(
    brand: HomePlatformBrand,
    onOpenAccount: (String) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val accounts by HomeDeviceRepository.accountsFlow().collectAsState(initial = emptyList())
    val existing = accounts.firstOrNull { it.platform == HomePlatform.TUYA }
    var name by remember { mutableStateOf("涂鸦") }
    var regionIndex by remember { mutableStateOf(0) }
    var clientId by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val regions = listOf("cn", "us", "eu", "in")
    val regionItems = listOf(
        DropdownItem(text = stringResource(R.string.home_region_cn)),
        DropdownItem(text = stringResource(R.string.home_region_us)),
        DropdownItem(text = stringResource(R.string.home_region_eu)),
        DropdownItem(text = stringResource(R.string.home_region_in)),
    )
    val canSave = clientId.isNotBlank() && secret.isNotBlank() && !busy

    ScaffoldPage(title = brand.name, onBack = onBack) {
        if (existing != null) {
            item(key = "existing") {
                EtaPreferenceGroup {
                    EtaArrowPreference(
                        title = stringResource(R.string.home_platform_connected_account),
                        summary = existing.name,
                        startAction = { BrandBadge(brand) },
                        onClick = { onOpenAccount(existing.id) },
                    )
                }
            }
        }
        item(key = "step") {
            EtaPreferenceGroup {
                EtaPreference(
                    title = stringResource(R.string.home_platform_tuya_step_title),
                    summary = stringResource(R.string.home_platform_tuya_step_summary),
                )
            }
            EtaTextButton(
                text = stringResource(R.string.home_platform_open_tuya_console),
                onClick = { openBrowser(context, "https://iot.tuya.com/") },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
            )
        }
        item(key = "form") {
            EtaPreferenceGroupTitle(stringResource(R.string.home_platform_credentials))
            Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp)) {
                TextField(
                    value = name,
                    onValueChange = { name = it },
                    label = stringResource(R.string.home_platform_account_name),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                )
                EtaDropdownPreference(
                    title = stringResource(R.string.home_tuya_region),
                    items = regionItems,
                    selectedIndex = regionIndex,
                    enabled = !busy,
                    onSelectedIndexChange = { regionIndex = it },
                )
                TextField(
                    value = clientId,
                    onValueChange = { clientId = it.trim() },
                    label = stringResource(R.string.home_tuya_client_id),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 12.dp),
                )
                TextField(
                    value = secret,
                    onValueChange = { secret = it.trim() },
                    label = stringResource(R.string.home_tuya_secret),
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = stringResource(R.string.home_platform_tuya_region_hint),
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(start = 4.dp, top = 6.dp),
                )
                EtaTextButton(
                    text = if (busy) {
                        stringResource(R.string.home_platform_verifying)
                    } else {
                        stringResource(R.string.home_platform_save_verify)
                    },
                    enabled = canSave,
                    onClick = {
                        busy = true
                        error = null
                        scope.launch {
                            try {
                                val account = HomeDeviceRepository.addAccount(
                                    HomePlatformAccount(
                                        id = "",
                                        platform = HomePlatform.TUYA,
                                        name = name,
                                        region = regions[regionIndex.coerceIn(regions.indices)],
                                        clientId = clientId.trim(),
                                    ),
                                    secret = secret.trim(),
                                )
                                onOpenAccount(account.id)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Throwable) {
                                error = failure.message ?: failure.javaClass.simpleName
                            } finally {
                                busy = false
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                )
                error?.let {
                    Text(
                        text = stringResource(R.string.home_add_failed, it),
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.error,
                        modifier = Modifier.padding(start = 4.dp, top = 8.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun HomeAssistantAuthPage(
    brand: HomePlatformBrand,
    onOpenAccount: (String) -> Unit,
    onBack: () -> Unit,
    initialUrl: String? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val accounts by HomeDeviceRepository.accountsFlow().collectAsState(initial = emptyList())
    val existing = accounts.firstOrNull { it.platform == HomePlatform.HOME_ASSISTANT }
    var name by remember { mutableStateOf("Home Assistant") }
    var url by remember { mutableStateOf(initialUrl.orEmpty()) }
    var token by remember { mutableStateOf("") }
    var insecureTls by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember {
        mutableStateOf(
            initialUrl?.takeIf { it.isNotBlank() }
                ?.let { context.getString(R.string.home_ha_prefilled_notice, it) },
        )
    }
    var localNetwork by remember { mutableStateOf(LocalNetworkPermission.accessState(context)) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        localNetwork = LocalNetworkPermission.accessState(context)
    }
    val canSave = url.isNotBlank() && token.isNotBlank() && !busy
    val canTest = url.isNotBlank() && token.isNotBlank() && !testing && !scanning

    ScaffoldPage(title = brand.name, onBack = onBack) {
        if (existing != null) {
            item(key = "existing") {
                EtaPreferenceGroup {
                    EtaArrowPreference(
                        title = stringResource(R.string.home_platform_connected_account),
                        summary = existing.name,
                        startAction = { BrandBadge(brand) },
                        onClick = { onOpenAccount(existing.id) },
                    )
                }
            }
        }
        if (localNetwork == LocalNetworkPermission.AccessState.DENIED) {
            item(key = "local_network") {
                EtaPreferenceGroup {
                    EtaPreference(
                        title = stringResource(R.string.home_ha_perm_title),
                        summary = stringResource(R.string.home_ha_perm_body),
                    )
                }
                EtaTextButton(
                    text = stringResource(R.string.home_ha_perm_grant),
                    onClick = { permissionLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
                )
            }
        }
        item(key = "step") {
            EtaPreferenceGroup {
                EtaPreference(
                    title = stringResource(R.string.home_platform_ha_step_title),
                    summary = stringResource(R.string.home_platform_ha_step_summary),
                )
            }
            EtaTextButton(
                text = stringResource(R.string.home_platform_open_ha_token),
                onClick = {
                    val target = if (url.startsWith("http://") || url.startsWith("https://")) {
                        url.trimEnd('/') + "/profile/security"
                    } else {
                        "https://www.home-assistant.io/docs/authentication/"
                    }
                    openBrowser(context, target)
                },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
            )
        }
        item(key = "form") {
            EtaPreferenceGroupTitle(stringResource(R.string.home_platform_credentials))
            Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp)) {
                TextField(
                    value = name,
                    onValueChange = { name = it },
                    label = stringResource(R.string.home_platform_account_name),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                )
                TextField(
                    value = url,
                    onValueChange = { url = it.trim() },
                    label = stringResource(R.string.home_ha_url),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = stringResource(R.string.home_ha_url_hint),
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(start = 4.dp, top = 6.dp),
                )
                EtaTextButton(
                    text = if (scanning) {
                        stringResource(R.string.home_ha_scanning)
                    } else {
                        stringResource(R.string.home_ha_scan)
                    },
                    enabled = !scanning && !busy,
                    onClick = {
                        scanning = true
                        error = null
                        notice = null
                        scope.launch {
                            val found = runCatching {
                                HomeAssistantDiscovery.discover(context)
                            }.getOrDefault(emptyList())
                            scanning = false
                            val first = found.firstOrNull()
                            if (first == null) {
                                notice = context.getString(R.string.home_ha_scan_none)
                            } else {
                                url = first.url
                                notice = context.getString(R.string.home_ha_scan_found, first.url)
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                )
                TextField(
                    value = token,
                    onValueChange = { token = it.trim() },
                    label = stringResource(R.string.home_ha_token),
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                )
                EtaSwitchPreference(
                    title = stringResource(R.string.home_ha_trust_insecure),
                    summary = stringResource(R.string.home_ha_trust_insecure_summary),
                    checked = insecureTls,
                    onCheckedChange = { insecureTls = it },
                    modifier = Modifier.padding(top = 8.dp),
                )
                EtaTextButton(
                    text = if (testing) {
                        stringResource(R.string.home_ha_testing)
                    } else {
                        stringResource(R.string.home_ha_test)
                    },
                    enabled = canTest,
                    onClick = {
                        testing = true
                        error = null
                        notice = null
                        scope.launch {
                            try {
                                val info = HomeAssistantProvider.verify(url, token, insecureTls)
                                notice = if (info.version.isBlank()) {
                                    context.getString(
                                        R.string.home_ha_test_ok_simple,
                                        info.locationName.ifBlank { url },
                                    )
                                } else {
                                    context.getString(
                                        R.string.home_ha_test_ok,
                                        info.locationName.ifBlank { "Home Assistant" },
                                        info.version,
                                    )
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Throwable) {
                                error = homeAssistantErrorText(context, failure)
                            } finally {
                                testing = false
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
                notice?.let {
                    Text(
                        text = it,
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 4.dp, top = 8.dp),
                    )
                }
                error?.let {
                    Text(
                        text = it,
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.error,
                        modifier = Modifier.padding(start = 4.dp, top = 8.dp),
                    )
                }
                EtaTextButton(
                    text = if (busy) {
                        stringResource(R.string.home_platform_verifying)
                    } else {
                        stringResource(R.string.home_platform_save_verify)
                    },
                    enabled = canSave,
                    onClick = {
                        busy = true
                        error = null
                        notice = null
                        scope.launch {
                            try {
                                val account = HomeDeviceRepository.addAccount(
                                    HomePlatformAccount(
                                        id = "",
                                        platform = HomePlatform.HOME_ASSISTANT,
                                        name = name,
                                        endpoint = url.trim(),
                                        insecureTls = insecureTls,
                                    ),
                                    secret = token.trim(),
                                )
                                onOpenAccount(account.id)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Throwable) {
                                error = homeAssistantErrorText(context, failure)
                            } finally {
                                busy = false
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                )
            }
        }
    }
}

/** 把 Home Assistant 的稳定错误码翻成可执行的提示。 */
private fun homeAssistantErrorText(context: Context, failure: Throwable): String {
    val code = (failure as? HomePlatformException)?.code.orEmpty()
    return when (code) {
        "HA_URL_MISSING" -> context.getString(R.string.home_ha_error_url)
        "HA_TOKEN_MISSING" -> context.getString(R.string.home_ha_error_token)
        "HA_DNS" -> context.getString(R.string.home_ha_error_dns)
        "HA_CONNECT" -> context.getString(R.string.home_ha_error_connect)
        "HA_TIMEOUT" -> context.getString(R.string.home_ha_error_timeout)
        "HA_TLS" -> context.getString(R.string.home_ha_error_tls)
        "HA_AUTH" -> context.getString(R.string.home_ha_error_auth)
        "HA_NOT_FOUND" -> context.getString(R.string.home_ha_error_not_found)
        "HA_BAD_RESPONSE" -> context.getString(R.string.home_ha_error_bad_response)
        else -> context.getString(
            R.string.home_add_failed,
            failure.message ?: failure.javaClass.simpleName,
        )
    }
}

@Composable
private fun PathPill(path: HomeAccessPath) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(MiuixTheme.colorScheme.surfaceContainerHigh)
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(
            text = stringResource(path.labelRes),
            style = MiuixTheme.textStyles.footnote2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}

@Composable
internal fun BrandBadge(brand: HomePlatformBrand, size: androidx.compose.ui.unit.Dp = 42.dp) {
    CatalogBrandTile(
        monogram = brand.monogram,
        color = Color(brand.color),
        size = size,
    )
}

private fun directAccount(
    brand: HomePlatformBrand,
    accounts: List<HomePlatformAccount>,
): HomePlatformAccount? = when (brand.path) {
    HomeAccessPath.DIRECT_TUYA -> accounts.firstOrNull { it.platform == HomePlatform.TUYA }
    HomeAccessPath.DIRECT_HA -> accounts.firstOrNull { it.platform == HomePlatform.HOME_ASSISTANT }
    else -> null
}

private fun openBrowser(context: Context, url: String) {
    runCatching {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}
