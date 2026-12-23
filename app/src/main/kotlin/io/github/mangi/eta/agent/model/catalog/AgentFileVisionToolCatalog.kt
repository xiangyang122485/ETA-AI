package io.github.mangi.eta.agent.model.catalog

import io.github.mangi.eta.agent.document.DocumentEditPlan
import io.github.mangi.eta.agent.document.DocumentImagePlan
import io.github.mangi.eta.agent.document.DocumentMediaPlan
import io.github.mangi.eta.agent.document.DocumentPlan
import io.github.mangi.eta.agent.document.DocumentWritePlan
import io.github.mangi.eta.agent.document.ImageFormat
import io.github.mangi.eta.agent.media.MediaFramePlan
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.model.AgentIdentitySchema

/** 文件路径到模型视觉输入的通用能力，不依赖任何个人数据 Provider。 */
internal object AgentFileVisionToolCatalog {
    fun appendTo(tools: JSONArray) {
        tools.put(
            AgentToolSchema.function(
                name = "read_image",
                description = "Read one image from a path the user names or from a system gallery URI and provide it to the model as visual input. Call at most once per turn; to view more images, wait for the current image to come back, observe it, then read the next one in a later turn.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject().put(
                            "path",
                            JSONObject()
                                .put("type", "string")
                                .put("maxLength", 1_024)
                                .put("description", "Any absolute image path, file URI or gallery content URI. Local paths are read by the privileged execution identity (adb)."),
                        ),
                    )
                    .put("required", JSONArray(listOf("path"))),
            ),
        )
        tools.put(
            AgentToolSchema.function(
                name = "read_media_frames",
                description = "Read a video file or animated image from a path the user names or from a system gallery URI, decode evenly spaced frames, and provide them to the model as visual input." +
                    "Call at most once per turn; to keep watching, wait for this batch of frames, observe it, then resume in a later turn from the resume position the result gives." +
                    "Video and GIF sample evenly across a time window; APNG and animated WebP have no seekable frame interface, so only the first frame is given. result_shape and frame_note state which span this call covered." +
                    "When no time window is given, the full duration from container metadata is used; when the duration cannot be read, the call returns that a time window is required and never guesses start or end." +
                    "When the frames together exceed the per-call limit, has_more and next_start_ms give the position to resume from.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "path",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", 1_024)
                                    .put("description", "Any absolute media path, file URI or gallery content URI. Local paths are read by the privileged execution identity (adb)."),
                            )
                            .put(
                                "max_frames",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("minimum", MediaFramePlan.MIN_FRAME_COUNT)
                                    .put("maximum", MediaFramePlan.MAX_FRAME_COUNT)
                                    .put("description", "Frames to extract this call, ${MediaFramePlan.MIN_FRAME_COUNT}–${MediaFramePlan.MAX_FRAME_COUNT}; defaults to ${MediaFramePlan.DEFAULT_FRAME_COUNT}. Out-of-range input is clamped into range."),
                            )
                            .put(
                                "start_ms",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("minimum", 0)
                                    .put("description", "Start of the frame time window, in milliseconds relative to the start of the media; defaults to 0. Used by containers sampled by timestamp (video and GIF)."),
                            )
                            .put(
                                "end_ms",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("minimum", 1)
                                    .put("description", "End of the frame time window, in milliseconds relative to the start of the media; defaults to the duration in container metadata. Used by containers sampled by timestamp (video and GIF)."),
                            ),
                    )
                    .put("required", JSONArray(listOf("path"))),
            ),
        )
        tools.put(
            AgentToolSchema.function(
                name = "read_document",
                description = "Read PDF/.docx/.pptx/.xlsx by file header, from a path or gallery URI. result_shape names the route: document_page_text (PDF text layer), document_pages (PDF page images), or document_text (Office text in document order, no layout). pdf_content defaults auto: try PDF text, rasterize if the window has no text; below API 35 auto returns images because the system text API is absent." +
                    "Does not read image/scanned-PDF text, charts/SmartArt, docx headers/footers/notes/comments, or formula cells without cached results. document_text includes a media ledger (counts cover all entries; rows describe format/bytes/dimensions and used_by); only ${DocumentMediaPlan.MAX_MEDIA_ROWS} rows are sent, with media_rows_capped. The ledger does not extract image bytes; use read_image on the original file. Legacy .doc/.ppt/.xls have no parser." +
                    "When capped, has_more and next_start_page/block plus next_start_char resume the read. Call at most once per turn, inspect the result, then resume next turn.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "path",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", 1_024)
                                    .put("description", "Any absolute document path, file URI or gallery content URI. Local paths are read by the privileged execution identity (adb)."),
                            )
                            .put(
                                "pdf_content",
                                JSONObject()
                                    .put("type", "string")
                                    .put("enum", JSONArray(listOf("auto", "pages", "text")))
                                    .put(
                                        "description",
                                        "PDF body-text route: text uses this file's own text layer, pages rasterizes pages into images, " +
                                            "auto tries text first and rasterizes only when no page in the window yielded text. Defaults to auto. " +
                                            "PDF only; other containers always take document_text.",
                                    ),
                            )
                            .put(
                                "start_page",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("minimum", 1)
                                    .put(
                                        "description",
                                        "1-based page to start from, defaults to 1; both PDF routes (document_page_text and document_pages) start their window here.",
                                    ),
                            )
                            .put(
                                "max_pages",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("minimum", DocumentPlan.MIN_PAGES)
                                    .put("maximum", DocumentPlan.MAX_PAGES)
                                    .put(
                                        "description",
                                        "Pages this call, ${DocumentPlan.MIN_PAGES}–${DocumentPlan.MAX_PAGES} (default ${DocumentPlan.DEFAULT_PAGES}, clamped); both PDF routes (document_page_text and document_pages) use this window.",
                                    ),
                            )
                            .put(
                                "long_edge_px",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("minimum", DocumentPlan.MIN_PAGE_LONG_EDGE)
                                    .put("maximum", DocumentPlan.PAGE_LONG_EDGE)
                                    .put(
                                        "description",
                                        "Page image long edge in pixels (${DocumentPlan.MIN_PAGE_LONG_EDGE}–${DocumentPlan.PAGE_LONG_EDGE}, default ${DocumentPlan.PAGE_LONG_EDGE}); aspect ratio preserved; document_pages only.",
                                    ),
                            )
                            .put(
                                "start_block",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("minimum", 0)
                                    .put(
                                        "description",
                                        "0-based block to start from, the same scale as block_index in the result; defaults to 0. document_text only.",
                                    ),
                            )
                            .put(
                                "start_char",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("minimum", 0)
                                    .put(
                                        "description",
                                        "0-based resume offset within the selected page/block; document_page_text uses it for PDF text, document_text for Office blocks; other pages/blocks start at 0.",
                                    ),
                            )
                            .put(
                                "max_blocks",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("minimum", DocumentPlan.MIN_BLOCKS)
                                    .put("maximum", DocumentPlan.MAX_BLOCKS)
                                    .put(
                                        "description",
                                        "Blocks/call: ${DocumentPlan.MIN_BLOCKS}–${DocumentPlan.MAX_BLOCKS} (default ${DocumentPlan.DEFAULT_BLOCKS}); also capped at ${DocumentPlan.MAX_BLOCK_CHARS} chars/block and ${DocumentPlan.MAX_TEXT_CHARS_PER_CALL} chars total.",
                                    ),
                            ),
                    )
                    .put("required", JSONArray(listOf("path"))),
            ),
        )
        tools.put(
            AgentToolSchema.function(
                name = "write_document",
                description = "Create .docx/.pptx/.xlsx/.pdf; format must match the extension or provide it. blocks, slides and sheets apply only to supported containers; skipped content is listed. Exceeding any limit rejects the whole file before writing. Existing files require overwrite=true. Verification reports bytes, SHA-256 and parsed counts; unreadable body text returns ok=false. Images keep their source format, obey per-image/total limits and report actual placement after width clamping. No charts, SmartArt, formulas or custom masters; xlsx is text-only, docx omits headers, footers and footnotes. Path and identity follow write_file.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "path",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", 4_096)
                                    .put("description", "Absolute filesystem path, or a path relative to cwd; content URIs and doc URIs are not accepted."),
                            )
                            .put(
                                "format",
                                JSONObject()
                                    .put("type", "string")
                                    .put("enum", JSONArray(listOf("docx", "pptx", "xlsx", "pdf")))
                                    .put("description", "Target container; defaults to the extension of path."),
                            )
                            .put("title", JSONObject().put("type", "string").put("maxLength", DocumentWritePlan.MAX_TITLE_CHARS)
                                .put("description", "Document/cover title; xlsx stores it in properties."))
                            .put("subtitle", JSONObject().put("type", "string").put("maxLength", DocumentWritePlan.MAX_SUBTITLE_CHARS)
                                .put("description", "Document/cover subtitle."))
                            .put("author", JSONObject().put("type", "string").put("maxLength", DocumentWritePlan.MAX_AUTHOR_CHARS)
                                .put("description", "Container author property."))
                            .put(
                                "blocks",
                                JSONObject()
                                    .put("type", "array")
                                    .put("maxItems", DocumentWritePlan.MAX_BLOCKS)
                                    .put("description", "Ordered body blocks; used by docx/pdf only.")
                                    .put(
                                        "items",
                                        JSONObject()
                                            .put("type", "object")
                                            .put(
                                                "properties",
                                                JSONObject()
                                                    .put(
                                                        "type",
                                                        JSONObject()
                                                            .put("type", "string")
                                                            .put("enum", JSONArray(DocumentWritePlan.BLOCK_TYPES))
                                                            .put("description", "Block type: text for heading/paragraph/quote/code, items for lists, columns+rows for tables, no extra keys for page_break; image uses path/width_mm/alt only (else WRITE_IMAGE_FIELD_UNKNOWN)."),
                                                    )
                                                    .put("text", JSONObject().put("type", "string").put("maxLength", DocumentWritePlan.MAX_BLOCK_CHARS)
                                                        .put("description", "Block text: used by heading, paragraph, quote and code."))
                                                    .put("level", JSONObject().put("type", "integer").put("minimum", 1).put("maximum", DocumentWritePlan.MAX_OUTLINE_DEPTH)
                                                        .put("default", 1).put("description", "Heading level 1–${DocumentWritePlan.MAX_OUTLINE_DEPTH}, defaults to 1. Used by heading only."))
                                                    .put("items", JSONObject().put("type", "array").put("maxItems", DocumentWritePlan.MAX_LIST_ITEMS)
                                                        .put("items", JSONObject().put("type", "string").put("maxLength", DocumentWritePlan.MAX_BLOCK_CHARS))
                                                        .put("description", "List items, used by bullets and numbered."))
                                                    .put("ordered", JSONObject().put("type", "boolean").put("default", false)
                                                        .put("description", "Whether the list is numbered; equivalent to true when type is numbered."))
                                                    .put("columns", JSONObject().put("type", "array").put("maxItems", DocumentWritePlan.MAX_TABLE_COLUMNS)
                                                        .put("items", JSONObject().put("type", "string").put("maxLength", DocumentWritePlan.MAX_CELL_CHARS))
                                                        .put("description", "Header row, left to right; table and sheets cells align to it."))
                                                    .put("rows", JSONObject().put("type", "array").put("maxItems", DocumentWritePlan.MAX_TABLE_ROWS)
                                                        .put("items", JSONObject().put("type", "array").put("items", JSONObject().put("type", "string").put("maxLength", DocumentWritePlan.MAX_CELL_CHARS)))
                                                        .put("description", "Rows are string arrays; uneven rows are padded."))
                                                    .put("path", imagePathSchema())
                                                    .put("width_mm", imageWidthSchema())
                                                    .put("alt", imageAltSchema()),
                                            ),
                                    ),
                            )
                            .put(
                                "slides",
                                JSONObject()
                                    .put("type", "array")
                                    .put("maxItems", DocumentWritePlan.MAX_SLIDES)
                                    .put("description", "Slides; used by pptx only.")
                                    .put(
                                        "items",
                                        JSONObject()
                                            .put("type", "object")
                                            .put(
                                                "properties",
                                                JSONObject()
                                                    .put("title", JSONObject().put("type", "string").put("maxLength", DocumentWritePlan.MAX_BLOCK_CHARS)
                                                        .put("description", "Slide title; when omitted, the first bullet is used."))
                                                    .put("subtitle", JSONObject().put("type", "string").put("maxLength", DocumentWritePlan.MAX_BLOCK_CHARS)
                                                        .put("description", "Slide subtitle."))
                                                    .put("bullets", JSONObject().put("type", "array").put("maxItems", DocumentWritePlan.MAX_LIST_ITEMS)
                                                        .put("items", JSONObject().put("type", "string").put("maxLength", DocumentWritePlan.MAX_BLOCK_CHARS))
                                                        .put("description", "Body bullets; when title comes from the first bullet, that bullet is not repeated."))
                                                    .put("notes", JSONObject().put("type", "string").put("maxLength", DocumentWritePlan.MAX_NOTES_CHARS)
                                                        .put("description", "Speaker notes."))
                                                    .put(
                                                        "image",
                                                        JSONObject()
                                                            .put("type", "object")
                                                            .put("properties", JSONObject()
                                                                .put("path", imagePathSchema())
                                                                .put("width_mm", imageWidthSchema())
                                                                .put("alt", imageAltSchema()))
                                                            .put("required", JSONArray(listOf("path")))
                                                            .put("description", "One image per slide; only path/width_mm/alt keys are allowed. Title, body and image share the body area; image scales to the remaining space."),
                                                    ),
                                            ),
                                    ),
                            )
                            .put(
                                "sheets",
                                JSONObject()
                                    .put("type", "array")
                                    .put("maxItems", DocumentWritePlan.MAX_SHEETS)
                                    .put("description", "Worksheets: used by xlsx, tables in docx/pdf, ignored by pptx. Names default to SheetN; invalid Excel characters become underscores; duplicates error.")
                                    .put(
                                        "items",
                                        JSONObject()
                                            .put("type", "object")
                                            .put(
                                                "properties",
                                                JSONObject()
                                                    .put("name", JSONObject().put("type", "string").put("maxLength", DocumentWritePlan.MAX_SHEET_NAME_CHARS)
                                                        .put("description", "Sheet name, unique within the document."))
                                                    .put("columns", JSONObject().put("type", "array").put("maxItems", DocumentWritePlan.MAX_TABLE_COLUMNS)
                                                        .put("items", JSONObject().put("type", "string").put("maxLength", DocumentWritePlan.MAX_CELL_CHARS))
                                                        .put("description", "Header row names; xlsx freezes this row when freeze_header is true."))
                                                    .put("rows", JSONObject().put("type", "array").put("maxItems", DocumentWritePlan.MAX_SHEET_ROWS)
                                                        .put("items", JSONObject().put("type", "array").put("items", JSONObject().put("type", "string").put("maxLength", DocumentWritePlan.MAX_CELL_CHARS)))
                                                        .put("description", "Data rows, each an array of strings, at most ${DocumentWritePlan.MAX_SHEET_ROWS} rows."))
                                                    .put("freeze_header", JSONObject().put("type", "boolean").put("default", true)
                                                        .put("description", "Whether to write the header row as a frozen header. Used by sheets only.")),
                                            ),
                                    ),
                            )
                            .put(
                                "page",
                                JSONObject()
                                    .put("type", "object")
                                    .put("description", "Page setup, applied to docx and pdf only: size is one of ${DocumentWritePlan.PAGE_SIZES.joinToString(", ")} (default a4), " +
                                        "margin_mm is ${DocumentWritePlan.MIN_MARGIN_MM}–${DocumentWritePlan.MAX_MARGIN_MM} millimetres " +
                                        "(default ${DocumentWritePlan.DEFAULT_MARGIN_MM} mm, clamped to the endpoints when out of range), and landscape is a boolean.")
                                    .put("properties", JSONObject()
                                        .put("size", JSONObject().put("type", "string").put("enum", JSONArray(DocumentWritePlan.PAGE_SIZES.sorted())))
                                        .put("margin_mm", JSONObject().put("type", "integer"))
                                        .put("landscape", JSONObject().put("type", "boolean"))),
                            )
                            .put("overwrite", JSONObject().put("type", "boolean").put("default", false)
                                .put("description", "Allow replacing an existing path; otherwise FILE_ALREADY_EXISTS leaves it untouched."))
                            .put("environment", JSONObject().put("type", "string").put("enum", JSONArray(listOf("android", "linux")))
                                .put("description", "Environment that path belongs to, default android; pass linux explicitly when reading or writing a path inside the Linux environment."))
                            .put("terminal_profile_id", JSONObject().put("type", "string").put("maxLength", 128)
                                .put("description", "Optional active terminal profile; its environment, rootfs and owner/generation remain authoritative."))
                            .put("identity", AgentIdentitySchema.json(AgentIdentitySchema.commandIdentities))
                            .put("cwd", JSONObject().put("type", "string").put("maxLength", 4_096)
                                .put("description", "Optional working directory used as the base when path is relative; when omitted, the current environment's default workspace is used.")),
                    )
                    .put("required", JSONArray(listOf("path"))),
            ),
        )
        tools.put(
            AgentToolSchema.function(
                name = "edit_document",
                description = "Edit an existing .docx/.pptx/.xlsx in place; never creates files. Format is detected from package contents. Replacements alter text nodes and preserve other entries; supported parts are docx body/headers/footers/notes/comments, pptx masters/layouts/slides/notes, and xlsx strings/cells/comments. Master/layout edits affect every page using them. old_text must exactly match one text element; multiple matches reject unless all=true. No match, overlap, missing new_text or unchanged text return errors; empty new_text deletes. dry_run writes nothing. Limits are ${DocumentEditPlan.MAX_EDITS} edits, ${DocumentEditPlan.MAX_MATCH_CHARS} chars/match, ${DocumentEditPlan.MAX_TOTAL_CHARS} total, ${DocumentEditPlan.MAX_INPUT_BYTES / 1024 / 1024} MiB input; output cap matches write_document. The full source must be read first; original digest/version reject concurrent changes. Chunked writes are not atomic; failures report restore status. Readback may be unverified. Path and identity follow file tools.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "path",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", 4_096)
                                    .put("description", "An existing document: absolute filesystem path, or a path relative to cwd; content URIs and doc URIs are not accepted."),
                            )
                            .put(
                                "edits",
                                JSONObject()
                                    .put("type", "array")
                                    .put("minItems", 1)
                                    .put("maxItems", DocumentEditPlan.MAX_EDITS)
                                    .put("description", "Replacements applied in list order; they must not overlap (a matching segment inside another's old or new text returns EDIT_OVERLAPPING_MATCHES).")
                                    .put(
                                        "items",
                                        JSONObject()
                                            .put("type", "object")
                                            .put(
                                                "properties",
                                                JSONObject()
                                                    .put("old_text", JSONObject().put("type", "string").put("maxLength", DocumentEditPlan.MAX_MATCH_CHARS)
                                                        .put("description", "Original text to replace; it matches only when equal character for character to the text of a single text element in the package. Must not be an empty string."))
                                                    .put("new_text", JSONObject().put("type", "string").put("maxLength", DocumentEditPlan.MAX_MATCH_CHARS)
                                                        .put("description", "New text to put in place; an empty string deletes the old_text segment. This key is required."))
                                                    .put("all", JSONObject().put("type", "boolean").put("default", false)
                                                        .put("description", "Whether to change every match. When false and the document has more than one match, the whole call is rejected.")),
                                            ),
                                    ),
                            )
                            .put("dry_run", JSONObject().put("type", "boolean").put("default", false)
                                .put("description", "Only count matches and assemble the rewritten package; nothing is written and this file is not changed."))
                            .put("environment", JSONObject().put("type", "string").put("enum", JSONArray(listOf("android", "linux")))
                                .put("description", "Environment that path belongs to, default android; pass linux explicitly when editing a path inside the Linux environment."))
                            .put("terminal_profile_id", JSONObject().put("type", "string").put("maxLength", 128)
                                .put("description", "Optional active terminal profile; its environment, rootfs and owner/generation remain authoritative."))
                            .put("identity", AgentIdentitySchema.json(AgentIdentitySchema.commandIdentities))
                            .put("cwd", JSONObject().put("type", "string").put("maxLength", 4_096)
                                .put("description", "Optional working directory used as the base when path is relative; when omitted, the current environment's default workspace is used.")),
                    )
                    .put("required", JSONArray(listOf("path", "edits"))),
            ),
        )
    }

    // 图片三键只在这一处定义：blocks 里 type=image 的条目与 slides[].image 用的是同一套字段与同一套上限，
    // 两处各写一份就会出现「说明里的上限和报错的上限不是同一个数」。
    private fun imagePathSchema(): JSONObject =
        JSONObject()
            .put("type", "string")
            .put("maxLength", 4_096)
            .put(
                "description",
                "Absolute filesystem path of the image; content and doc URIs are not accepted. Read through the same file channel and access boundary as path. " +
                    "Allowed formats are ${ImageFormat.ALLOWED_LABELS}; a format not recognized from the byte header returns WRITE_IMAGE_FORMAT_UNSUPPORTED, naming the family it recognized.",
            )

    private fun imageWidthSchema(): JSONObject =
        JSONObject()
            .put("type", "integer")
            .put("minimum", DocumentImagePlan.MIN_WIDTH_MM)
            .put(
                "description",
                "Display width in millimetres; height follows the aspect ratio. Omitted, the natural size is computed from pixels at 96 DPI; " +
                    "a width wider than the body width is narrowed. images_placed gives the width_mm/height_mm actually used.",
            )

    private fun imageAltSchema(): JSONObject =
        JSONObject()
            .put("type", "string")
            .put("maxLength", DocumentImagePlan.MAX_ALT_CHARS)
            .put(
                "description",
                "Alternative text. docx and pptx write it into the image description property; pdf has nowhere to store it. It counts toward the body character total.",
            )
}
