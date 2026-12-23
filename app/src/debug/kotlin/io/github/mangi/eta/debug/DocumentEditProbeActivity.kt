package io.github.mangi.eta.debug

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.Bundle
import android.os.SystemClock
import io.github.mangi.eta.agent.model.format.AgentFileResultFormatter
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.tool.AgentLocalTools
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.File
import java.util.zip.ZipFile
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/**
 * 文档写改侧的边界格探针：把 §一百八十四（新能力⑨ 放图）与 §一百八十三（新能力⑧ 就地改）两份真机清单里
 * **不需要他眼睛、也不需要他 PC 上 Office** 的那几格跑掉；产物留在自己的目录里，由 PC 侧脚本做结构校验。
 *
 * 与 §一百八十六 那份矩阵探针的分工：那份证的是「四容器各走通一遍」，这一份证的是**边界与拒绝**——
 * 单张超 8 MiB、宽度写超、整段匹配不到、跨条目命中、共享字符串、预演不落盘、第三方抢先写、几 MB 文件的成本。
 * 拒绝类每一格都按老规矩**同源量两次**（改盘前后各读一次 sha256），不接受回执里那句「文件未改动」当证据。
 *
 * 三张夹具是手工造的包（手工脚本生成），不是我们写侧的形状：
 * 「一段话跨多个 run」「同句在正文页与备注页各一处」「多个格引用同一条共享字符串」这三种，
 * 我们自己的写侧产不出来——用写侧的产物去验收侧，测到的只是写侧。
 *
 * 只落结构与自造文本，不读他目录里已有的文档；`am start -n` 触发，读数落 `files/document-edit-probe.txt`。
 */
class DocumentEditProbeActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Thread {
            val lines = runCatching { probe() }.getOrElse { listOf("probe_failed=${it.javaClass.simpleName}:${it.message}") }
            runCatching { File(filesDir, OUT_FILE).writeText(lines.joinToString("\n") + "\n") }
            runOnUiThread { finish() }
        }.start()
    }

    private fun probe(): List<String> {
        File(PROBE_DIR).mkdirs()
        val out = mutableListOf("dir=$PROBE_DIR present=${File(PROBE_DIR).exists()}")
        val tools = AgentLocalTools(
            context = this,
            logger = AndroidAgentLogger,
            terminalToolsEnabled = { true },
            memoryToolsEnabled = { false },
        )
        try {
            out += makeEncoderOutputs()
            out += cellsImages(tools)
            out += cellsEdit(tools)
        } finally {
            runCatching { tools.close() }
        }
        return out
    }

    /**
     * 两张**不是手写字节**的输入：一张系统 JPEG 编码器真产出的照片、一张 9 MiB 的超限文件。
     * 前者用来替「手机拍的照片」那一格里能自动判的部分（编码器产物的字节头与尺寸），
     * 后者用来撞单张上限——文件由探针自己造，不占 adb 传输，也不碰他的相册。
     */
    private fun makeEncoderOutputs(): List<String> {
        val jpg = File(PROBE_DIR, "enc-photo.jpg")
        val bitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply {
            drawColor(Color.WHITE)
            drawRect(
                0f,
                0f,
                bitmap.width.toFloat(),
                bitmap.height.toFloat(),
                Paint().apply {
                    shader = LinearGradient(
                        0f,
                        0f,
                        bitmap.width.toFloat(),
                        bitmap.height.toFloat(),
                        Color.rgb(20, 60, 160),
                        Color.rgb(220, 180, 40),
                        Shader.TileMode.CLAMP,
                    )
                },
            )
        }
        val compressed = runCatching {
            jpg.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 88, it) }
            jpg.length()
        }.getOrDefault(-1L)
        bitmap.recycle()

        val huge = File(PROBE_DIR, "huge.png")
        runCatching {
            huge.outputStream().use { sink ->
                sink.write(PNG_MAGIC)
                val block = ByteArray(64 * 1024)
                repeat((BIG_TARGET / block.size).toInt()) { sink.write(block) }
            }
        }
        val head = runCatching {
            jpg.inputStream().use { input ->
                val buffer = ByteArray(4)
                val read = input.read(buffer)
                if (read < 2) "short" else "%02x%02x".format(buffer[0], buffer[1])
            }
        }.getOrDefault("unreadable")

        // 两条「看着像图但不是」的字节：一条谁都不是（该报别家格式/不像图片），一条前缀是 PNG 但头读不出宽高。
        val foreign = File(PROBE_DIR, "bad-header.bin")
        runCatching { foreign.writeText("这不是图片的字节头，只是一段普通文本，用来撞 FORMAT_UNSUPPORTED。") }
        val stubPng = File(PROBE_DIR, "png-no-ihdr.png")
        runCatching {
            stubPng.outputStream().use { sink ->
                sink.write(PNG_MAGIC)
                sink.write(ByteArray(64))
            }
        }
        return listOf(
            "input encoder_jpg bytes=$compressed magic=$head target=${BIG_TARGET} huge_bytes=${huge.length()}" +
                " huge_over_limit=${huge.length() > 8L * 1024 * 1024}" +
                " bad_header_bytes=${foreign.length()} stub_png_bytes=${stubPng.length()}",
        )
    }

    // ---- §一百八十四 真机清单：放图这一族的边界 ----

    private fun cellsImages(tools: AgentLocalTools): List<String> {
        val jpg = "$PROBE_DIR/enc-photo.jpg"
        val out = mutableListOf<String>()

        // 第 1 格：真编码器产出的 JPEG 进 docx 与 pdf，读侧台账与回执要对得上；产物留给 PC 侧结构校验。
        out += placeInto(tools, tag = "img-jpg-docx", path = "$PROBE_DIR/c234-jpg.docx", format = "docx", image = jpg)
        out += placeInto(tools, tag = "img-jpg-pdf", path = "$PROBE_DIR/c234-jpg.pdf", format = "pdf", image = jpg)

        // 第 3 格：两种区域——整页图 vs 图文同页——同一个 200 mm 请求应当收到两个不同的实际宽度。
        out += pptxTwoRegions(tools)

        // 第 4 格：单张超 8 MiB ⇒ 整次拒绝，且盘上没有半成品（前后各量一次）。
        out += tooLargeRefused(tools)

        // 第 6 格：其余七条拒绝各走一遍真实文件通道——每条只看两件事，码对不对、盘上是不是真没多出一份。
        out += refusalFamily(tools)

        // 第 5 格：宽度写超 400 mm ⇒ 请求值原样交出、实际值收到容器可用宽，且比例不变。
        out += widthOverRequested(tools)

        // 第 8 格：折叠行里不许出现路径，也不许出现正文。
        out += summaryPrivacy(tools)
        return out
    }

    private fun placeInto(tools: AgentLocalTools, tag: String, path: String, format: String, image: String): List<String> {
        File(path).delete()
        val blocks = JSONArray()
            .put(JSONObject().put("type", "heading").put("level", 1).put("text", "$tag 标题"))
            .put(JSONObject().put("type", "paragraph").put("text", "$tag 正文一句"))
            .put(JSONObject().put("type", "image").put("path", image).put("width_mm", 120))
        val written = call(tools, "write_document", JSONObject().put("path", path).put("identity", "user").put("blocks", blocks))
        if (written == null || !written.optBoolean("ok")) {
            return listOf("$tag write code=${written?.optString("code", "-")} msg=${written?.optString("message")?.take(160)}")
        }
        val placed = written.optJSONArray("images_placed")?.optJSONObject(0)
        val read = call(tools, "read_document", JSONObject().put("path", path).put("identity", "user"))
        val row = read?.optJSONArray("media")?.optJSONObject(0)
        val onDisk = File(path).length()
        return listOf(
            "$tag write format=${written.opt("format")} bytes=${written.opt("bytes_on_disk")} disk=$onDisk" +
                " pages_written=${written.opt("pages_written")} images_written=${written.opt("images_written")}" +
                " readback=${written.optJSONObject("verification")?.opt("readback")}" +
                " notes=${written.optJSONArray("content_notes")?.toStringList()}" +
                " summary=${AgentFileResultFormatter.summarize("write_document", written) ?: "-"}",
            "$tag placed part=${placed?.opt("part")} fmt=${placed?.opt("format")} bytes=${placed?.opt("bytes")}" +
                " px=${placed?.opt("width_px")}x${placed?.opt("height_px")} mm=${placed?.opt("width_mm")}x${placed?.opt("height_mm")}" +
                " requested=${placed?.opt("requested_width_mm")}",
            "$tag read shape=${read?.opt("result_shape")} format=${read?.opt("format")} blocks=${read?.opt("block_count")}" +
                " media_count=${read?.opt("media_count")}" +
                " row_fmt=${row?.opt("format")} row_px=${row?.opt("width_px")}x${row?.opt("height_px")}" +
                " row_used_by=${row?.optJSONArray("used_by")?.toStringList()} dims_unreadable=${read?.opt("media_dimensions_unreadable")}" +
                " sha=${shaOf(path)}",
        )
    }

    private fun pptxTwoRegions(tools: AgentLocalTools): List<String> {
        val path = "$PROBE_DIR/c234-ppt-regions.pptx"
        File(path).delete()
        val slides = JSONArray()
            .put(
                JSONObject().put("title", "整页图").put(
                    "image",
                    JSONObject().put("path", "$PROBE_DIR/enc-photo.jpg").put("width_mm", 200),
                ),
            )
            .put(
                JSONObject()
                    .put("title", "图文同页")
                    .put("bullets", JSONArray().put("要点甲").put("要点乙").put("要点丙"))
                    .put("image", JSONObject().put("path", "$PROBE_DIR/enc-photo.jpg").put("width_mm", 200)),
            )
        val written = call(tools, "write_document", JSONObject().put("path", path).put("identity", "user").put("slides", slides))
        if (written == null || !written.optBoolean("ok")) {
            return listOf("ppt-regions write code=${written?.optString("code", "-")} msg=${written?.optString("message")?.take(160)}")
        }
        val rows = written.optJSONArray("images_placed") ?: JSONArray()
        val perRow = (0 until rows.length()).map { index ->
            val row = rows.getJSONObject(index)
            "${row.opt("part")}:${row.opt("width_mm")}mm/${row.opt("height_mm")}mm(req ${row.opt("requested_width_mm")})"
        }
        val read = call(tools, "read_document", JSONObject().put("path", path).put("identity", "user"))
        val mediaRows = read?.optJSONArray("media") ?: JSONArray()
        val usedBy = (0 until mediaRows.length()).map { index -> mediaRows.getJSONObject(index).optJSONArray("used_by")?.toStringList() }
        return listOf(
            "ppt-regions write bytes=${written.opt("bytes_on_disk")} images_written=${written.opt("images_written")}" +
                " placed=$perRow readback=${written.optJSONObject("verification")?.opt("readback")}" +
                " notes=${written.optJSONArray("content_notes")?.toStringList()}",
            "ppt-regions read media_count=${read?.opt("media_count")} used_by=$usedBy" +
                " slides=${read?.opt("slide_count")} sha=${shaOf(path)}",
        )
    }

    private fun tooLargeRefused(tools: AgentLocalTools): List<String> {
        val path = "$PROBE_DIR/c234-toolarge.docx"
        File(path).delete()
        val blocks = JSONArray()
            .put(JSONObject().put("type", "paragraph").put("text", "超限那一格的正文"))
            .put(JSONObject().put("type", "image").put("path", "$PROBE_DIR/huge.png").put("width_mm", 100))
        val written = call(tools, "write_document", JSONObject().put("path", path).put("identity", "user").put("blocks", blocks))
        val after = File(path).exists()
        return listOf(
            "too-large ok=${written?.optBoolean("ok")} code=${written?.optString("code", "-")}" +
                " absent_before=${!File(path).exists() && !after} file_on_disk=$after" +
                " msg=${written?.optString("message")?.take(160)}",
        )
    }

    /**
     * 第 6 格：图片这一族的七条拒绝各走一遍真实文件通道，每条只看两件事——码对不对，盘上是不是真没多出一份。
     *
     * 这七条的下一步动作各不相同（换容器 / 转码 / 换一张坏文件 / 改宽度 / 改写法 / 换路径 / 拆成多份），
     * 所以合成一条「图片没进去」不合格；纯层单测已经钉过每条语义，这里只补通道侧的
     * 「一个字节都没写」这句话在 user 这条后端上是不是真话——尤其是 `WRITE_IMAGE_LIMIT` 与
     * `WRITE_IMAGE_UNREADABLE` 这两条：一条要在**碰任何图片字节之前**红，一条靠的正是
     * 「整份读回拿不到字节」这个只有真通道才会给的答案。
     */
    private fun refusalFamily(tools: AgentLocalTools): List<String> {
        val jpg = "$PROBE_DIR/enc-photo.jpg"
        val cases = listOf(
            Triple("refuse-xlsx", "$PROBE_DIR/c234-refuse.xlsx", imageBlocks(jpg, 100)),
            Triple("refuse-foreign", "$PROBE_DIR/c234-refuse-bad.docx", imageBlocks("$PROBE_DIR/bad-header.bin", 100)),
            Triple("refuse-nosize", "$PROBE_DIR/c234-refuse-png.docx", imageBlocks("$PROBE_DIR/png-no-ihdr.png", 100)),
            Triple("refuse-width", "$PROBE_DIR/c234-refuse-width.docx", imageBlocks(jpg, 0)),
            Triple("refuse-relative", "$PROBE_DIR/c234-refuse-rel.docx", imageBlocks("enc-photo.jpg", 100)),
            Triple("refuse-unreadable", "$PROBE_DIR/c234-refuse-gone.docx", imageBlocks("$PROBE_DIR/not-there.jpg", 100)),
            Triple("refuse-count", "$PROBE_DIR/c234-refuse-count.docx", thirteenImageBlocks(jpg)),
        )
        return cases.map { (tag, path, blocks) ->
            File(path).delete()
            val written = call(
                tools,
                "write_document",
                JSONObject().put("path", path).put("identity", "user").put("title", "$tag 拒绝格").put("blocks", blocks),
            )
            "$tag ok=${written?.optBoolean("ok")} code=${written?.optString("code", "-")}" +
                " file_on_disk=${File(path).exists()} msg=${written?.optString("message")?.take(150)}"
        }
    }

    private fun imageBlocks(image: String, widthMm: Int): JSONArray = JSONArray()
        .put(JSONObject().put("type", "paragraph").put("text", "拒绝格的正文"))
        .put(JSONObject().put("type", "image").put("path", image).put("width_mm", widthMm))

    /** 十三处引用十三张**真实存在**的小图：张数上限要在读任何字节之前红，因此夹具得齐，只是不许落盘。 */
    private fun thirteenImageBlocks(jpg: String): JSONArray {
        val blocks = JSONArray().put(JSONObject().put("type", "paragraph").put("text", "张数上限那一格的正文"))
        (1..13).forEach { index ->
            val copy = File(PROBE_DIR, "many-$index.jpg")
            runCatching { File(jpg).copyTo(copy, overwrite = true) }
            blocks.put(JSONObject().put("type", "image").put("path", copy.absolutePath).put("width_mm", 40))
        }
        return blocks
    }

    private fun widthOverRequested(tools: AgentLocalTools): List<String> {
        val path = "$PROBE_DIR/c234-width400.docx"
        File(path).delete()
        val blocks = JSONArray()
            .put(JSONObject().put("type", "paragraph").put("text", "宽度写超那一格"))
            .put(JSONObject().put("type", "image").put("path", "$PROBE_DIR/enc-photo.jpg").put("width_mm", 400))
        val written = call(tools, "write_document", JSONObject().put("path", path).put("identity", "user").put("blocks", blocks))
        val row = written?.optJSONArray("images_placed")?.optJSONObject(0) ?: return listOf("width400 write failed code=${written?.opt("code")}")
        val requested = row.optDouble("requested_width_mm", 0.0)
        val actual = row.optDouble("width_mm", 0.0)
        val height = row.optDouble("height_mm", 0.0)
        val pxWide = row.optDouble("width_px", 0.0)
        val pxTall = row.optDouble("height_px", 0.0)
        // 比例不变 = 毫米的宽高比与像素的宽高比一致；收窄只许缩尺寸，不许拉变形。
        val ratioDelta = kotlin.math.abs(actual / height - pxWide / pxTall)
        return listOf(
            "width400 requested=$requested actual=$actual height=$height px=${pxWide.toInt()}x${pxTall.toInt()}" +
                " clamped=${actual < requested} ratio_delta=$ratioDelta" +
                " bytes=${written.opt("bytes_on_disk")} readback=${written.optJSONObject("verification")?.opt("readback")}",
        )
    }

    /** 折叠行是他每轮都看得见的那一行：路径与正文都不该出现在里面。 */
    private fun summaryPrivacy(tools: AgentLocalTools): List<String> {
        val path = "$PROBE_DIR/c234-summary.docx"
        File(path).delete()
        val secret = "折叠行不许出现的句子"
        val blocks = JSONArray()
            .put(JSONObject().put("type", "paragraph").put("text", secret))
            .put(JSONObject().put("type", "image").put("path", "$PROBE_DIR/enc-photo.jpg").put("width_mm", 60))
        val written = call(tools, "write_document", JSONObject().put("path", path).put("identity", "user").put("blocks", blocks))
        val writeSummary = written?.let { AgentFileResultFormatter.summarize("write_document", it) }
        val edited = call(
            tools,
            "edit_document",
            JSONObject().put("path", path).put("identity", "user").put(
                "edits",
                JSONArray().put(JSONObject().put("old_text", secret).put("new_text", "折叠行不许出现的句子改后")),
            ),
        )
        val editSummary = edited?.let { AgentFileResultFormatter.summarize("edit_document", it) }
        val leaked = listOfNotNull(writeSummary, editSummary).filter { line ->
            line.contains("eta-edit-probe") || line.contains("/") || line.contains("折叠行") || line.contains("enc-photo")
        }
        return listOf(
            "summary-privacy write=${writeSummary ?: "-"} edit=${editSummary ?: "-"} leaked_rows=${leaked.size}" +
                " ok=${written?.optBoolean("ok")} edit_ok=${edited?.optBoolean("ok")}",
        )
    }

    // ---- §一百八十三 真机清单：就地改这一族的边界 ----

    private fun cellsEdit(tools: AgentLocalTools): List<String> {
        val missing = listOf("f-runs.docx", "f-shared.xlsx").filter { name -> !File(PROBE_DIR, name).exists() }
        if (missing.isNotEmpty()) return listOf("fixtures missing=$missing expected=${PROBE_DIR} 先跑 edit-fixtures.py 并 adb push")
        val out = mutableListOf<String>()
        out += crossRunParagraph(tools)
        out += ambiguousAcrossParts(tools)
        out += sharedStringsCell(tools)
        out += dryRunNotWritten(tools)
        out += thirdPartyWins(tools)
        out += largeFileCost(tools)
        return out
    }

    /**
     * 第 3 格：真实文档里「一整段」常常跨多个 run，而这一版不做跨 run 合并——
     * 所以整段话应当**匹配不到并拒绝**，改用其中连续片段才改得动，且两次都同源量 sha。
     */
    private fun crossRunParagraph(tools: AgentLocalTools): List<String> {
        val path = "$PROBE_DIR/f-runs.docx"
        val whole = "这一段在包里被拆成了三个文本块，整段拿去找应当匹配不到"
        val shaBefore = shaOf(path)
        val missed = call(
            tools,
            "edit_document",
            JSONObject().put("path", path).put("identity", "user").put(
                "edits",
                JSONArray().put(JSONObject().put("old_text", whole).put("new_text", "不该出现的结果")),
            ),
        )
        val shaAfterMiss = shaOf(path)
        val fragment = call(
            tools,
            "edit_document",
            JSONObject().put("path", path).put("identity", "user").put(
                "edits",
                JSONArray().put(JSONObject().put("old_text", "三个文本块").put("new_text", "四个文本块")),
            ),
        )
        val shaAfterHit = shaOf(path)
        val read = call(tools, "read_document", JSONObject().put("path", path).put("identity", "user"))
        val texts = read?.optJSONArray("blocks")?.let { found ->
            (0 until found.length()).joinToString("|") { index -> found.getJSONObject(index).optString("text") }
        }
        return listOf(
            "runs-notfound ok=${missed?.optBoolean("ok")} code=${missed?.optString("code", "-")}" +
                " parts_scanned=${missed?.opt("parts_scanned")} sha_stable=${shaBefore == shaAfterMiss}" +
                " msg=${missed?.optString("message")?.take(200)}",
            "runs-fragment ok=${fragment?.optBoolean("ok")} code=${fragment?.optString("code", "-")}" +
                " hits=${fragment?.optJSONArray("hits")?.toStringList()} parts_changed=${fragment?.optJSONArray("parts_changed")?.toStringList()}" +
                " readback=${fragment?.optJSONObject("verification")?.opt("readback")} sha_changed=${shaAfterMiss != shaAfterHit}" +
                " texts=$texts",
        )
    }

    /** 第 4 格：同一句在正文页与备注页各一处——不给 `all` 应当报「命中 2 处」并拒改，给了才两处一起变。 */
    private fun ambiguousAcrossParts(tools: AgentLocalTools): List<String> {
        val path = "$PROBE_DIR/c32-notes.pptx"
        File(path).delete()
        val shared = "正文页与备注页共有的一句话"
        val slides = JSONArray().put(
            JSONObject()
                .put("title", "跨条目那一格")
                .put("bullets", JSONArray().put(shared))
                .put("notes", shared),
        )
        val written = call(tools, "write_document", JSONObject().put("path", path).put("identity", "user").put("slides", slides))
        val partsBefore = runCatching { zipNames(path) }.getOrElse { listOf("unreadable") }
        val shaBefore = shaOf(path)
        val editArg = JSONObject().put("old_text", shared).put("new_text", "共有句改后")
        val ambiguous = call(
            tools,
            "edit_document",
            JSONObject().put("path", path).put("identity", "user").put("edits", JSONArray().put(editArg)),
        )
        val shaAfterAmbiguous = shaOf(path)
        val all = call(
            tools,
            "edit_document",
            JSONObject().put("path", path).put("identity", "user").put(
                "edits",
                JSONArray().put(JSONObject().put("old_text", shared).put("new_text", "共有句改后").put("all", true)),
            ),
        )
        val read = call(tools, "read_document", JSONObject().put("path", path).put("identity", "user"))
        return listOf(
            "ambiguous write ok=${written?.optBoolean("ok")} entries=$partsBefore",
            "ambiguous no-all ok=${ambiguous?.optBoolean("ok")} code=${ambiguous?.optString("code", "-")}" +
                " hits=${ambiguous?.optJSONArray("hits")?.toStringList()} parts_scanned=${ambiguous?.opt("parts_scanned")}" +
                " sha_stable=${shaBefore == shaAfterAmbiguous} msg=${ambiguous?.optString("message")?.take(200)}",
            "ambiguous all=true ok=${all?.optBoolean("ok")} hits=${all?.optJSONArray("hits")?.toStringList()}" +
                " parts_changed=${all?.optJSONArray("parts_changed")?.toStringList()} entries_rewritten=${all?.opt("entries_rewritten")}" +
                " bytes_after=${all?.opt("bytes_after")} readback=${all?.optJSONObject("verification")?.opt("readback")}" +
                " slides=${read?.opt("slide_count")} sha=${shaOf(path)}",
        )
    }

    /** 第 5 格：多个格引用同一条共享字符串——改一处，条目只有 `xl/sharedStrings.xml` 这一条。 */
    private fun sharedStringsCell(tools: AgentLocalTools): List<String> {
        val path = "$PROBE_DIR/f-shared.xlsx"
        val shaBefore = shaOf(path)
        val edited = call(
            tools,
            "edit_document",
            JSONObject().put("path", path).put("identity", "user").put(
                "edits",
                JSONArray().put(JSONObject().put("old_text", "共享的表头文字").put("new_text", "共享的表头文字改后")),
            ),
        )
        val read = call(tools, "read_document", JSONObject().put("path", path).put("identity", "user"))
        val texts = read?.optJSONArray("blocks")?.let { found ->
            (0 until found.length()).joinToString("|") { index -> found.getJSONObject(index).optString("text") }
        }
        return listOf(
            "shared-strings ok=${edited?.optBoolean("ok")} code=${edited?.optString("code", "-")}" +
                " hits=${edited?.optJSONArray("hits")?.toStringList()} parts_changed=${edited?.optJSONArray("parts_changed")?.toStringList()}" +
                " parts_scanned=${edited?.opt("parts_scanned")} sha_before=$shaBefore sha_after=${shaOf(path)}" +
                " structure_note=${edited?.optString("structure_note")?.take(140)} texts=$texts",
        )
    }

    /** 第 7 格：预演把命中数与改写后的包都算出来，但一个字节都不交——盘上 sha 前后一致。 */
    private fun dryRunNotWritten(tools: AgentLocalTools): List<String> {
        val path = "$PROBE_DIR/c32-base.docx"
        File(path).delete()
        val blocks = JSONArray()
            .put(JSONObject().put("type", "paragraph").put("text", "预演格的第一段"))
            .put(JSONObject().put("type", "paragraph").put("text", "预演格的第二段不动"))
        call(tools, "write_document", JSONObject().put("path", path).put("identity", "user").put("blocks", blocks))
        val shaBefore = shaOf(path)
        val edits = JSONArray().put(JSONObject().put("old_text", "预演格的第一段").put("new_text", "预演格的第一段已改"))
        val dry = call(
            tools,
            "edit_document",
            JSONObject().put("path", path).put("identity", "user").put("dry_run", true).put("edits", edits),
        )
        val shaAfterDry = shaOf(path)
        val real = call(tools, "edit_document", JSONObject().put("path", path).put("identity", "user").put("edits", edits))
        return listOf(
            "dry-run ok=${dry?.optBoolean("ok")} hits=${dry?.optJSONArray("hits")?.toStringList()} dry_run=${dry?.opt("dry_run")}" +
                " parts_changed=${dry?.optJSONArray("parts_changed")?.toStringList()} note=${dry?.optString("dry_run_note")?.take(160)}" +
                " sha_stable=${shaBefore == shaAfterDry} summary=${dry?.let { AgentFileResultFormatter.summarize("edit_document", it) } ?: "-"}",
            "dry-run-real ok=${real?.optBoolean("ok")} sha_changed=${shaAfterDry != shaOf(path)}" +
                " readback=${real?.optJSONObject("verification")?.opt("readback")} bytes_after=${real?.opt("bytes_after")}",
        )
    }

    /**
     * 第 6 格的**仿真版**（说明写在这里，免得读数被当成真并发验收）：
     * 探针不调 `read_document` 之后干等，而是直接把另一份文档的字节盖到同一份文件上，模拟第三方抢先写完。
     * 这一格真正要判的是**我们有没有拿着一份旧字节改盘**：`edit_document` 在交出字节之前才读这份文件，
     * 所以第三方把那句话换掉之后，我们的整段匹配应当**落空并拒绝**，盘上留的应当是他们那份字节。
     * §一百八十三 当初把判据写成 `FILE_CHANGED`——那个码压根不存在，这一格顺手把它纠正成实际行为。
     */
    private fun thirdPartyWins(tools: AgentLocalTools): List<String> {
        val target = "$PROBE_DIR/c32-third.docx"
        val other = "$PROBE_DIR/c32-third-other.docx"
        listOf(target, other).forEach { File(it).delete() }
        val mine = JSONArray().put(JSONObject().put("type", "paragraph").put("text", "我这一份的原句在这里"))
        call(tools, "write_document", JSONObject().put("path", target).put("identity", "user").put("blocks", mine))
        val readBefore = call(tools, "read_document", JSONObject().put("path", target).put("identity", "user"))
        val theirs = JSONArray().put(JSONObject().put("type", "paragraph").put("text", "第三方把整份换掉了"))
        call(tools, "write_document", JSONObject().put("path", other).put("identity", "user").put("blocks", theirs))
        val theirsBytes = runCatching { File(other).readBytes() }.getOrElse { ByteArray(0) }
        val overwrite = runCatching { File(target).writeBytes(theirsBytes); "ok" }.getOrElse { "failed:${it.javaClass.simpleName}" }
        val shaTheirs = shaOf(target)
        val stale = call(
            tools,
            "edit_document",
            JSONObject().put("path", target).put("identity", "user").put(
                "edits",
                JSONArray().put(JSONObject().put("old_text", "我这一份的原句在这里").put("new_text", "拿着旧字节改的一行")),
            ),
        )
        val shaAfterStale = shaOf(target)
        val readAfter = call(tools, "read_document", JSONObject().put("path", target).put("identity", "user"))
        val texts = readAfter?.optJSONArray("blocks")?.let { found ->
            (0 until found.length()).joinToString("|") { index -> found.getJSONObject(index).optString("text") }
        }
        return listOf(
            "third-party overwrite=$overwrite their_sha=$shaTheirs" +
                " before_texts=${readBefore?.optJSONArray("blocks")?.length()} read_theirs=${texts?.contains("第三方")}" +
                " stale_ok=${stale?.optBoolean("ok")} stale_code=${stale?.optString("code", "-")}" +
                " sha_stays_theirs=${shaTheirs == shaAfterStale} texts=$texts" +
                " msg=${stale?.optString("message")?.take(160)}",
        )
    }

    /**
     * 第 8 格：几 MB 的一份文档走 adb 通道读一句、改一句，只收数字不设阈值；再加一份故意越过上限的。
     *
     * 这一格不能用 `write_document` 造：单次正文合计上限 200 000 字符，装机第二轮读数报的是
     * `WRITE_TOTAL_CHAR_LIMIT`「这次交进来的正文合计 1573594 字符，超过单次上限 200000 字符」——
     * 所以「几 MB 的一份文档」只能 PC 侧打包再 push（`edit-big-fixtures.py`）。
     * 标记段在两千多段的**最后**，因此这一格同时判就地修改扫的是整份包、不受读侧一次 200 段的预算限制。
     * `over-limit.docx` 撞的是 `DocumentEditPlan.MAX_INPUT_BYTES`：判据和其余拒绝格一样——
     * 拒绝发生在交出字节之前，所以盘上 sha 前后一致。
     */
    private fun largeFileCost(tools: AgentLocalTools): List<String> {
        val big = "$PROBE_DIR/big.docx"
        val over = "$PROBE_DIR/over-limit.docx"
        val missing = listOf(big, over).filter { name -> !File(name).exists() }
        if (missing.isNotEmpty()) return listOf("large fixtures missing=$missing 先跑 edit-big-fixtures.py 并 adb push")
        val marker = "大文件格里要被改的那一句"
        val out = mutableListOf<String>()

        val readStart = SystemClock.elapsedRealtime()
        val read = call(tools, "read_document", JSONObject().put("path", big).put("identity", "adb"))
        val readMs = SystemClock.elapsedRealtime() - readStart
        val totalBlocks = read?.optInt("block_count", 0) ?: 0
        // 标记句在两千多段的最后，因此第一页（默认 200 段）看不到它；再按 block_count 取尾页，
        // 于是「读侧要翻页才看得到」与「就地修改一次就扫到」这两件事在同一份字节上分开成立。
        val tailStart = (totalBlocks - 3).coerceAtLeast(0)
        val tailReadStart = SystemClock.elapsedRealtime()
        val tail = call(
            tools,
            "read_document",
            JSONObject().put("path", big).put("identity", "adb").put("start_block", tailStart).put("max_blocks", 5),
        )
        val tailReadMs = SystemClock.elapsedRealtime() - tailReadStart
        val firstPageHasMarker = containsMarker(read, marker)
        val tailPageHasMarker = containsMarker(tail, marker)
        out +=
            "large read ms=$readMs file_bytes=${File(big).length()} block_count=$totalBlocks" +
            " blocks_sent=${read?.opt("blocks_sent")} chars_sent=${read?.opt("chars_sent")}" +
            " has_more=${read?.opt("has_more")} next_start_block=${read?.opt("next_start_block")}" +
            " stop_note=${read?.optString("stop_note")?.take(60)}" +
            " lower_bound=${read?.opt("block_count_is_lower_bound")} marker_in_first_page=$firstPageHasMarker"
        out +=
            "large tail ms=$tailReadMs start_block=$tailStart blocks_sent=${tail?.opt("blocks_sent")}" +
            " marker_in_tail_page=$tailPageHasMarker ok=${tail?.optBoolean("ok")} code=${tail?.optString("code", "-")}"

        val shaBefore = shaOf(big)
        val editStart = SystemClock.elapsedRealtime()
        val edited = call(
            tools,
            "edit_document",
            JSONObject().put("path", big).put("identity", "adb").put(
                "edits",
                JSONArray().put(JSONObject().put("old_text", marker).put("new_text", "$marker（已改）")),
            ),
        )
        val editMs = SystemClock.elapsedRealtime() - editStart
        out +=
            "large edit ms=$editMs ok=${edited?.optBoolean("ok")} code=${edited?.optString("code", "-")}" +
            " hits=${edited?.optJSONArray("hits")?.toStringList()} parts_changed=${edited?.optJSONArray("parts_changed")?.toStringList()}" +
            " bytes_before=${edited?.opt("bytes_before")} bytes_after=${edited?.opt("bytes_after")}" +
            " entries_rewritten=${edited?.opt("entries_rewritten")} chunk_limit_bytes=${edited?.opt("chunk_limit_bytes")}" +
            " readback=${edited?.optJSONObject("verification")?.opt("readback")} sha_changed=${shaBefore != shaOf(big)}" +
            " msg=${edited?.optString("message")?.take(160)}"

        val overStart = SystemClock.elapsedRealtime()
        val overRead = call(tools, "read_document", JSONObject().put("path", over).put("identity", "adb"))
        val overReadMs = SystemClock.elapsedRealtime() - overStart
        val shaOverBefore = shaOf(over)
        val overEditStart = SystemClock.elapsedRealtime()
        val overEdited = call(
            tools,
            "edit_document",
            JSONObject().put("path", over).put("identity", "adb").put(
                "edits",
                JSONArray().put(JSONObject().put("old_text", marker).put("new_text", "$marker（不该落盘）")),
            ),
        )
        val overEditMs = SystemClock.elapsedRealtime() - overEditStart
        out +=
            "over-limit read ms=$overReadMs file_bytes=${File(over).length()} ok=${overRead?.optBoolean("ok")}" +
            " code=${overRead?.optString("code", "-")} block_count=${overRead?.opt("block_count")}" +
            " marker_in_read_page=${containsMarker(overRead, marker)} media_count=${overRead?.opt("media_count")}" +
            " media=${overRead?.optJSONArray("media")?.let { ledger ->
                (0 until ledger.length()).joinToString(";") { index ->
                    ledger.getJSONObject(index).optString("part") + "/" +
                        ledger.getJSONObject(index).optString("format") + "/" +
                        ledger.getJSONObject(index).opt("bytes")
                }
            }}"
        out +=
            "over-limit edit ms=$overEditMs ok=${overEdited?.optBoolean("ok")}" +
            " code=${overEdited?.optString("code", "-")} sha_stable=${shaOverBefore == shaOf(over)}" +
            " msg=${overEdited?.optString("message")?.take(200)}"
        return out
    }

    // ---- 公共小工具 ----

    /** 包内条目名：跨条目那一格要知道备注页到底进了包，判据不能只看回执说扫了几个条目。 */
    private fun zipNames(path: String): List<String> = ZipFile(File(path)).use { archive ->
        archive.entries().toList().map { entry -> entry.name }
    }

    /**
     * 这一页送出的正文里有没有出现标记句。
     *
     * 没有 blocks 键（读侧直接拒绝）时回 null，不写成 false——「这一页没有」与「这一页压根没送出来」是两件事。
     */
    private fun containsMarker(payload: JSONObject?, needle: String): Boolean? =
        payload?.optJSONArray("blocks")?.let { found ->
            (0 until found.length()).any { index -> found.getJSONObject(index).optString("text").contains(needle) }
        }

    private fun shaOf(path: String): String = runCatching {
        MessageDigest.getInstance("SHA-256").digest(File(path).readBytes()).joinToString("") { "%02x".format(it) }.take(16)
    }.getOrElse { "unreadable" }

    private fun call(tools: AgentLocalTools, name: String, args: JSONObject): JSONObject? =
        callRaw(tools, name, args)?.let { runCatching { JSONObject(it) }.getOrNull() }

    private fun callRaw(tools: AgentLocalTools, name: String, args: JSONObject): String? =
        runCatching {
            tools.execute(AgentModelClient.ToolCall(id = "edit-probe-$name", name = name, argumentsJson = args.toString())).content
        }.getOrNull()

    private fun JSONArray.toStringList(): List<String> = (0 until length()).map { optString(it) }

    private companion object {
        const val OUT_FILE = "document-edit-probe.txt"
        const val PROBE_DIR = "/sdcard/Download/eta-edit-probe"
        const val BIG_TARGET = 9L * 1024 * 1024
        val PNG_MAGIC = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())
    }
}