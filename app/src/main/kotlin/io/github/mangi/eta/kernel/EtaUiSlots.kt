package io.github.mangi.eta.kernel

import java.net.URI
import java.util.concurrent.atomic.AtomicLong

/** 文本样式由宿主映射到自己的 Miuix 字体系统。 */
enum class EtaUiTextStyle { TITLE, BODY, CAPTION, LABEL }

enum class EtaUiTone { NEUTRAL, ACCENT, SUCCESS, WARNING, DANGER }

/**
 * 宿主渲染的声明式 UI 节点。
 *
 * 插件不能提交 Compose、View 或任意脚本；每个节点都由宿主映射为原生组件。
 * WebView 岛只接受 https 地址，且宿主固定关闭文件访问、JS 桥和不受限导航。
 */
sealed class EtaUiNode {
    data class Row(
        val children: List<EtaUiNode> = emptyList(),
        val gapDp: Int = 8,
    ) : EtaUiNode()

    data class Column(
        val children: List<EtaUiNode> = emptyList(),
        val gapDp: Int = 8,
    ) : EtaUiNode()

    data class Text(
        val text: String,
        val style: EtaUiTextStyle = EtaUiTextStyle.BODY,
        val maxLines: Int = 3,
    ) : EtaUiNode()

    data class Badge(
        val text: String,
        val tone: EtaUiTone = EtaUiTone.NEUTRAL,
    ) : EtaUiNode()

    data class Button(
        val label: String,
        val actionId: String,
        val tone: EtaUiTone = EtaUiTone.ACCENT,
    ) : EtaUiNode()

    data class Icon(
        val name: String,
        val contentDescription: String? = null,
    ) : EtaUiNode()

    data class Spacer(val heightDp: Int = 8) : EtaUiNode()

    data class Image(
        val url: String,
        val contentDescription: String? = null,
        val heightDp: Int = 120,
        val cornerRadiusDp: Int = 12,
    ) : EtaUiNode()

    data class WebViewIsland(
        val url: String,
        val heightDp: Int = 240,
    ) : EtaUiNode()
}

data class EtaUiSlotSpec(
    val id: String,
    val exclusiveAllowed: Boolean,
    val maxContributions: Int,
)

/** 当前开放的聊天/设置展示位。 */
object EtaUiSlots {
    val CHAT_TOP = EtaUiSlotSpec("chat.top", exclusiveAllowed = false, maxContributions = 3)
    val CHAT_COMPOSER_ABOVE = EtaUiSlotSpec("chat.composer.above", exclusiveAllowed = false, maxContributions = 3)
    val CHAT_COMPOSER_LEADING = EtaUiSlotSpec("chat.composer.leading", exclusiveAllowed = true, maxContributions = 1)
    val CHAT_COMPOSER_TRAILING = EtaUiSlotSpec("chat.composer.trailing", exclusiveAllowed = true, maxContributions = 1)
    val CHAT_MESSAGE_FOOTER = EtaUiSlotSpec("chat.message.footer", exclusiveAllowed = false, maxContributions = 2)
    val CHAT_MESSAGE_OVERLAY = EtaUiSlotSpec("chat.message.overlay", exclusiveAllowed = true, maxContributions = 1)
    val SETTINGS_SECTION = EtaUiSlotSpec("settings.section", exclusiveAllowed = false, maxContributions = 8)

    val all: List<EtaUiSlotSpec> = listOf(
        CHAT_TOP,
        CHAT_COMPOSER_ABOVE,
        CHAT_COMPOSER_LEADING,
        CHAT_COMPOSER_TRAILING,
        CHAT_MESSAGE_FOOTER,
        CHAT_MESSAGE_OVERLAY,
        SETTINGS_SECTION,
    )

    fun find(id: String): EtaUiSlotSpec? = all.firstOrNull { it.id == id }
}

class EtaUiSlotValidationException(val code: String, message: String) : IllegalArgumentException(message)

class EtaUiSlotUnavailableException(val code: String, message: String) : IllegalStateException(message)

data class EtaUiSlotContribution(
    val id: String,
    val slotId: String,
    val priority: Int = 0,
    val exclusive: Boolean = false,
    val nodes: List<EtaUiNode>,
)

object EtaUiSlotValidator {
    const val MAX_DEPTH = 8
    const val MAX_NODES = 64
    const val MAX_CHILDREN = 12
    const val MAX_TEXT_LENGTH = 500
    const val MAX_URL_LENGTH = 2048
    private val ID_PATTERN = Regex("^[a-z][a-z0-9._-]{1,63}$")

    fun validate(contribution: EtaUiSlotContribution) {
        if (!ID_PATTERN.matches(contribution.id)) invalid("UI_SLOT_ID_INVALID", "slot contribution id is invalid")
        if (EtaUiSlots.find(contribution.slotId) == null) {
            invalid("UI_SLOT_UNKNOWN", "unknown ui slot: ${contribution.slotId}")
        }
        if (contribution.priority !in -1000..1000) {
            invalid("UI_SLOT_PRIORITY_INVALID", "slot priority is out of range")
        }
        if (contribution.nodes.isEmpty()) invalid("UI_SLOT_EMPTY", "slot contribution has no nodes")
        val counter = intArrayOf(0)
        contribution.nodes.forEach { validateNode(it, depth = 1, counter) }
    }

    private fun validateNode(node: EtaUiNode, depth: Int, counter: IntArray) {
        if (depth > MAX_DEPTH) invalid("UI_NODE_DEPTH_EXCEEDED", "ui node depth exceeds $MAX_DEPTH")
        counter[0] += 1
        if (counter[0] > MAX_NODES) invalid("UI_NODE_COUNT_EXCEEDED", "ui node count exceeds $MAX_NODES")
        when (node) {
            is EtaUiNode.Row -> validateChildren(node.children, depth, counter, node.gapDp)
            is EtaUiNode.Column -> validateChildren(node.children, depth, counter, node.gapDp)
            is EtaUiNode.Text -> {
                validateText(node.text, "text")
                if (node.maxLines !in 1..10) invalid("UI_TEXT_MAX_LINES_INVALID", "text maxLines is out of range")
            }

            is EtaUiNode.Badge -> validateText(node.text, "badge", maxLength = 40)
            is EtaUiNode.Button -> {
                validateText(node.label, "button label", maxLength = 40)
                if (!ID_PATTERN.matches(node.actionId)) {
                    invalid("UI_ACTION_ID_INVALID", "button actionId is invalid")
                }
            }

            is EtaUiNode.Icon -> {
                if (!ID_PATTERN.matches(node.name)) invalid("UI_ICON_NAME_INVALID", "icon name is invalid")
                node.contentDescription?.let { validateText(it, "icon description", maxLength = 120, allowBlank = true) }
            }

            is EtaUiNode.Spacer -> if (node.heightDp !in 1..64) {
                invalid("UI_SPACER_INVALID", "spacer height is out of range")
            }

            is EtaUiNode.Image -> {
                validateHttpsUrl(node.url, "image url")
                node.contentDescription?.let { validateText(it, "image description", maxLength = 120, allowBlank = true) }
                if (node.heightDp !in 40..600) invalid("UI_IMAGE_HEIGHT_INVALID", "image height is out of range")
                if (node.cornerRadiusDp !in 0..48) {
                    invalid("UI_IMAGE_RADIUS_INVALID", "image corner radius is out of range")
                }
            }

            is EtaUiNode.WebViewIsland -> {
                validateHttpsUrl(node.url, "webview url")
                if (node.heightDp !in 160..600) {
                    invalid("UI_WEBVIEW_HEIGHT_INVALID", "webview island height is out of range")
                }
            }
        }
    }

    private fun validateChildren(children: List<EtaUiNode>, depth: Int, counter: IntArray, gapDp: Int) {
        if (children.isEmpty()) invalid("UI_CONTAINER_EMPTY", "container must have at least one child")
        if (children.size > MAX_CHILDREN) invalid("UI_CONTAINER_TOO_LARGE", "container has too many children")
        if (gapDp !in 0..48) invalid("UI_CONTAINER_GAP_INVALID", "container gap is out of range")
        children.forEach { validateNode(it, depth + 1, counter) }
    }

    private fun validateText(text: String, field: String, maxLength: Int = MAX_TEXT_LENGTH, allowBlank: Boolean = false) {
        if ((!allowBlank && text.isBlank()) || text.length > maxLength) {
            invalid("UI_TEXT_INVALID", "$field length is invalid")
        }
        if (text.any { it.code < 0x20 && it != '\n' && it != '\t' }) {
            invalid("UI_TEXT_INVALID", "$field contains control characters")
        }
    }

    private fun validateHttpsUrl(url: String, field: String) {
        if (url.isBlank() || url.length > MAX_URL_LENGTH) invalid("UI_URL_INVALID", "$field length is invalid")
        val uri = runCatching { URI(url) }.getOrNull() ?: invalid("UI_URL_INVALID", "$field is not a valid URI")
        if (!uri.scheme.equals("https", ignoreCase = true)) {
            invalid("UI_URL_SCHEME_INVALID", "$field must use https")
        }
        val host = uri.host?.lowercase().orEmpty()
        if (host.isBlank() || uri.userInfo != null || host == "localhost" || host.endsWith(".local") || isPrivateHost(host)) {
            invalid("UI_URL_HOST_INVALID", "$field host is not allowed")
        }
    }

    private fun isPrivateHost(host: String): Boolean {
        if (host.startsWith("127.") || host.startsWith("10.") || host.startsWith("192.168.") || host.startsWith("169.254.")) {
            return true
        }
        if (host.startsWith("172.")) {
            val second = host.split('.').getOrNull(1)?.toIntOrNull() ?: return false
            return second in 16..31
        }
        if (!host.contains(':')) return host == "0.0.0.0"
        return host == "::1" || host.startsWith("fc") || host.startsWith("fd") || host.startsWith("fe80")
    }

    private fun invalid(code: String, message: String): Nothing = throw EtaUiSlotValidationException(code, message)
}

data class EtaUiSlotEntry(
    val token: Long,
    val ownerId: String,
    val contribution: EtaUiSlotContribution,
    val exclusive: Boolean,
)

/**
 * 展示位租约表。
 *
 * - 共享槽位允许多个插件按优先级叠放，但有数量上限；
 * - 独占槽位通过 [EtaResourceArbiter] 取得租约，同一时间只有一个持有者；
 * - 插件停用或句柄关闭时按 token 精确撤销，不会误删其他插件的展示项。
 */
class EtaUiSlotRegistry(
    private val arbiter: EtaResourceArbiter = EtaResourceArbiter(),
) {
    private class InternalEntry(
        val sequence: Long,
        val token: Long,
        val ownerId: String,
        val contribution: EtaUiSlotContribution,
        val exclusive: Boolean,
        val lease: EtaResourceLease?,
    )

    private val lock = Any()
    private val nextSequence = AtomicLong(0)
    private val entries = LinkedHashMap<Long, InternalEntry>()
    private val revisionCounter = AtomicLong(0)

    val revision: Long get() = revisionCounter.get()

    fun install(ownerId: String, contribution: EtaUiSlotContribution): EtaUiSlotHandle {
        if (!OWNER_PATTERN.matches(ownerId)) {
            throw EtaUiSlotValidationException("UI_SLOT_OWNER_INVALID", "slot owner id is invalid")
        }
        EtaUiSlotValidator.validate(contribution)
        val spec = requireNotNull(EtaUiSlots.find(contribution.slotId))
        if (spec.maxContributions == 1 && !contribution.exclusive) {
            throw EtaUiSlotValidationException("UI_SLOT_EXCLUSIVE_REQUIRED", "slot ${spec.id} requires an exclusive lease")
        }
        if (contribution.exclusive && !spec.exclusiveAllowed) {
            throw EtaUiSlotValidationException("UI_SLOT_EXCLUSIVE_UNSUPPORTED", "slot ${spec.id} does not support exclusive mode")
        }
        synchronized(lock) {
            replaceSameContribution(ownerId, contribution)
            val slotEntries = entries.values.filter { it.contribution.slotId == contribution.slotId }
            if (!contribution.exclusive && slotEntries.size >= spec.maxContributions) {
                throw EtaUiSlotUnavailableException("UI_SLOT_FULL", "slot ${spec.id} is full")
            }
            val lease = if (contribution.exclusive) {
                val result = arbiter.acquire(
                    EtaResourceRequest(
                        ownerId = ownerId,
                        resources = setOf(exclusiveResource(contribution.slotId)),
                        priority = contribution.priority,
                        busyDisposition = EtaBusyDisposition.DISCARD,
                    ),
                )
                when (result) {
                    is EtaLeaseResult.Acquired -> result.lease
                    is EtaLeaseResult.Deferred, is EtaLeaseResult.Discarded ->
                        throw EtaUiSlotUnavailableException("UI_SLOT_BUSY", "slot ${spec.id} is busy")
                }
            } else null
            val token = nextSequence.incrementAndGet()
            entries[token] = InternalEntry(
                sequence = token,
                token = token,
                ownerId = ownerId,
                contribution = contribution,
                exclusive = contribution.exclusive,
                lease = lease,
            )
            revisionCounter.incrementAndGet()
            return EtaUiSlotHandle(this, token)
        }
    }

    fun remove(handle: EtaUiSlotHandle) = removeToken(handle.token)

    internal fun removeToken(token: Long) {
        synchronized(lock) {
            val entry = entries.remove(token) ?: return
            entry.lease?.close()
            revisionCounter.incrementAndGet()
        }
    }

    fun removeOwner(ownerId: String) {
        synchronized(lock) {
            val owned = entries.values.filter { it.ownerId == ownerId }
            owned.forEach { entry ->
                entries.remove(entry.token)
                entry.lease?.close()
            }
            if (owned.isNotEmpty()) revisionCounter.incrementAndGet()
        }
    }

    fun snapshot(slotId: String): List<EtaUiSlotEntry> = synchronized(lock) {
        entries.values
            .filter { it.contribution.slotId == slotId && (it.lease == null || it.lease.active) }
            .sortedWith(
                compareByDescending<InternalEntry> { it.contribution.priority }
                    .thenBy { it.sequence },
            )
            .map { entry ->
                EtaUiSlotEntry(
                    token = entry.token,
                    ownerId = entry.ownerId,
                    contribution = entry.contribution,
                    exclusive = entry.exclusive,
                )
            }
    }

    fun activeCount(slotId: String): Int = synchronized(lock) {
        entries.values.count { it.contribution.slotId == slotId && (it.lease == null || it.lease.active) }
    }

    private fun replaceSameContribution(ownerId: String, contribution: EtaUiSlotContribution) {
        val same = entries.values.filter {
            it.ownerId == ownerId && it.contribution.slotId == contribution.slotId && it.contribution.id == contribution.id
        }
        same.forEach { entry ->
            entries.remove(entry.token)
            entry.lease?.close()
        }
        if (same.isNotEmpty()) revisionCounter.incrementAndGet()
    }

    private fun exclusiveResource(slotId: String): String = "ui.slot.$slotId"

    companion object {
        private val OWNER_PATTERN = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")
    }
}

class EtaUiSlotHandle internal constructor(
    private val registry: EtaUiSlotRegistry,
    val token: Long,
) : AutoCloseable {
    override fun close() = registry.remove(this)
}