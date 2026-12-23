package io.github.mangi.eta.ui.screens.cloud

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.cloud.CloudDriveAccount
import io.github.mangi.eta.agent.cloud.CloudDriveProvider
import io.github.mangi.eta.agent.cloud.QrLoginState
import io.github.mangi.eta.ui.components.EtaArrowPreference
import io.github.mangi.eta.ui.components.EtaCard
import io.github.mangi.eta.ui.components.EtaPreferenceDefaults
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaTextButton
import io.github.mangi.eta.ui.components.EtaWindowDialog
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.model.AgentCloudDriveAction
import io.github.mangi.eta.ui.model.AgentCloudDriveUiState
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun CloudDriveProviderScreen(
    providerId: String,
    state: AgentCloudDriveUiState,
    onAction: (AgentCloudDriveAction) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val provider = CloudDriveProvider.fromId(providerId)
    if (provider == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    var pendingDisconnect by remember { mutableStateOf(false) }
    var appId by remember { mutableStateOf("") }
    var clientId by remember { mutableStateOf("") }
    var clientSecret by remember { mutableStateOf("") }
    val uriHandler = LocalUriHandler.current
    val connected = provider.id in state.connected
    val busy = state.busyProvider == provider.id

    ScaffoldPage(
        title = cloudDriveName(provider),
        onBack = onBack,
        modifier = modifier,
    ) {
        item(key = "hero") {
            if (connected) {
                AccountCard(provider, state.accounts[provider.id])
            }
        }
        if (connected) {
            item(key = "disconnect") {
                EtaTextButton(
                    text = stringResource(R.string.cloud_drive_disconnect),
                    onClick = { pendingDisconnect = true },
                    enabled = state.busyProvider == null,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = EtaPreferenceDefaults.SidePadding)
                        .padding(top = 8.dp),
                    colors = ButtonDefaults.textButtonColors(textColor = MiuixTheme.colorScheme.error),
                )
            }
        } else {
            item(key = "guide") {
                GuideGroup(provider) { uriHandler.openUri(platformUrl(provider)) }
            }
            item(key = "form") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = EtaPreferenceDefaults.SidePadding)
                        .padding(top = EtaPreferenceDefaults.GroupSpacing),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (provider == CloudDriveProvider.Pan115) {
                        Field(
                            value = appId,
                            onValueChange = { appId = it },
                            label = stringResource(R.string.cloud_drive_115_client_id),
                            enabled = !state.signingIn,
                        )
                        PrimaryButton(
                            text = stringResource(R.string.cloud_drive_115_start),
                            enabled = !state.signingIn && appId.isNotBlank(),
                            onClick = { onAction(AgentCloudDriveAction.StartQrLogin(appId)) },
                        )
                        if (state.signingIn) {
                            InfiniteProgressIndicator(size = 18.dp)
                        }
                    } else {
                        Field(
                            value = clientId,
                            onValueChange = { clientId = it },
                            label = stringResource(R.string.cloud_drive_123_client_id),
                            enabled = !busy,
                        )
                        Field(
                            value = clientSecret,
                            onValueChange = { clientSecret = it },
                            label = stringResource(R.string.cloud_drive_123_client_secret),
                            enabled = !busy,
                            secret = true,
                        )
                        PrimaryButton(
                            text = stringResource(R.string.cloud_drive_connect),
                            enabled = !busy && clientId.isNotBlank() && clientSecret.isNotBlank(),
                            onClick = { onAction(AgentCloudDriveAction.Connect123(clientId, clientSecret)) },
                        )
                        if (busy) {
                            InfiniteProgressIndicator(size = 18.dp)
                        }
                    }
                }
            }
            val qr = state.qr
            if (provider == CloudDriveProvider.Pan115 && qr != null && state.qrState != QrLoginState.Confirmed) {
                item(key = "qr") {
                    EtaCard(
                        modifier = Modifier
                            .padding(horizontal = EtaPreferenceDefaults.SidePadding)
                            .padding(top = EtaPreferenceDefaults.GroupSpacing),
                        insideMargin = PaddingValues(16.dp),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(0.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            QrImage(qr.content)
                            Text(
                                text = when (state.qrState) {
                                    QrLoginState.Scanned -> stringResource(R.string.cloud_drive_qr_scanned)
                                    QrLoginState.Confirmed -> stringResource(R.string.cloud_drive_qr_confirmed)
                                    else -> state.qrMessage.ifBlank { stringResource(R.string.cloud_drive_qr_waiting) }
                                },
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                            EtaTextButton(
                                text = stringResource(R.string.cloud_drive_qr_cancel),
                                onClick = { onAction(AgentCloudDriveAction.CancelQrLogin) },
                            )
                        }
                    }
                }
            }
        }
        item(key = "bottom") { Spacer(modifier = Modifier.height(24.dp)) }
    }

    if (pendingDisconnect) {
        val cancel = { pendingDisconnect = false }
        val confirm = {
            pendingDisconnect = false
            onAction(AgentCloudDriveAction.Disconnect(provider.id))
        }
        val title = cloudDriveName(provider)
        EtaWindowDialog(
            show = true,
            title = title,
            summary = stringResource(R.string.cloud_drive_disconnect_confirm),
            onDismissRequest = cancel,
        ) {
            DialogActions(
                confirmText = stringResource(R.string.cloud_drive_disconnect),
                cancelText = stringResource(R.string.action_cancel),
                destructive = true,
                onCancel = cancel,
                onConfirm = confirm,
            )
        }
    }

    state.notice?.let { notice ->
        CloudDriveNoticeDialog(notice) { onAction(AgentCloudDriveAction.DismissNotice) }
    }
}

@Composable
private fun AccountCard(
    provider: CloudDriveProvider,
    account: CloudDriveAccount?,
) {
    EtaCard(
        modifier = Modifier
            .padding(horizontal = EtaPreferenceDefaults.SidePadding)
            .padding(top = EtaPreferenceDefaults.GroupSpacing),
        insideMargin = PaddingValues(16.dp),
    ) {
        // 卡片的 insideMargin 已经留过白，内容不再重复加边距。
        Column(modifier = Modifier.padding(0.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CloudDriveBadge(provider, size = 48.dp)
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = account?.displayName?.takeIf { it.isNotBlank() } ?: cloudDriveName(provider),
                        style = MiuixTheme.textStyles.body1,
                        fontWeight = FontWeight.SemiBold,
                        color = MiuixTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = stringResource(R.string.cloud_drive_status_connected),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.primary,
                    )
                }
            }
            if (account != null && account.totalBytes > 0) {
                Spacer(modifier = Modifier.height(14.dp))
                UsageBar(usedBytes = account.usedBytes, totalBytes = account.totalBytes)
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(
                            R.string.cloud_drive_usage,
                            readableBytes(account.usedBytes),
                            readableBytes(account.totalBytes),
                        ),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    if (account.vipLevel.isNotBlank()) {
                        Text(
                            text = stringResource(R.string.cloud_drive_vip, account.vipLevel),
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            } else if (account != null && account.vipLevel.isNotBlank()) {
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = stringResource(R.string.cloud_drive_vip, account.vipLevel),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
    }
}

@Composable
private fun GuideGroup(provider: CloudDriveProvider, onOpenPlatform: () -> Unit) {
    val steps = if (provider == CloudDriveProvider.Pan115) {
        listOf(R.string.cloud_drive_115_step_1, R.string.cloud_drive_115_step_2)
    } else {
        listOf(R.string.cloud_drive_123_step_1, R.string.cloud_drive_123_step_2)
    }
    EtaPreferenceGroup(
        modifier = Modifier
            .padding(horizontal = EtaPreferenceDefaults.SidePadding)
            .padding(top = EtaPreferenceDefaults.GroupSpacing),
    ) {
        steps.forEachIndexed { index, step ->
            if (index > 0) EtaPreferenceDivider(hasLeading = false)
            StepRow(index = index + 1, text = stringResource(step))
        }
        EtaPreferenceDivider(hasLeading = false)
        EtaArrowPreference(
            title = stringResource(R.string.cloud_drive_open_platform),
            onClick = onOpenPlatform,
        )
    }
}

@Composable
private fun StepRow(index: Int, text: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = EtaPreferenceDefaults.SidePadding, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(20.dp)
                .clip(CircleShape)
                .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = index.toString(),
                style = MiuixTheme.textStyles.footnote1,
                fontWeight = FontWeight.SemiBold,
                color = MiuixTheme.colorScheme.primary,
            )
        }
        Text(
            text = text,
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun UsageBar(usedBytes: Long, totalBytes: Long) {
    val fraction = if (totalBytes > 0) {
        (usedBytes.toDouble() / totalBytes).coerceIn(0.0, 1.0).toFloat()
    } else {
        0f
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
    ) {
        if (fraction > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(fraction)
                    .height(6.dp)
                    .background(MiuixTheme.colorScheme.primary),
            )
        }
    }
}

@Composable
private fun PrimaryButton(text: String, enabled: Boolean, onClick: () -> Unit) {
    EtaTextButton(
        text = text,
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 8.dp),
        colors = ButtonDefaults.textButtonColorsPrimary(),
    )
}

@Composable
internal fun CloudDriveBadge(provider: CloudDriveProvider, size: Dp = 40.dp) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(RoundedCornerShape(size / 4))
            .background(
                when (provider) {
                    CloudDriveProvider.Pan115 -> Color(0xFF1466FF)
                    CloudDriveProvider.Pan123 -> Color(0xFF00B96B)
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = provider.id,
            style = MiuixTheme.textStyles.body2,
            fontWeight = FontWeight.Bold,
            color = Color.White,
        )
    }
}

@Composable
internal fun cloudDriveName(provider: CloudDriveProvider): String = stringResource(
    when (provider) {
        CloudDriveProvider.Pan115 -> R.string.cloud_drive_115_title
        CloudDriveProvider.Pan123 -> R.string.cloud_drive_123_title
    },
)

@Composable
internal fun CloudDriveNoticeDialog(notice: String, onDismiss: () -> Unit) {
    EtaWindowDialog(
        show = true,
        title = stringResource(R.string.route_cloud_drives),
        summary = notice,
        onDismissRequest = onDismiss,
    ) {
        EtaTextButton(
            text = stringResource(R.string.ui_knew_cb63c6),
            onClick = onDismiss,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

private fun platformUrl(provider: CloudDriveProvider): String = when (provider) {
    CloudDriveProvider.Pan115 -> "https://open.115.com/"
    CloudDriveProvider.Pan123 -> "https://www.123pan.com/developer/"
}

/** 二维码只用 core 的编码器画成位图；不引扫描库，也不依赖任何在线短链。 */
@Composable
private fun QrImage(content: String) {
    val bitmap: ImageBitmap? = remember(content) {
        runCatching {
            val size = 480
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size)
            val pixels = IntArray(size * size) { index ->
                val x = index % size
                val y = index / size
                if (matrix.get(x, y)) android.graphics.Color.BLACK else android.graphics.Color.WHITE
            }
            android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
                .apply { setPixels(pixels, 0, size, 0, 0, size, size) }
                .asImageBitmap()
        }.getOrNull()
    }
    Box(
        modifier = Modifier
            .size(220.dp)
            .background(Color.White)
            .padding(8.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(bitmap = bitmap, contentDescription = null, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun Field(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    enabled: Boolean,
    secret: Boolean = false,
) {
    val transformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None
    TextField(
        value = value,
        onValueChange = onValueChange,
        label = label,
        singleLine = true,
        enabled = enabled,
        visualTransformation = transformation,
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 12.dp),
    )
}

internal fun readableBytes(bytes: Long): String {
    if (bytes <= 0) return "0 MB"
    val gb = bytes / 1024.0 / 1024.0 / 1024.0
    val mb = bytes / 1024.0 / 1024.0
    return if (gb >= 1) String.format(java.util.Locale.ROOT, "%.1f GB", gb)
    else String.format(java.util.Locale.ROOT, "%.0f MB", mb)
}
