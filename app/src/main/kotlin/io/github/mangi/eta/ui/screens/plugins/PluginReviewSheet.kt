package io.github.mangi.eta.ui.screens.plugins

import android.content.Context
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginHost
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.glass.GlassBottomSheet
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.glass.Close
import top.yukonga.miuix.kmp.icon.glass.Search
import io.github.mangi.eta.ui.components.glassOverlayFieldBackgroundColor
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal data class PluginDetailStat(val label: String, val value: String)

internal data class PluginPermissionItem(val title: String, val summary: String)

internal data class PluginDetailModel(
    val key: String,
    val title: String,
    val subtitle: String,
    val badge: String? = null,
    val accent: Color? = null,
    val stats: List<PluginDetailStat> = emptyList(),
    val description: String = "",
    val tags: List<String> = emptyList(),
    val checkTitle: String = "没有发现风险特征",
    val checkSummary: String = "",
    val checkWarning: Boolean = false,
    val features: List<String> = emptyList(),
    val featuresTitle: String = "声明能力",
    val flags: List<String> = emptyList(),
    val permissions: List<PluginPermissionItem> = emptyList(),
    val permissionsLoading: Boolean = false,
    val permissionsNote: String = "",
    val securityNotices: List<String> = emptyList(),
    val infoRows: List<Pair<String, String>> = emptyList(),
    val loadError: String? = null,
)

/**
 * 插件审查/详情面板：统一使用 Miuix 原生 GlassBottomSheet，带原生弹出与跟手动画。
 * 市场安装前用它展示来源、介绍、自动检查结果、将申请的能力；已安装插件也复用它做启用面板。
 */
@Composable
internal fun PluginDetailSheet(
    model: PluginDetailModel?,
    onDismissRequest: () -> Unit,
    primaryText: String,
    primaryEnabled: Boolean,
    onPrimary: () -> Unit,
    primaryLoading: Boolean = false,
    secondaryActions: List<Pair<String, () -> Unit>> = emptyList(),
    managementContent: (@Composable () -> Unit)? = null,
    show: Boolean = model != null,
    onDismissFinished: (() -> Unit)? = null,
    sheetTitle: String = "插件详情",
    permissionsTitle: String = "将申请的能力与权限",
) {
    var lastModel by remember { mutableStateOf(model) }
    var lastPrimaryText by remember { mutableStateOf(primaryText) }
    var lastPrimaryEnabled by remember { mutableStateOf(primaryEnabled) }
    var lastPrimaryLoading by remember { mutableStateOf(primaryLoading) }
    var lastOnPrimary by remember { mutableStateOf(onPrimary) }
    var lastSecondaryActions by remember { mutableStateOf(secondaryActions) }
    SideEffect {
        if (model != null) {
            lastModel = model
            lastPrimaryText = primaryText
            lastPrimaryEnabled = primaryEnabled
            lastPrimaryLoading = primaryLoading
            lastOnPrimary = onPrimary
            lastSecondaryActions = secondaryActions
        }
    }
    GlassBottomSheet(
        show = show,
        backdrop = io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop(),
        progressiveBlur = false,
        title = sheetTitle,
        onDismissRequest = onDismissRequest,
        onDismissFinished = onDismissFinished,
        insideMargin = DpSize(0.dp, 0.dp),
    ) { _ ->
        lastModel?.let { detail ->
            val density = LocalDensity.current
            val sheetHeight = with(density) { LocalWindowInfo.current.containerSize.height.toDp() } * 0.9f
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = sheetHeight)
                    .navigationBarsPadding(),
            ) {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false),
                    contentPadding = PaddingValues(bottom = 6.dp),
                ) {
                    item(key = "detail_header") {
                        PluginDetailHeader(detail)
                    }
                    if (detail.stats.isNotEmpty()) {
                        item(key = "detail_stats") {
                            PluginDetailStats(detail.stats)
                        }
                    }
                    if (detail.description.isNotBlank()) {
                        item(key = "detail_description") {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = "简介",
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                                Text(
                                    text = detail.description,
                                    style = MiuixTheme.textStyles.body2,
                                    color = MiuixTheme.colorScheme.onSurface,
                                )
                            }
                        }
                    }
                    if (detail.tags.isNotEmpty()) {
                        item(key = "detail_tags") {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = "标签",
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                                FlowChips(detail.tags)
                            }
                        }
                    }
                    item(key = "detail_check") {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "自动检查",
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                            Surface(
                                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)),
                                color = MiuixTheme.colorScheme.surfaceContainerHigh,
                            ) {
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = detail.checkTitle,
                                        style = MiuixTheme.textStyles.title4,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (detail.checkWarning) Color(0xFFC75B00) else MiuixTheme.colorScheme.primary,
                                    )
                                    if (detail.checkSummary.isNotBlank()) {
                                        Text(
                                            text = detail.checkSummary,
                                            style = MiuixTheme.textStyles.footnote2,
                                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (detail.features.isNotEmpty()) {
                        item(key = "detail_features") {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = detail.featuresTitle,
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                                SectionCard {
                                    detail.features.forEach { feature ->
                                        DetailBullet(feature)
                                    }
                                }
                            }
                        }
                    }
                    if (detail.flags.isNotEmpty()) {
                        item(key = "detail_flags") {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = "风险标记",
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = Color(0xFFC75B00),
                                )
                                SectionCard {
                                    detail.flags.forEach { flag ->
                                        DetailBullet(flag, Color(0xFFC75B00))
                                    }
                                }
                            }
                        }
                    }
                    item(key = "detail_permissions") {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = permissionsTitle,
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                            if (!detail.permissionsLoading && detail.securityNotices.isNotEmpty()) {
                                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(
                                        text = "敏感能力提示",
                                        style = MiuixTheme.textStyles.footnote2,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color(0xFFC75B00),
                                    )
                                    detail.securityNotices.forEach { notice ->
                                        Text(
                                            text = "• $notice",
                                            style = MiuixTheme.textStyles.footnote2,
                                            color = Color(0xFFC75B00),
                                        )
                                    }
                                }
                            }
                            SectionCard {
                                when {
                                    detail.permissionsLoading -> Text(
                                        text = "正在读取插件包并做静态审查…",
                                        style = MiuixTheme.textStyles.body2,
                                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    )
                                    detail.permissions.isEmpty() -> Text(
                                        text = detail.permissionsNote.ifBlank { "声明式插件，只贡献文案、界面或静态资源，不申请敏感权限。" },
                                        style = MiuixTheme.textStyles.body2,
                                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    )
                                    else -> detail.permissions.forEachIndexed { index, item ->
                                        if (index > 0) Spacer(modifier = Modifier.height(8.dp))
                                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Text(
                                                text = item.title,
                                                style = MiuixTheme.textStyles.body2,
                                                fontWeight = FontWeight.SemiBold,
                                                color = MiuixTheme.colorScheme.onSurface,
                                            )
                                            if (item.summary.isNotBlank()) {
                                                Text(
                                                    text = item.summary,
                                                    style = MiuixTheme.textStyles.footnote2,
                                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            if (detail.permissionsNote.isNotBlank() && detail.permissions.isNotEmpty()) {
                                Text(
                                    text = detail.permissionsNote,
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                        }
                    }
                    if (detail.loadError != null) {
                        item(key = "detail_error") {
                            Text(
                                text = "审查信息读取失败：${detail.loadError}",
                                style = MiuixTheme.textStyles.footnote1,
                                color = Color(0xFFC75B00),
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
                            )
                        }
                    }
                    if (detail.infoRows.isNotEmpty()) {
                        item(key = "detail_info") {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = "信息",
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                                SectionCard {
                                    detail.infoRows.forEachIndexed { index, row ->
                                        if (index > 0) {
                                            Spacer(modifier = Modifier.height(10.dp))
                                        }
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.Top,
                                        ) {
                                            Text(
                                                text = row.first,
                                                style = MiuixTheme.textStyles.body2,
                                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                                modifier = Modifier.width(88.dp),
                                            )
                                            Text(
                                                text = row.second,
                                                style = MiuixTheme.textStyles.body2,
                                                color = MiuixTheme.colorScheme.onSurface,
                                                modifier = Modifier.weight(1f),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (managementContent != null) {
                        item(key = "detail_management") {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = "管理",
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                                managementContent()
                            }
                        }
                    }
                }
                if (lastSecondaryActions.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .padding(top = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        lastSecondaryActions.forEach { (label, action) ->
                            TextButton(
                                text = label,
                                onClick = action,
                                modifier = Modifier.weight(1f).height(46.dp),
                                cornerRadius = 14.dp,
                            )
                        }
                    }
                }
                TextButton(
                    text = lastPrimaryText,
                    onClick = lastOnPrimary,
                    enabled = lastPrimaryEnabled && !lastPrimaryLoading,
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(top = 8.dp, bottom = 12.dp)
                        .height(50.dp),
                    cornerRadius = 16.dp,
                )
            }
        }
    }
}

@Composable
private fun PluginDetailHeader(detail: PluginDetailModel) {
    val accent = detail.accent ?: Color(0xFFDCE8FF)
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(top = 2.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier.size(62.dp).clip(RoundedCornerShape(18.dp)).background(accent),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = detail.title.trim().take(1).uppercase().ifBlank { "P" },
                style = MiuixTheme.textStyles.title1,
                fontWeight = FontWeight.SemiBold,
                color = MiuixTheme.colorScheme.onSurface,
            )
        }
        Spacer(modifier = Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = detail.title,
                style = MiuixTheme.textStyles.title2,
                fontWeight = FontWeight.SemiBold,
                color = MiuixTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = detail.subtitle,
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            detail.badge?.takeIf { it.isNotBlank() }?.let { badge ->
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MiuixTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Text(
                        text = badge,
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun PluginDetailStats(stats: List<PluginDetailStat>) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
        stats.forEach { stat ->
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.weight(1f)) {
                Text(
                    text = stat.value,
                    style = MiuixTheme.textStyles.title3,
                    fontWeight = FontWeight.SemiBold,
                    color = MiuixTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stat.label,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
    }
}

@Composable
private fun SectionCard(content: @Composable () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)),
        color = MiuixTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            content()
        }
    }
}

@Composable
private fun DetailBullet(text: String, color: Color = MiuixTheme.colorScheme.onSurface) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = "·",
            style = MiuixTheme.textStyles.body2,
            color = color,
            modifier = Modifier.width(12.dp),
        )
        Text(
            text = text,
            style = MiuixTheme.textStyles.body2,
            color = color,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun FlowChips(items: List<String>) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        items.chunked(3).forEach { rowItems ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                rowItems.forEach { item ->
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MiuixTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        Text(
                            text = item,
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

// ---------- 插件包静态审查 ----------

internal data class EtapReviewInspection(
    val capabilities: Set<String>,
    val sidecarScripts: Int = 0,
    val skillCount: Int = 0,
    val promptCount: Int = 0,
    val sidecarPermissions: List<String> = emptyList(),
)

private val capabilityCopy: Map<String, Pair<String, String>> = mapOf(
    PluginCapability.NETWORK to ("访问网络" to "通过宿主网络代理发起联网请求"),
    PluginCapability.FILES to ("读写文件" to "在授权范围内读取或写入文件"),
    PluginCapability.TERMINAL to ("执行命令" to "调用终端或运行系统命令"),
    PluginCapability.MCP to ("连接器与 MCP" to "读取或提供 MCP 连接器目录及服务"),
    PluginCapability.MODEL to ("调用模型" to "使用宿主配置的模型或提供模型适配器"),
    PluginCapability.HOST_MODEL to ("调用宿主大模型" to "使用你当前配置的模型、API Key 和额度发起额外请求，可能产生 Token 费用；请求内容会发送给当前模型服务商"),
    PluginCapability.SECRETS to ("保存密钥" to "在宿主加密存储中保存 API Key 等敏感配置"),
    PluginCapability.UI_AUTOMATION to ("界面自动化" to "模拟点击、输入或读取界面控件"),
    PluginCapability.DEVICE to ("设备能力" to "访问设备状态或系统能力"),
    PluginCapability.MULTIMODAL_GENERATION to ("图像与多模态生成" to "生成图片、视频或音频内容，或向模型提供媒体生成工具"),
    PluginCapability.STORAGE to ("本地存储" to "使用插件专属持久化存储"),
    PluginCapability.UI to ("界面模块" to "向宿主贡献界面页面或组件"),
    PluginCapability.PROMPT to ("注入提示词" to "向系统提示词加入声明式内容"),
    PluginCapability.PROMPT_OVERRIDE to ("覆盖提示词" to "替换或接管核心提示词策略"),
    PluginCapability.AGENT_PRESETS to ("Agent 预设" to "向模式选择贡献 Agent 预设"),
    PluginCapability.AGENT_CONTROLS to ("Agent 控制项" to "向输入区贡献可切换的 Agent 控制项"),
    PluginCapability.SKILLS to ("提供 Skill" to "向模型提供可读取的 Skill 说明"),
    PluginCapability.SERVICES to ("插件服务" to "向其他插件提供或调用 JSON 服务"),
    PluginCapability.SCHEDULER to ("定时任务" to "注册定时触发任务"),
    PluginCapability.BACKGROUND_EVENTS to ("后台事件" to "监听宿主事件并在后台处理回调"),
    PluginCapability.TTS to ("语音合成" to "调用或提供文字转语音能力"),
    PluginCapability.WEB_SEARCH to ("联网搜索" to "调用或接管联网搜索源"),
    PluginCapability.WEB_FETCH to ("网页读取" to "读取网页正文并转换为文本"),
    PluginCapability.ASR to ("语音识别" to "调用或接管语音转写能力"),
    PluginCapability.KNOWLEDGE to ("知识库" to "解析或检索知识库文件"),
    PluginCapability.MEMORY to ("长期记忆" to "读写档案记忆"),
    PluginCapability.CONNECTORS to ("连接器目录" to "提供或接管连接器目录"),
    PluginCapability.COMPACTION to ("上下文压缩" to "提供或接管长对话摘要压缩"),
    PluginCapability.CONTEXT to ("上下文文本" to "向上下文加入静态文本片段"),
    PluginCapability.AGENT_TOOLS to ("Agent 工具" to "向模型注册可调用工具"),
    PluginCapability.AGENT_HOOKS to ("Agent 钩子" to "在对话生命周期关键节点介入"),
    PluginCapability.AGENT_OBSERVER to ("Agent 观察器" to "旁路观察对话过程"),
    PluginCapability.AGENT_WORKFLOW to ("工作流建议" to "在每轮对话提供指导建议"),
    PluginCapability.EXECUTION_ENVIRONMENT to ("执行环境" to "提供或使用 Linux 执行环境"),
    PluginCapability.EXECUTION_BACKEND to ("执行后端" to "向执行后端注册能力"),
    PluginCapability.RUNTIME_FAMILIES to ("运行时扩展" to "安装并运行第三方运行时制品"),
    PluginCapability.SIDECAR to ("辅内核调用" to "调用 Node/Cordis 兼容侧车"),
    PluginCapability.SIDECAR_PLUGIN to ("Node/Cordis 脚本" to "在 Node 兼容环境中运行插件脚本"),
)

/** 只为真正可能造成费用、数据泄露或本机执行风险的能力生成提示；普通能力不弹额外提醒。 */
internal fun securityNoticesForCapabilities(capabilities: Collection<String>): List<String> {
    val notices = ArrayList<String>()
    if (PluginCapability.HOST_MODEL in capabilities) {
        notices.add("调用宿主大模型：会使用你当前配置的模型与额度，可能产生 Token 费用，请求内容会发送给当前模型服务商。")
    }
    if (PluginCapability.SIDECAR_PLUGIN in capabilities || PluginCapability.SIDECAR in capabilities) {
        notices.add("运行侧车脚本：会在 Node/Cordis 兼容环境中执行插件代码，可访问该环境内的数据和网络。")
    }
    if (PluginCapability.RUNTIME_FAMILIES in capabilities) {
        notices.add("第三方运行时：会下载并执行插件提供的运行时制品。")
    }
    if (PluginCapability.TERMINAL in capabilities || PluginCapability.EXECUTION_ENVIRONMENT in capabilities) {
        notices.add("命令/Linux 环境：可能执行本机命令并修改文件或环境状态。")
    }
    if (PluginCapability.FILES in capabilities) {
        notices.add("读写文件：可在授权范围内读取或修改文件。")
    }
    if (PluginCapability.UI_AUTOMATION in capabilities) {
        notices.add("界面自动化：可模拟点击、输入或读取界面控件。")
    }
    if (PluginCapability.DEVICE in capabilities) {
        notices.add("设备能力：可访问设备状态与系统能力。")
    }
    if (PluginCapability.SECRETS in capabilities) {
        notices.add("保存密钥：会在宿主加密存储中保存 API Key 等敏感凭据。")
    }
    return notices
}

internal fun permissionItemsForCapabilities(capabilities: Collection<String>): List<PluginPermissionItem> =
    capabilities.sortedWith(compareBy { it }).map { capability ->
        val copy = capabilityCopy[capability]
        PluginPermissionItem(
            title = copy?.first ?: capability,
            summary = copy?.second ?: "声明并使用宿主能力 $capability",
        )
    }

private val cordisServiceCopy: Map<String, String> = mapOf(
    "fs" to "访问文件系统",
    "bash" to "执行 Bash 命令",
    "subprocess" to "启动子进程",
    "web" to "发起网络请求",
    "tools" to "注册或调用 Agent 工具",
    "systemPrompt" to "注入或修改系统提示词",
    "sessions" to "读取会话数据",
    "agents" to "访问 Agent 运行时",
    "subagents" to "派发子智能体",
    "skills" to "读写 Skill",
    "attachments" to "读取会话附件",
    "connectors" to "访问连接器",
    "commands" to "注册聊天命令",
    "userInteraction" to "弹出交互或确认框",
    "tokenMeter" to "读取 Token 用量",
    "jobs" to "管理后台任务",
    "tasks" to "管理任务",
    "pty" to "创建伪终端",
    "terminals" to "操作终端",
    "goals" to "操作目标模式",
    "agentTeams" to "操作智能体团队",
    "llm" to "调用大语言模型",
)

private val cordisServiceRegex = Regex(
    "\\b(?:ctx|this\\.ctx|app)\\.(fs|bash|subprocess|web|tools|systemPrompt|sessions|agents|subagents|skills|attachments|connectors|commands|userInteraction|tokenMeter|jobs|tasks|pty|terminals|goals|agentTeams|llm)\\b",
)

/** 读取 ETAP 包内的 manifest.json 与脚本，做不执行代码的安装前静态审查。 */
internal fun inspectEtapArchive(bytes: ByteArray): EtapReviewInspection {
    var capabilities = emptySet<String>()
    var skillCount = 0
    var promptCount = 0
    var sidecarScripts = 0
    val serviceNames = linkedSetOf<String>()
    val sourceChunks = StringBuilder()
    ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
        while (true) {
            val entry = zip.nextEntry ?: break
            val name = entry.name
            if (entry.isDirectory) continue
            val isWanted = name == "manifest.json" ||
                (name.startsWith("sidecar/") && name.endsWith(".js", ignoreCase = true)) ||
                (name.startsWith("sidecar/") && name.endsWith(".mjs", ignoreCase = true)) ||
                (name.startsWith("tools/") && name.endsWith(".js", ignoreCase = true))
            if (!isWanted) {
                if (name.startsWith("skills/") && name.endsWith("SKILL.md")) skillCount += 1
                if (name.startsWith("prompts/") && name.endsWith(".md")) promptCount += 1
                continue
            }
            val text = runCatching {
                zip.readBytes().takeIf { it.size <= 512 * 1024 }?.toString(Charsets.UTF_8)
            }.getOrNull() ?: continue
            if (name == "manifest.json") {
                runCatching {
                    val json = JSONObject(text)
                    // ETAP 包内 manifest.json 是 {"manifest": {...}, "tools": [...]} 包装结构，兼容裸清单。
                    val manifest = json.optJSONObject("manifest") ?: json
                    val array = manifest.optJSONArray("capabilities") ?: JSONArray()
                    capabilities = buildSet {
                        for (index in 0 until array.length()) {
                            val raw = array.optString(index)
                            if (raw.isNotBlank()) add(PluginCapability.normalize(raw))
                        }
                    }
                }
            } else {
                if (name.startsWith("sidecar/")) sidecarScripts += 1
                if (sourceChunks.length < 400_000) sourceChunks.append('\n').append(text.take(120_000))
                cordisServiceRegex.findAll(text).forEach { match -> serviceNames.add(match.groupValues[1]) }
            }
        }
    }
    val source = sourceChunks.toString()
    val findings = linkedSetOf<String>()
    if (Regex("\\b(child_process|execSync|spawnSync|execFile|spawn\\s*\\()").containsMatchIn(source)) {
        findings.add("执行系统命令或启动子进程")
    }
    if (Regex("\\b(fetch\\s*\\(|https?\\.request|axios|node-fetch)").containsMatchIn(source)) {
        findings.add("发起网络请求")
    }
    if (Regex("\\bprocess\\.env\\b").containsMatchIn(source)) {
        findings.add("读取进程环境变量")
    }
    serviceNames.mapNotNullTo(findings) { cordisServiceCopy[it] }
    return EtapReviewInspection(
        capabilities = capabilities,
        sidecarScripts = sidecarScripts,
        skillCount = skillCount,
        promptCount = promptCount,
        sidecarPermissions = findings.toList(),
    )
}

// ---------- 一次性授予全部权限并启用 ----------

/**
 * 一键启用：把插件声明的、宿主允许授予的全部能力一次性写入授权，再启用插件，
 * 不再让用户逐项点开关或逐条授权。
 */
internal fun enablePluginWithAllPermissions(host: PluginHost, id: String) {
    val declared = host.declaredCapabilities(id)
    val grantable = declared.filterTo(linkedSetOf()) { host.canGrantCapability(id, it) }
    if (grantable.isNotEmpty()) host.grantCapabilities(id, grantable)
    val missing = declared - host.grantedCapabilities(id)
    if (missing.isNotEmpty()) {
        val labels = permissionItemsForCapabilities(missing).joinToString("、") { it.title }
        throw IllegalStateException("以下能力超出宿主允许范围，无法授予：$labels")
    }
    host.enable(id, manual = true)
}

// ---------- 安装来源记录 ----------

private const val PLUGIN_SOURCE_PREFS = "eta_plugin_install_sources"

internal fun recordPluginInstallSource(context: Context, pluginId: String, source: String) {
    if (pluginId.isBlank() || source.isBlank()) return
    context.applicationContext.getSharedPreferences(PLUGIN_SOURCE_PREFS, Context.MODE_PRIVATE)
        .edit().putString(pluginId, source).apply()
}

internal fun installedPluginSourceLabel(context: Context, pluginId: String): String {
    val stored = context.applicationContext.getSharedPreferences(PLUGIN_SOURCE_PREFS, Context.MODE_PRIVATE)
        .getString(pluginId, null)
    if (!stored.isNullOrBlank()) return stored
    return if (pluginId.startsWith("dsh.")) {
        "DSH 兼容插件 · 通过插件市场或远程安装"
    } else {
        "外部 ETAP 插件包"
    }
}


/**
 * 受控文本输入框：直接持有 TextFieldValue，输入时光标位置完全跟随用户输入，
 * 不会因为父级重组或逐字 trim 把光标弹回开头（修复远程安装输入倒序/光标前跳）。
 */
@Composable
internal fun PluginInputField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    compact: Boolean = false,
    onSearch: () -> Unit = {},
) {
    var textFieldValue by remember { mutableStateOf(TextFieldValue(value, selection = androidx.compose.ui.text.TextRange(value.length))) }
    SideEffect {
        if (textFieldValue.text != value) {
            textFieldValue = TextFieldValue(value, selection = androidx.compose.ui.text.TextRange(value.length))
        }
    }
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(999.dp),
        color = glassOverlayFieldBackgroundColor(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(if (compact) 44.dp else 54.dp)
                .padding(horizontal = if (compact) 12.dp else 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = MiuixIcons.Glass.Search,
                contentDescription = null,
                tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.size(if (compact) 17.dp else 20.dp),
            )
            BasicTextField(
                value = textFieldValue,
                onValueChange = { updated ->
                    if (enabled) {
                        textFieldValue = updated
                        if (updated.text != value) onValueChange(updated.text)
                    }
                },
                modifier = Modifier.weight(1f),
                enabled = enabled,
                singleLine = true,
                textStyle = if (compact) {
                    MiuixTheme.textStyles.body2.copy(color = MiuixTheme.colorScheme.onSurface)
                } else {
                    MiuixTheme.textStyles.body1.copy(color = MiuixTheme.colorScheme.onSurface)
                },
                cursorBrush = SolidColor(MiuixTheme.colorScheme.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { if (enabled) onSearch() }),
                decorationBox = { innerTextField ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (textFieldValue.text.isEmpty()) {
                            Text(
                                text = placeholder,
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        innerTextField()
                    }
                },
            )
            if (textFieldValue.text.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .clickable(enabled = enabled) {
                            textFieldValue = TextFieldValue("")
                            onValueChange("")
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = MiuixIcons.Glass.Close,
                        contentDescription = "清空",
                        tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

/** 原生底部输入面板：用于添加索引源、远程安装等，避免自绘小弹窗与按钮挤在一起。 */
@Composable
internal fun PluginInputSheet(
    show: Boolean,
    title: String,
    summary: String,
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    confirmText: String,
    onConfirm: () -> Unit,
    onDismissRequest: () -> Unit,
    confirmEnabled: Boolean,
    loading: Boolean = false,
    errorText: String? = null,
) {
    GlassBottomSheet(
        show = show,
        backdrop = io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop(),
        progressiveBlur = false,
        title = title,
        onDismissRequest = { if (!loading) onDismissRequest() },
        insideMargin = DpSize(0.dp, 0.dp),
    ) { _ ->
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = summary,
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(top = 2.dp),
            )
            PluginInputField(
                value = value,
                onValueChange = onValueChange,
                placeholder = label,
                enabled = !loading,
                onSearch = { if (confirmEnabled && !loading) onConfirm() },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
            )
            if (!errorText.isNullOrBlank()) {
                Text(
                    text = errorText,
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.error,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                )
            }
            TextButton(
                text = if (loading) "处理中…" else confirmText,
                onClick = onConfirm,
                enabled = confirmEnabled && !loading,
                colors = ButtonDefaults.textButtonColorsPrimary(),
                cornerRadius = 16.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(top = 4.dp)
                    .height(50.dp),
            )
        }
    }
}
