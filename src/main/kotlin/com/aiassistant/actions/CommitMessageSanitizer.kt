package com.aiassistant.actions

/**
 * 模型输出的 commit message 清洗器。
 *
 * 生成结果是流式原样写入提交框的，模型可能带出前言、代码围栏、多个候选、
 * 引号包裹等杂质。prompt 的输出契约只能降低出现概率，这里提供确定性的兜底清洗。
 *
 * 设计说明：
 * - 保留「subject + 空行 + body」结构。body 用来解释**为什么这么改**（动机、要解决的问题、
 *   影响），是提交信息的有效组成部分，不能像前言一样被丢弃。
 * - 优先选第一条符合 Conventional Commits 的行作为 subject；找不到（例如 merge message）时
 *   退化为第一条有效行，而不是强行拼一个类型前缀。
 * - subject 之后再出现一条符合规范的行，说明模型给了多个候选，正文在那里截断。
 * - 完全提取不到内容时返回空字符串，由调用方决定回退策略（通常是保留原始输出），
 *   避免把用户提交框清空。
 */
object CommitMessageSanitizer {

    /** Conventional Commits 的 subject 惯例长度上限（字符） */
    const val DEFAULT_MAX_SUBJECT_LENGTH = 72

    /** 正文最多保留的行数，防止模型把 diff 逐行复述成冗长正文 */
    const val MAX_BODY_LINES = 12

    private val typePattern = Regex(
        "^(feat|fix|refactor|perf|docs|style|test|build|ci|chore|revert)(\\([^)]+\\))?!?:\\s*\\S.*",
        RegexOption.IGNORE_CASE
    )

    /** 列表序号或符号，例如 "1."、"2)"、"-"、"*" */
    private val listMarkerPattern = Regex("^(?:[-*•]|\\d+[.)])\\s+")

    /** 成对包裹符号：引号、反引号、markdown 加粗 */
    private val wrappingPairs = listOf(
        "**" to "**",
        "__" to "__",
        "\"" to "\"",
        "'" to "'",
        "`" to "`",
        "“" to "”",
        "‘" to "’",
        "「" to "」",
        "『" to "』"
    )

    private val sentenceEndings = charArrayOf('。', '.')
    private val boundaryChars = charArrayOf(' ', '，', '、', ',', '；', ';')

    /**
     * 清洗模型原始输出，返回可直接提交的 message（subject + 可选的 body）。
     *
     * @param raw 模型完整输出（可能包含前言、围栏、多个候选）
     * @param maxSubjectLength subject 最大字符数，超出时优先在标点或空格处断开；不影响 body
     * @return 清洗后的 message；无法提取任何内容时返回空字符串
     */
    fun sanitize(raw: String, maxSubjectLength: Int = DEFAULT_MAX_SUBJECT_LENGTH): String {
        if (raw.isBlank()) return ""

        // 围栏行整行丢弃；空行必须保留，它是 subject 与 body 的分界
        val lines = raw.lines()
            .map { it.trim() }
            .filter { !it.startsWith("```") && !it.startsWith("~~~") }

        val conventionalIndex = lines.indexOfFirst {
            val candidate = normalizeSubject(it)
            candidate.isNotEmpty() && typePattern.matches(candidate)
        }
        val subjectIndex =
            if (conventionalIndex >= 0) conventionalIndex else lines.indexOfFirst {
                normalizeSubject(
                    it
                ).isNotEmpty()
            }
        if (subjectIndex < 0) return ""

        val subject = truncateAtBoundary(
            normalizeSubject(lines[subjectIndex]).trimEnd(*sentenceEndings),
            maxSubjectLength
        )
        if (subject.isEmpty()) return ""

        val body = extractBody(lines.drop(subjectIndex + 1))
        return if (body.isEmpty()) subject else "$subject\n\n$body"
    }

    /** subject 归一化：去掉列表序号与成对包裹符号，例如 "1. **fix: xxx**" → "fix: xxx" */
    private fun normalizeSubject(line: String): String =
        unwrap(line.replace(listMarkerPattern, "")).trim()

    /**
     * 提取 subject 之后的正文（为什么这么改、有什么影响）。
     *
     * - 再出现一条符合 Conventional Commits 的行 → 视为下一个候选答案，正文到此为止
     * - 正文里的列表符号（"- "）是有效排版，保留；成对引号、加粗仍去掉
     * - 前导空行丢弃、连续空行折叠、末尾空行去掉，由调用方统一补一个空行分隔
     * - 最多保留 [MAX_BODY_LINES] 行
     */
    private fun extractBody(lines: List<String>): String {
        val bodyLines = mutableListOf<String>()
        for (line in lines) {
            if (line.isNotEmpty() && typePattern.matches(normalizeSubject(line))) break
            if (line.isEmpty()) {
                // 前导空行与连续空行都不进正文
                if (bodyLines.isEmpty() || bodyLines.last().isEmpty()) continue
                bodyLines.add("")
            } else {
                bodyLines.add(unwrap(line))
            }
            if (bodyLines.size >= MAX_BODY_LINES) break
        }
        while (bodyLines.lastOrNull()?.isEmpty() == true) bodyLines.removeAt(bodyLines.lastIndex)
        return bodyLines.joinToString("\n").trim()
    }

    /** 去掉一组成对包裹符号，例如 "**fix: xxx**" → "fix: xxx" */
    private fun unwrap(text: String): String {
        for ((open, close) in wrappingPairs) {
            if (text.length > open.length + close.length &&
                text.startsWith(open) && text.endsWith(close)
            ) {
                return text.removePrefix(open).removeSuffix(close).trim()
            }
        }
        return text
    }

    /**
     * 超长截断。优先在标点或空格处断开，避免从词语中间切一刀；
     * 断点太靠前（不足上限一半）时退化为硬截断，保证长度一定受控。
     */
    private fun truncateAtBoundary(text: String, maxLength: Int): String {
        if (maxLength <= 0 || text.length <= maxLength) return text
        val window = text.take(maxLength)
        val cutAt = window.indexOfLast { it in boundaryChars }
        val truncated = if (cutAt > maxLength / 2) window.take(cutAt) else window
        return truncated.trimEnd(*sentenceEndings).trimEnd(*boundaryChars)
    }
}
