package io.github.mangi.eta.agent.mcp

/**
 * stdio 传输的命令行切分。
 *
 * 只切分，不展开：不做变量替换、不做命令替换、不认通配符，切出来的 argv 直接交给内核执行，
 * 设置页里写的这一行不会再被第二个 shell 重新解释一次。
 */
internal object McpCommandLine {
    const val MAX_COMMAND_CHARS = 2_000
    const val MAX_ARGUMENTS = 64
    const val MAX_ENVIRONMENT_ENTRIES = 32
    const val MAX_ENVIRONMENT_VALUE_CHARS = 4_096

    /** 空白分词；`'…'` 与 `"…"` 各自成段，单引号外的反斜杠转义下一个字符。 */
    fun split(raw: String): List<String> {
        require(raw.length <= MAX_COMMAND_CHARS) { "MCP 启动命令过长" }
        val argv = mutableListOf<String>()
        val token = StringBuilder()
        var quote: Char? = null
        var started = false
        var index = 0
        while (index < raw.length) {
            val char = raw[index]
            when {
                quote == null && char == '\\' && index + 1 < raw.length -> {
                    token.append(raw[index + 1])
                    started = true
                    index += 2
                    continue
                }
                quote == null && (char == '\'' || char == '"') -> {
                    quote = char
                    started = true
                }
                quote != null && char == quote -> quote = null
                quote == null && char.isWhitespace() -> {
                    if (started) {
                        argv += token.toString()
                        token.setLength(0)
                        started = false
                    }
                }
                else -> {
                    token.append(char)
                    started = true
                }
            }
            index++
        }
        require(quote == null) { "MCP 启动命令的引号没有闭合" }
        if (started) argv += token.toString()
        require(argv.isNotEmpty()) { "MCP 启动命令不能为空" }
        require(argv.size <= MAX_ARGUMENTS) { "MCP 启动命令参数过多" }
        require(argv.none { it.isEmpty() }) { "MCP 启动命令有空参数" }
        return argv
    }

    /** 校验整行并返回去首尾空白的原值，供设置页在落库前挡住明显不合法的配置。 */
    fun normalize(raw: String): String {
        split(raw)
        return raw.trim()
    }

    /** 把 argv 逐段单引号包裹后拼回 shell 片段，段内不含任何未加引号的原文。 */
    fun toShellWords(argv: List<String>): String = argv.joinToString(" ") { word ->
        "'" + word.replace("'", "'\\''") + "'"
    }

    /** 环境变量名按 POSIX 惯例限制，避免把整段 shell 语法写进键名。 */
    fun validEnvironmentName(name: String): Boolean =
        name.length in 1..128 &&
            (name.first().isLetter() || name.first() == '_') &&
            name.all { it.isLetterOrDigit() || it == '_' }

    /**
     * 解析设置页里逐行写下的 `KEY=VALUE`：空行忽略，值的首尾空白不计入，
     * 值为空表示删除该变量，同名只允许出现一次。
     */
    fun parseEnvironment(raw: String): Map<String, String> {
        val entries = linkedMapOf<String, String>()
        raw.lineSequence().forEach { line ->
            if (line.isBlank()) return@forEach
            val separator = line.indexOf('=')
            require(separator > 0) { "MCP 环境变量每行需要写成 KEY=VALUE" }
            val name = line.substring(0, separator).trim()
            require(validEnvironmentName(name)) { "MCP 环境变量名不合法：$name" }
            val value = line.substring(separator + 1).trim()
            if (value.isEmpty()) return@forEach
            require(value.length <= MAX_ENVIRONMENT_VALUE_CHARS) { "MCP 环境变量的值过长" }
            require(name !in entries) { "MCP 环境变量名重复：$name" }
            entries[name] = value
        }
        require(entries.size <= MAX_ENVIRONMENT_ENTRIES) { "MCP 环境变量条数过多" }
        return entries
    }

    /**
     * 目录模板要求、用户却留空或删掉的变量名。
     *
     * [parseEnvironment] 把空值当成“删除该变量”，所以模板本身解析出来是空表；
     * 这里只取键名，再逐项核对用户当前填写的值。[optional] 里的键照样预填给用户，
     * 但留空不算缺失（登录态 Cookie、自有应用资料等可选变量）。
     */
    fun missingTemplateValues(
        environment: Map<String, String>,
        template: String,
        optional: String = "",
    ): List<String> {
        val optionalKeys = optional.lineSequence()
            .map { it.substringBefore('=').trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        return template.lineSequence()
            .filter { it.isNotBlank() }
            .map { it.substringBefore('=').trim() }
            .filter { it.isNotEmpty() && it !in optionalKeys && environment[it].isNullOrBlank() }
            .toList()
    }

    /** 把已保存的环境变量还原成设置页的逐行写法，按键名排序保证同一配置每次长得一样。 */
    fun toEnvironmentText(entries: Map<String, String>): String =
        entries.entries.sortedBy { it.key }
            .joinToString("\n") { "${it.key}=${it.value}" }
}
