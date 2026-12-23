package io.github.mangi.eta.agent.tool

import android.content.Context
import android.os.SystemClock
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.media.AgentImageCodec
import io.github.mangi.eta.agent.media.MAX_AGENT_IMAGE_BYTES
import io.github.mangi.eta.agent.media.MediaSourceKind
import io.github.mangi.eta.agent.media.MediaSourceStager
import io.github.mangi.eta.agent.media.StageFailure
import io.github.mangi.eta.agent.media.StageOutcome
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.core.AgentLogger
import io.github.mangi.eta.core.AndroidAgentLogger
import org.json.JSONObject

/** 读取用户已明确指定的单张图片，并以临时视觉附件交给当前模型回合。 */
internal class AgentImageTools(
    private val context: Context,
    root: BoundedRootCommandExecutor,
    private val rootAvailable: () -> Boolean = { RootAccess.isGranted },
    private val logger: AgentLogger = AndroidAgentLogger,
) {
    private val stager = MediaSourceStager(context, root, rootAvailable, logger)

    fun readImage(args: JSONObject): AgentModelClient.ToolResult {
        val source = args.getString("path").removePrefix("file://")
        val sourceKind = when {
            source.startsWith("content://") -> MediaSourceKind.ContentUri
            source.startsWith("/") && !source.contains('\u0000') -> MediaSourceKind.File
            else -> return sensitive(
                error("IMAGE_PATH_DENIED", "图片路径必须是绝对路径、file URI 或已授权的 content URI"),
            )
        }
        val startedAt = SystemClock.elapsedRealtime()
        return when (val outcome = stager.stage(
            source = source,
            kind = sourceKind,
            temporaryPrefix = TEMPORARY_PREFIX,
            temporarySuffix = ".img",
            // 图片按字节解码，交给解码器之前先有一份自己能读的副本；原位读省下的是复制，不是解码。
            allowInPlace = false,
            maxCopyBytes = MAX_IMAGE_FILE_BYTES,
        )) {
            is StageOutcome.Failed -> sensitive(stageFailure(outcome.reason))
            is StageOutcome.Ready -> {
                val staged = outcome.staged
                try {
                    val file = staged.file
                        ?: return sensitive(error("IMAGE_UNAVAILABLE", "图片读取失败"))
                    val image = AgentImageCodec.fromToolFile(
                        file = file,
                        source = "tool_read_image",
                    )
                    if (image == null) {
                        logger.info(
                            "Agent read_image stage=${staged.route} outcome=undecodable " +
                                "bytes=${file.length()} ms=${SystemClock.elapsedRealtime() - startedAt}",
                        )
                        sensitive(error("IMAGE_UNSUPPORTED", "文件不是可识别的图片"))
                    } else {
                        logger.info(
                            "Agent read_image stage=${staged.route} outcome=ok " +
                                "bytes=${file.length()} ms=${SystemClock.elapsedRealtime() - startedAt}",
                        )
                        sensitive(
                            content = JSONObject()
                                .put("ok", true)
                                .put("tool", "read_image")
                                .put("path", source)
                                .put("image_attached", true)
                                .toString(),
                            images = listOf(image),
                        )
                    }
                } finally {
                    staged.temporaryFile?.delete()
                }
            }
        }
    }

    private fun stageFailure(reason: StageFailure): String {
        logger.info("Agent read_image stage=channel outcome=failed reason=${reason.name}")
        return when (reason) {
            StageFailure.TemporaryFileFailed ->
                error("IMAGE_TEMPORARY_FILE_FAILED", "无法创建图片临时文件")
            StageFailure.NoReadableRoute ->
                error("IMAGE_ACCESS_DENIED", "Eta 无法读取此图片；请先通过文件选择器导入或授予读取权限")
            StageFailure.SourceMissing ->
                error("IMAGE_SOURCE_UNAVAILABLE", "图片源文件不存在或当前不可读")
            StageFailure.TooLarge ->
                error("IMAGE_TOO_LARGE", "图片超过大小限制")
            StageFailure.StageFailed ->
                error("IMAGE_STAGE_FAILED", "特权执行通道无法将图片复制到 Eta 临时缓存")
            StageFailure.Unreadable ->
                error("IMAGE_UNAVAILABLE", "图片读取失败")
        }
    }

    private fun error(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("message", message).toString()

    private fun sensitive(
        content: String,
        images: List<AgentModelClient.ModelImage> = emptyList(),
    ) = AgentModelClient.ToolResult(content = content, images = images, sensitive = true)

    private companion object {
        const val TEMPORARY_PREFIX = "eta-read-image-"

        val MAX_IMAGE_FILE_BYTES = MAX_AGENT_IMAGE_BYTES.toLong()
    }
}
