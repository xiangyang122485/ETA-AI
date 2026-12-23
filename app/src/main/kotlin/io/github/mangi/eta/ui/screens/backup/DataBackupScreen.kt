package io.github.mangi.eta.ui.screens.backup

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.core.safeStackTrace
import io.github.mangi.eta.data.repository.backup.EtaBackupSummary
import io.github.mangi.eta.data.repository.migration.EtaMigrationCrypto
import io.github.mangi.eta.data.repository.migration.EtaMigrationManifest
import io.github.mangi.eta.data.repository.migration.EtaMigrationSummary
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.SecureTextField
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.components.rememberDraftTextFieldState
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.preference.ArrowPreference

@Composable
internal fun DataBackupScreen(
    context: Context,
    onBack: () -> Unit,
    onExport: suspend (OutputStream) -> EtaBackupSummary,
    onImport: suspend (InputStream) -> EtaBackupSummary,
    onExportMigration: suspend (OutputStream, String?) -> EtaMigrationSummary,
    onInspectMigration: suspend (InputStream) -> EtaMigrationManifest,
    onImportMigration: suspend (InputStream, String?) -> EtaMigrationSummary,
) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var pendingImportUri by remember { mutableStateOf<Uri?>(null) }
    var showImportDialog by remember { mutableStateOf(false) }

    var exportPassphrase by remember { mutableStateOf("") }
    var showExportPassphrase by remember { mutableStateOf(false) }
    var pendingMigrationUri by remember { mutableStateOf<Uri?>(null) }
    var migrationManifest by remember { mutableStateOf<EtaMigrationManifest?>(null) }
    var showMigrationConfirm by remember { mutableStateOf(false) }
    var importPassphrase by remember { mutableStateOf("") }
    var showImportPassphrase by remember { mutableStateOf(false) }

    fun showFailure(throwable: Throwable) {
        if (throwable is CancellationException) throw throwable
        AndroidAgentLogger.error("Agent backup UI failed: type=${throwable.safeLogType()}\n${throwable.safeStackTrace()}")
        Toast.makeText(
            context,
            throwable.message ?: context.getString(R.string.data_backup_failed),
            Toast.LENGTH_LONG,
        ).show()
    }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            try {
                val output = context.contentResolver.openOutputStream(uri)
                    ?: error(context.getString(R.string.data_backup_file_open_failed))
                val summary = output.use { onExport(it) }
                Toast.makeText(
                    context,
                    context.getString(
                        R.string.data_backup_exported,
                        summary.conversationCount,
                        summary.providerCount,
                    ),
                    Toast.LENGTH_SHORT,
                ).show()
            } catch (throwable: Throwable) {
                showFailure(throwable)
            } finally {
                busy = false
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            pendingImportUri = uri
            showImportDialog = true
        }
    }

    val migrationExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val passphrase = exportPassphrase.takeIf { it.isNotEmpty() }
        exportPassphrase = ""
        scope.launch {
            busy = true
            try {
                val output = context.contentResolver.openOutputStream(uri)
                    ?: error(context.getString(R.string.data_backup_file_open_failed))
                val summary = output.use { onExportMigration(it, passphrase) }
                Toast.makeText(
                    context,
                    context.getString(
                        R.string.data_backup_migration_exported,
                        summary.counts.conversations,
                        summary.counts.scheduledTasks,
                        summary.counts.mcpServers,
                    ),
                    Toast.LENGTH_LONG,
                ).show()
            } catch (throwable: Throwable) {
                showFailure(throwable)
            } finally {
                busy = false
            }
        }
    }

    val migrationImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            try {
                val input = context.contentResolver.openInputStream(uri)
                    ?: error(context.getString(R.string.data_backup_file_open_failed))
                migrationManifest = input.use { onInspectMigration(it) }
                pendingMigrationUri = uri
                showMigrationConfirm = true
            } catch (throwable: Throwable) {
                showFailure(throwable)
            } finally {
                busy = false
            }
        }
    }

    fun runMigrationImport() {
        val uri = pendingMigrationUri ?: return
        val passphrase = importPassphrase.takeIf { it.isNotEmpty() }
        importPassphrase = ""
        scope.launch {
            busy = true
            try {
                val input = context.contentResolver.openInputStream(uri)
                    ?: error(context.getString(R.string.data_backup_file_open_failed))
                input.use { onImportMigration(it, passphrase) }
                Toast.makeText(context, R.string.data_backup_migration_imported, Toast.LENGTH_LONG).show()
            } catch (throwable: Throwable) {
                showFailure(throwable)
            } finally {
                pendingMigrationUri = null
                migrationManifest = null
                busy = false
            }
        }
    }

    val confirmImportText = if (busy) {
        stringResource(R.string.data_backup_working)
    } else {
        stringResource(R.string.action_import)
    }
    val onDismissImport: () -> Unit = {
        if (!busy) {
            showImportDialog = false
            pendingImportUri = null
        }
    }
    val onConfirmImport: () -> Unit = {
        val uri = pendingImportUri
        if (uri != null) {
            showImportDialog = false
            scope.launch {
                busy = true
                try {
                    val input = context.contentResolver.openInputStream(uri)
                        ?: error(context.getString(R.string.data_backup_file_open_failed))
                    val summary = input.use { onImport(it) }
                    Toast.makeText(
                        context,
                        context.getString(
                            R.string.data_backup_imported,
                            summary.conversationCount,
                            summary.providerCount,
                        ),
                        Toast.LENGTH_SHORT,
                    ).show()
                } catch (throwable: Throwable) {
                    showFailure(throwable)
                } finally {
                    pendingImportUri = null
                    busy = false
                }
            }
        }
    }

    ScaffoldPage(
        title = stringResource(R.string.data_backup_title),
        onBack = onBack,
        overlay = {
            GlassDialog(
                show = showImportDialog,
                backdrop = currentGlassOverlayBackdrop(),
                title = stringResource(R.string.data_backup_import_confirm_title),
                summary = stringResource(R.string.data_backup_import_confirm_summary),
                onDismissRequest = onDismissImport,
            ) {
                DialogActions(
                    confirmText = confirmImportText,
                    destructive = true,
                    cancelEnabled = !busy,
                    confirmEnabled = !busy,
                    onCancel = onDismissImport,
                    onConfirm = onConfirmImport,
                )
            }
        },
    ) {
        item(key = "warning") {
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(top = 8.dp, bottom = 12.dp),
            ) {
                BasicComponent(
                    title = stringResource(R.string.data_backup_warning_title),
                    summary = stringResource(R.string.data_backup_warning_summary),
                )
            }
        }
        item(key = "actions") {
            SmallTitle(stringResource(R.string.data_backup_actions))
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                ArrowPreference(
                    title = stringResource(R.string.data_backup_export),
                    summary = if (busy) stringResource(R.string.data_backup_working) else null,
                    enabled = !busy,
                    endActions = {
                        if (busy) {
                            InfiniteProgressIndicator(size = 20.dp)
                        }
                    },
                    onClick = {
                        exportLauncher.launch(defaultBackupFileName())
                    },
                )
                ArrowPreference(
                    title = stringResource(R.string.data_backup_import),
                    enabled = !busy,
                    onClick = {
                        importLauncher.launch(arrayOf("application/json", "text/plain"))
                    },
                )
            }
        }
        item(key = "migration") {
            SmallTitle(stringResource(R.string.data_backup_migration_title))
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                ArrowPreference(
                    title = stringResource(R.string.data_backup_migration_export),
                    summary = stringResource(R.string.data_backup_migration_export_summary),
                    enabled = !busy,
                    endActions = {
                        if (busy) {
                            InfiniteProgressIndicator(size = 20.dp)
                        }
                    },
                    onClick = {
                        exportPassphrase = ""
                        showExportPassphrase = true
                    },
                )
                ArrowPreference(
                    title = stringResource(R.string.data_backup_migration_import),
                    summary = stringResource(R.string.data_backup_migration_import_summary),
                    enabled = !busy,
                    onClick = {
                        migrationImportLauncher.launch(
                            arrayOf("application/zip", "application/octet-stream"),
                        )
                    },
                )
            }
        }
    }

    if (showExportPassphrase) {
        MigrationPassphraseDialog(
            title = stringResource(R.string.data_backup_migration_passphrase_title),
            message = stringResource(R.string.data_backup_migration_passphrase_message),
            value = exportPassphrase,
            onValueChange = { exportPassphrase = it },
            confirmEnabled = exportPassphrase.isEmpty() ||
                exportPassphrase.length >= EtaMigrationCrypto.MIN_PASSPHRASE_LENGTH,
            onConfirm = {
                showExportPassphrase = false
                migrationExportLauncher.launch(defaultMigrationFileName())
            },
            onDismiss = {
                showExportPassphrase = false
                exportPassphrase = ""
            },
        )
    }

    if (showImportPassphrase) {
        MigrationPassphraseDialog(
            title = stringResource(R.string.data_backup_migration_passphrase_title),
            message = stringResource(R.string.data_backup_migration_passphrase_required),
            value = importPassphrase,
            onValueChange = { importPassphrase = it },
            confirmEnabled = importPassphrase.isNotEmpty(),
            onConfirm = {
                showImportPassphrase = false
                runMigrationImport()
            },
            onDismiss = {
                showImportPassphrase = false
                importPassphrase = ""
            },
        )
    }

    if (showMigrationConfirm) {
        val manifest = migrationManifest
        val summary = manifest?.let { item ->
            val text = context.getString(
                R.string.data_backup_migration_confirm_summary,
                item.counts.conversations,
                item.counts.scheduledTasks,
                item.counts.mcpServers,
                item.counts.skills,
            )
            val secrets = context.getString(
                if (item.hasSecrets) {
                    R.string.data_backup_migration_confirm_secrets
                } else {
                    R.string.data_backup_migration_no_secrets
                },
            )
            "$text\n$secrets"
        } ?: stringResource(R.string.data_backup_migration_confirm_summary, 0, 0, 0, 0)
        val dismiss = {
            if (!busy) {
                showMigrationConfirm = false
                pendingMigrationUri = null
                migrationManifest = null
            }
        }
        val confirm = {
            showMigrationConfirm = false
            if (manifest?.hasSecrets == true) {
                importPassphrase = ""
                showImportPassphrase = true
            } else {
                runMigrationImport()
            }
        }
        GlassDialog(
            show = true,
            backdrop = currentGlassOverlayBackdrop(),
            title = stringResource(R.string.data_backup_migration_confirm_title),
            summary = summary,
            onDismissRequest = dismiss,
        ) {
            DialogActions(
                confirmText = stringResource(R.string.action_import),
                destructive = true,
                cancelEnabled = !busy,
                confirmEnabled = !busy,
                onCancel = dismiss,
                onConfirm = confirm,
            )
        }
    }
}

@Composable
private fun MigrationPassphraseDialog(
    title: String,
    message: String,
    value: String,
    onValueChange: (String) -> Unit,
    confirmEnabled: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    GlassDialog(
        show = true,
        backdrop = currentGlassOverlayBackdrop(),
        title = title,
        summary = message,
        onDismissRequest = onDismiss,
    ) {
        SecureTextField(
            state = rememberDraftTextFieldState(value, onValueChange),
            label = stringResource(R.string.data_backup_migration_passphrase_placeholder),
            visible = false,
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 12.dp),
        )
        DialogActions(
            confirmText = stringResource(R.string.action_confirm),
            cancelEnabled = true,
            confirmEnabled = confirmEnabled,
            onCancel = onDismiss,
            onConfirm = onConfirm,
        )
    }
}

private fun defaultBackupFileName(): String =
    "Eta-backup-${SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())}.eta-backup.json"

private fun defaultMigrationFileName(): String =
    "Eta-migration-${SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())}.zip"
