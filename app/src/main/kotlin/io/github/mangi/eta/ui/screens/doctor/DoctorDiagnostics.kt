package io.github.mangi.eta.ui.screens.doctor

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import io.github.mangi.eta.BuildConfig
import io.github.mangi.eta.R
import io.github.mangi.eta.core.CrashJournal
import io.github.mangi.eta.core.CrashRecord
import io.github.mangi.eta.core.DiagnosticFileLog
import io.github.mangi.eta.plugin.EtaKernel
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal enum class DoctorCheckKind {
    PLUGIN,
    CRASH,
    LOG,
    STORAGE,
    MEMORY,
    DATABASE,
}

internal enum class DoctorCheckLevel { OK, WARN, ERROR }

internal data class DoctorCheckSignal(
    val kind: DoctorCheckKind,
    val level: DoctorCheckLevel,
)

internal data class DoctorHealthCheck(
    val kind: DoctorCheckKind,
    val level: DoctorCheckLevel,
    val title: String,
    val value: String,
    val detail: String,
)

internal data class DoctorFacts(
    val pluginHostAvailable: Boolean,
    val pluginTotal: Int,
    val pluginEnabled: Int,
    val pluginExternal: Int,
    val pluginCrashed: Int,
    val safeMode: Boolean,
    val hasFatalCrash: Boolean,
    val logBytes: Long,
    val storageFreeBytes: Long,
    val storageTotalBytes: Long,
    val memoryFreeBytes: Long,
    val memoryTotalBytes: Long,
    val databaseBytes: Long,
)

internal data class DoctorSnapshot(
    val generatedAt: String,
    val versionName: String,
    val versionCode: Long,
    val androidVersion: String,
    val sdkInt: Int,
    val deviceModel: String,
    val abi: String,
    val memoryFreeBytes: Long,
    val memoryTotalBytes: Long,
    val storageFreeBytes: Long,
    val storageTotalBytes: Long,
    val databaseBytes: Long,
    val logBytes: Long,
    val logLines: Int,
    val logPath: String,
    val safeMode: Boolean,
    val pluginHostAvailable: Boolean,
    val pluginTotal: Int,
    val pluginEnabled: Int,
    val pluginExternal: Int,
    val pluginCrashed: Int,
    val lastPluginCrash: String?,
    val fatalCrash: CrashRecord?,
    val checks: List<DoctorHealthCheck>,
) {
    val issueCount: Int get() = checks.count { it.level != DoctorCheckLevel.OK }
    val errorCount: Int get() = checks.count { it.level == DoctorCheckLevel.ERROR }
    val warnCount: Int get() = checks.count { it.level == DoctorCheckLevel.WARN }
}

internal enum class DoctorLogFilter { ALL, WARN, ERROR }

private val DOCTOR_LOG_HEADER = Regex("^\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3}\\s+([VDIWEF])\\s.*")

internal fun evaluateDoctorChecks(facts: DoctorFacts): List<DoctorCheckSignal> = buildList {
    add(
        DoctorCheckSignal(
            kind = DoctorCheckKind.PLUGIN,
            level = when {
                !facts.pluginHostAvailable -> DoctorCheckLevel.WARN
                facts.pluginCrashed > 0 -> DoctorCheckLevel.ERROR
                facts.safeMode -> DoctorCheckLevel.WARN
                else -> DoctorCheckLevel.OK
            },
        ),
    )
    add(
        DoctorCheckSignal(
            kind = DoctorCheckKind.CRASH,
            level = if (facts.hasFatalCrash) DoctorCheckLevel.WARN else DoctorCheckLevel.OK,
        ),
    )
    add(
        DoctorCheckSignal(
            kind = DoctorCheckKind.LOG,
            level = if (facts.logBytes > 0L) DoctorCheckLevel.OK else DoctorCheckLevel.WARN,
        ),
    )
    add(
        DoctorCheckSignal(
            kind = DoctorCheckKind.STORAGE,
            level = when {
                facts.storageTotalBytes <= 0L -> DoctorCheckLevel.WARN
                facts.storageFreeBytes <= 200L * 1024 * 1024 -> DoctorCheckLevel.ERROR
                facts.storageFreeBytes <= 1024L * 1024 * 1024 -> DoctorCheckLevel.WARN
                else -> DoctorCheckLevel.OK
            },
        ),
    )
    add(
        DoctorCheckSignal(
            kind = DoctorCheckKind.MEMORY,
            level = if (facts.memoryTotalBytes > 0L && facts.memoryFreeBytes <= 200L * 1024 * 1024) {
                DoctorCheckLevel.WARN
            } else {
                DoctorCheckLevel.OK
            },
        ),
    )
    add(
        DoctorCheckSignal(
            kind = DoctorCheckKind.DATABASE,
            level = when {
                facts.databaseBytes <= 0L -> DoctorCheckLevel.WARN
                facts.databaseBytes > 1024L * 1024 * 1024 -> DoctorCheckLevel.WARN
                else -> DoctorCheckLevel.OK
            },
        ),
    )
}

/**
 * 按日志级别与关键词筛选滚动日志，保留“原因”等续行。
 * 返回最近 maxLines 条匹配记录的原始文本，避免把整个日志塞进界面。
 */
internal fun filterDoctorLog(
    raw: String,
    filter: DoctorLogFilter,
    query: String = "",
    maxLines: Int = 80,
): String {
    val records = mutableListOf<Pair<Char?, MutableList<String>>>()
    raw.lineSequence().forEach { line ->
        val match = DOCTOR_LOG_HEADER.find(line)
        if (match != null) {
            records += match.groupValues[1].first() to mutableListOf(line)
        } else if (records.isNotEmpty()) {
            records.last().second += line
        } else if (line.isNotBlank()) {
            records += null to mutableListOf(line)
        }
    }
    val needle = query.trim()
    val matches = records.mapNotNull { (level, lines) ->
        val text = lines.joinToString("\n")
        val levelMatches = when (filter) {
            DoctorLogFilter.ALL -> true
            DoctorLogFilter.WARN -> level == 'W' || level == 'E' || level == 'F'
            DoctorLogFilter.ERROR -> level == 'E' || level == 'F'
        }
        val queryMatches = needle.isEmpty() || text.contains(needle, ignoreCase = true)
        if (levelMatches && queryMatches) text else null
    }
    return matches.takeLast(maxLines.coerceAtLeast(1)).joinToString("\n")
}

internal fun countDoctorLogLines(text: String): Int = text.lineSequence().count { it.isNotBlank() }

internal fun formatDoctorBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> String.format(Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024 * 1024))
    bytes >= 1024L * 1024 -> String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024))
    bytes >= 1024L -> String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0)
    else -> "$bytes B"
}

internal fun collectDoctorSnapshot(context: Context): DoctorSnapshot {
    val app = context.applicationContext
    val packageInfo = runCatching { app.packageManager.getPackageInfo(app.packageName, 0) }.getOrNull()
    val versionName = packageInfo?.versionName ?: BuildConfig.VERSION_NAME
    val versionCode = if (Build.VERSION.SDK_INT >= 28) {
        packageInfo?.longVersionCode ?: BuildConfig.VERSION_CODE.toLong()
    } else {
        @Suppress("DEPRECATION")
        packageInfo?.versionCode?.toLong() ?: BuildConfig.VERSION_CODE.toLong()
    }
    val activityManager = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    val memoryInfo = ActivityManager.MemoryInfo()
    runCatching { activityManager?.getMemoryInfo(memoryInfo) }
    val statFs = runCatching { StatFs(app.filesDir.absolutePath) }.getOrNull()
    val storageFree = statFs?.availableBytes ?: 0L
    val storageTotal = statFs?.totalBytes ?: 0L
    val dbFile = app.getDatabasePath("eta.db")
    val databaseBytes = runCatching {
        dbFile.parentFile?.listFiles()
            ?.filter { it.isFile && it.name.startsWith("eta.db") }
            ?.sumOf { it.length() }
            ?: dbFile.length()
    }.getOrDefault(0L)
    val host = EtaKernel.pluginHost()
    val statuses = host?.status().orEmpty()
    val safeMode = EtaKernel.isSafeMode()
    val fatalCrash = CrashJournal.lastFatal()
    val pluginCrash = host?.lastCrash()
    val logBytes = DiagnosticFileLog.sizeBytes()
    val logLines = DiagnosticFileLog.lineCount()
    val checks = evaluateDoctorChecks(
        DoctorFacts(
            pluginHostAvailable = host != null,
            pluginTotal = statuses.size,
            pluginEnabled = statuses.count { it.state.name == "ENABLED" },
            pluginExternal = statuses.count { it.external },
            pluginCrashed = statuses.count { it.crashCount > 0 },
            safeMode = safeMode,
            hasFatalCrash = fatalCrash != null,
            logBytes = logBytes,
            storageFreeBytes = storageFree,
            storageTotalBytes = storageTotal,
            memoryFreeBytes = memoryInfo.availMem,
            memoryTotalBytes = memoryInfo.totalMem,
            databaseBytes = databaseBytes,
        ),
    ).map { signal ->
        healthCheckFor(
            context = app,
            signal = signal,
            statusesTotal = statuses.size,
            statusesEnabled = statuses.count { it.state.name == "ENABLED" },
            statusesExternal = statuses.count { it.external },
            statusesCrashed = statuses.count { it.crashCount > 0 },
            pluginHostAvailable = host != null,
            safeMode = safeMode,
            fatalCrash = fatalCrash,
            logBytes = logBytes,
            logLines = logLines,
            storageFree = storageFree,
            storageTotal = storageTotal,
            memoryFree = memoryInfo.availMem,
            memoryTotal = memoryInfo.totalMem,
            databaseBytes = databaseBytes,
        )
    }
    return DoctorSnapshot(
        generatedAt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date()),
        versionName = versionName,
        versionCode = versionCode,
        androidVersion = Build.VERSION.RELEASE ?: "?",
        sdkInt = Build.VERSION.SDK_INT,
        deviceModel = listOf(Build.MANUFACTURER, Build.MODEL).filter { !it.isNullOrBlank() }.joinToString(" "),
        abi = Build.SUPPORTED_ABIS?.firstOrNull().orEmpty(),
        memoryFreeBytes = memoryInfo.availMem,
        memoryTotalBytes = memoryInfo.totalMem,
        storageFreeBytes = storageFree,
        storageTotalBytes = storageTotal,
        databaseBytes = databaseBytes,
        logBytes = logBytes,
        logLines = logLines,
        logPath = DiagnosticFileLog.path,
        safeMode = safeMode,
        pluginHostAvailable = host != null,
        pluginTotal = statuses.size,
        pluginEnabled = statuses.count { it.state.name == "ENABLED" },
        pluginExternal = statuses.count { it.external },
        pluginCrashed = statuses.count { it.crashCount > 0 },
        lastPluginCrash = pluginCrash,
        fatalCrash = fatalCrash,
        checks = checks,
    )
}

private fun healthCheckFor(
    context: Context,
    signal: DoctorCheckSignal,
    statusesTotal: Int,
    statusesEnabled: Int,
    statusesExternal: Int,
    statusesCrashed: Int,
    pluginHostAvailable: Boolean,
    safeMode: Boolean,
    fatalCrash: CrashRecord?,
    logBytes: Long,
    logLines: Int,
    storageFree: Long,
    storageTotal: Long,
    memoryFree: Long,
    memoryTotal: Long,
    databaseBytes: Long,
): DoctorHealthCheck {
    val pluginSummary = context.getString(
        R.string.doctor_check_plugin_summary,
        statusesTotal,
        statusesEnabled,
        statusesExternal,
    )
    return when (signal.kind) {
        DoctorCheckKind.PLUGIN -> DoctorHealthCheck(
            kind = signal.kind,
            level = signal.level,
            title = context.getString(R.string.doctor_check_plugin_title),
            value = when {
                !pluginHostAvailable -> context.getString(R.string.doctor_check_plugin_unavailable)
                safeMode -> context.getString(R.string.doctor_check_plugin_safe)
                statusesCrashed > 0 -> context.getString(R.string.doctor_check_plugin_crashed, statusesCrashed)
                else -> pluginSummary
            },
            detail = when {
                !pluginHostAvailable || safeMode -> pluginSummary
                statusesCrashed > 0 -> context.getString(R.string.doctor_check_plugin_crashed, statusesCrashed)
                else -> context.getString(R.string.doctor_check_plugin_ready)
            },
        )
        DoctorCheckKind.CRASH -> DoctorHealthCheck(
            kind = signal.kind,
            level = signal.level,
            title = context.getString(R.string.doctor_check_crash_title),
            value = if (fatalCrash == null) {
                context.getString(R.string.doctor_check_crash_none)
            } else {
                context.getString(
                    R.string.doctor_check_crash_found,
                    fatalCrash.timestamp,
                    fatalCrash.thread,
                )
            },
            detail = fatalCrash?.detail?.lineSequence()?.firstOrNull()?.take(160).orEmpty(),
        )
        DoctorCheckKind.LOG -> DoctorHealthCheck(
            kind = signal.kind,
            level = signal.level,
            title = context.getString(R.string.doctor_check_log_title),
            value = if (logBytes <= 0L) {
                context.getString(R.string.doctor_check_log_none)
            } else {
                context.getString(R.string.doctor_check_log_summary, formatDoctorBytes(logBytes), logLines)
            },
            detail = DiagnosticFileLog.path,
        )
        DoctorCheckKind.STORAGE -> DoctorHealthCheck(
            kind = signal.kind,
            level = signal.level,
            title = context.getString(R.string.doctor_check_storage_title),
            value = context.getString(
                R.string.doctor_check_storage_summary,
                formatDoctorBytes(storageFree),
                formatDoctorBytes(storageTotal),
            ),
            detail = context.filesDir.absolutePath,
        )
        DoctorCheckKind.MEMORY -> DoctorHealthCheck(
            kind = signal.kind,
            level = signal.level,
            title = context.getString(R.string.doctor_check_memory_title),
            value = context.getString(
                R.string.doctor_check_memory_summary,
                formatDoctorBytes(memoryFree),
                formatDoctorBytes(memoryTotal),
            ),
            detail = context.getString(R.string.doctor_check_memory_detail),
        )
        DoctorCheckKind.DATABASE -> DoctorHealthCheck(
            kind = signal.kind,
            level = signal.level,
            title = context.getString(R.string.doctor_check_database_title),
            value = if (databaseBytes <= 0L) {
                context.getString(R.string.doctor_check_db_none)
            } else {
                context.getString(R.string.doctor_check_db_summary, formatDoctorBytes(databaseBytes))
            },
            detail = "eta.db",
        )
    }
}

internal fun buildDoctorReport(context: Context, snapshot: DoctorSnapshot): String = buildString {
    val app = context.applicationContext
    appendLine(context.getString(R.string.doctor_report_header))
    appendLine(context.getString(R.string.doctor_report_generated, snapshot.generatedAt))
    appendLine()
    appendLine("== " + context.getString(R.string.doctor_report_section_device) + " ==")
    appendLine("Eta ${snapshot.versionName} (${snapshot.versionCode})")
    appendLine("${snapshot.deviceModel} · Android ${snapshot.androidVersion} (SDK ${snapshot.sdkInt}) · ${snapshot.abi}")
    appendLine()
    appendLine("== " + context.getString(R.string.doctor_report_section_health) + " ==")
    snapshot.checks.forEach { check ->
        append("- [${check.level}] ${check.title}: ${check.value}")
        if (check.detail.isNotBlank()) append(" · ${check.detail}")
        appendLine()
    }
    appendLine()
    appendLine("== " + context.getString(R.string.doctor_report_section_plugins) + " ==")
    appendLine(
        context.getString(
            R.string.doctor_check_plugin_summary,
            snapshot.pluginTotal,
            snapshot.pluginEnabled,
            snapshot.pluginExternal,
        ),
    )
    appendLine("safeMode=${snapshot.safeMode}, crashed=${snapshot.pluginCrashed}")
    snapshot.lastPluginCrash?.takeIf { it.isNotBlank() }?.let { crash ->
        appendLine(context.getString(R.string.doctor_last_plugin_crash))
        appendLine(crash.take(4000))
    }
    appendLine()
    appendLine("== " + context.getString(R.string.doctor_report_section_crash) + " ==")
    snapshot.fatalCrash?.let { fatal ->
        appendLine("${fatal.timestamp} · ${fatal.thread}")
        appendLine(fatal.detail.take(6000))
    } ?: appendLine(context.getString(R.string.doctor_no_fatal_crash))
    appendLine()
    appendLine("== " + context.getString(R.string.doctor_section_log) + " ==")
    appendLine("path=${snapshot.logPath} size=${formatDoctorBytes(snapshot.logBytes)} lines=${snapshot.logLines}")
}.trimEnd()