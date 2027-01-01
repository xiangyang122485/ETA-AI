package io.github.mangi.eta.ui.screens.settings

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.produceState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Pets
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import io.github.mangi.eta.agent.pet.PetCatalogLoad
import io.github.mangi.eta.agent.pet.PetFilterSettings
import io.github.mangi.eta.agent.pet.PetLicenseClass
import io.github.mangi.eta.agent.pet.PetMarketItem
import io.github.mangi.eta.agent.pet.PetMarketRepository
import io.github.mangi.eta.agent.pet.PetMarketSource
import io.github.mangi.eta.agent.pet.PetMarketStore
import io.github.mangi.eta.agent.pet.PetOverlayService
import io.github.mangi.eta.agent.pet.PetPreviewLoader
import top.yukonga.miuix.kmp.basic.BasicComponent
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.SettingsTextField
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.preference.SwitchPreference

@Composable
internal fun PetSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val store = remember { PetMarketStore(context) }
    val repository = remember { PetMarketRepository(context) }
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    var sources by remember { mutableStateOf(store.sources()) }
    var filters by remember { mutableStateOf(store.filters()) }
    var installed by remember { mutableStateOf(store.installed()) }
    var selectedId by remember { mutableStateOf(store.selectedPetId()) }
    var overlayEnabled by remember { mutableStateOf(store.overlayEnabled()) }
    var catalog by remember { mutableStateOf(PetCatalogLoad()) }
    var loading by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var refreshToken by remember { mutableStateOf(0) }
    var installingKey by remember { mutableStateOf<String?>(null) }
    var importing by remember { mutableStateOf(false) }
    var newSourceName by remember { mutableStateOf("") }
    var newSourceUrl by remember { mutableStateOf("") }
    var showCount by remember { mutableStateOf(60) }
    var overlaySizeDp by remember { mutableStateOf(store.overlaySizeDp()) }

    LaunchedEffect(query, filters, refreshToken) {
        showCount = 60
    }

    fun toast(message: String) {
        Toast.makeText(context.applicationContext, message, Toast.LENGTH_SHORT).show()
    }

    fun stopOverlay() {
        PetOverlayService.stop(context)
        store.setOverlayEnabled(false)
        overlayEnabled = false
    }

    fun startOverlay(pet: io.github.mangi.eta.agent.pet.InstalledPet?) {
        if (pet == null) {
            toast("请先安装并选择一个宠物")
            return
        }
        if (!Settings.canDrawOverlays(context)) {
            toast("请先授予“显示在其他应用上层”权限")
            store.setOverlayEnabled(true)
            overlayEnabled = true
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                )
            }
            return
        }
        store.setSelectedPetId(pet.id)
        selectedId = pet.id
        // 不要 stop 后立刻 start：停止是异步的，可能把刚拉起的新悬浮窗一起销毁。
        // 服务自己会根据宠物和尺寸变化重建悬浮窗。
        PetOverlayService.start(context)
        store.setOverlayEnabled(true)
        overlayEnabled = true
    }

    fun reloadInstalled() {
        installed = store.installed()
        selectedId = store.selectedPetId()
    }

    fun updateFilters(updated: PetFilterSettings) {
        filters = updated
        store.saveFilters(updated)
    }

    fun updateSources(updated: List<PetMarketSource>) {
        sources = updated
        store.saveSources(updated)
    }

    LaunchedEffect(refreshToken, sources) {
        loading = true
        catalog = repository.loadCatalog(sources)
        loading = false
    }

    // 用户从系统悬浮窗授权页返回时，如果开关仍为开就继续把服务拉起来。
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && overlayEnabled) {
                if (Settings.canDrawOverlays(context) && store.selectedPet() != null) {
                    PetOverlayService.start(context)
                } else if (!Settings.canDrawOverlays(context)) {
                    store.setOverlayEnabled(false)
                    overlayEnabled = false
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val sourcePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
                }.getOrElse { "" }
            }
            repository.addLocalSourceFile("", text)
                .onSuccess {
                    sources = store.sources()
                    toast("已添加本地源：${it.name}")
                }
                .onFailure { toast("导入失败：${it.message ?: "格式不正确"}") }
        }
    }

    val petZipPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            importing = true
            repository.importLocalZip(uri)
                .onSuccess { pet ->
                    reloadInstalled()
                    if (overlayEnabled) startOverlay(pet)
                    toast("已导入宠物：${pet.name}")
                }
                .onFailure { toast("导入失败：${it.message ?: "无法读取 ZIP"}") }
            importing = false
        }
    }

    val selectedPet = installed.firstOrNull { it.id == selectedId }
    val filteredItems = catalog.items.filter { filters.accepts(it.license, it.risk) }
    val hiddenCount = catalog.items.size - filteredItems.size
    val matchedItems = if (query.isBlank()) filteredItems else filteredItems.filter { item ->
        item.name.contains(query, ignoreCase = true) ||
            item.author.contains(query, ignoreCase = true) ||
            item.description.contains(query, ignoreCase = true) ||
            item.sourceName.contains(query, ignoreCase = true)
    }
    val visibleItems = matchedItems.take(showCount)

    ScaffoldPage(title = "宠物", onBack = onBack) {
        item(key = "pet_overlay") {
            SmallTitle("桌面宠物")
            Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = if (selectedPet != null) "当前宠物：${selectedPet.name}" else "当前没有选择宠物",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "悬浮窗显示在所有应用上层，点击宠物会挥手，按住可拖动。",
                    )
                    SwitchPreference(
                        title = "显示桌面宠物",
                        summary = if (overlayEnabled) "已开启悬浮窗 · 会跟随 Eta 思考、执行、等待和报错状态" else "默认关闭，开启时需要授予悬浮窗权限",
                        checked = overlayEnabled,
                        onCheckedChange = { checked ->
                            if (checked) startOverlay(store.selectedPet()) else stopOverlay()
                        },
                    )
                    Text("宠物大小")
                    Spacer(Modifier.height(4.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(80 to "小", 104 to "中", 136 to "大").forEach { (sizeDp, label) ->
                            TextButton(
                                text = if (overlaySizeDp == sizeDp) "✓ $label" else label,
                                onClick = {
                                    store.setOverlaySizeDp(sizeDp)
                                    overlaySizeDp = sizeDp
                                    if (overlayEnabled) startOverlay(store.selectedPet())
                                },
                            )
                        }
                    }
                }
            }
        }

        item(key = "pet_filter") {
            SmallTitle("许可证过滤")
            Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "无许可证默认可用；明确写“需作者授权 / 保留所有权利”的默认过滤。",
                    )
                    Spacer(Modifier.height(8.dp))
                    SwitchPreference(
                        title = "隐藏需要作者授权 / 保留权利",
                        summary = "LicenseRef-Author-Permission、作者授权、All rights reserved 等",
                        checked = filters.hidePermissionRequired,
                        onCheckedChange = { updateFilters(filters.copy(hidePermissionRequired = it)) },
                    )
                    SwitchPreference(
                        title = "隐藏非商用 / 仅个人使用",
                        summary = "CC-BY-NC、Personal use only、非商用声明",
                        checked = filters.hideNoncommercial,
                        onCheckedChange = { updateFilters(filters.copy(hideNoncommercial = it)) },
                    )
                    SwitchPreference(
                        title = "隐藏未声明许可证",
                        summary = "关闭表示默认显示“许可证未声明”的宠物",
                        checked = filters.hideUnlicensed,
                        onCheckedChange = { updateFilters(filters.copy(hideUnlicensed = it)) },
                    )
                    SwitchPreference(
                        title = "隐藏同人 / IP 风险",
                        summary = "provenance_risk、fan-art、非官方等标记",
                        checked = filters.hideRisky,
                        onCheckedChange = { updateFilters(filters.copy(hideRisky = it)) },
                    )
                    SwitchPreference(
                        title = "显示被过滤内容",
                        summary = "强制显示所有许可证类别（风险自担）",
                        checked = filters.showFiltered,
                        onCheckedChange = { updateFilters(filters.copy(showFiltered = it)) },
                    )
                    Spacer(Modifier.height(6.dp))
                    Text("已加载 ${catalog.items.size} 个 · 已过滤 $hiddenCount 个 · 匹配 ${matchedItems.size} 个")
                }
            }
        }

        item(key = "pet_sources") {
            SmallTitle("宠物市场源")
            Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("内置源可开关；自定义源像插件源一样自己添加，本地 JSON 源也可以。")
                    sources.forEach { source ->
                        SwitchPreference(
                            title = source.name,
                            summary = source.url + if (source.builtin) " · 内置" else " · 自定义",
                            checked = source.enabled,
                            onCheckedChange = { checked ->
                                updateSources(sources.map { if (it.id == source.id) it.copy(enabled = checked) else it })
                            },
                        )
                        if (!source.builtin) {
                            TextButton(
                                text = "删除这个源",
                                onClick = {
                                    updateSources(sources.filterNot { it.id == source.id })
                                },
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    SettingsTextField(
                        label = "自定义源名称（可选）",
                        value = newSourceName,
                        onChange = { newSourceName = it },
                    )
                    Spacer(Modifier.height(8.dp))
                    SettingsTextField(
                        label = "源 JSON 地址（http/https/file）",
                        value = newSourceUrl,
                        onChange = { newSourceUrl = it },
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            text = "添加远程源",
                            onClick = {
                                repository.addCustomSource(newSourceName, newSourceUrl)
                                    .onSuccess {
                                        sources = store.sources()
                                        newSourceName = ""
                                        newSourceUrl = ""
                                        toast("已添加源：${it.name}")
                                    }
                                    .onFailure { toast("添加失败：${it.message ?: "地址无效"}") }
                            },
                        )
                        TextButton(
                            text = "导入本地源 JSON",
                            onClick = { sourcePicker.launch(arrayOf("application/json", "text/plain", "*/*")) },
                        )
                        TextButton(text = "刷新目录", onClick = { refreshToken++ })
                    }
                }
            }
        }

        item(key = "pet_market_search") {
            SmallTitle("宠物市场")
            Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    SettingsTextField(
                        label = "搜索宠物、作者或来源",
                        value = query,
                        onChange = { query = it },
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        when {
                            loading -> "正在加载市场目录…"
                            catalog.errors.isNotEmpty() -> "部分源加载失败：${catalog.errors.joinToString("；")}"
                            else -> "显示 ${visibleItems.size} / ${matchedItems.size} 个"
                        },
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        visibleItems.forEachIndexed { index, item ->
            item(key = "pet_item_${item.key}_$index") {
                PetMarketItemCard(
                    item = item,
                    installing = installingKey == item.key,
                    installed = installed.any { it.name == item.name && it.sourceName == item.sourceName },
                    onInstall = {
                        scope.launch {
                            installingKey = item.key
                            repository.install(item)
                                .onSuccess { pet ->
                                    reloadInstalled()
                                    if (overlayEnabled) startOverlay(pet)
                                    toast("已安装：${pet.name}")
                                }
                                .onFailure { toast("安装失败：${it.message ?: "下载或校验失败"}") }
                            installingKey = null
                        }
                    },
                    onOpenPage = {
                        if (item.pageUrl.isNotBlank()) {
                            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(item.pageUrl))) }
                        }
                    },
                )
            }
        }

        if (visibleItems.size < matchedItems.size) {
            item(key = "pet_load_more") {
                Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
                    TextButton(
                        text = "加载更多（还有 ${matchedItems.size - visibleItems.size} 个）",
                        onClick = { showCount += 60 },
                    )
                }
            }
        }

        item(key = "pet_installed") {
            SmallTitle("已安装宠物")
            Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            text = if (importing) "正在导入…" else "导入本地宠物 ZIP",
                            onClick = { petZipPicker.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
                        )
                    }
                    if (installed.isEmpty()) {
                        BasicComponent(title = "还没有宠物", summary = "从上面的市场安装，或导入本地 Codex Pet ZIP。")
                    } else {
                        installed.forEach { pet ->
                            Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                                Text(
                                    text = pet.name + if (pet.id == selectedId) "（使用中）" else "",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${pet.sourceName.ifBlank { "本地" }} · ${licenseBadge(PetLicenseClass.fromId(pet.licenseClass), pet.licenseRaw)}",
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton(
                                        text = if (pet.id == selectedId) "使用中" else "使用",
                                        onClick = {
                                            store.setSelectedPetId(pet.id)
                                            selectedId = pet.id
                                            if (overlayEnabled) startOverlay(pet)
                                            toast("已选择：${pet.name}")
                                        },
                                    )
                                    TextButton(
                                        text = "删除",
                                        onClick = {
                                            val wasSelected = pet.id == selectedId
                                            store.deletePet(pet.id)
                                            reloadInstalled()
                                            if (wasSelected) {
                                                if (overlayEnabled) {
                                                    val next = store.selectedPet()
                                                    if (next != null) startOverlay(next) else stopOverlay()
                                                }
                                            }
                                            toast("已删除：${pet.name}")
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        item(key = "pet_footer") {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text("说明：Eta 只按需从原站下载宠物包，不镜像、不二次分发；宠物包只允许 pet.json 和精灵图。")
            }
        }
    }
}

@Composable
private fun PetMarketItemCard(
    item: PetMarketItem,
    installing: Boolean,
    installed: Boolean,
    onInstall: () -> Unit,
    onOpenPage: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                PetPreviewImage(url = item.previewUrl.ifBlank { item.imageUrl })
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.name,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${item.sourceName} · ${item.author.ifBlank { "未知作者" }}",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "许可：${licenseBadge(item.license, item.licenseRaw)}" +
                            if (item.risk) " · 风险：${item.riskNote.ifBlank { "疑似同人/IP" }}" else "",
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (item.description.isNotBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = item.description,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (item.downloadable) {
                    TextButton(
                        text = when {
                            installing -> "安装中…"
                            installed -> "重新安装"
                            else -> "安装"
                        },
                        onClick = onInstall,
                    )
                } else {
                    TextButton(text = "打开原站", onClick = onOpenPage)
                }
                if (item.pageUrl.isNotBlank() && item.downloadable) {
                    TextButton(text = "查看原页", onClick = onOpenPage)
                }
            }
        }
    }
}

@Composable
private fun PetPreviewImage(url: String) {
    val bitmap by produceState<Bitmap?>(initialValue = null, key1 = url) {
        value = if (url.isBlank()) null else PetPreviewLoader.load(url)
    }
    Box(
        modifier = Modifier
            .size(72.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0x1A808080)),
        contentAlignment = Alignment.Center,
    ) {
        val frame = bitmap
        if (frame != null) {
            Image(
                bitmap = frame.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.fillMaxWidth(),
                contentScale = ContentScale.Crop,
            )
        } else {
            Icon(
                imageVector = Icons.Rounded.Pets,
                contentDescription = null,
                modifier = Modifier.size(28.dp),
            )
        }
    }
}

private fun licenseBadge(license: PetLicenseClass, raw: String): String {
    val label = when (license) {
        PetLicenseClass.OPEN -> "开放许可"
        PetLicenseClass.UNLICENSED -> "许可未声明"
        PetLicenseClass.NONCOMMERCIAL -> "非商用/仅个人"
        PetLicenseClass.PERMISSION_REQUIRED -> "需作者授权"
    }
    return if (raw.isBlank()) label else "$label（${raw.take(48)}）"
}
