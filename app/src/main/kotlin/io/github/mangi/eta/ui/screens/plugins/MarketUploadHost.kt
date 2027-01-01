package io.github.mangi.eta.ui.screens.plugins

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.EtaTextButton
import io.github.mangi.eta.ui.components.EtaWindowDialog
import io.github.mangi.eta.ui.components.SettingsTextField
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 全局上传流程：插件页上传图标和聊天框口令都通过 [MarketUploadBus] 触发。
 * 上传会以当前 GitHub 账号向仓库提交 `submissions/` 文件并自动开 Pull Request。
 */
@Composable
internal fun MarketUploadHost() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val client = remember { MarketUploadClient(AgentHttpClient.client) }

    var chooserVisible by remember { mutableStateOf(false) }
    var pendingKind by remember { mutableStateOf<MarketUploadKind?>(null) }
    var prepared by remember { mutableStateOf<PreparedMarketSubmission?>(null) }
    var failedPrepared by remember { mutableStateOf<PreparedMarketSubmission?>(null) }
    var summary by remember { mutableStateOf("") }
    var author by remember { mutableStateOf("") }
    var token by remember { mutableStateOf(MarketUploadTokenStore.read(context)) }
    var busyMessage by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var uploadResult by remember { mutableStateOf<MarketUploadResult?>(null) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val kind = pendingKind
        if (uri == null || kind == null) return@rememberLauncherForActivityResult
        busyMessage = "正在校验${kind.label}文件…"
        progress = "只会读取这个文件，不会修改原文件"
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    when (kind) {
                        MarketUploadKind.PLUGIN -> preparePluginSubmission(context, uri)
                        MarketUploadKind.SKILL -> prepareSkillSubmission(context, uri)
                    }
                }
            }
            busyMessage = null
            progress = ""
            outcome.onSuccess { item ->
                prepared = item
                summary = item.summary
                author = ""
                token = MarketUploadTokenStore.read(context)
            }.onFailure { failure ->
                errorMessage = "文件校验失败：${failure.message ?: failure.javaClass.simpleName}"
            }
        }
    }

    fun launchPicker(kind: MarketUploadKind) {
        pendingKind = kind
        chooserVisible = false
        runCatching { picker.launch(marketUploadMimeTypes(kind)) }
            .onFailure { errorMessage = it.message ?: "无法打开文件选择器" }
    }

    LaunchedEffect(Unit) {
        MarketUploadBus.requests.collect { request ->
            prepared = null
            uploadResult = null
            errorMessage = null
            val kind = request.kind
            if (kind == null) {
                chooserVisible = true
            } else {
                launchPicker(kind)
            }
        }
    }

    if (chooserVisible) {
        EtaWindowDialog(
            show = true,
            title = "上传到 Eta 市场",
            summary = "选择要上传的内容。上传会通过 GitHub Pull Request 提交，校验并合并后进入市场。",
            onDismissRequest = { chooserVisible = false },
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                EtaTextButton(
                    text = "上传插件（.etap）",
                    onClick = { launchPicker(MarketUploadKind.PLUGIN) },
                    modifier = Modifier.fillMaxWidth(),
                )
                EtaTextButton(
                    text = "上传 Skill（.zip / SKILL.md）",
                    onClick = { launchPicker(MarketUploadKind.SKILL) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = "也可以在聊天框直接说：帮我上传一下这个插件 / 帮我上传一下这个 Skill",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            DialogActions(
                confirmText = "关闭",
                showCancel = false,
                onCancel = { chooserVisible = false },
                onConfirm = { chooserVisible = false },
            )
        }
    }

    prepared?.let { item ->
        EtaWindowDialog(
            show = true,
            title = "提交${item.kind.label}到 Eta 市场",
            summary = "将自动创建 GitHub Pull Request；合并到 main 后会自动同步到市场分支。",
            onDismissRequest = { if (busyMessage == null) prepared = null },
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "${item.name}  ·  v${item.version}",
                    style = MiuixTheme.textStyles.title4,
                    fontWeight = FontWeight.SemiBold,
                    color = MiuixTheme.colorScheme.onSurface,
                )
                Text(
                    text = "标识：${item.key} · 文件 ${item.files.size} 个",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                SettingsTextField(
                    label = "简介（可选）",
                    value = summary,
                    onChange = { summary = it },
                )
                SettingsTextField(
                    label = "作者署名（可选）",
                    value = author,
                    onChange = { author = it },
                )
                SettingsTextField(
                    label = "GitHub 令牌（只保存在本机）",
                    value = token,
                    secret = true,
                    onChange = { token = it },
                )
                Text(
                    text = "令牌需要 public_repo 权限；Fine-grained 令牌需要目标仓库的 Contents 与 Pull requests 读写权限。上传只会把文件提交到目标仓库的 Pull Request，不会发送到其他地方。",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                EtaTextButton(
                    text = "去 GitHub 创建令牌",
                    onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(
                                    Intent.ACTION_VIEW,
                                    Uri.parse("https://github.com/settings/tokens/new?scopes=public_repo&description=Eta%20Market%20Upload"),
                                ),
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            DialogActions(
                confirmText = "提交 PR",
                cancelText = "取消",
                confirmEnabled = token.isNotBlank() && busyMessage == null,
                onCancel = { if (busyMessage == null) prepared = null },
                onConfirm = {
                    val target = prepared ?: return@DialogActions
                    val cleanToken = token.trim()
                    if (cleanToken.isEmpty()) return@DialogActions
                    MarketUploadTokenStore.write(context, cleanToken)
                    prepared = null
                    busyMessage = "正在提交到 GitHub…"
                    progress = "正在连接 GitHub…"
                    val mainHandler = Handler(Looper.getMainLooper())
                    scope.launch {
                        val outcome = withContext(Dispatchers.IO) {
                            runCatching {
                                client.upload(
                                    token = cleanToken,
                                    prepared = target,
                                    summary = summary,
                                    author = author,
                                ) { message ->
                                    mainHandler.post { progress = message }
                                }
                            }
                        }
                        busyMessage = null
                        progress = ""
                        outcome.onSuccess { result ->
                            uploadResult = result
                        }.onFailure { failure ->
                            failedPrepared = target
                            errorMessage = failure.message ?: failure.javaClass.simpleName
                        }
                    }
                },
            )
        }
    }

    if (busyMessage != null) {
        EtaWindowDialog(
            show = true,
            title = busyMessage,
            summary = progress.ifBlank { "请稍候…" },
            onDismissRequest = null,
        ) {
            Box(modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp), contentAlignment = Alignment.Center) {
                InfiniteProgressIndicator(size = 30.dp)
            }
        }
    }

    errorMessage?.let { message ->
        EtaWindowDialog(
            show = true,
            title = "上传失败",
            summary = message,
            onDismissRequest = { errorMessage = null },
        ) {
            DialogActions(
                confirmText = "重试",
                cancelText = "关闭",
                onCancel = { errorMessage = null },
                onConfirm = {
                    errorMessage = null
                    prepared = failedPrepared
                    failedPrepared = null
                },
            )
        }
    }

    uploadResult?.let { result ->
        EtaWindowDialog(
            show = true,
            title = "已创建 Pull Request #${result.prNumber}",
            summary = "PR 链接：${result.prUrl}",
            onDismissRequest = { uploadResult = null },
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "校验通过并合并到 main 后，GitHub Actions 会自动同步到市场分支。",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                EtaTextButton(
                    text = "在浏览器打开 PR",
                    onClick = {
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(result.prUrl)))
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                EtaTextButton(
                    text = "复制 PR 链接",
                    onClick = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        clipboard?.setPrimaryClip(ClipData.newPlainText("Eta PR", result.prUrl))
                        Toast.makeText(context, "已复制 PR 链接", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            DialogActions(
                confirmText = "完成",
                showCancel = false,
                onCancel = { uploadResult = null },
                onConfirm = { uploadResult = null },
            )
        }
    }
}
