package io.github.mangi.eta.ui.screens.plugins

import android.content.Context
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
 * 插件页上传入口：只在本地校验并暂存投稿文件，然后交给聊天里的模型，
 * 由模型通过用户已经配置好的 GitHub 连接器创建 Pull Request。
 * App 自己不保存 GitHub 令牌，也不直接调用 GitHub API。
 */
@Composable
internal fun MarketUploadHost(
    onHandoff: (prompt: String, stagedDirectory: String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // r36 曾把用户输入的 GitHub 令牌明文写进 SharedPreferences；升级后立刻清掉旧值。
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            runCatching {
                context.applicationContext.getSharedPreferences("eta_market_upload", Context.MODE_PRIVATE)
                    .edit()
                    .remove("github_token")
                    .commit()
            }
        }
    }

    var chooserVisible by remember { mutableStateOf(false) }
    var pendingKind by remember { mutableStateOf<MarketUploadKind?>(null) }
    var prepared by remember { mutableStateOf<PreparedMarketSubmission?>(null) }
    var failedPrepared by remember { mutableStateOf<PreparedMarketSubmission?>(null) }
    var summary by remember { mutableStateOf("") }
    var author by remember { mutableStateOf("") }
    var busyMessage by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }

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
            summary = "选择要上传的内容。App 只做本地校验与暂存，随后交给模型用你已连接的 GitHub 连接器创建 Pull Request。",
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
                    text = "也可以直接把 .etap 或 Skill 文件发到聊天里，说：帮我上传一下这个插件 / 帮我上传一下这个 Skill。",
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
            summary = "将交给聊天里的模型，通过你已连接的 GitHub 连接器创建 Pull Request；合并到 main 后会自动同步到市场分支。",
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
                Text(
                    text = "不需要在 App 里填写 GitHub Token。模型会复用你在「连接器」里配置好的 GitHub 远程连接器，Token 继续由 MCP 的安全存储保管。",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            DialogActions(
                confirmText = "交给模型提 PR",
                cancelText = "取消",
                confirmEnabled = busyMessage == null,
                onCancel = { if (busyMessage == null) prepared = null },
                onConfirm = {
                    val target = prepared ?: return@DialogActions
                    val cleanSummary = summary.trim()
                    val cleanAuthor = author.trim()
                    prepared = null
                    busyMessage = "正在准备投稿文件…"
                    progress = "写入 submissions 目录并附加给模型"
                    scope.launch {
                        val outcome = withContext(Dispatchers.IO) {
                            runCatching {
                                val stagedDirectory = stageMarketSubmission(
                                    context = context,
                                    prepared = target,
                                    summary = cleanSummary,
                                    author = cleanAuthor,
                                )
                                marketSubmissionPrompt(
                                    prepared = target,
                                    summary = cleanSummary,
                                    author = cleanAuthor,
                                    stagedDirectory = stagedDirectory,
                                ) to stagedDirectory.absolutePath
                            }
                        }
                        busyMessage = null
                        progress = ""
                        outcome.onSuccess { (prompt, stagedDirectory) ->
                            Toast.makeText(context, "已交给模型，正在打开聊天", Toast.LENGTH_SHORT).show()
                            onHandoff(prompt, stagedDirectory)
                        }.onFailure { failure ->
                            failedPrepared = target
                            errorMessage = "投稿准备失败：${failure.message ?: failure.javaClass.simpleName}"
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
}
