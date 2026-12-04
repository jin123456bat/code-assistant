package com.aiassistant.actions

/**
 * 模型输出的 commit message 清洗器。
 *
 * 生成结果是流式原样写入提交框的，模型可能带出前言、代码围栏、多个候选、
 * 引号包裹等杂质。prompt 的输出契约只能降低出现概率，这里提供确定性的兜底清洗。
 *
 * 设计说明：
 * - 只保留一行 subject。正文、解释、候选列表都会被丢弃，避免把说明文字提交进历史。
 * - 优先选第一条符合 Conventional Commits 的行；找不到（例如 merge message）时
 *   退化为第一条有效行，而不是强行拼一个类型前缀。
 * - 完全提取不到内容时返回空字符串，由调用方决定回退策略（通常是保留原始输出），
 *   避免把用户提交框清空。
 */
object CommitMessageSanitizer {

    /** Conventional Commits 的 subject 惯例长度上限（字符） */
    const val DEFAULT_MAX_SUBJECT_LENGTH = 72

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
     * 清洗模型原始输出，返回可直接提交的单行 message。
     *
     * @param raw 模型完整输出（可能包含前言、围栏、正文）
     * @param maxSubjectLength subject 最大字符数，超出时优先在标点或空格处断开
     * @return 清洗后的 message；无法提取任何内容时返回空字符串
     */
    fun sanitize(raw: String, maxSubjectLength: Int = DEFAULT_MAX_SUBJECT_LENGTH): String {
        if (raw.isBlank()) return ""

        val candidates = raw.lines()
            .map { it.trim() }
            // 围栏行整行丢弃，围栏内的内容保留参与后续匹配
            .filter { it.isNotEmpty() && !it.startsWith("```") && !it.startsWith("~~~") }
            .map { unwrap(it.replace(listMarkerPattern, "")) }
            .filter { it.isNotEmpty() }

        if (candidates.isEmpty()) return ""

        val subject = candidates.firstOrNull { typePattern.matches(it) } ?: candidates.first()
        return truncateAtBoundary(subject.trim().trimEnd(*sentenceEndings), maxSubjectLength)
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
