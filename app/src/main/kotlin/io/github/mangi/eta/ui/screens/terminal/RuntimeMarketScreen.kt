package io.github.mangi.eta.ui.screens.terminal

import android.content.Context
import android.net.Uri
import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Extension
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.terminal.linux.AlpineEnvironmentPaths
import io.github.mangi.eta.agent.terminal.linux.CustomRootfsImporter
import io.github.mangi.eta.agent.terminal.linux.CustomRootfsImportResult
import io.github.mangi.eta.agent.terminal.linux.InstallerShellRunner
import io.github.mangi.eta.agent.terminal.LinuxDistribution
import io.github.mangi.eta.agent.terminal.linux.LinuxEnvironmentPaths
import io.github.mangi.eta.agent.terminal.LinuxExecutionBackend
import io.github.mangi.eta.agent.terminal.linux.LinuxPackageProfile
import io.github.mangi.eta.agent.terminal.linux.LinuxPackageProfileInstaller
import io.github.mangi.eta.agent.terminal.linux.LinuxPackageProfiles
import io.github.mangi.eta.agent.terminal.linux.PackageProfileInstallProgress
import io.github.mangi.eta.agent.terminal.linux.PackageProfileInstallResult
import io.github.mangi.eta.agent.terminal.linux.PackageProfileInstallStage
import io.github.mangi.eta.agent.terminal.RuntimeCatalog
import io.github.mangi.eta.agent.terminal.RuntimeFamily
import io.github.mangi.eta.agent.terminal.RuntimeInstallProgress
import io.github.mangi.eta.agent.terminal.RuntimeInstallResult
import io.github.mangi.eta.agent.terminal.RuntimeInstallStage
import io.github.mangi.eta.agent.terminal.RuntimeInstaller
import io.github.mangi.eta.agent.terminal.RuntimeVersion
import io.github.mangi.eta.agent.terminal.rootfsBackendOrNull
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.agent.terminal.linux.linuxPackageProfileReady
import io.github.mangi.eta.agent.terminal.terminalEnvironment
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.repository.LinuxEnvironmentSettingsRepository
import io.github.mangi.eta.ui.app.launchForegroundExecution
import io.github.mangi.eta.ui.app.rememberExecutionNotificationRequest
import io.github.mangi.eta.ui.components.EtaArrowPreference
import io.github.mangi.eta.ui.components.EtaCard
import io.github.mangi.eta.ui.components.EtaPreference
import io.github.mangi.eta.ui.components.EtaPreferenceColors
import io.github.mangi.eta.ui.components.EtaPreferenceDefaults
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaPreferenceGroupTitle
import io.github.mangi.eta.ui.components.EtaPreferenceIcon
import io.github.mangi.eta.ui.components.EtaTextButton
import io.github.mangi.eta.ui.components.EtaWindowDialog
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.navigation.AppRoute
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 市场列表：每行给出可装版本或当前版本，点进详情装具体版本。 */
@Composable
internal fun RuntimeMarketScreen(
    context: Context,
    profileId: String? = null,
    onNavigate: (AppRoute) -> Unit,
    onBack: () -> Unit,
) {
    val appContext = context.applicationContext
    val distribution by remember(appContext) {
        LinuxEnvironmentSettingsRepository.selectedFlow(appContext)
    }.collectAsState(initial = LinuxEnvironmentSettingsRepository.current(appContext))
    val profileBinding = remember(profileId) {
        profileId?.let { id -> EtaKernel.terminalProfileBindings().singleOrNull { it.profile.id == id } }
    }
    val rootfs = remember(appContext, distribution, profileId, profileBinding) {
        when {
            profileBinding != null -> LinuxEnvironmentPaths.rootfsDir(appContext, profileBinding)
            profileId != null -> null
            else -> LinuxEnvironmentPaths.rootfsDir(appContext, distribution)
        }
    }
    val installer = remember(appContext, distribution, rootfs) {
        if (profileId != null && rootfs != null) RuntimeInstaller(appContext, rootfs)
        else RuntimeInstaller(appContext, distribution)
    }
    val coroutineScope = rememberCoroutineScope()
    val requestExecutionNotifications = rememberExecutionNotificationRequest()
    val changeTick by RuntimeInstaller.changes.collectAsState()
    val catalogRevision by RuntimeCatalog.revisions.collectAsState()
    var installed by remember(distribution, profileId, changeTick, catalogRevision) {
        mutableStateOf(RuntimeCatalog.families.associate { it.id to installer.installedVersions(it.id) })
    }
    var current by remember(distribution, changeTick, catalogRevision) {
        mutableStateOf(RuntimeCatalog.families.associate { it.id to installer.currentVersion(it.id) })
    }
    // 环境是否就绪要读文件系统，放到 IO 线程做，组合阶段只读状态。
    var environmentReady by remember(distribution, profileId, changeTick) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(appContext, distribution, profileId, rootfs, changeTick, catalogRevision) {
        environmentReady = withContext(Dispatchers.IO) {
            rootfs != null && LinuxEnvironmentPaths.rootfsReady(rootfs.absolutePath) &&
                (profileBinding != null || File(rootfs, AlpineEnvironmentPaths.COMMON_TOOLS_MARKER).isFile)
        }
    }
    var importingRootfs by remember { mutableStateOf(false) }
    var importResult by remember { mutableStateOf<CustomRootfsImportResult?>(null) }
    val rootfsPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        val binding = profileId?.let { id ->
            EtaKernel.terminalProfileBindings().singleOrNull { it.profile.id == id }
        }?.takeIf { it.rootfsBackendOrNull() == LinuxExecutionBackend.PROOT }
            ?: return@rememberLauncherForActivityResult
        if (uri == null) return@rememberLauncherForActivityResult
        importingRootfs = true
        requestExecutionNotifications()
        coroutineScope.launchForegroundExecution(
            context = appContext,
            onUnavailable = {
                importingRootfs = false
                environmentReady = false
            },
            block = {
                try {
                    importResult = CustomRootfsImporter.importArchive(
                        filesDir = appContext.filesDir,
                        cacheDir = appContext.cacheDir,
                        binding = binding,
                        openArchive = { appContext.contentResolver.openInputStream(uri) },
                    )
                } finally {
                    importingRootfs = false
                    environmentReady = withContext(Dispatchers.IO) {
                        rootfs != null && LinuxEnvironmentPaths.rootfsReady(rootfs.absolutePath)
                    }
                }
            },
        )
    }
    val families = RuntimeCatalog.families

    ScaffoldPage(
        title = stringResource(R.string.linux_market_title),
        onBack = onBack,
    ) {
        if (environmentReady == null) return@ScaffoldPage
        if (profileId != null && profileBinding == null) {
            item(key = "profile-unavailable") {
                EtaPreference(title = "Terminal environment is no longer available")
            }
            return@ScaffoldPage
        }
        if (profileBinding != null) {
            item(key = "profile-rootfs") {
                EtaPreferenceGroup(
                    modifier = Modifier.padding(horizontal = EtaPreferenceDefaults.SidePadding)
                        .padding(bottom = EtaPreferenceDefaults.GroupSpacing),
                ) {
                    EtaArrowPreference(
                        title = profileBinding.profile.label,
                        summary = when {
                            importingRootfs -> "Importing Linux rootfs…"
                            environmentReady == true -> "Linux environment ready; runtimes are installed here."
                            else -> importResult?.name ?: "Import an Ubuntu or other Linux rootfs archive for this environment."
                        },
                        onClick = {
                            if (!importingRootfs && environmentReady != true) {
                                rootfsPicker.launch(arrayOf("application/gzip", "application/x-xz", "application/octet-stream"))
                            }
                        },
                    )
                }
            }
            if (environmentReady != true) return@ScaffoldPage
        } else if (environmentReady == false) {
            item(key = "environment-required") {
                EtaPreferenceGroupTitle(stringResource(R.string.linux_market_category))
            }
            item(key = "environment-required-card") {
                EtaCard(
                    modifier = Modifier
                        .padding(horizontal = EtaPreferenceDefaults.SidePadding)
                        .padding(bottom = EtaPreferenceDefaults.GroupSpacing),
                    insideMargin = PaddingValues(16.dp),
                ) {
                    MarketNote(stringResource(R.string.linux_market_environment_required))
                }
            }
            return@ScaffoldPage
        }
        item(key = "category") {
            EtaPreferenceGroupTitle(stringResource(R.string.linux_market_category))
        }
        item(key = "families") {
            EtaPreferenceGroup(
                modifier = Modifier
                    .padding(horizontal = EtaPreferenceDefaults.SidePadding)
                    .padding(bottom = EtaPreferenceDefaults.GroupSpacing),
            ) {
                families.forEachIndexed { index, family ->
                    if (index > 0) EtaPreferenceDivider(hasLeading = false)
                    val familyInstalled = installed[family.id].orEmpty()
                    val familyCurrent = current[family.id]
                    EtaArrowPreference(
                        title = family.displayName,
                        summary = if (familyInstalled.isEmpty()) {
                            context.getString(
                                R.string.linux_market_family_available,
                                family.versions.joinToString(" / ") { it.version },
                            )
                        } else {
                            context.getString(
                                R.string.linux_market_family_status,
                                familyCurrent ?: "—",
                                familyInstalled.joinToString(" / "),
                            )
                        },
                        onClick = { onNavigate(AppRoute.RuntimeDetail(family.id, profileId)) },
                    )
                }
            }
        }
        item(key = "build-title") {
            EtaPreferenceGroupTitle(stringResource(R.string.linux_market_build_title))
        }
        item(key = "build-card") {
            ProfileMarketSection(
                context = appContext,
                distribution = distribution,
                entries = buildProfileMarketUis,
                summaryRes = R.string.linux_market_build_summary,
                unsupportedRes = R.string.linux_market_build_debian_only,
            )
        }
        item(key = "ui-title") {
            EtaPreferenceGroupTitle(stringResource(R.string.linux_market_ui_title))
        }
        item(key = "ui-card") {
            ProfileMarketSection(
                context = appContext,
                distribution = distribution,
                entries = uiProfileMarketUis,
                summaryRes = R.string.linux_market_ui_summary,
                unsupportedRes = R.string.linux_market_ui_debian_only,
            )
        }
        item(key = "advanced-title") {
            EtaPreferenceGroupTitle(stringResource(R.string.linux_market_advanced_title))
        }
        item(key = "advanced-card") {
            AdvancedPackageInstall(context = appContext, distribution = distribution)
        }
    }
}

/**
 * 详情页：一个运行时的全部版本。安装、切换、卸载都只动本市场的目录，
 * 每次操作完重新扫描文件系统，界面状态与磁盘保持一致。
 */
@Composable
internal fun RuntimeDetailScreen(
    context: Context,
    familyId: String,
    profileId: String? = null,
    onBack: () -> Unit,
) {
    val appContext = context.applicationContext
    val catalogRevision by RuntimeCatalog.revisions.collectAsState()
    val family = remember(familyId, catalogRevision) { RuntimeCatalog.family(familyId) }
    val distribution by remember(appContext) {
        LinuxEnvironmentSettingsRepository.selectedFlow(appContext)
    }.collectAsState(initial = LinuxEnvironmentSettingsRepository.current(appContext))
    val profileBinding = remember(profileId) {
        profileId?.let { id -> EtaKernel.terminalProfileBindings().singleOrNull { it.profile.id == id } }
    }
    val rootfs = remember(appContext, distribution, profileId, profileBinding) {
        when {
            profileBinding != null -> LinuxEnvironmentPaths.rootfsDir(appContext, profileBinding)
            profileId != null -> null
            else -> LinuxEnvironmentPaths.rootfsDir(appContext, distribution)
        }
    }
    val installer = remember(appContext, distribution, rootfs) {
        if (profileId != null && rootfs != null) RuntimeInstaller(appContext, rootfs)
        else RuntimeInstaller(appContext, distribution)
    }
    val changeTick by RuntimeInstaller.changes.collectAsState()
    var profileRootfsReady by remember(profileId, changeTick) { mutableStateOf(profileId == null) }
    LaunchedEffect(profileId, rootfs, changeTick) {
        profileRootfsReady = withContext(Dispatchers.IO) {
            profileId == null || (rootfs != null && LinuxEnvironmentPaths.rootfsReady(rootfs.absolutePath))
        }
    }
    val coroutineScope = rememberCoroutineScope()
    val requestExecutionNotifications = rememberExecutionNotificationRequest()
    val backend = remember(appContext, distribution, profileBinding) {
        profileBinding?.rootfsBackendOrNull()
            ?: LinuxEnvironmentSettingsRepository.backend(appContext, distribution)
    }
    var installed by remember(distribution, profileId, familyId, changeTick, catalogRevision) {
        mutableStateOf(installer.installedVersions(familyId))
    }
    var current by remember(distribution, profileId, familyId, changeTick, catalogRevision) { mutableStateOf(installer.currentVersion(familyId)) }
    var busy by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableStateOf<RuntimeInstallProgress?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var confirmUninstall by remember { mutableStateOf<RuntimeVersion?>(null) }
    var detailImportResult by remember { mutableStateOf<CustomRootfsImportResult?>(null) }
    val detailRootfsPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        val binding = profileId?.let { id -> EtaKernel.terminalProfileBindings().singleOrNull { it.profile.id == id } }
            ?.takeIf { it.rootfsBackendOrNull() == LinuxExecutionBackend.PROOT }
            ?: return@rememberLauncherForActivityResult
        if (uri == null) return@rememberLauncherForActivityResult
        requestExecutionNotifications()
        coroutineScope.launchForegroundExecution(
            context = appContext,
            onUnavailable = { message = context.getString(R.string.capability_background_failed) },
            block = {
                try {
                    detailImportResult = CustomRootfsImporter.importArchive(
                        filesDir = appContext.filesDir,
                        cacheDir = appContext.cacheDir,
                        binding = binding,
                        openArchive = { appContext.contentResolver.openInputStream(uri) },
                    )
                } finally {
                    profileRootfsReady = withContext(Dispatchers.IO) {
                        rootfs?.let { LinuxEnvironmentPaths.rootfsReady(it.absolutePath) } == true
                    }
                }
            },
        )
    }

    if (family == null || (profileId != null && profileBinding == null)) {
        ScaffoldPage(title = stringResource(R.string.linux_market_title), onBack = onBack) {
            item(key = "missing") {
                EtaPreference(title = if (family == null) stringResource(R.string.linux_market_empty) else "Terminal environment is no longer available")
            }
        }
        return
    }

    fun refresh() {
        installed = installer.installedVersions(familyId)
        current = installer.currentVersion(familyId)
    }

    fun launchInstallation(block: suspend () -> Unit) {
        val operation: suspend () -> Unit = {
            try {
                block()
            } finally {
                progress = null
                busy = null
            }
        }
        if (backend == LinuxExecutionBackend.PROOT) {
            requestExecutionNotifications()
            coroutineScope.launchForegroundExecution(
                context = appContext,
                onUnavailable = {
                    busy = null
                    message = context.getString(R.string.capability_background_failed)
                },
                block = operation,
            )
        } else {
            coroutineScope.launch { operation() }
        }
    }

    fun install(runtime: RuntimeVersion) {
        if (busy != null) return
        busy = runtime.version
        message = null
        AndroidAgentLogger.debug { "Runtime ui action=install family=${family.id} version=${runtime.version}" }
        launchInstallation {
            val result = installer.install(runtime) { update ->
                withContext(Dispatchers.Main.immediate) { progress = update }
            }
            refresh()
            message = result.toMessage(context, family.displayName, runtime.version)
            AndroidAgentLogger.debug {
                "Runtime ui action=install family=${family.id} version=${runtime.version} " +
                    "result=${result::class.simpleName} message=$message"
            }
        }
    }

    fun switchTo(runtime: RuntimeVersion) {
        if (busy != null) return
        busy = runtime.version
        message = null
        coroutineScope.launch {
            AndroidAgentLogger.debug { "Runtime ui action=switch family=${family.id} version=${runtime.version}" }
            val switched = withContext(Dispatchers.IO) { installer.activate(runtime) }
            refresh()
            busy = null
            message = if (switched) {
                context.getString(R.string.linux_market_result_switched, "${family.displayName} ${runtime.version}")
            } else {
                context.getString(R.string.linux_market_failed, runtime.version)
            }
            AndroidAgentLogger.debug {
                "Runtime ui action=switch family=${family.id} version=${runtime.version} " +
                    "switched=$switched message=$message"
            }
        }
    }

    fun uninstall(runtime: RuntimeVersion) {
        if (busy != null) return
        busy = runtime.version
        message = null
        launchInstallation {
            AndroidAgentLogger.debug { "Runtime ui action=uninstall family=${family.id} version=${runtime.version}" }
            val removed = withContext(Dispatchers.IO) { installer.uninstall(runtime) }
            refresh()
            message = if (removed) {
                context.getString(R.string.linux_market_result_uninstalled, "${family.displayName} ${runtime.version}")
            } else {
                context.getString(R.string.linux_market_failed, runtime.version)
            }
            AndroidAgentLogger.debug {
                "Runtime ui action=uninstall family=${family.id} version=${runtime.version} " +
                    "removed=$removed message=$message"
            }
        }
    }

    ScaffoldPage(
        title = family.displayName,
        onBack = onBack,
    ) {
        if (profileId != null && profileRootfsReady != true) {
            item(key = "profile-rootfs-required") {
                EtaPreferenceGroup(
                    modifier = Modifier.padding(horizontal = EtaPreferenceDefaults.SidePadding)
                        .padding(bottom = EtaPreferenceDefaults.GroupSpacing),
                ) {
                    EtaArrowPreference(
                        title = profileBinding!!.profile.label,
                        summary = detailImportResult?.name ?: "Import a Linux rootfs before installing runtimes.",
                        enabled = profileRootfsReady == false && busy == null,
                        onClick = {
                            detailRootfsPicker.launch(arrayOf("application/gzip", "application/x-xz", "application/octet-stream"))
                        },
                    )
                }
            }
            return@ScaffoldPage
        }
        item(key = "summary") {
            EtaCard(
                modifier = Modifier
                    .padding(horizontal = EtaPreferenceDefaults.SidePadding)
                    .padding(top = 8.dp, bottom = EtaPreferenceDefaults.GroupSpacing),
                insideMargin = PaddingValues(16.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    MarketNote(stringResource(R.string.linux_market_detail_summary))
                    val status = progress?.summary(context) ?: message
                    if (status != null) {
                        androidx.compose.foundation.layout.Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            if (progress != null) InfiniteProgressIndicator(size = 18.dp)
                            MarketNote(status)
                        }
                    }
                }
            }
        }
        item(key = "versions") {
            EtaPreferenceGroup(
                modifier = Modifier
                    .padding(horizontal = EtaPreferenceDefaults.SidePadding)
                    .padding(bottom = EtaPreferenceDefaults.GroupSpacing),
            ) {
                family.versions.forEachIndexed { index, runtime ->
                    if (index > 0) EtaPreferenceDivider(hasLeading = false)
                    val isInstalled = runtime.version in installed
                    val isCurrent = runtime.version == current
                    EtaPreference(
                        title = runtime.version,
                        summary = buildString {
                            append(context.getString(R.string.linux_market_download_size, runtime.downloadBytes.readable(context)))
                            if (isInstalled) {
                                append(" · ")
                                append(
                                    context.getString(
                                        if (isCurrent) R.string.linux_market_current else R.string.linux_market_installed,
                                    ),
                                )
                            }
                        },
                        endActions = {
                            when {
                                busy == runtime.version -> EtaTextButton(
                                    text = context.getString(R.string.linux_market_installing),
                                    enabled = false,
                                    onClick = {},
                                )
                                !isInstalled -> EtaTextButton(
                                    text = context.getString(R.string.linux_market_install),
                                    enabled = busy == null,
                                    onClick = { install(runtime) },
                                )
                                else -> {
                                    if (!isCurrent) {
                                        EtaTextButton(
                                            text = context.getString(R.string.linux_market_switch),
                                            enabled = busy == null,
                                            onClick = { switchTo(runtime) },
                                        )
                                    }
                                    EtaTextButton(
                                        text = context.getString(R.string.linux_market_uninstall),
                                        enabled = busy == null,
                                        onClick = { confirmUninstall = runtime },
                                    )
                                }
                            }
                        },
                    )
                }
            }
        }
    }

    confirmUninstall?.let { runtime ->
        val title = context.getString(
            R.string.linux_market_uninstall_title,
            "${family.displayName} ${runtime.version}",
        )
        EtaWindowDialog(
            show = true,
            title = title,
            summary = stringResource(R.string.linux_market_uninstall_summary),
            onDismissRequest = { confirmUninstall = null },
        ) {
            DialogActions(
                confirmText = stringResource(R.string.linux_market_uninstall),
                onCancel = { confirmUninstall = null },
                onConfirm = {
                    confirmUninstall = null
                    uninstall(runtime)
                },
                destructive = true,
            )
        }
    }
}

/** 高级直装：常用包直接点装，其他包按包名装；两者装完都走包数据库复核。 */
@Composable
private fun AdvancedPackageInstall(context: Context, distribution: LinuxDistribution) {
    val appContext = context.applicationContext
    val coroutineScope = rememberCoroutineScope()
    val requestExecutionNotifications = rememberExecutionNotificationRequest()
    val backend = remember(appContext, distribution) {
        LinuxEnvironmentSettingsRepository.backend(appContext, distribution)
    }
    val entries = remember(distribution) { PackageCatalog.entries(distribution) }
    var states by remember(distribution) {
        mutableStateOf<Map<String, PackageCatalog.PackageState>>(emptyMap())
    }
    var scanning by remember(distribution) { mutableStateOf(true) }
    var probeFailed by remember(distribution) { mutableStateOf(false) }
    var busy by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var input by rememberSaveable(distribution) { mutableStateOf("") }
    val tokens = remember(input) { input.trim().split(WHITESPACE).filter { it.isNotEmpty() } }
    val valid = tokens.isNotEmpty() && tokens.size <= PackageCatalog.MAX_PACKAGES &&
        tokens.all { it.matches(PackageCatalog.packageNamePattern) }

    suspend fun readStates(): Map<String, PackageCatalog.PackageState>? {
        val result = withContext(Dispatchers.IO) {
            InstallerShellRunner.run(
                command = PackageCatalog.probeCommand(distribution, entries.map { it.name }),
                timeoutSeconds = PROBE_TIMEOUT_SECONDS,
                environment = distribution.terminalEnvironment,
                linuxRootfsPath = LinuxEnvironmentPaths.rootfsDir(appContext, distribution).absolutePath,
            )
        }
        return if (result.exitCode == 0) {
            PackageCatalog.parseProbe(distribution, result.output)
        } else {
            AndroidAgentLogger.info(
                "Package advanced action=probe distribution=${distribution.wireName} exitCode=${result.exitCode}",
            )
            null
        }
    }

    LaunchedEffect(distribution) {
        scanning = true
        val refreshed = readStates()
        if (refreshed != null) states = refreshed
        probeFailed = refreshed == null
        scanning = false
    }

    fun install(names: List<String>, busyKey: String) {
        if (busy != null) return
        busy = busyKey
        message = null
        val command = PackageCatalog.installCommand(distribution, names)
        val operation: suspend () -> Unit = {
            try {
                val result = withContext(Dispatchers.IO) {
                    InstallerShellRunner.run(
                        command = command,
                        timeoutSeconds = ADVANCED_TIMEOUT_SECONDS,
                        environment = distribution.terminalEnvironment,
                        linuxRootfsPath = LinuxEnvironmentPaths.rootfsDir(appContext, distribution).absolutePath,
                    )
                }
                val refreshed = readStates()
                if (refreshed != null) {
                    states = refreshed
                    probeFailed = false
                }
                message = when (result.exitCode) {
                    0 -> context.getString(
                        R.string.linux_market_advanced_done,
                        names.joinToString(", ") { name ->
                            refreshed?.get(name)?.installedVersion?.let { "$name $it" } ?: name
                        },
                    )
                    PackageCatalog.VERIFY_FAILED_EXIT_CODE -> context.getString(
                        R.string.linux_market_advanced_verify_failed,
                        names.joinToString(", "),
                    )
                    else -> context.getString(R.string.linux_market_advanced_failed, result.exitCode)
                }
                AndroidAgentLogger.info(
                    "Package advanced action=install distribution=${distribution.wireName} " +
                        "packages=${names.joinToString("+")} exitCode=${result.exitCode} " +
                        "verified=${result.exitCode == 0} " +
                        "outcome=" + if (result.exitCode == 0) "succeeded" else "failed",
                )
            } finally {
                busy = null
            }
        }
        if (backend == LinuxExecutionBackend.PROOT) {
            requestExecutionNotifications()
            coroutineScope.launchForegroundExecution(
                context = appContext,
                onUnavailable = {
                    busy = null
                    message = context.getString(R.string.capability_background_failed)
                },
                block = operation,
            )
        } else {
            coroutineScope.launch { operation() }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        MarketNote(
            text = stringResource(R.string.linux_market_advanced_summary),
            modifier = Modifier.padding(horizontal = EtaPreferenceDefaults.SidePadding),
        )
        EtaPreferenceGroup(
            modifier = Modifier
                .padding(horizontal = EtaPreferenceDefaults.SidePadding)
                .padding(bottom = EtaPreferenceDefaults.GroupSpacing),
        ) {
            entries.forEachIndexed { index, entry ->
                if (index > 0) EtaPreferenceDivider(hasLeading = false)
                val state = states[entry.name]
                EtaPreference(
                    title = entry.name,
                    summary = buildString {
                        append(context.getString(entry.summary))
                        state?.installedVersion?.let {
                            append(" · ")
                            append(context.getString(R.string.linux_market_pkg_installed, it))
                        } ?: state?.candidateVersion?.let {
                            append(" · ")
                            append(context.getString(R.string.linux_market_pkg_available, it))
                        }
                    },
                    endActions = {
                        val installed = state?.installedVersion != null
                        EtaTextButton(
                            text = context.getString(
                                when {
                                    busy == entry.name -> R.string.linux_market_installing
                                    installed -> R.string.linux_market_installed
                                    else -> R.string.linux_market_install
                                },
                            ),
                            enabled = busy == null && !installed,
                            onClick = { install(listOf(entry.name), entry.name) },
                        )
                    },
                )
            }
        }
        if (scanning || probeFailed) {
            MarketNote(
                text = stringResource(
                    if (scanning) R.string.linux_market_pkg_checking else R.string.linux_market_pkg_probe_failed,
                ),
                modifier = Modifier.padding(horizontal = EtaPreferenceDefaults.SidePadding),
            )
        }
        message?.let {
            MarketNote(
                text = it,
                modifier = Modifier.padding(horizontal = EtaPreferenceDefaults.SidePadding),
            )
        }
        EtaCard(
            modifier = Modifier
                .padding(horizontal = EtaPreferenceDefaults.SidePadding)
                .padding(bottom = EtaPreferenceDefaults.GroupSpacing),
            insideMargin = PaddingValues(16.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                MarketBody(stringResource(R.string.linux_market_advanced_manual_title))
                TextField(
                    value = input,
                    onValueChange = { input = it.take(200) },
                    label = stringResource(R.string.linux_market_advanced_hint),
                    singleLine = true,
                    enabled = busy == null,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (tokens.isNotEmpty() && !valid) {
                    MarketNote(stringResource(R.string.linux_market_advanced_invalid), error = true)
                }
                EtaTextButton(
                    text = stringResource(
                        if (busy == "manual") R.string.linux_market_advanced_running else R.string.linux_market_advanced_run,
                    ),
                    enabled = busy == null && valid,
                    onClick = { install(tokens, "manual") },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

private data class ProfileMarketUi(
    val profile: LinuxPackageProfile,
    @param:StringRes val titleRes: Int,
    @param:StringRes val summaryRes: Int,
    @param:StringRes val readyRes: Int,
)

private val buildProfileMarketUis = listOf(
    ProfileMarketUi(
        profile = LinuxPackageProfiles.WINDOWS_CROSS,
        titleRes = R.string.linux_market_windows_cross_title,
        summaryRes = R.string.linux_market_windows_cross_summary,
        readyRes = R.string.linux_market_windows_cross_ready,
    ),
    ProfileMarketUi(
        profile = LinuxPackageProfiles.LINUX_X86_CROSS,
        titleRes = R.string.linux_market_linux_x86_cross_title,
        summaryRes = R.string.linux_market_linux_x86_cross_summary,
        readyRes = R.string.linux_market_linux_x86_cross_ready,
    ),
)

private val uiProfileMarketUis = listOf(
    ProfileMarketUi(
        profile = LinuxPackageProfiles.UI_PREVIEW,
        titleRes = R.string.linux_market_ui_preview_title,
        summaryRes = R.string.linux_market_ui_preview_summary,
        readyRes = R.string.linux_market_ui_preview_ready,
    ),
    ProfileMarketUi(
        profile = LinuxPackageProfiles.UI_GTK,
        titleRes = R.string.linux_market_ui_gtk_title,
        summaryRes = R.string.linux_market_ui_gtk_summary,
        readyRes = R.string.linux_market_ui_gtk_ready,
    ),
    ProfileMarketUi(
        profile = LinuxPackageProfiles.UI_QT,
        titleRes = R.string.linux_market_ui_qt_title,
        summaryRes = R.string.linux_market_ui_qt_summary,
        readyRes = R.string.linux_market_ui_qt_ready,
    ),
    ProfileMarketUi(
        profile = LinuxPackageProfiles.WEB_UI,
        titleRes = R.string.linux_market_web_ui_title,
        summaryRes = R.string.linux_market_web_ui_summary,
        readyRes = R.string.linux_market_web_ui_ready,
    ),
)

/**
 * profile 安装分区：构建工具链与 UI 设计共用同一套安装器与进度展示。
 * 只有当前发行版有规格的条目才给出安装按钮，其余条目只说明原因。
 */
@Composable
private fun ProfileMarketSection(
    context: Context,
    distribution: LinuxDistribution,
    entries: List<ProfileMarketUi>,
    @StringRes summaryRes: Int,
    @StringRes unsupportedRes: Int,
) {
    val appContext = context.applicationContext
    val coroutineScope = rememberCoroutineScope()
    val requestExecutionNotifications = rememberExecutionNotificationRequest()
    val backend = remember(appContext, distribution) {
        LinuxEnvironmentSettingsRepository.backend(appContext, distribution)
    }
    val rootfs = remember(appContext, distribution) { LinuxEnvironmentPaths.rootfsDir(appContext, distribution) }
    val available = remember(distribution, entries) { entries.filter { it.profile.supports(distribution) } }
    val installers = remember(appContext, distribution, entries) {
        available.associate { it.profile.id to LinuxPackageProfileInstaller(appContext, distribution, it.profile) }
    }
    var ready by remember(distribution, entries) {
        mutableStateOf(entries.associate { it.profile.id to linuxPackageProfileReady(rootfs, it.profile) })
    }
    var busy by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableStateOf<PackageProfileInstallProgress?>(null) }
    var message by remember { mutableStateOf<String?>(null) }

    fun launchInstallation(block: suspend () -> Unit) {
        val operation: suspend () -> Unit = {
            try {
                block()
            } finally {
                progress = null
                busy = null
            }
        }
        if (backend == LinuxExecutionBackend.PROOT) {
            requestExecutionNotifications()
            coroutineScope.launchForegroundExecution(
                context = appContext,
                onUnavailable = {
                    busy = null
                    message = context.getString(R.string.capability_background_failed)
                },
                block = operation,
            )
        } else {
            coroutineScope.launch { operation() }
        }
    }

    fun install(ui: ProfileMarketUi) {
        if (busy != null) return
        busy = ui.profile.id
        message = null
        launchInstallation {
            val result = installers.getValue(ui.profile.id).install { update ->
                withContext(Dispatchers.Main.immediate) { progress = update }
            }
            ready = entries.associate { it.profile.id to linuxPackageProfileReady(rootfs, it.profile) }
            val title = context.getString(ui.titleRes)
            message = when (result) {
                PackageProfileInstallResult.Installed, PackageProfileInstallResult.AlreadyReady ->
                    context.getString(R.string.linux_market_result_installed, title)
                PackageProfileInstallResult.UnsupportedDistribution ->
                    context.getString(unsupportedRes)
                PackageProfileInstallResult.EnvironmentNotReady ->
                    context.getString(R.string.linux_market_environment_required)
                is PackageProfileInstallResult.DependencyMissing ->
                    context.getString(R.string.linux_market_failed, result.profileId)
                is PackageProfileInstallResult.Failed -> context.getString(
                    R.string.linux_market_failed,
                    buildString {
                        append(result.stage.name.lowercase())
                        result.failure?.let { failure ->
                            append(" · ")
                            append(failure.cause)
                        }
                    },
                )
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        MarketNote(
            text = stringResource(summaryRes),
            modifier = Modifier.padding(horizontal = EtaPreferenceDefaults.SidePadding),
        )
        if (available.size < entries.size) {
            MarketNote(
                text = stringResource(unsupportedRes),
                modifier = Modifier.padding(horizontal = EtaPreferenceDefaults.SidePadding),
            )
        }
        if (available.isEmpty()) return@Column
        EtaPreferenceGroup(
            modifier = Modifier
                .padding(horizontal = EtaPreferenceDefaults.SidePadding)
                .padding(bottom = EtaPreferenceDefaults.GroupSpacing),
        ) {
            available.forEachIndexed { index, ui ->
                if (index > 0) EtaPreferenceDivider(hasLeading = false)
                val isReady = ready[ui.profile.id] == true
                EtaPreference(
                    title = stringResource(ui.titleRes),
                    summary = stringResource(if (isReady) ui.readyRes else ui.summaryRes),
                    endActions = {
                        EtaTextButton(
                            text = stringResource(
                                when {
                                    busy == ui.profile.id -> R.string.linux_market_installing
                                    isReady -> R.string.linux_market_build_ready_label
                                    else -> R.string.linux_market_install
                                },
                            ),
                            enabled = busy == null && !isReady,
                            onClick = { install(ui) },
                        )
                    },
                )
            }
        }
        progress?.let { update ->
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = EtaPreferenceDefaults.SidePadding),
            ) {
                InfiniteProgressIndicator(size = 18.dp)
                MarketNote(update.summary(context))
            }
        }
        message?.let {
            MarketNote(
                text = it,
                modifier = Modifier.padding(horizontal = EtaPreferenceDefaults.SidePadding),
            )
        }
    }
}

private fun PackageProfileInstallProgress.summary(context: Context): String = when (stage) {
    PackageProfileInstallStage.CHECKING -> context.getString(R.string.linux_market_stage_checking)
    PackageProfileInstallStage.DOWNLOADING -> if (totalBytes > 0) {
        context.getString(
            R.string.linux_market_stage_downloading_percent,
            (downloadedBytes * 100L / totalBytes).coerceIn(0L, 100L).toInt(),
        )
    } else {
        context.getString(R.string.linux_market_stage_downloading)
    }
    PackageProfileInstallStage.INSTALLING -> context.getString(R.string.linux_market_stage_verifying)
    PackageProfileInstallStage.COMPLETE -> context.getString(R.string.linux_market_stage_complete)
}

/** 市场页的正文与说明。 */
@Composable
private fun MarketNote(text: String, modifier: Modifier = Modifier, error: Boolean = false) {
    Text(
        text = text,
        modifier = modifier,
        style = MiuixTheme.textStyles.footnote1,
        color = if (error) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurfaceVariantSummary,
    )
}

@Composable
private fun MarketBody(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        modifier = modifier,
        style = MiuixTheme.textStyles.body2,
    )
}

/** 市场入口；放在「可选工具」之后，进入的是独立页面而不是再挤一层列表。 */
@Composable
internal fun RuntimeMarketEntry(onClick: () -> Unit) {
    EtaPreferenceGroup(
        modifier = Modifier
            .padding(horizontal = EtaPreferenceDefaults.SidePadding)
            .padding(bottom = EtaPreferenceDefaults.GroupSpacing),
    ) {
        EtaArrowPreference(
            title = stringResource(R.string.linux_market_entry_title),
            summary = stringResource(R.string.linux_market_entry_summary),
            startAction = { EtaPreferenceIcon(Icons.Rounded.Extension, tint = EtaPreferenceColors.Green) },
            onClick = onClick,
        )
    }
}

private fun Long.readable(context: Context): String = Formatter.formatShortFileSize(context, this)

private fun RuntimeInstallProgress.summary(context: Context): String = when (stage) {
    RuntimeInstallStage.CHECKING -> context.getString(R.string.linux_market_stage_checking)
    RuntimeInstallStage.DOWNLOADING -> if (totalBytes > 0) {
        context.getString(
            R.string.linux_market_stage_downloading_percent,
            (downloadedBytes * 100L / totalBytes).coerceIn(0L, 100L).toInt(),
        )
    } else {
        context.getString(R.string.linux_market_stage_downloading)
    }
    RuntimeInstallStage.EXTRACTING -> context.getString(R.string.linux_market_stage_extracting)
    RuntimeInstallStage.VERIFYING -> context.getString(R.string.linux_market_stage_verifying)
    RuntimeInstallStage.ACTIVATING -> context.getString(R.string.linux_market_stage_activating)
    RuntimeInstallStage.COMPLETE -> context.getString(R.string.linux_market_stage_complete)
}

private fun RuntimeInstallResult.toMessage(context: Context, family: String, version: String): String =
    when (this) {
        RuntimeInstallResult.AlreadyInstalled ->
            context.getString(R.string.linux_market_result_already, "$family $version")
        RuntimeInstallResult.EnvironmentNotReady -> context.getString(R.string.linux_market_environment_required)
        is RuntimeInstallResult.InsufficientSpace -> context.getString(
            R.string.linux_market_insufficient_space,
            requiredBytes.readable(context),
            availableBytes.readable(context),
        )
        is RuntimeInstallResult.Installed -> context.getString(R.string.linux_market_result_installed, "$family $version")
        is RuntimeInstallResult.Failed -> context.getString(
            R.string.linux_market_failed,
            buildString {
                append(detail.step)
                append(" · ")
                append(detail.cause)
                detail.outputTail?.takeIf { it.isNotBlank() }?.let { tail ->
                    append(" · ")
                    append(tail.takeLast(160))
                }
            },
        )
    }

private val WHITESPACE = Regex("\\s+")
private const val ADVANCED_TIMEOUT_SECONDS = 900L
private const val PROBE_TIMEOUT_SECONDS = 60L