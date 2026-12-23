package io.github.mangi.eta.core

/**
 * 内容超出预算时的唯一写法：留下前 [maxChars] 字，并把被掐掉的长度点名报出来。
 *
 * 审批弹窗、通知栏出口、浏览器对话框、MCP 工具目录读的都是同一份字符串。这些位置没有续读游标，
 * 被截的那一截拿不回来；不报数就等于让读者把前缀当成全文——用户会批准一条他没读完的命令，
 * 模型会按半句说明调用工具。
 */
internal fun String.boundedAt(maxChars: Int): String =
    if (length <= maxChars) this else take(maxChars) + "…（此处显示前 $maxChars 字，共 $length 字）"
