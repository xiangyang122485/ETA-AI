package io.github.mangi.eta.ui.screens.mcp

import android.content.Context

/** 目录条目对外展示用的名称、说明与分类；内置条目读字符串资源，插件条目读自带文本。 */
internal fun McpConnectorEntry.displayName(context: Context): String =
    name.ifBlank {
        nameRes?.let { runCatching { context.getString(it) }.getOrNull() }.orEmpty()
    }.ifBlank { id }

internal fun McpConnectorEntry.displayDescription(context: Context): String =
    description.ifBlank {
        descriptionRes?.let { runCatching { context.getString(it) }.getOrNull() }.orEmpty()
    }

internal fun McpConnectorEntry.displayCategory(context: Context): String =
    runCatching { context.getString(category.labelRes) }.getOrElse { category.name }