package io.github.mangi.eta.ui.screens.settings

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.model.AgentPromptBuilder
import io.github.mangi.eta.agent.model.AgentPromptBuilder.PrivilegeTier
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.ui.components.FooterHint
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.SettingsTextField
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.TextButton

/**
 * 开发者选项 → 编辑提示词。
 *
 * 身份与规则、运行身份（root/adb/无特权三档）、运行环境、安全边界都可编辑；
 * 工具说明仍由代码固定。清空某一段或点重置，该段回落到内置原文。
 */
@Composable
internal fun DeveloperPromptScreen(
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val prefs = remember {
        Prefs.localAgentPreferences() ?: run {
            Prefs.initLocal(context.applicationContext)
            Prefs.localAgentPreferences()
        }
    }

    val coreDefault = remember { AgentPromptBuilder.defaultCoreRulesForEditor() }
    val rootDefault = remember { AgentPromptBuilder.defaultPrivilegeIdentity(PrivilegeTier.ROOT) }
    val adbDefault = remember { AgentPromptBuilder.defaultPrivilegeIdentity(PrivilegeTier.ADB) }
    val noneDefault = remember { AgentPromptBuilder.defaultPrivilegeIdentity(PrivilegeTier.NONE) }
    val environmentDefault = remember { AgentPromptBuilder.defaultRunEnvironmentNote() }
    val boundaryDefault = remember { AgentPromptBuilder.defaultHardBoundaryNote() }

    var coreDraft by remember {
        mutableStateOf(Prefs.devCoreRulesOverride() ?: coreDefault)
    }
    var rootDraft by remember {
        mutableStateOf(Prefs.devPrivilegeOverride(Prefs.Keys.DEV_PRIVILEGE_ROOT_OVERRIDE) ?: rootDefault)
    }
    var adbDraft by remember {
        mutableStateOf(Prefs.devPrivilegeOverride(Prefs.Keys.DEV_PRIVILEGE_ADB_OVERRIDE) ?: adbDefault)
    }
    var noneDraft by remember {
        mutableStateOf(Prefs.devPrivilegeOverride(Prefs.Keys.DEV_PRIVILEGE_NONE_OVERRIDE) ?: noneDefault)
    }
    var environmentDraft by remember {
        mutableStateOf(Prefs.devRunEnvironmentOverride() ?: environmentDefault)
    }
    var boundaryDraft by remember {
        mutableStateOf(Prefs.devHardBoundaryOverride() ?: boundaryDefault)
    }
    var customized by remember { mutableStateOf(hasAnyOverride()) }

    val savedHint = stringResource(R.string.developer_system_prompt_saved)
    val resetHint = stringResource(R.string.developer_system_prompt_reset_done)
    val failedHint = stringResource(R.string.page_save_failed_40525a)
    val importedHint = stringResource(R.string.developer_prompt_imported)
    val importFailedHint = stringResource(R.string.developer_prompt_import_failed)
    val exportedHint = stringResource(R.string.developer_prompt_exported)
    val exportFailedHint = stringResource(R.string.developer_prompt_export_failed)

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri != null) {
            val payload = JSONObject()
                .put("schema", "eta.developer.prompt")
                .put("version", 2)
                .put("identityRules", coreDraft)
                .put(
                    "privilegeIdentity",
                    JSONObject()
                        .put("root", rootDraft)
                        .put("adb", adbDraft)
                        .put("none", noneDraft),
                )
                .put("runEnvironment", environmentDraft)
                .put("hardBoundary", boundaryDraft)
                .put("exportedAt", System.currentTimeMillis())
                .toString(2)
            val ok = runCatching {
                context.contentResolver.openOutputStream(uri)?.use {
                    it.write(payload.toByteArray(Charsets.UTF_8))
                } ?: error("no output stream")
            }.isSuccess
            Toast.makeText(
                context,
                if (ok) exportedHint else exportFailedHint,
                Toast.LENGTH_SHORT,
            ).show()
        }
    }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            val raw = runCatching {
                context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use {
                    it.readText()
                }
            }.getOrNull()
            val json = raw?.takeIf { it.isNotBlank() }?.let {
                runCatching { JSONObject(it) }.getOrNull()
            }
            var applied = false
            if (json != null) {
                json.optString("identityRules").ifBlank { json.optString("prompt") }
                    .takeIf { it.isNotBlank() }
                    ?.let { coreDraft = it; applied = true }
                json.optJSONObject("privilegeIdentity")?.let { identity ->
                    identity.optString("root").takeIf { it.isNotBlank() }
                        ?.let { rootDraft = it; applied = true }
                    identity.optString("adb").takeIf { it.isNotBlank() }
                        ?.let { adbDraft = it; applied = true }
                    identity.optString("none").takeIf { it.isNotBlank() }
                        ?.let { noneDraft = it; applied = true }
                }
                json.optString("runEnvironment").takeIf { it.isNotBlank() }
                    ?.let { environmentDraft = it; applied = true }
                json.optString("hardBoundary").takeIf { it.isNotBlank() }
                    ?.let { boundaryDraft = it; applied = true }
            } else if (!raw.isNullOrBlank()) {
                // 纯文本按“身份与规则”导入，兼容旧版导出。
                coreDraft = raw
                applied = true
            }
            Toast.makeText(
                context,
                if (applied) importedHint else importFailedHint,
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    val onSave: () -> Unit = {
        val editor = prefs?.edit()
        val expected = linkedMapOf<String, String?>()
        fun stage(key: String, value: String, default: String) {
            if (value.isBlank() || value.trim() == default.trim()) {
                editor?.remove(key)
                expected[key] = null
            } else {
                editor?.putString(key, value)
                expected[key] = value
            }
        }
        stage(Prefs.Keys.DEV_CORE_RULES_OVERRIDE, coreDraft, coreDefault)
        stage(Prefs.Keys.DEV_PRIVILEGE_ROOT_OVERRIDE, rootDraft, rootDefault)
        stage(Prefs.Keys.DEV_PRIVILEGE_ADB_OVERRIDE, adbDraft, adbDefault)
        stage(Prefs.Keys.DEV_PRIVILEGE_NONE_OVERRIDE, noneDraft, noneDefault)
        stage(Prefs.Keys.DEV_RUN_ENVIRONMENT_OVERRIDE, environmentDraft, environmentDefault)
        stage(Prefs.Keys.DEV_HARD_BOUNDARY_OVERRIDE, boundaryDraft, boundaryDefault)
        // commit 同步落盘并回读校验；失败就不改界面状态，避免“显示已保存、实际没写进去”。
        val applied = editor?.commit() == true &&
            expected.all { (key, value) -> prefs?.getString(key, null) == value }
        if (applied) {
            customized = expected.values.any { it != null }
            Toast.makeText(context, savedHint, Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(context, failedHint, Toast.LENGTH_SHORT).show()
        }
    }
    val onReset: () -> Unit = {
        val keys = listOf(
            Prefs.Keys.DEV_CORE_RULES_OVERRIDE,
            Prefs.Keys.DEV_PRIVILEGE_ROOT_OVERRIDE,
            Prefs.Keys.DEV_PRIVILEGE_ADB_OVERRIDE,
            Prefs.Keys.DEV_PRIVILEGE_NONE_OVERRIDE,
            Prefs.Keys.DEV_RUN_ENVIRONMENT_OVERRIDE,
            Prefs.Keys.DEV_HARD_BOUNDARY_OVERRIDE,
        )
        val editor = prefs?.edit()
        keys.forEach { editor?.remove(it) }
        // 以回读为准：只有确实读不到覆盖，才把界面切回内置并提示成功。
        val applied = editor?.commit() == true && keys.all { prefs?.getString(it, null) == null }
        if (applied) {
            coreDraft = coreDefault
            rootDraft = rootDefault
            adbDraft = adbDefault
            noneDraft = noneDefault
            environmentDraft = environmentDefault
            boundaryDraft = boundaryDefault
            customized = false
            Toast.makeText(context, resetHint, Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(context, failedHint, Toast.LENGTH_SHORT).show()
        }
    }

    ScaffoldPage(
        title = stringResource(R.string.developer_prompt_entry_title),
        onBack = onBack,
    ) {
        item(key = "developer_prompt_io") {
            SmallTitle(stringResource(R.string.developer_prompt_import_export_title))
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TextButton(
                        text = stringResource(R.string.developer_prompt_import),
                        minWidth = 0.dp,
                        minHeight = 36.dp,
                        insideMargin = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                        onClick = {
                            importLauncher.launch(arrayOf("application/json", "text/plain"))
                        },
                    )
                    TextButton(
                        text = stringResource(R.string.developer_prompt_export),
                        minWidth = 0.dp,
                        minHeight = 36.dp,
                        insideMargin = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                        onClick = { exportLauncher.launch("eta-prompt.json") },
                    )
                }
            }
        }

        item(key = "developer_prompt_identity") {
            SmallTitle(stringResource(R.string.developer_system_prompt_title))
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    SettingsTextField(
                        label = stringResource(R.string.developer_system_prompt_title),
                        value = coreDraft,
                        singleLine = false,
                        inputTransformation = null,
                        onChange = { coreDraft = it },
                    )
                }
            }
        }

        item(key = "developer_prompt_privilege") {
            SmallTitle(stringResource(R.string.developer_prompt_section_privilege))
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    SettingsTextField(
                        label = stringResource(R.string.developer_prompt_privilege_root),
                        value = rootDraft,
                        singleLine = false,
                        inputTransformation = null,
                        onChange = { rootDraft = it },
                    )
                    SettingsTextField(
                        label = stringResource(R.string.developer_prompt_privilege_adb),
                        value = adbDraft,
                        singleLine = false,
                        inputTransformation = null,
                        onChange = { adbDraft = it },
                    )
                    SettingsTextField(
                        label = stringResource(R.string.developer_prompt_privilege_none),
                        value = noneDraft,
                        singleLine = false,
                        inputTransformation = null,
                        onChange = { noneDraft = it },
                    )
                }
            }
        }

        item(key = "developer_prompt_environment") {
            SmallTitle(stringResource(R.string.developer_prompt_section_environment))
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    SettingsTextField(
                        label = stringResource(R.string.developer_prompt_section_environment),
                        value = environmentDraft,
                        singleLine = false,
                        inputTransformation = null,
                        onChange = { environmentDraft = it },
                    )
                }
            }
        }

        item(key = "developer_prompt_boundary") {
            SmallTitle(stringResource(R.string.developer_prompt_section_boundary))
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    SettingsTextField(
                        label = stringResource(R.string.developer_prompt_section_boundary),
                        value = boundaryDraft,
                        singleLine = false,
                        inputTransformation = null,
                        onChange = { boundaryDraft = it },
                    )
                }
            }
        }

        item(key = "developer_prompt_actions") {
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(
                        text = stringResource(R.string.developer_system_prompt_reset),
                        minWidth = 0.dp,
                        minHeight = 36.dp,
                        insideMargin = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                        onClick = onReset,
                    )
                    TextButton(
                        text = stringResource(R.string.developer_system_prompt_save),
                        minWidth = 0.dp,
                        minHeight = 36.dp,
                        insideMargin = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                        onClick = onSave,
                    )
                }
            }
            FooterHint(
                text = stringResource(
                    if (customized) {
                        R.string.developer_system_prompt_note_custom
                    } else {
                        R.string.developer_system_prompt_note_builtin
                    },
                ),
            )
        }
    }
}

/** 任一提示段存在覆盖即视为已自定义。 */
private fun hasAnyOverride(): Boolean =
    Prefs.devCoreRulesOverride() != null ||
        Prefs.devPrivilegeOverride(Prefs.Keys.DEV_PRIVILEGE_ROOT_OVERRIDE) != null ||
        Prefs.devPrivilegeOverride(Prefs.Keys.DEV_PRIVILEGE_ADB_OVERRIDE) != null ||
        Prefs.devPrivilegeOverride(Prefs.Keys.DEV_PRIVILEGE_NONE_OVERRIDE) != null ||
        Prefs.devRunEnvironmentOverride() != null ||
        Prefs.devHardBoundaryOverride() != null
