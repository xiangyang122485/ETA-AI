package io.github.mangi.eta.agent.document

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.json.JSONObject

/** 一次就地改文的请求：路径交给文件工具解析，替换条目已经过形状校验。 */
internal data class DocumentEditSpec(
    val path: String,
    val edits: List<OoxmlTextPatch.Edit>,
    val dryRun: Boolean,
)

/**
 * 一份已经改好的文档包。
 *
 * [partsChanged] 只列真正改动过的条目：命中但内容没变不算改动。
 * [entriesRewritten] 是包里的条目总数，其中没改动的条目按原始字节整份带过。
 */
internal data class DocumentEditOutcome(
    val format: DocumentFormat,
    val hits: List<Int>,
    val partsScanned: Int,
    val partsChanged: List<String>,
    val entriesRewritten: Int,
    val outputBytes: Long,
    val spaceAttributesAdded: Int,
)

/**
 * 改文档的规则层：校验替换、数命中、把包重写成一份新字节。
 *
 * 两遍工序是这条路的形状：第一遍只数命中，因此"整份文档只有一处"是在看过所有正文条目之后判的，
 * 不是按条目次序改到第一处就算完；第二遍才改，并按原条目次序整份重写——没改动的条目按原始字节带过，
 * 图片、图表、母版这些不在替换范围内的内容不会因为这次修改而换掉字节。
 *
 * 任何一条计数判不过都在这里抛出，此时还没有把任何字节交给落盘工序，所以"没改成"与"改坏一半"
 * 在回执里分得开。这一层不碰 Android 类型，整条工序能离机逐条测。
 */
internal object DocumentEditPlan {
    const val MAX_EDITS = 50

    /** 单条替换的匹配文本与新文本各自的字符上限。 */
    const val MAX_MATCH_CHARS = 4_000

    /** 本次所有替换的匹配文本与新文本合计字符上限。 */
    const val MAX_TOTAL_CHARS = 20_000

    /** 就地修改要整份读进内存、再整份写回，因此比读取侧的 64 MiB 低一档。 */
    const val MAX_INPUT_BYTES = 32L * 1024 * 1024

    /** 单个条目的展开上限。 */
    const val MAX_ENTRY_BYTES = 64L * 1024 * 1024

    /** 整份包的展开上限：包大小与展开大小差到这一档以上就不再当成正文包重写。 */
    const val MAX_EXPANDED_BYTES = 128L * 1024 * 1024

    /** 成品字节上限与生成侧同档。 */
    const val MAX_OUTPUT_BYTES = DocumentWritePlan.MAX_OUTPUT_BYTES

    fun parse(args: JSONObject): DocumentEditSpec {
        val path = args.optString("path").trim().removePrefix("file://")
        if (path.isBlank()) throw DocumentSpecException("EDIT_PATH_EMPTY", "path 不能为空")
        if ("://" in path) {
            throw DocumentSpecException(
                "EDIT_PATH_DENIED",
                "就地修改只接受文件系统绝对路径（或相对 cwd 的路径），不接受 content 与 doc URI。",
            )
        }
        val array = args.optJSONArray("edits")
        if (array == null || array.length() == 0) {
            throw DocumentSpecException(
                "EDIT_NO_EDITS",
                "edits 至少要有一条替换，每条给 old_text、new_text，可选 all。",
            )
        }
        if (array.length() > MAX_EDITS) {
            throw DocumentSpecException("EDIT_TOO_MANY_EDITS", "edits 最多 $MAX_EDITS 条，这次给了 ${array.length()} 条")
        }
        val edits = (0 until array.length()).map { index ->
            val item = array.optJSONObject(index)
                ?: throw DocumentSpecException("EDIT_ITEM_INVALID", "edits[$index] 不是对象")
            val oldText = item.optString("old_text")
            if (oldText.isEmpty()) {
                throw DocumentSpecException("EDIT_OLD_TEXT_EMPTY", "edits[$index].old_text 不能是空字符串")
            }
            if (!item.has("new_text")) {
                // 键没给与给空串是两件事：漏写这个键不能变成"把这段文字删掉"。
                throw DocumentSpecException(
                    "EDIT_NEW_TEXT_MISSING",
                    "edits[$index].new_text 必须给出；要删掉这段文字就显式给空字符串。",
                )
            }
            val newText = item.optString("new_text")
            if (oldText.length > MAX_MATCH_CHARS || newText.length > MAX_MATCH_CHARS) {
                throw DocumentSpecException(
                    "EDIT_TEXT_TOO_LONG",
                    "edits[$index] 的 old_text 长 ${oldText.length} 字符、new_text 长 ${newText.length} 字符，" +
                        "单条上限 $MAX_MATCH_CHARS 字符。",
                )
            }
            OoxmlTextPatch.Edit(oldText, newText, item.optBoolean("all", false))
        }
        val total = edits.sumOf { it.oldText.length + it.newText.length }
        if (total > MAX_TOTAL_CHARS) {
            throw DocumentSpecException(
                "EDIT_TOTAL_CHAR_LIMIT",
                "这次交进来的替换合计 $total 字符，超过单次上限 $MAX_TOTAL_CHARS 字符；请分成多次调用。",
            )
        }
        if (edits.all { it.oldText == it.newText }) {
            throw DocumentSpecException("EDIT_NO_CHANGE", "每条替换的 old_text 与 new_text 都相同，这份文档不会有任何变化。")
        }
        checkNotOverlapping(edits)
        return DocumentEditSpec(path = path, edits = edits, dryRun = args.optBoolean("dry_run", false))
    }

    /**
     * 把 [source] 改写进 [target]，并给出每条替换的命中数。
     *
     * [format] 由调用方按文件头与条目名判定后传入；PDF、旧版二进制与未知容器没有可替换的正文条目，
     * 在这里拒绝，不去猜包结构。
     */
    fun edit(source: File, format: DocumentFormat, spec: DocumentEditSpec, target: File): DocumentEditOutcome {
        if (!isEditable(format)) {
            throw DocumentSpecException(
                "EDIT_FORMAT_NOT_EDITABLE",
                "${format.name} 这类容器没有可就地替换的正文条目：能改的是 docx、pptx、xlsx。文件未改动。",
            )
        }
        try {
            ZipFile(source).use { zip ->
                val reader = EntryReader(zip)
                val counted = countHits(reader, format, spec.edits)
                val totals = IntArray(spec.edits.size)
                counted.forEach { (_, hits) -> hits.forEachIndexed { index, hit -> totals[index] += hit } }
                rejectUnusable(spec.edits, totals, counted.map { (name, _) -> name })
                return rewrite(reader, format, spec, target, counted.size, totals)
            }
        } catch (failure: DocumentSpecException) {
            throw failure
        } catch (failure: Exception) {
            throw DocumentSpecException(
                "EDIT_ARCHIVE_UNREADABLE",
                "这份文档的包结构读不出来，无法改写：${failure.message ?: failure.javaClass.simpleName}。文件未改动。",
            )
        }
    }

    fun isEditable(format: DocumentFormat): Boolean =
        format == DocumentFormat.Word || format == DocumentFormat.Presentation || format == DocumentFormat.Spreadsheet

    /** 第一遍：只数命中，按条目名列出每个正文条目的命中数，一个字节都不改。 */
    private fun countHits(
        reader: EntryReader,
        format: DocumentFormat,
        edits: List<OoxmlTextPatch.Edit>,
    ): List<Pair<String, IntArray>> {
        val perPart = mutableListOf<Pair<String, IntArray>>()
        val skipPhonetic = OoxmlTextPatch.skipPhoneticRuns(format)
        reader.entries().forEach { entry ->
            if (entry.isDirectory || !OoxmlTextPatch.isTextPart(entry.name, format)) return@forEach
            val xml = String(reader.read(entry), Charsets.UTF_8)
            val counts = IntArray(edits.size)
            OoxmlTextPatch.count(xml, edits, skipPhonetic).forEachIndexed { index, hit -> counts[index] = hit }
            perPart += entry.name to counts
        }
        return perPart
    }

    /**
     * 命中数判不过的两种情形都在这里拒绝，此时还没有交出去任何要落盘的字节。
     *
     * 报错要把数到的实际命中念出来：模型只有拿到"这一条命中 3 处"才知道该补上下文还是该改 all。
     */
    private fun rejectUnusable(edits: List<OoxmlTextPatch.Edit>, totals: IntArray, scanned: List<String>) {
        val scannedNote = "查过的正文条目：" + scanned.joinToString("、").ifBlank { "这份包里没有正文条目" } + "。文件未改动。"
        val misses = edits.indices.filter { totals[it] == 0 }
        if (misses.isNotEmpty()) {
            throw DocumentSpecException(
                "EDIT_MATCH_NOT_FOUND",
                misses.joinToString("；") { index ->
                    "edits[$index] 的 old_text「${edits[index].oldText.take(80)}」没有命中"
                } + "。$scannedNote",
            )
        }
        val ambiguous = edits.indices.filter { index -> totals[index] > 1 && !edits[index].all }
        if (ambiguous.isNotEmpty()) {
            throw DocumentSpecException(
                "EDIT_AMBIGUOUS_MATCH",
                ambiguous.joinToString("；") { index ->
                    "edits[$index] 的 old_text「${edits[index].oldText.take(80)}」命中 ${totals[index]} 处"
                } + "。请给 old_text 补更多上下文，或明确 all=true 以改掉全部命中。$scannedNote",
            )
        }
    }

    /** 第二遍：改正文条目，其余条目按原始字节带过，按原条目次序整份重写到 [target]。 */
    private fun rewrite(
        reader: EntryReader,
        format: DocumentFormat,
        spec: DocumentEditSpec,
        target: File,
        partsScanned: Int,
        totals: IntArray,
    ): DocumentEditOutcome {
        val hits = IntArray(spec.edits.size)
        val partsChanged = mutableListOf<String>()
        var entries = 0
        var spaceAttributes = 0
        // 每条替换的额度在第一遍已经定死：不给 all 的那一条只有一处可改，all 的那一条按数到的命中给。
        val budget = spec.edits.mapIndexed { index, edit -> if (edit.all) maxOf(1, totals[index]) else 1 }
        val skipPhonetic = OoxmlTextPatch.skipPhoneticRuns(format)
        FileOutputStream(target).use { file ->
            ZipOutputStream(file).use { archive ->
                archive.setMethod(ZipOutputStream.DEFLATED)
                reader.entries().forEach { entry ->
                    val editable = !entry.isDirectory && OoxmlTextPatch.isTextPart(entry.name, format)
                    val raw = reader.read(entry)
                    val data = if (!editable) {
                        raw
                    } else {
                        val xml = String(raw, Charsets.UTF_8)
                        val patch = OoxmlTextPatch.apply(xml, spec.edits, budget, skipPhonetic)
                        patch.hits.forEachIndexed { index, hit -> hits[index] += hit }
                        spaceAttributes += patch.spaceAttributesAdded
                        // 内容没变的条目连字节都不动，避免让一次改写留下与本意无关的差异。
                        if (patch.xml == xml) raw else patch.xml.toByteArray(Charsets.UTF_8)
                    }
                    if (editable && data !== raw) partsChanged += entry.name
                    writeEntry(archive, entry, data)
                    entries++
                }
            }
        }
        val outputBytes = target.length()
        if (outputBytes > MAX_OUTPUT_BYTES) {
            throw DocumentSpecException(
                "EDIT_OUTPUT_TOO_LARGE",
                "改写后的包 ${outputBytes} 字节，超过单次上限 $MAX_OUTPUT_BYTES 字节。文件未改动。",
            )
        }
        return DocumentEditOutcome(
            format = format,
            hits = hits.toList(),
            partsScanned = partsScanned,
            partsChanged = partsChanged,
            entriesRewritten = entries,
            outputBytes = outputBytes,
            spaceAttributesAdded = spaceAttributes,
        )
    }

    /**
     * 条目按原名字与原压缩方式写出，时间戳一并带过。
     *
     * 条目的扩展字段不带：那里的字节长度字段与本次重新压缩后的尺寸不再相符，
     * 带着比丢掉更容易被办公套件判成损坏。
     */
    private fun writeEntry(archive: ZipOutputStream, source: ZipEntry, data: ByteArray) {
        val entry = ZipEntry(source.name)
        if (source.method == ZipEntry.STORED) {
            entry.method = ZipEntry.STORED
            entry.size = data.size.toLong()
            entry.compressedSize = data.size.toLong()
            entry.crc = CRC32().apply { update(data) }.value
        }
        source.comment?.let { entry.comment = it }
        if (source.time >= 0) entry.time = source.time
        archive.putNextEntry(entry)
        archive.write(data)
        archive.closeEntry()
    }

    /**
     * 逐条替换的文本必须互不重叠，否则第一遍数到的命中与第二遍改到的命中解释不了同一件事。
     *
     * 新文本为空串时不参加这条比较：删掉一段文字是合法的一条替换，而空串含在任何文本里，
     * 带着它比会把"一条删除加一条改写"判成重叠。
     */
    private fun checkNotOverlapping(edits: List<OoxmlTextPatch.Edit>) {
        for (first in edits.indices) {
            for (second in edits.indices) {
                if (first == second) continue
                val conflict = edits[second].oldText.contains(edits[first].oldText) ||
                    (edits[first].newText.isNotEmpty() && edits[second].oldText.contains(edits[first].newText))
                if (conflict) {
                    throw DocumentSpecException(
                        "EDIT_OVERLAPPING_MATCHES",
                        "edits[$first] 与 edits[$second] 重叠：前者要匹配的文本、或它写入的新文本里含 " +
                            "edits[$second].old_text 的那一段。请合并成一条，或分成两次调用。",
                    )
                }
            }
        }
    }

    /**
     * 两遍工序共用一个读数器，因此 [MAX_EXPANDED_BYTES] 量的是本次调用累计取进内存的字节数，
     * 而不是包本身展开后的体积。超过上限就拒绝改写，不把一份展开到几百兆的包交出去。
     */
    private class EntryReader(private val zip: ZipFile) {
        private var expanded = 0L

        fun entries(): List<ZipEntry> = zip.entries().toList()

        fun read(entry: ZipEntry): ByteArray {
            if (entry.isDirectory) return ByteArray(0)
            val collected = ByteArrayOutputStream(64 * 1024)
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            zip.getInputStream(entry).use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read.toLong()
                    if (total > MAX_ENTRY_BYTES) {
                        throw DocumentSpecException(
                            "EDIT_ENTRY_TOO_LARGE",
                            "条目 ${entry.name} 展开到 $total 字节，超过单条目上限 $MAX_ENTRY_BYTES 字节。文件未改动。",
                        )
                    }
                    expanded += read.toLong()
                    if (expanded > MAX_EXPANDED_BYTES) {
                        throw DocumentSpecException(
                            "EDIT_ARCHIVE_EXPANDED_TOO_LARGE",
                            "这份包累计展开超过 $MAX_EXPANDED_BYTES 字节，不当成可改写的文档包。文件未改动。",
                        )
                    }
                    collected.write(buffer, 0, read)
                }
            }
            return collected.toByteArray()
        }
    }
}
