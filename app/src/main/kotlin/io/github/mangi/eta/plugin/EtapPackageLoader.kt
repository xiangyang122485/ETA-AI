package io.github.mangi.eta.plugin

import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipFile
import io.github.mangi.eta.agent.scheduler.ScheduledTaskEvents
import io.github.mangi.eta.agent.terminal.RuntimeArtifact
import io.github.mangi.eta.agent.terminal.RuntimeCatalog
import io.github.mangi.eta.agent.terminal.RuntimeFamily
import io.github.mangi.eta.agent.terminal.RuntimePayload
import io.github.mangi.eta.agent.terminal.RuntimeVersion
import io.github.mangi.eta.agent.terminal.linux.VerifiedArtifact
import io.github.mangi.eta.kernel.EtaMiddlewareStage
import io.github.mangi.eta.kernel.EtaUiNode
import io.github.mangi.eta.kernel.EtaUiSlotContribution
import io.github.mangi.eta.kernel.EtaUiSlotValidationException
import io.github.mangi.eta.kernel.EtaUiSlotValidator
import io.github.mangi.eta.kernel.EtaUiSlots
import io.github.mangi.eta.kernel.EtaUiTextStyle
import io.github.mangi.eta.kernel.EtaUiTone
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskCapabilities
import io.github.mangi.eta.data.model.ScheduledTaskSchedule
import io.github.mangi.eta.data.model.ScheduledTaskTriggerKind
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject


internal object EtapPackageLoader {
    /** 公共安全上限：覆盖 V8 大包档，不代表所有运行时都能用到这个额度。 */
    const val MAX_ARCHIVE_BYTES = 128 * 1024 * 1024L
    const val MAX_EXPANDED_BYTES = 256 * 1024 * 1024
    const val MAX_MANIFEST_BYTES = 512 * 1024
    /** 单个标准脚本的 V8 档上限。 */
    const val MAX_SCRIPT_BYTES = 16 * 1024 * 1024
    const val MAX_SKILL_INSTRUCTIONS_BYTES = 128 * 1024
    const val MAX_ENTRIES = 16384
    const val MAX_TOOLS = 64
    const val MAX_HOOKS = 64
    const val MAX_PROVIDER_ADAPTERS = 16
    const val MAX_MULTIMODAL_PROVIDERS = 16
    const val MAX_WEB_SEARCH_PROVIDERS = 16
    const val MAX_WEB_FETCH_PROVIDERS = 16
    const val MAX_ASR_PROVIDERS = 16
    const val MAX_KNOWLEDGE_PARSERS = 16
    const val MAX_MEMORY_PROVIDERS = 16
    const val MAX_CONNECTOR_CATALOG_PROVIDERS = 16
    const val MAX_COMPACTION_PROVIDERS = 16
    const val MAX_CONNECTOR_PROVIDER_ENTRIES = 64
    const val MAX_SKILLS = 64
    const val MAX_SKILL_PROVIDERS = 8
    const val MAX_WEB_ROUTES = 64
    const val MAX_PROMPT_SEGMENTS = 64
    const val MAX_AGENT_PRESETS = 32
    const val MAX_AGENT_CONTROLS = 24
    const val MAX_PROMPT_TEXT_LENGTH = 16_000
    const val MAX_UI_PAGES = 16
    const val MAX_MARKET_SOURCES = 8
    const val MAX_FEATURES = 32
    const val MAX_COMPOSER_MENU = 24
    const val MAX_CHAT_SLOTS = 16
    const val MAX_CHAT_SUGGESTIONS = 16
    const val MAX_UI_SECTIONS = 64
    const val MAX_LIST_ITEMS = 64
    const val MAX_UI_TEXT_LENGTH = 8_000
    internal const val MAX_UI_WEB_HTML_CHARS = 2_000_000
    const val MAX_JSON_DEPTH = 64
    const val MAX_FEATURE_RESPONSE_LENGTH = 8_000
    const val MAX_MCP_SERVERS = 16
    const val MAX_MCP_TEXT_LENGTH = 8_000
    const val MAX_CONTEXT_SOURCES = 64
    const val MAX_SIDECAR_PLUGINS = 16
    const val MAX_SIDECAR_SERVICES = 16
    const val MAX_SIDECAR_SCRIPT_BYTES = 8 * 1024 * 1024
    const val MAX_SIDECAR_BINARY_BYTES = 32 * 1024 * 1024
    const val MAX_SIDECAR_BUNDLE_FILES = 4096
    const val MAX_SIDECAR_BUNDLE_BYTES = 96 * 1024 * 1024
    const val MAX_SIDECAR_TOTAL_BYTES = 160 * 1024 * 1024
    const val MAX_SIDECAR_CONFIG_BYTES = 32 * 1024
    const val MAX_SIDECAR_TOOLS = 32
    const val MAX_SIDECAR_TIMEOUT_MS = 300_000
    const val MAX_EXECUTION_BACKENDS = 16
    const val MAX_EXECUTION_BACKEND_ALIASES = 16
    const val MAX_EXECUTION_BACKEND_LABEL_CHARS = 128
    const val MAX_SESSION_PAGES = 8
    const val MAX_SERVICE_PROVIDERS = 16
    const val MAX_SERVICE_METHODS = 32
    const val MAX_RUNTIME_FAMILIES = 8
    const val MAX_RUNTIME_VERSIONS = 16
    const val MAX_RUNTIME_ARTIFACTS = 8
    const val MAX_RUNTIME_COMMANDS = 32
    const val MAX_RUNTIME_ARTIFACT_BYTES = 1536L * 1024L * 1024L
    const val MAX_RUNTIME_INSTALL_BYTES = 6L * 1024L * 1024L * 1024L
    const val MAX_CONNECTOR_CATALOG = 16
    const val MAX_CONNECTOR_KEYWORDS = 8
    const val MAX_CONNECTOR_KEYWORD_LENGTH = 24
    const val MAX_THEME_ASSET_BYTES = 2 * 1024 * 1024
    const val MAX_THEME_ASSETS_BYTES = 3 * 1024 * 1024
    const val MAX_THEME_ASSET_DIMENSION = 2048
    const val MAX_V8_MODULE_ROOTS = 4
    const val MAX_V8_MODULES = 256
    const val MAX_V8_MODULE_BYTES = 2 * 1024 * 1024
    const val MAX_V8_MODULES_TOTAL_BYTES = 16 * 1024 * 1024
    const val MAX_RESOURCES = 1024
    const val MAX_RESOURCE_BYTES = 2 * 1024 * 1024
    const val MAX_RESOURCES_TOTAL_BYTES = 32 * 1024 * 1024
    val V8_MODULE_ROOTS = setOf("lib", "modules", "node_modules")

    fun load(file: File): LoadedEtapPackage = EtapPackageParser.load(file)

    internal fun validateLoadedPackage(packageDefinition: LoadedEtapPackage) = EtapPackageValidator.validateLoadedPackage(packageDefinition)

    internal fun parseConnectorCatalogEntries(
        entriesJson: JSONArray,
        maxEntries: Int = MAX_CONNECTOR_CATALOG,
    ): List<ConnectorCatalogContribution> = EtapPackageParser.parseConnectorCatalogEntries(entriesJson, maxEntries)

    internal fun buildSidecarToolScript(pluginId: String, tool: String): String =
        EtapPackageSupport.buildSidecarToolScript(pluginId, tool)
}
