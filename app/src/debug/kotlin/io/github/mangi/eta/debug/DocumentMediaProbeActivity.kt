package io.github.mangi.eta.debug

import android.app.Activity
import android.os.Bundle
import android.os.SystemClock
import io.github.mangi.eta.agent.model.format.AgentFileResultFormatter
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.tool.AgentLocalTools
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * 媒体台账探针：不经模型，直接在进程里用真工具分派跑 `read_document` / `write_document` / `edit_document`，
 * 把包内图片台账的结构字段落进一个文件。
 *
 * 为什么要有它：§一百八十五 那 9 格要的是**手机上真实存在的一份包**读出来长什么样——
 * 关系表落在 `_rels` 目录层、页眉也引图、一张图两页共用、xlsx 的表名与条目编号错开、
 * 61 张图截断、带 5 KB EXIF 的照片读不出尺寸。这些在单测里跑的是临时目录里的同一份夹具，
 * 而装机这一趟要证的是路径、字节通道与出厂的那份 dex。
 *
 * 夹具是**手工造的包**（手工脚本生成），不是我们写侧产出的形状——
 * 否则测的只是自己的写侧对读侧。写侧闭环那一格（写→读→改→读）另外用一次真 `write_document`。
 *
 * 只落结构与自造文本：探针正文是我自己写的「探针正文第 N 段」，没有一句来自他真说过的话，
 * 也不会去读他目录里已有的文档——只读 `PROBE_DIR` 这一个目录。
 *
 * am start -n io.github.mangi.eta.dev/io.github.mangi.eta.debug.DocumentMediaProbeActivity
 * 读数：run-as io.github.mangi.eta.dev cat files/document-media-probe.txt
 */
class DocumentMediaProbeActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Thread {
            val lines = runCatching { probe() }.getOrElse { listOf("probe_failed=${it.javaClass.simpleName}:${it.message}") }
            runCatching { File(filesDir, OUT_FILE).writeText(lines.joinToString("\n") + "\n") }
            runOnUiThread { finish() }
        }.start()
    }

    private fun probe(): List<String> {
        val out = mutableListOf("h dir=$PROBE_DIR")
        val tools = AgentLocalTools(
            context = this,
            logger = AndroidAgentLogger,
            terminalToolsEnabled = { true },
            memoryToolsEnabled = { false },
        )
        try {
            out += readFixtures(tools)
            IDENTITIES.forEach { identity -> out += roundTrip(tools, identity) }
            IDENTITIES.forEach { identity -> out += matrix(tools, identity) }
        } finally {
            runCatching { tools.close() }
            IDENTITIES.forEach { identity -> runCatching { File("$PROBE_DIR/out-$identity.docx").delete() } }
            IDENTITIES.forEach { identity -> CONTAINERS.forEach { suffix -> runCatching { File("$PROBE_DIR/m-$identity.$suffix").delete() } } }
        }
        return out
    }

    /** 五份手工包挨个读：台账的每一个字段都单独成行，判据不用事后从 JSON 里刨。 */
    private fun readFixtures(tools: AgentLocalTools): List<String> {
        val dir = File(PROBE_DIR)
        val present = FIXTURES.map { name -> name to File(dir, name) }.filter { it.second.exists() }
        val missing = if (present.size == FIXTURES.size) emptyList() else out_missing(dir)
        return missing + present.flatMap { (name, file) -> readOne(tools, name.substringBefore('.'), file.absolutePath) }
    }

    private fun out_missing(dir: File): List<String> =
        listOf("missing expected=${FIXTURES.size} present=${FIXTURES.count { name -> File(dir, name).exists() }}")

    /**
     * 台账的每一个字段单独成行，判据不用事后从 JSON 里刨；`chars` 是这一次交给模型的整份回执字节数，
     * 60 行台账到底吃多少 token 只有量过才知道——离机没量过，所以这里连着读一次一并记下。
     */
    private fun readOne(tools: AgentLocalTools, tag: String, path: String, identity: String? = null): List<String> {        val args = JSONObject().put("path", path)
        identity?.let { args.put("identity", it) }
        val start = SystemClock.elapsedRealtime()
        val content = callRaw(tools, "read_document", args)
        val ms = SystemClock.elapsedRealtime() - start
        val json = content?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?: return listOf("$tag read returned nothing ms=$ms")
        if (!json.optBoolean("ok")) return listOf("$tag code=${json.optString("code", "-")} ms=$ms")
        val rows = json.optJSONArray("media") ?: JSONArray()
        val sections = json.optJSONArray("blocks")?.let { blocks ->
            (0 until blocks.length()).map { blocks.getJSONObject(it).optString("section", "-") }.distinct()
        }.orEmpty()
        return mutableListOf(
            "$tag ok shape=${json.optString("result_shape")} format=${json.optString("format")}" +
                " blocks=${json.opt("block_count")} slides=${json.opt("slide_count")}" +
                " sheets=${json.optJSONArray("sheet_names")?.toStringList()} pages=${json.opt("page_count")}" +
                " sections=${sections.joinToString("+").ifEmpty { "-" }}" +
                " media_count=${json.opt("media_count")} total_bytes=${json.opt("media_total_bytes")}" +
                " rows=${rows.length()} unattributed=${json.opt("media_unattributed")}" +
                " capped=${json.opt("media_rows_capped")} dims_unreadable=${json.opt("media_dimensions_unreadable")}" +
                " chars=${content.length} ms=$ms summary=${AgentFileResultFormatter.summarize("read_document", json) ?: "-"}",
        ) + (0 until rows.length()).map { index ->
            val row = rows.getJSONObject(index)
            "$tag|row part=${row.optString("part")} fmt=${row.optString("format")} bytes=${row.opt("bytes")}" +
                " px=${row.opt("width_px")}x${row.opt("height_px")} used_by=${row.optJSONArray("used_by")?.toStringList().orEmpty()}"
        }
    }

    /**
     * 写→读→改→读，**两条身份各跑一遍**（adb 与 user）。
     *
     * 这一格同时是新能力⑨的正面验收（同一路径两个宽度 ⇒ 两行、包内只一份字节）和⑩的第 9 格
     * （改完一句文字，那一行图还在）。分成两条身份是因为读图字节走的是所选那条文件通道：
     * adb 身份的一次性的命令通道把 stdout 当 UTF-8 字符串收回再转回字节，非 ASCII 字节在这一趟里被换掉，
     * 于是"这张图的字节头不是允许的格式"这种话可能是在讲通道没读回来，而不是讲图。只有两条身份并排才分得开。
     */
    private fun roundTrip(tools: AgentLocalTools, identity: String): List<String> {
        val imagePath = "$PROBE_DIR/probe-img.png"
        val target = "$PROBE_DIR/out-$identity.docx"
        File(target).delete()
        val blocks = JSONArray()
            .put(JSONObject().put("type", "heading").put("level", 1).put("text", "台账闭环探针"))
            .put(JSONObject().put("type", "paragraph").put("text", "探针正文待替换"))
            .put(JSONObject().put("type", "image").put("path", imagePath).put("width_mm", 120))
            .put(JSONObject().put("type", "image").put("path", imagePath).put("width_mm", 60))
        val tag = "rt-$identity"
        val written = call(tools, "write_document", JSONObject().put("path", target).put("identity", identity).put("blocks", blocks))
        if (written == null || !written.optBoolean("ok")) {
            return listOf(
                "$tag write code=${written?.optString("code", "-")}" +
                    " msg=${written?.optString("message")?.take(160)} channel_bytes_head=${hexHeadOf(imagePath)}",
            )
        }
        val placed = written.optJSONArray("images_placed")
        val out = mutableListOf(
            "$tag write format=${written.opt("format")} identity=${written.opt("identity")} bytes=${written.opt("bytes_on_disk")}" +
                " images_written=${written.opt("images_written")}" +
                " placed_rows=${placed?.length()} widths=${placed?.let { rows -> (0 until rows.length()).joinToString("+") { i -> rows.getJSONObject(i).opt("width_mm").toString() } }}" +
                " readback=${written.optJSONObject("verification")?.opt("readback")} parsed=${written.optJSONObject("verification")?.opt("parsed")}" +
                " summary=${AgentFileResultFormatter.summarize("write_document", written) ?: "-"}",
        )
        out += readOne(tools, "${tag}_after_write", target, identity)
        val edited = call(
            tools,
            "edit_document",
            JSONObject().put("path", target).put("identity", identity).put(
                "edits",
                JSONArray().put(JSONObject().put("old_text", "探针正文待替换").put("new_text", "探针正文已替换")),
            ),
        )
        val hits = edited?.optJSONArray("hits")
        out += "$tag edit ok=${edited?.optBoolean("ok")} code=${edited?.optString("code", "-")}" +
            " hits=${(0 until (hits?.length() ?: 0)).sumOf { hits?.optInt(it) ?: 0 }}" +
            " parts_changed=${edited?.optJSONArray("parts_changed")?.toStringList()}" +
            " bytes_after=${edited?.opt("bytes_after")}" +
            " readback=${edited?.optJSONObject("verification")?.opt("readback")}" +
            " summary=${edited?.let { AgentFileResultFormatter.summarize("edit_document", it) } ?: "-"}"
        val reread = call(tools, "read_document", JSONObject().put("path", target).put("identity", identity))
        val rows = reread?.optJSONArray("media") ?: JSONArray()
        val parts = (0 until rows.length()).map { rows.getJSONObject(it).optString("part") }
        val texts = reread?.optJSONArray("blocks")?.let { found -> (0 until found.length()).joinToString("+") { i -> found.getJSONObject(i).optString("text") } }
        out += "${tag}_after_edit media_count=${reread?.opt("media_count")} parts=$parts" +
            " image_row_kept=${parts.any { it.startsWith("word/media/") }} text_replaced=${texts?.contains("已替换")}"
        val gone = File(target).delete()
        out += "$tag cleanup deleted=$gone still_there=${File(target).exists()}"
        return out
    }

    /**
     * 四容器的「写（含图）→读→改→读」矩阵，两条身份各跑一遍。
     *
     * 装机关联的三张清单在这里合流：#225 要四容器都能落盘并回读、#234 要同一张图在包内只存一份字节而
     * 两处排版各出一行回执、#232 要改一句文字不重生成且图还在。这三条全靠真机才能证的那一半是通道：
     * 图片字节走的是 #237 修好的那条读路，四种容器的落点写法又各不同。
     *
     * pdf 停在「改应当被拒」这一格：它没有可替换的正文条目，要证的是没做到时回执怎么说，不是默默做成。
     * pdf 那一格的图用两种各一张：带真像素的那份要画进页面（`images_written` 只数真画出去的），
     * 41 字节的合成 PNG 字节头认得出、系统解不出像素，要它落在 `content_notes` 里被点名而不是静默少一张。
     * xlsx 不嵌图，因此故意给一处 image 条目（放在它不取用的 blocks 里）：这一档是整次拒绝并交出路径，
     * 比 [DocumentWritePlan.shapeNotes] 那种"其余部分点名后照常写"更硬，回执要说清"一个字节都没写"。
     */
    private fun matrix(tools: AgentLocalTools, identity: String): List<String> {
        val image = "$PROBE_DIR/probe-img.png"
        val out = mutableListOf<String>()
        CONTAINERS.forEach { format ->
            val path = "$PROBE_DIR/m-$identity.$format"
            val tag = "mx-$format-$identity"
            File(path).delete()
            val args = JSONObject()
                .put("path", path)
                .put("identity", identity)
                .put("format", format)
                .put("title", "容器矩阵探针")
            when (format) {
                "pptx" -> args.put(
                    "slides",
                    JSONArray()
                        .put(
                            JSONObject()
                                .put("title", "第一页")
                                .put("bullets", JSONArray(listOf(PENDING)))
                                .put("image", JSONObject().put("path", image).put("width_mm", 120)),
                        )
                        .put(
                            JSONObject()
                                .put("title", "第二页")
                                .put("image", JSONObject().put("path", image).put("width_mm", 60)),
                        ),
                )

                "xlsx" -> args.put(
                    "sheets",
                    JSONArray().put(
                        JSONObject()
                            .put("name", "矩阵")
                            .put("columns", JSONArray(listOf("列A", "列B")))
                            .put("rows", JSONArray(listOf(listOf(PENDING, "1"), listOf("第二行", "2"))),
                        ),
                    ),
                )

                "pdf" -> args.put(
                    "blocks",
                    JSONArray()
                        .put(JSONObject().put("type", "paragraph").put("text", PENDING))
                        // PDF 画进页面要的是系统解得出像素的图，因此这里用带真像素的那份；
                        // 41 字节的合成 PNG 字节头认得出、像素解不出，故意并排一张，看回执怎么说这种图。
                        .put(JSONObject().put("type", "image").put("path", "$PROBE_DIR/probe-real.png").put("width_mm", 120))
                        .put(JSONObject().put("type", "image").put("path", image).put("width_mm", 60)),
                )

                else -> args.put(
                    "blocks",
                    JSONArray()
                        .put(JSONObject().put("type", "paragraph").put("text", PENDING))
                        .put(JSONObject().put("type", "image").put("path", image).put("width_mm", 120))
                        .put(JSONObject().put("type", "image").put("path", image).put("width_mm", 60)),
                )
            }
            val written = call(tools, "write_document", args)
            if (written == null || !written.optBoolean("ok")) {
                out += "$tag write ok=false code=${written?.optString("code", "-")}" +
                    " msg=${written?.optString("message")?.take(160)} channel_bytes_head=${hexHeadOf(image)}"
                return@forEach
            }
            val placed = written.optJSONArray("images_placed")
            out += "$tag write bytes=${written.opt("bytes_on_disk")} pages_written=${written.opt("pages_written")}" +
                " images_written=${written.opt("images_written")} placed_rows=${placed?.length()}" +
                " widths=${placed?.let { rows -> (0 until rows.length()).joinToString("+") { i -> rows.getJSONObject(i).opt("width_mm").toString() } }}" +
                " readback=${written.optJSONObject("verification")?.opt("readback")}" +
                " parsed=${written.optJSONObject("verification")?.opt("parsed")}" +
                " content_notes=${written.optJSONArray("content_notes")?.toStringList()}" +
                " summary=${AgentFileResultFormatter.summarize("write_document", written) ?: "-"}"
            out += readOne(tools, "$tag read", path, identity)
            val edited = call(
                tools,
                "edit_document",
                JSONObject().put("path", path).put("identity", identity).put(
                    "edits",
                    JSONArray().put(JSONObject().put("old_text", PENDING).put("new_text", DONE)),
                ),
            )
            val hits = edited?.optJSONArray("hits")
            out += "$tag edit ok=${edited?.optBoolean("ok")} code=${edited?.optString("code", "-")}" +
                " hits=${(0 until (hits?.length() ?: 0)).sumOf { hits?.optInt(it) ?: 0 }}" +
                " parts_changed=${edited?.optJSONArray("parts_changed")?.toStringList()}" +
                " bytes_after=${edited?.opt("bytes_after")}" +
                " readback=${edited?.optJSONObject("verification")?.opt("readback")}" +
                " msg=${edited?.optString("message")?.take(120)}"
            val reread = callRaw(tools, "read_document", JSONObject().put("path", path).put("identity", identity))
            val rows = reread?.let { runCatching { JSONObject(it) }.getOrNull() }?.optJSONArray("media") ?: JSONArray()
            out += "$tag after_edit media_parts=${(0 until rows.length()).map { rows.getJSONObject(it).optString("part") }}" +
                " text_done=${reread?.contains(DONE)} text_pending_left=${reread?.contains(PENDING)}" +
                " bytes_now=${File(path).length()}"
            out += "$tag cleanup deleted=${File(path).delete()} still_there=${File(path).exists()}"
        }
        // xlsx 给图是整次拒绝。这一格要证的是"拒了以后盘上没有这份文件"：调用前先把落点清成不存在，
        // 调用后在同一个路径上读一次存在性，前后两次都由探针自己量，不采信回执里的那句话。
        val refused = "$PROBE_DIR/m-$identity.xlsx"
        File(refused).delete()
        val rejected = call(
            tools,
            "write_document",
            JSONObject()
                .put("path", refused)
                .put("identity", identity)
                .put("format", "xlsx")
                .put(
                    "sheets",
                    JSONArray().put(
                        JSONObject().put("name", "带图").put("rows", JSONArray(listOf(listOf("1"), listOf("2")))),
                    ),
                )
                .put("blocks", JSONArray().put(JSONObject().put("type", "image").put("path", image))),
        )
        out += "mx-xlsx-img-$identity refuse ok=${rejected?.optBoolean("ok")} code=${rejected?.optString("code", "-")}" +
            " absent_before=${!File(refused).exists()} file_on_disk=${File(refused).exists()}" +
            " msg=${rejected?.optString("message")?.take(140)}"
        return out
    }

    /**
     * 探针自己按 uid 2000 之外的那只眼睛（App 进程直读文件）看一次这张图的头几个字节，
     * 好在"通道说它不是 PNG"和"这张图真不是 PNG"之间做区分——只落十六进制，不落正文。
     */
    private fun hexHeadOf(path: String): String =
        runCatching {
            File(path).inputStream().use { input ->
                val buffer = ByteArray(8)
                val read = input.read(buffer)
                if (read <= 0) "empty" else buffer.take(read).joinToString("") { "%02x".format(it) }
            }
        }.getOrElse { "unreadable(${it.javaClass.simpleName})" }

    private fun call(tools: AgentLocalTools, name: String, args: JSONObject): JSONObject? =
        callRaw(tools, name, args)?.let { runCatching { JSONObject(it) }.getOrNull() }

    private fun callRaw(tools: AgentLocalTools, name: String, args: JSONObject): String? =
        runCatching {
            tools.execute(AgentModelClient.ToolCall(id = "probe-$name", name = name, argumentsJson = args.toString())).content
        }.getOrNull()

    private fun JSONArray.toStringList(): List<String> = (0 until length()).map { optString(it) }

    private companion object {
        const val OUT_FILE = "document-media-probe.txt"
        const val PROBE_DIR = "/sdcard/Download/eta-media-probe"
        val FIXTURES = listOf("f-docx.docx", "f-pptx.pptx", "f-xlsx.xlsx", "f-many.docx", "f-big.docx")

        /** 文件通道的两种身份：adb 走一次性 shell 命令，user 是 App 进程自己读盘。 */
        val IDENTITIES = listOf("adb", "user")

        /** 写侧支持的四只容器；矩阵按这个顺序跑，扩展名与 format 用同一个值。 */
        val CONTAINERS = listOf("docx", "pptx", "xlsx", "pdf")

        /** 改前与改后的那句话：改完再读时要看到后者、不再看到前者。 */
        const val PENDING = "矩阵正文待替换"
        const val DONE = "矩阵正文已替换"
    }
}