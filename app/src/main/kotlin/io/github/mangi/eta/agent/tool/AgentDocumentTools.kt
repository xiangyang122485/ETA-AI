package io.github.mangi.eta.agent.tool

import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.annotation.RequiresApi
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.document.wireName
import io.github.mangi.eta.agent.document.DocumentDecodeException
import io.github.mangi.eta.agent.document.DocumentEditLanding
import io.github.mangi.eta.agent.document.DocumentEditPlan
import io.github.mangi.eta.agent.document.DocumentFormat
import io.github.mangi.eta.agent.document.DocumentImagePlan
import io.github.mangi.eta.agent.document.DocumentLanding
import io.github.mangi.eta.agent.document.DocumentMediaInventory
import io.github.mangi.eta.agent.document.DocumentMediaPlan
import io.github.mangi.eta.agent.document.DocumentPageWindow
import io.github.mangi.eta.agent.document.DocumentPlan
import io.github.mangi.eta.agent.document.DocumentReadback
import io.github.mangi.eta.agent.document.DocumentSpecException
import io.github.mangi.eta.agent.document.DocumentWriteFormat
import io.github.mangi.eta.agent.document.DocumentWritePlan
import io.github.mangi.eta.agent.document.DocumentWriteSpec
import io.github.mangi.eta.agent.document.DocxWriter
import io.github.mangi.eta.agent.document.EmbeddedImage
import io.github.mangi.eta.agent.document.OfficeDocumentReader
import io.github.mangi.eta.agent.document.PdfDocumentRenderer
import io.github.mangi.eta.agent.document.PdfDocumentText
import io.github.mangi.eta.agent.document.PdfWriter
import io.github.mangi.eta.agent.document.PlacedImage
import io.github.mangi.eta.agent.document.PptxWriter
import io.github.mangi.eta.agent.document.XlsxWriter
import io.github.mangi.eta.agent.media.MAX_AGENT_IMAGE_BYTES
import io.github.mangi.eta.agent.media.MediaSourceKind
import io.github.mangi.eta.agent.media.MediaSourceStager
import io.github.mangi.eta.agent.media.StageFailure
import io.github.mangi.eta.agent.media.StageOutcome
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.terminal.files.FileToolBackend
import io.github.mangi.eta.agent.terminal.files.FileToolException
import io.github.mangi.eta.core.AgentLogger
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.zip.ZipFile
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * 读一份办公文档，把内容交给当前模型回合。
 *
 * 两条结果形状：PDF 走页面栅格化，正文以图片进模型；Word、PPT、Excel 走包内 XML 解析，正文以文字进模型。
 * 分派只看文件头与包内条目名，不看扩展名——改过名的文件照样读得对。
 *
 * PDF 另有第三条路：本机系统提供按页取文字的接口时，正文以文字进模型（见 [pdfResult]），
 * 于是只有文字通道的模型也读得了 PDF，而不是只能拿到画面。
 */
internal class AgentDocumentTools(
    context: Context,
    root: BoundedRootCommandExecutor,
    private val rootAvailable: () -> Boolean = { RootAccess.isGranted },
    private val logger: AgentLogger = AndroidAgentLogger,
    /** 文档落盘走文件工具那套后端：同一份访问边界检查、同一个身份与环境口径，不另开一条写文件的路。 */
    private val fileBackend: (args: JSONObject, budgetSeconds: Int) -> FileToolBackend,
) {
    private val stager = MediaSourceStager(context, root, rootAvailable, logger)

    fun readDocument(args: JSONObject): AgentModelClient.ToolResult {
        val source = args.getString("path").removePrefix("file://")
        val sourceKind = when {
            source.startsWith("content://") -> MediaSourceKind.ContentUri
            source.startsWith("/") && !source.contains('\u0000') -> MediaSourceKind.File
            else -> return sensitive(
                error(
                    "DOCUMENT_PATH_DENIED",
                    "文档路径必须是绝对路径、file URI 或已授权的 content URI",
                ),
            )
        }
        val startedAt = SystemClock.elapsedRealtime()
        // 两条解析路都要能随机访问：页面渲染按页取、压缩包按条目名取，所以 content URI 必须先落地成文件。
        val outcome = stager.stage(
            source = source,
            kind = sourceKind,
            temporaryPrefix = TEMPORARY_PREFIX,
            temporarySuffix = ".document",
            allowInPlace = sourceKind == MediaSourceKind.File,
            maxCopyBytes = MAX_BASE64_FILE_BYTES,
            channelMaxBytes = DocumentPlan.MAX_DOCUMENT_FILE_BYTES,
            appCopyMaxBytes = DocumentPlan.MAX_DOCUMENT_FILE_BYTES,
        )
        val result = when (outcome) {
            is StageOutcome.Failed -> sensitive(stageFailure(outcome.reason))
            is StageOutcome.Ready -> {
                val staged = outcome.staged
                try {
                    val file = staged.file
                    if (file == null) {
                        sensitive(error("DOCUMENT_STAGE_FAILED", "文档未能落地成可随机访问的文件"))
                    } else {
                        dispatch(
                            file = file,
                            source = source,
                            args = args,
                        )
                    }
                } finally {
                    staged.temporaryFile?.delete()
                }
            }
        }
        logger.info(
            "Agent read_document outcome=${if (result.content.startsWith("{\"ok\":true")) "ok" else "failed"} " +
                "images=${result.images.size} ms=${SystemClock.elapsedRealtime() - startedAt}",
        )
        return result
    }

    /**
     * 生成一份办公文档，落到 [fileBackend] 所选的那条通道，并在同一条通道上回读校验。
     *
     * 目录规则、访问边界、取消与超时全部沿用文件工具的后端：这份文档能写到哪，和 write_file 能写到哪是同一个答案。
     * 校验按三层递进给出，每少一层都在 `verification` 里点名——同一后端读回的大小、读回字节的 sha256、
     * 再用我们自己的解析器把回读字节读成正文。`ok=true` 只在正文读得回来时给出。
     */
    fun writeDocument(args: JSONObject): AgentModelClient.ToolResult {
        val startedAt = SystemClock.elapsedRealtime()
        val spec = try {
            DocumentWritePlan.parse(args)
        } catch (failure: DocumentSpecException) {
            return toolFailure(failure.code, failure.message.orEmpty())
        } catch (failure: JSONException) {
            return toolFailure("INVALID_ARGUMENT", "参数不是有效的 JSON 结构：${failure.message.orEmpty()}")
        }
        val backend = try {
            fileBackend(args, WRITE_BUDGET_SECONDS)
        } catch (failure: FileToolException) {
            // 通道没起来和字节落不下去是两件事：这里一个字节都没交出去，必须说清楚，不能让模型以为写了一半。
            return toolFailure(
                failure.code,
                "文件通道未就绪，本次没有落盘任何字节：${failure.message.orEmpty()}",
            )
        }
        // 图片先绑后组：绑定要读盘，所以必须在这条通道起来之后；任何一张不合格都在此处拦下，
        // 那时组合还没开始，"一个字节都没写"这句拒绝才是真话。
        val images = try {
            bindImages(backend, spec)
        } catch (failure: DocumentSpecException) {
            return toolFailure(failure.code, failure.message.orEmpty())
        } catch (failure: FileToolException) {
            return toolFailure(
                "WRITE_IMAGE_CHANNEL_FAILED",
                "读图片要走同一条文件通道，这条通道这次没答上来：${failure.message.orEmpty()}。本次一个字节都没写。",
            )
        }
        val composed = try {
            composeDocument(spec, images)
        } catch (failure: DocumentSpecException) {
            return toolFailure(failure.code, failure.message.orEmpty())
        }
        val payload = try {
            DocumentLanding.land(backend, spec, composed.bytes, ::readBack)
        } catch (failure: FileToolException) {
            return toolFailure(failure.code, failure.message.orEmpty())
        } catch (failure: DocumentSpecException) {
            return toolFailure(failure.code, failure.message.orEmpty())
        } catch (failure: IOException) {
            return toolFailure("WRITE_IO_ERROR", "文档写入失败：${failure.message.orEmpty()}")
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            return toolFailure("CANCELLED", "文档写入已取消，盘上这份文件可能不完整，请用 read_document 复核。")
        }
        logger.info(
            "Agent write_document format=${spec.format.extension} bytes=${composed.bytes.size} " +
                "readback=${payload.optJSONObject("verification")?.optString("readback").orEmpty()} " +
                "ms=${SystemClock.elapsedRealtime() - startedAt}",
        )
        val notes = DocumentWritePlan.shapeNotes(spec.format, spec) + composed.notes
        payload
            .put("ok", true)
            .put("tool", "write_document")
            .put("environment", backend.environment)
            .put("identity", backend.identity.wireName)
            .put("blocks_written", spec.nodes.size)
            .put("slides_written", spec.slides.size)
            .put("sheets_written", spec.sheets.size)
        if (composed.pdfPages > 0) payload.put("pages_written", composed.pdfPages)
        // 报的是文件里真放出去的那几处（含每处实际占的毫米），不是请求的条数：一处一图，同一路径在两处引用就两行。
        if (composed.placed.isNotEmpty()) {
            payload.put("images_written", composed.placed.size)
            payload.put("images_placed", JSONArray(composed.placed.map { it.json() }))
        }
        if (notes.isNotEmpty()) payload.put("content_notes", JSONArray(notes))
        payload.put("structure_note", structureNote(spec.format))
        return if (payload.optJSONObject("verification")?.optBoolean("parsed") == true) {
            AgentModelClient.ToolResult(content = payload.toString())
        } else {
            AgentModelClient.ToolResult(
                content = payload.put("ok", false).put("code", "DOCUMENT_WRITE_UNPARSABLE").toString(),
            )
        }
    }

    /**
     * 就地改一份已经存在的文档：只替换命中的正文，其余条目整份带过。
     *
     * 与 [writeDocument] 共用文件工具的后端，因此这份文档能写到哪、以哪个身份写，和 write_file 是同一个答案。
     * 三条判据都在交出字节之前判完（命中数、包结构、条目预算），所以拒绝的回执里「文件未改动」是真话；
     * 开始写回之后就不再有这种保证，[DocumentEditLanding] 会把还原结果一并报出来。
     */
    fun editDocument(args: JSONObject): AgentModelClient.ToolResult {
        val startedAt = SystemClock.elapsedRealtime()
        val spec = try {
            DocumentEditPlan.parse(args)
        } catch (failure: DocumentSpecException) {
            return toolFailure(failure.code, failure.message.orEmpty())
        } catch (failure: JSONException) {
            return toolFailure("INVALID_ARGUMENT", "参数不是有效的 JSON 结构：${failure.message.orEmpty()}")
        }
        val backend = try {
            fileBackend(args, EDIT_BUDGET_SECONDS)
        } catch (failure: FileToolException) {
            return toolFailure(
                failure.code,
                "文件通道未就绪，本次没有改动任何字节：${failure.message.orEmpty()}",
            )
        }
        val payload = try {
            DocumentEditLanding.apply(backend, spec)
        } catch (failure: DocumentSpecException) {
            return toolFailure(failure.code, failure.message.orEmpty())
        } catch (failure: FileToolException) {
            return toolFailure(failure.code, failure.message.orEmpty())
        } catch (failure: IOException) {
            return toolFailure(
                "EDIT_IO_ERROR",
                "就地修改失败：${failure.message.orEmpty()}。这份文件当前是否完整未知，请先用 read_document 核对，" +
                    "不要直接重试。",
            )
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            return toolFailure(
                "CANCELLED",
                "本次修改已取消。分块覆盖不是原子动作，取消落在第几块决定这份文件是否完整，" +
                    "请先用 read_document 核对再决定是否重试。",
            )
        }
        val verification = payload.optJSONObject("verification")
        logger.info(
            "Agent edit_document format=${payload.optString("format")} dry_run=${payload.optBoolean("dry_run")} " +
                "parts_changed=${payload.optJSONArray("parts_changed")?.length() ?: 0} " +
                "readback=${verification?.optString("readback").orEmpty()} " +
                "ms=${SystemClock.elapsedRealtime() - startedAt}",
        )
        // dry_run 没有落盘，因此也就没有回读可校验；这一条不能折算成 DOCUMENT_EDIT_UNPARSABLE。
        if (spec.dryRun) return ok(payload.put("dry_run_note", DRY_RUN_NOTE))
        if (verification?.optBoolean("parsed") == true) return ok(payload)
        // 三种「没校验上」分开报：读不回、读回的不是这份、读回了但解析不出正文，下一步动作各不相同。
        val code = when (verification?.optString("readback")) {
            "skipped" -> "DOCUMENT_EDIT_UNVERIFIED"
            "mismatch" -> "DOCUMENT_EDIT_BYTES_DIFFER"
            else -> "DOCUMENT_EDIT_UNPARSABLE"
        }
        return ok(payload.put("ok", false).put("code", code))
    }

    private fun composeDocument(spec: DocumentWriteSpec, images: List<EmbeddedImage> = emptyList()): ComposedDocument =
        when (spec.format) {
            DocumentWriteFormat.Docx -> {
                val payload = DocxWriter.write(spec, images)
                ComposedDocument(payload.bytes, controlCharNotes(payload.droppedControlChars), placed = payload.placed)
            }

            DocumentWriteFormat.Xlsx -> {
                val payload = XlsxWriter.write(spec)
                ComposedDocument(payload.bytes, controlCharNotes(payload.droppedControlChars))
            }

            DocumentWriteFormat.Pptx -> {
                val payload = PptxWriter.write(spec, images)
                ComposedDocument(
                    payload.bytes,
                    controlCharNotes(payload.droppedControlChars) + PptxWriter.fitNotes(spec),
                    placed = payload.placed,
                )
            }

            DocumentWriteFormat.Pdf -> {
                val result = PdfWriter.compose(spec, images)
                ComposedDocument(
                    bytes = result.bytes,
                    notes = controlCharNotes(result.droppedControlChars) +
                        if (result.blocksTruncated == 0) {
                            emptyList()
                        } else {
                            listOf("有 ${result.blocksTruncated} 段正文高过单页可用高度，超出部分未写入。")
                        } +
                        if (result.undecodedImages == 0) {
                            emptyList()
                        } else {
                            listOf(
                                "有 ${result.undecodedImages} 张图的字节头认得出格式、但系统解不出像素，" +
                                    "这些图没画进页面；其余内容照常写出。",
                            )
                        },
                    pdfPages = result.pages,
                    placed = result.placed,
                )
            }
        }

    /**
     * 按这一份容器的版面把图片请求收成真正进包的图。
     *
     * 只读容器真会写的那一支（[DocumentWritePlan.imageRequests]）：给 PPTX 却去读 blocks 里的图，
     * 等于凭空多读一遍盘并让回执多报数。
     */
    private fun bindImages(backend: FileToolBackend, spec: DocumentWriteSpec): List<EmbeddedImage> {
        val requests = DocumentWritePlan.imageRequests(spec)
        if (requests.isEmpty()) return emptyList()
        val layout = DocumentWritePlan.imageLayout(spec)
        return DocumentImagePlan.bind(
            requests = requests,
            bytesOf = { request -> readImageBytes(backend, request.path) },
            partPrefix = layout.partPrefix,
            contentWidthMm = layout.contentWidthMm,
            contentHeightMm = layout.contentHeightMm,
        )
    }

    /**
     * 整份取回一张图的字节，取不回返回 null 交给绑定层判。
     *
     * 先 `stat` 再读：这条通道的整份读回在"文件比要读的字节数大"时也只回 null，那就把"这张太大"和
     * "这个文件没有"压成了同一条答案——超限要在读之前按真实大小判掉。
     *
     * `stat` 问不出这张图时（文件不存在、路径已被别人删掉）不许让 `NoSuchFileException` 从这一层冒出去：
     * 上面只兜得住 `DocumentSpecException` 与 `FileToolException`，冒出去就等于这次调用没有归因，
     * 而绑定层按 null 报的那一条码会点名是哪张图、并保证此时一个字节都没写。
     * 通道自己拒绝（`FileToolException`）不在这条路里：那说的是通道这次没答上来，下一步动作与换一张图不同。
     */
    private fun readImageBytes(backend: FileToolBackend, path: String): ByteArray? {
        val stat = try {
            backend.stat(path)
        } catch (failure: IOException) {
            return null
        }
        DocumentImagePlan.checkSize(path, stat.sizeBytes)
        return try {
            backend.readAllBytes(path, DocumentImagePlan.MAX_IMAGE_BYTES)
        } catch (failure: IOException) {
            null
        }
    }

    /** 回读的字节交给本家解析器：读法住在规则层，与落盘同一条工序一起离机可测。 */
    private fun readBack(temporary: File, format: DocumentWriteFormat, output: JSONObject) =
        DocumentReadback.apply(temporary, format, output)

    private fun controlCharNotes(droppedControlChars: Int): List<String> =
        if (droppedControlChars == 0) {
            emptyList()
        } else {
            listOf("有 $droppedControlChars 个 XML 不允许的控制字符已从写入内容中剔除，文件里的对应位置没有这些字符。")
        }

    /** 生成侧没写进去的部分与读取侧读不到的部分同一条口径，模型据此判断要不要再补一次调用。 */
    private fun structureNote(format: DocumentWriteFormat): String = when (format) {
        DocumentWriteFormat.Docx ->
            "文档按段落顺序写出，图片取自 blocks 里 type=image 的条目并嵌进正文流；" +
                "页眉、页脚、脚注与批注不在本次生成范围内；" +
                "docx 容器不保存分页信息，段落序号与实际页码没有对应关系。"

        DocumentWriteFormat.Pptx ->
            "每页幻灯片按标题、正文、备注与一张图片写出，图片取自 slides[].image；" +
                "封面页（第一页）不写图片；正文与图片同在一页时各占正文区的一部分，图片按原比例缩到剩余区域。" +
                "图表、SmartArt 与自定义母版不在本次生成范围内。"

        DocumentWriteFormat.Xlsx ->
            "单元格按文本写出，不含公式、数字格式与样式；工作表名里的非法字符已换成下划线。"

        DocumentWriteFormat.Pdf ->
            "正文由系统排版引擎按纸张与页边距画出，字体取自系统；分页由内容长度决定；" +
                "图片按字节头判出格式后交系统解码器绘在所在页，解不出像素的图片不进页面并在回执里计数。" +
                "图表不在本次生成范围内。"
    }

    private fun toolFailure(code: String, message: String): AgentModelClient.ToolResult =
        AgentModelClient.ToolResult(content = error(code, message))

    /** 改文回执只有条目名、命中数与字节数，不含正文，因此与 write_document 同档不标敏感。 */
    private fun ok(payload: JSONObject): AgentModelClient.ToolResult =
        AgentModelClient.ToolResult(content = payload.toString())

    private class ComposedDocument(
        val bytes: ByteArray,
        val notes: List<String>,
        val pdfPages: Int = 0,
        val placed: List<PlacedImage> = emptyList(),
    )

    private fun dispatch(
        file: File,
        source: String,
        args: JSONObject,
    ): AgentModelClient.ToolResult {
        val header = runCatching { readHeader(file) }.getOrElse { failure -> return sensitive(decodeFailure(failure)) }
        val entryNames = if (DocumentPlan.looksLikeArchive(header)) scanEntryNames(file) else null
        if (DocumentPlan.looksLikeArchive(header) && entryNames == null) {
            return sensitive(error("DOCUMENT_ARCHIVE_UNREADABLE", "压缩包结构读不出来，无法定位文档条目"))
        }
        return when (val format = DocumentPlan.formatOf(header, entryNames)) {
            DocumentFormat.Pdf -> pdfResult(file, source, args)
            DocumentFormat.Word, DocumentFormat.Presentation, DocumentFormat.Spreadsheet ->
                textResult(file, source, format, args)
            DocumentFormat.LegacyOffice -> sensitive(
                error(
                    "DOCUMENT_FORMAT_LEGACY",
                    "这是旧版二进制 Office 文件（.doc、.ppt、.xls）。系统没有可用的解析接口，" +
                        "因此这类文件读不出正文；请先另存为 .docx、.pptx 或 .xlsx。",
                ),
            )
            DocumentFormat.Unknown -> sensitive(
                error(
                    "DOCUMENT_FORMAT_UNKNOWN",
                    "文件头与包内条目都不属于可读的文档格式：已读取 ${header.size} 字节头部" +
                        (entryNames?.size?.let { "、$it 个包内条目名" } ?: "") + "。" +
                        "可读的是 PDF、.docx、.pptx、.xlsx。",
                ),
            )
        }
    }

    /**
     * PDF 三条路：文本层文字、页面图片、按本机情况自动选。
     *
     * `auto` 先读文本层，取到字就给文字，一页文字都没取到才栅格化：文字这一条任何模型都读得，
     * 画面只有带视觉能力的模型读得，能走文字就不该占页面预算。
     * 显式要 `text` 时不自动改道——把「本机接口不够」变成「这份文档没有正文」就是报错原因。
     */
    private fun pdfResult(file: File, source: String, args: JSONObject): AgentModelClient.ToolResult {
        val pageCount = runCatching { PdfDocumentRenderer.pageCount(file) }
            .getOrElse { failure -> return sensitive(decodeFailure(failure)) }
        val window = pdfWindow(pageCount, args) ?: return sensitive(pageRangeFailure(pageCount, args))
        return when (val selection = pdfContent(args)) {
            PDF_CONTENT_PAGES -> pagesResult(file, source, args, pageCount, window, null)
            PDF_CONTENT_TEXT, PDF_CONTENT_AUTO ->
                pdfTextRoute(file, source, args, pageCount, window, explicit = selection == PDF_CONTENT_TEXT)
            else -> sensitive(
                error(
                    "DOCUMENT_PDF_CONTENT_UNSUPPORTED",
                    "pdf_content 可接受的取值是 $PDF_CONTENT_AUTO、$PDF_CONTENT_PAGES、$PDF_CONTENT_TEXT，" +
                        "收到的是「$selection」；本次没有读取任何内容。",
                ),
            )
        }
    }

    /**
     * 文字这一条先判本机档位：够档就只走文字，不够档时 `auto` 退回画面、`text` 报不可用的原因。
     *
     * 判据写在调用处而不是藏进一个布尔封装，是为了让静态检查看得见这条 API 档位的闸门。
     */
    private fun pdfTextRoute(
        file: File,
        source: String,
        args: JSONObject,
        pageCount: Int,
        window: DocumentPageWindow,
        explicit: Boolean,
    ): AgentModelClient.ToolResult {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            return pageTextResult(file, source, args, pageCount, window, explicit)
        }
        if (explicit) {
            return sensitive(
                error(
                    "DOCUMENT_PDF_TEXT_UNSUPPORTED",
                    "按页取 PDF 文字的接口从 Android 15（API 35）起提供，本机系统低于这一档，" +
                        "本次没有读取任何内容。要读这份 PDF 请改用 pdf_content=pages，" +
                        "或不填 pdf_content 由本机选择。",
                ),
            )
        }
        return pagesResult(file, source, args, pageCount, window, PDF_TEXT_UNSUPPORTED_NOTE)
    }

    /** 页窗口与越界原因在两条 PDF 路之间共用：同一次请求的页号口径只能有一份。 */
    private fun pdfWindow(pageCount: Int, args: JSONObject): DocumentPageWindow? =
        DocumentPlan.pageWindow(
            totalPages = pageCount,
            startPage = args.intValue("start_page"),
            requestedPages = DocumentPlan.pageCount(args.intValue("max_pages")),
        )

    private fun pageRangeFailure(pageCount: Int, args: JSONObject): String =
        error(
            "DOCUMENT_PAGE_RANGE_OUT_OF_RANGE",
            "请求的起始页超出文档页数：这份文档共 $pageCount 页，start_page=${args.intValue("start_page") ?: 1}。",
        )

    private fun pdfContent(args: JSONObject): String =
        args.optString("pdf_content", PDF_CONTENT_AUTO).trim().lowercase(Locale.ROOT).ifBlank { PDF_CONTENT_AUTO }

    /**
     * 页面图片那条路，`text_note` 说明这次为什么给的是画面：
     * 显式要画面与自动退到画面是两件事，后者必须点名是哪几页没给出文字。
     */
    private fun pagesResult(
        file: File,
        source: String,
        args: JSONObject,
        pageCount: Int,
        window: DocumentPageWindow,
        textNote: String?,
    ): AgentModelClient.ToolResult {
        val render = runCatching {
            PdfDocumentRenderer.renderPages(
                file = file,
                window = window,
                longEdge = DocumentPlan.pageLongEdge(args.intValue("long_edge_px")),
                budgetBytes = DocumentPlan.MAX_TOTAL_PAGE_BYTES,
            )
        }.getOrElse { failure -> return sensitive(decodeFailure(failure)) }

        val payload = basePayload(source, "document_pages", "pdf")
            .put("page_count", render.pageCount)
            .put("start_page", window.startPage)
            .put("end_page", window.endPage)
            .put("pages_requested", window.endPage - window.startPage + 1)
            .put("page_long_edge_px", DocumentPlan.pageLongEdge(args.intValue("long_edge_px")))
            .put("render_elapsed_ms", render.elapsedMillis)
            .put("text_note", textNote ?: PAGE_IMAGE_TEXT_NOTE)
        val pages = JSONArray()
        render.pages.forEach { page ->
            pages.put(
                JSONObject()
                    .put("page_number", page.pageNumber)
                    .put("width_px", page.image.width)
                    .put("height_px", page.image.height)
                    .put("bytes", page.image.bytes),
            )
        }
        payload.put("pages", pages)
        payload.put("pages_sent", render.pages.size)
        payload.put("page_bytes_total", render.pages.sumOf { page -> page.image.bytes.toLong() })
        if (render.undecodablePages.isNotEmpty()) {
            payload
                .put("pages_undecodable", render.undecodablePages.size)
                .put("undecodable_pages", JSONArray(render.undecodablePages))
                .put(
                    "undecodable_note",
                    "这些页渲染器没有给出画面；渲染失败不等于文档里这些页是空白页。",
                )
        }
        render.stoppedAtPage?.let { page ->
            payload
                .put("has_more", true)
                .put("next_start_page", page)
                .put("stopped_reason", if (render.stoppedByBudget) "page_bytes_limit" else "cancelled")
                .put(
                    "stop_note",
                    if (render.stoppedByBudget) {
                        "页面正文合计达到单次上限，其后的页这次没有送出；从 next_start_page 继续可以再读。"
                    } else {
                        "本次渲染被中断，其后的页没有送出。"
                    },
                )
        }
        if (DocumentPlan.hasMorePages(render.pageCount, window)) {
            payload.put("has_more", true)
            // 停在预算上的页比窗口后面的页更靠前：游标只指向真正没送出的第一页。
            if (render.stoppedAtPage == null) payload.put("next_start_page", window.endPage + 1)
        }
        if (render.pages.isEmpty()) {
            return sensitive(
                payload.put("ok", false).put("code", "DOCUMENT_PAGES_UNDECODABLE").toString(),
            )
        }
        return sensitive(
            content = payload.put("image_attached", true).toString(),
            images = render.pages.map { page -> page.image },
        )
    }

    /**
     * PDF 文本层那条路：正文按页给出，取不到正文的页分两类各报一笔。
     *
     * [explicit] 为真时是模型点名要文字，整窗没取到字也留在这条路上报原因，不悄悄换成画面；
     * 为假时是 `auto`，一页文字都没取到才交给页面图片那条路。
     */
    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    private fun pageTextResult(
        file: File,
        source: String,
        args: JSONObject,
        pageCount: Int,
        window: DocumentPageWindow,
        explicit: Boolean,
    ): AgentModelClient.ToolResult {
        val slice = runCatching {
            DocumentPlan.takePageText(
                reads = PdfDocumentText.readPages(file, window),
                startChar = args.intValue("start_char") ?: 0,
                charBudget = DocumentPlan.MAX_TEXT_CHARS_PER_CALL,
            )
        }.getOrElse { failure -> return sensitive(decodeFailure(failure)) }
        if (slice.pages.isEmpty() && !explicit) {
            return pagesResult(file, source, args, pageCount, window, textFallbackNote(slice))
        }

        val payload = basePayload(source, "document_page_text", "pdf")
            .put("page_count", pageCount)
            .put("start_page", window.startPage)
            .put("end_page", window.endPage)
            .put("pages", JSONArray().also { array ->
                slice.pages.forEach { sent ->
                    array.put(
                        JSONObject()
                            .put("page_number", sent.pageNumber)
                            .put("text", sent.text)
                            .apply {
                                if (sent.startChar > 0) put("start_char", sent.startChar)
                                if (sent.truncated) {
                                    put("truncated", true)
                                    put("original_chars", sent.originalChars)
                                }
                            },
                    )
                }
            })
            .put("pages_sent", slice.pages.size)
            .put("chars_sent", slice.charsSent)
            .put("text_layer_note", PDF_TEXT_LAYER_NOTE)
        if (slice.withoutTextPages.isNotEmpty()) {
            payload
                .put("pages_without_text", slice.withoutTextPages.size)
                .put("without_text_pages", JSONArray(slice.withoutTextPages))
                .put("without_text_note", WITHOUT_TEXT_NOTE)
        }
        if (slice.unreadablePages.isNotEmpty()) {
            payload
                .put("pages_unreadable", slice.unreadablePages.size)
                .put("unreadable_pages", JSONArray(slice.unreadablePages))
                .put("unreadable_note", UNREADABLE_NOTE)
        }
        slice.nextStartPage?.let { page ->
            payload
                .put("has_more", true)
                .put("next_start_page", page)
                .put("stopped_reason", "text_char_limit")
            slice.nextStartChar?.let { char -> payload.put("next_start_char", char) }
            payload.put(
                "stop_note",
                "本次正文合计达到 ${DocumentPlan.MAX_TEXT_CHARS_PER_CALL} 字符上限，" +
                    "该页剩余部分与其后的页这次没有送出；从 next_start_page 与 next_start_char 继续可以再读。",
            )
        }
        if (DocumentPlan.hasMorePages(pageCount, window) && slice.nextStartPage == null) {
            payload.put("has_more", true).put("next_start_page", window.endPage + 1)
        }
        if (slice.pages.isEmpty()) {
            return sensitive(
                payload.put("ok", false).put("code", "DOCUMENT_PDF_TEXT_LAYER_MISSING").toString(),
            )
        }
        return sensitive(payload.toString())
    }

    /** 自动退到画面时，把「为什么这次给的是画面」写进同一条 text_note，模型据此决定下一轮走哪条路。 */
    private fun textFallbackNote(slice: DocumentPlan.PageTextSlice): String =
        "本次改为页面图片：窗口内取出文字的页为 0，" +
            "文本层没有文字对象的页 ${slice.withoutTextPages.size} 页，取文字时返回失败的页 ${slice.unreadablePages.size} 页。" +
            PAGE_IMAGE_TEXT_NOTE

    private fun textResult(
        file: File,
        source: String,
        format: DocumentFormat,
        args: JSONObject,
    ): AgentModelClient.ToolResult {
        val document = runCatching { OfficeDocumentReader.read(file, format) }
            .getOrElse { failure -> return sensitive(decodeFailure(failure)) }
        val requestedBlock = args.intValue("start_block") ?: 0
        // 与 PDF 同一条口径：起点越过末尾要说破，不能让模型以为那一段真读到了空内容。
        if (document.blocks.isNotEmpty() && requestedBlock >= document.blocks.size) {
            return sensitive(
                error(
                    "DOCUMENT_BLOCK_RANGE_OUT_OF_RANGE",
                    "请求的起始段超出正文段落数：这份文档读出 ${document.blocks.size} 段，" +
                        "start_block=$requestedBlock（段落下标从 0 起，最大 ${document.blocks.size - 1}）。",
                ),
            )
        }
        val slice = DocumentPlan.takeText(
            blocks = document.blocks.map { block -> block.text },
            startBlock = requestedBlock,
            startChar = args.intValue("start_char") ?: 0,
            maxBlocks = DocumentPlan.blockCount(args.intValue("max_blocks")),
        )
        val payload = basePayload(source, "document_text", formatLabel(format))
            .put("block_count", document.blocks.size)
            .put("start_block", slice.startBlock)
            .put("blocks", JSONArray().also { array ->
                slice.blocks.forEach { sent ->
                    array.put(
                        JSONObject()
                            .put("block_index", sent.blockIndex)
                            .put("kind", document.blocks[sent.blockIndex].kind)
                            .apply { document.blocks[sent.blockIndex].section?.let { put("section", it) } }
                            .put("text", sent.text)
                            .apply {
                                if (sent.startChar > 0) put("start_char", sent.startChar)
                                if (sent.truncated) {
                                    put("truncated", true)
                                    put("original_chars", sent.originalChars)
                                }
                            },
                    )
                }
            })
            .put("blocks_sent", slice.blocks.size)
            .put("chars_sent", slice.charsSent)
        // 预算到顶必然停在还有段落的地上，因此带得回续读位置；没有游标就是正文已经送完。
        slice.nextStartBlock?.let { next ->
            payload.put("has_more", true).put("next_start_block", next)
            slice.nextStartChar?.let { char -> payload.put("next_start_char", char) }
            payload.put(
                "stop_note",
                if (slice.stoppedByBudget) {
                    "正文合计达到单次字符上限，其后的段落这次没有送出；从 next_start_block 继续可以再读。"
                } else {
                    "本次段落数达到上限，其后的段落留待续读。"
                },
            )
        }
        if (document.blocksCapped) {
            payload
                .put("block_count_is_lower_bound", true)
                .put(
                    "block_count_note",
                    "这份文档的段落数达到解析上限 ${DocumentPlan.MAX_DOCUMENT_BLOCKS} 后停止，" +
                        "block_count 是已解析到的段数，不是整份文档的段数。",
                )
        }
        if (document.nameScanCapped) {
            payload
                .put("entry_name_scan_capped", true)
                .put(
                    "entry_name_scan_note",
                    "包内条目名达到 ${DocumentPlan.MAX_ZIP_NAMES_SCANNED} 后停止扫描，" +
                        "其后的条目名这次没有读到，可能有段落与媒体条目因此没被收录；" +
                        "media_count 与 block_count 同档，都是下界而不是总数。",
                )
        }
        putMediaLedger(payload, document.media)
        when (format) {
            DocumentFormat.Word -> payload.put(
                "structure_note",
                "段落按文档顺序编号，docx 容器不保存分页信息，因此 block_index 与页码没有对应关系。" +
                    "页眉、页脚、脚注、尾注、批注与图片内的文字未读取。" +
                    "包内的图片本体在 media 台账里按条目名与字节给出，used_by 的取值是正文、页眉与页脚。",
            )

            DocumentFormat.Presentation -> payload
                .put("slide_count", document.slideCount)
                .put(
                    "structure_note",
                    "每页幻灯片的文字按出现顺序给出，section 标明属于哪一页；" +
                        "图表、SmartArt、表格图片与母版上的文字未读取。" +
                        "包内的图片本体在 media 台账里给出，used_by 用 slide N 标明它落在哪一页，与 section 同一个写法。",
                )

            DocumentFormat.Spreadsheet -> payload
                .put("sheet_names", JSONArray(document.sheetNames))
                .put("sheet_count", document.sheetNames.size)
                .apply {
                    if (document.emptySheets.isNotEmpty()) {
                        put("empty_sheets", JSONArray(document.emptySheets))
                        put("empty_sheets_note", "这些工作表里没有取出任何非空单元格；没有取出可能是内容为空，也可能是解析未覆盖该单元格类型。")
                    }
                    if (document.sheetsWithoutPart.isNotEmpty()) {
                        put("sheets_without_part", JSONArray(document.sheetsWithoutPart))
                        put("sheets_without_part_note", "这些工作表在工作簿里登记了名称，但包里找不到对应的数据条目，因此整张表没有读取。")
                    }
                    if (document.cellsWithoutCachedValue > 0) {
                        put("cells_without_cached_value", document.cellsWithoutCachedValue)
                        put(
                            "cells_without_cached_value_note",
                            "这些单元格只存了公式、没有存上一次计算的结果值，因此本次没有给出取值。",
                        )
                    }
                    put(
                        "value_note",
                        "单元格按 地址=值 给出。日期与时间在 xlsx 里存的是序列数，本次不做换算；" +
                            "布尔值写成 TRUE 与 FALSE。",
                    )
                    put(
                        "media_usage_note",
                        "工作表里的图片经绘图层引用，本工具不追这一层，因此媒体条目都记在 media_unattributed 里；" +
                            "这不表示它们没被使用。",
                    )
                }

            else -> Unit
        }
        if (slice.blocks.isEmpty()) {
            return sensitive(
                payload.put("ok", false).put("code", "DOCUMENT_TEXT_EMPTY").toString(),
            )
        }
        return sensitive(payload.toString())
    }

    /**
     * 媒体台账：包里有几张图、各是什么格式、多大、被哪一处正文引用。
     *
     * 三档缺口各占一列，不并成"没有图"：`media_unattributed` 是引用关系没对上（非标准包，或引用在本次不解析的部分里）、
     * `media_rows_capped` 是行数到了单次上限（总数仍在 `media_count` 里）、`media_dimensions_unreadable` 是格式认得
     * 但字节头读不出像素。图的本体不在这里给出，也不落到某个可再读的路径上：这一条由 `media_note` 说清，
     * 免得模型以为拿着 `part` 就能调 read_image。
     */
    private fun putMediaLedger(payload: JSONObject, media: DocumentMediaInventory) {
        payload.put("media_count", media.count).put("media_total_bytes", media.totalBytes)
        if (media.rows.isEmpty()) return
        payload.put(
            "media",
            JSONArray().also { array ->
                media.rows.forEach { row ->
                    array.put(
                        JSONObject()
                            .put("part", row.part)
                            .put("format", row.format)
                            .put("bytes", row.bytes)
                            .apply {
                                if (row.widthPx != null && row.heightPx != null) {
                                    put("width_px", row.widthPx)
                                    put("height_px", row.heightPx)
                                }
                                if (row.usedBy.isNotEmpty()) put("used_by", JSONArray(row.usedBy))
                            },
                    )
                }
            },
        )
        payload.put(
            "media_note",
            "台账给的是包内媒体条目的条目名、格式与字节，不取出图的本体，图片里的文字也未读取；" +
                "要看某一张图请对它原来的文件用 read_image。",
        )
        if (media.unattributed > 0) {
            payload
                .put("media_unattributed", media.unattributed)
                .put(
                    "media_unattributed_note",
                    "这些媒体条目没能与正文的引用处对上：要么这份包不是标准写法，要么引用在本次不解析的部分里。" +
                        "这不表示它们没被使用。",
                )
        }
        if (media.rowsCapped) {
            payload
                .put("media_rows_capped", true)
                .put(
                    "media_rows_note",
                    "本次只送出前 ${DocumentMediaPlan.MAX_MEDIA_ROWS} 行；" +
                        "media_count 与 media_total_bytes 数的仍是全部媒体条目。",
                )
        }
        if (media.dimensionsUnreadable > 0) {
            payload
                .put("media_dimensions_unreadable", media.dimensionsUnreadable)
                .put(
                    "media_dimensions_unreadable_note",
                    "这些条目的格式认得出，但开头 ${DocumentMediaPlan.MEDIA_HEADER_BYTES} 字节里读不出像素宽高，" +
                        "因此对应的行没有 width_px 与 height_px。",
                )
        }
    }

    private fun basePayload(source: String, shape: String, format: String): JSONObject =
        JSONObject()
            .put("ok", true)
            .put("tool", "read_document")
            .put("path", source)
            .put("result_shape", shape)
            .put("format", format)

    /** 容器由文件头与包内条目名判定，扩展名不参与，因此结果里的 format 是读出来的事实而不是请求值。 */
    private fun formatLabel(format: DocumentFormat): String = when (format) {
        DocumentFormat.Word -> "word"
        DocumentFormat.Presentation -> "presentation"
        DocumentFormat.Spreadsheet -> "spreadsheet"
        DocumentFormat.Pdf -> "pdf"
        DocumentFormat.LegacyOffice -> "legacy_office"
        DocumentFormat.Unknown -> "unknown"
    }

    private fun readHeader(file: File): ByteArray = file.inputStream().use { input ->
        val buffer = ByteArray(DocumentPlan.HEADER_BYTES)
        var filled = 0
        while (filled < buffer.size) {
            val read = input.read(buffer, filled, buffer.size - filled)
            if (read < 0) break
            filled += read
        }
        buffer.copyOf(filled)
    }

    /** 条目名只用于分派容器，读不到包时返回 null 由调用方报原因。 */
    private fun scanEntryNames(file: File): List<String>? =
        runCatching { ZipFile(file).use { zip -> DocumentPlan.entryNames(zip).names } }.getOrNull()

    private fun decodeFailure(failure: Throwable): String {
        val message = when (failure) {
            is DocumentDecodeException -> failure.message.orEmpty()
            is IOException -> "文档读取失败：${failure.message.orEmpty()}"
            else -> "文档解析失败：${failure.message ?: failure.javaClass.simpleName}"
        }
        return error("DOCUMENT_DECODE_FAILED", message)
    }

    private fun stageFailure(reason: StageFailure): String {
        logger.info("Agent read_document stage=channel outcome=failed reason=${reason.name}")
        return when (reason) {
            StageFailure.TemporaryFileFailed ->
                error("DOCUMENT_TEMPORARY_FILE_FAILED", "无法创建文档临时文件")
            StageFailure.NoReadableRoute ->
                error(
                    "DOCUMENT_ACCESS_DENIED",
                    "Eta 与特权执行通道都读不到这份文档：请先通过文件选择器导入，或授予所有文件访问权限。",
                )
            StageFailure.SourceMissing ->
                error("DOCUMENT_SOURCE_UNAVAILABLE", "文档源文件不存在或当前不可读")
            StageFailure.TooLarge ->
                error(
                    "DOCUMENT_TOO_LARGE",
                    "文档超过单次落地预算：逐块带回上限 ${mibLabel(MAX_BASE64_FILE_BYTES)}，" +
                        "复制与特权通道上限 ${mibLabel(DocumentPlan.MAX_DOCUMENT_FILE_BYTES)}。",
                )
            StageFailure.StageFailed ->
                error("DOCUMENT_STAGE_FAILED", "特权执行通道无法将文档复制到 Eta 临时缓存")
            StageFailure.Unreadable ->
                error(
                    "DOCUMENT_STAGE_UNREADABLE",
                    "特权通道已把文档复制进临时缓存，但当前挂载下 Eta 读不到那份副本；" +
                        "逐块带回只适用于不超过带回上限的文件。",
                )
        }
    }

    private fun mibLabel(bytes: Long): String = "${bytes / 1024 / 1024} MiB"

    /**
     * 键没给与给的是 0 必须分开：`optInt` 两者都给 0。
     *
     * `start_page` 的 0 与 `start_block` 的 0 含义不同（页号从 1 起、段落下标从 0 起），
     * 把没给当成 0 会让 PDF 从一份不存在的第 0 页开始。
     */
    private fun JSONObject.intValue(key: String): Int? = if (has(key)) optInt(key) else null

    private fun error(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("message", message).toString()

    private fun sensitive(content: String) =
        AgentModelClient.ToolResult(content = content, sensitive = true)

    private fun sensitive(
        content: String,
        images: List<AgentModelClient.ModelImage>,
    ) = AgentModelClient.ToolResult(content = content, images = images, sensitive = true)

    private companion object {
        const val TEMPORARY_PREFIX = "eta-read-document-"

        // 一次生成最长排 200 页 PDF，再加分块落盘与回读校验；文件工具那 60 秒的预算罩不住这一整条工序。
        const val WRITE_BUDGET_SECONDS = 180

        // 就地修改要整份读回、重写这份包、分块写回同一份、再整份读回校验，成本与生成同一档。
        const val EDIT_BUDGET_SECONDS = 180

        const val DRY_RUN_NOTE =
            "dry_run=true：已按正文条目数完命中并组出改写后的包，但没有把任何字节交给这条通道，盘上这份文件未改动。"

        // 逐块 base64 带回按 1 MiB 一趟往返，只在这条线以内值得走；再大交给特权通道落地。
        val MAX_BASE64_FILE_BYTES = MAX_AGENT_IMAGE_BYTES.toLong()

        const val PDF_CONTENT_AUTO = "auto"
        const val PDF_CONTENT_PAGES = "pages"
        const val PDF_CONTENT_TEXT = "text"

        const val PAGE_IMAGE_TEXT_NOTE = "正文以页面图片给出，文字由模型按画面读出；本次未取 PDF 自带文本层的文字。"

        const val PDF_TEXT_UNSUPPORTED_NOTE =
            "按页取 PDF 文字的接口从 Android 15（API 35）起提供，本机系统低于这一档，因此正文以页面图片给出。"

        const val PDF_TEXT_LAYER_NOTE =
            "正文取自这份 PDF 自带的文本层，按页给出；同一页内系统返回的文字条目之间以换行分隔，" +
                "条目本身的切分未由我们改动，也没有按坐标合并同一行或重排阅读顺序。"

        const val WITHOUT_TEXT_NOTE =
            "这些页的文本层没有给出任何文字对象。两种情况都落在这一类里：页面本身是空白页，" +
                "以及整页是一张扫描图片。需要确认时对这些页改用 pdf_content=pages 取画面。"

        const val UNREADABLE_NOTE =
            "这些页向系统取文字时返回了失败，本次结果里没有它们的内容。取字失败不等于这一页没有文字，" +
                "也不等于文档损坏；需要这一页时改用 pdf_content=pages 取画面。"
    }
}