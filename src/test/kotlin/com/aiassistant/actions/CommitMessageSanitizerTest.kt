package com.aiassistant.actions

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * commit message 输出清洗测试。
 *
 * 背景：模型输出会原样流式写入提交框，中文 prompt 未约束"只输出 message"时，
 * 容易带出前言、代码围栏、多个候选、引号包裹等杂质。
 */
class CommitMessageSanitizerTest {

    @Test
    fun `规范单行输入原样保留`() {
        assertEquals(
            "fix(agent): 解决图片工具执行问题",
            CommitMessageSanitizer.sanitize("fix(agent): 解决图片工具执行问题")
        )
    }

    @Test
    fun `首尾空白被去除`() {
        assertEquals(
            "fix: 修复空指针",
            CommitMessageSanitizer.sanitize("\n\n  fix: 修复空指针  \n\n")
        )
    }

    @Test
    fun `破坏性变更标记被保留`() {
        assertEquals(
            "feat(api)!: 移除旧版登录接口",
            CommitMessageSanitizer.sanitize("feat(api)!: 移除旧版登录接口")
        )
    }

    @Test
    fun `去掉代码围栏和语言标记`() {
        val raw = "```text\nfix: 修复空指针\n```"
        assertEquals("fix: 修复空指针", CommitMessageSanitizer.sanitize(raw))
    }

    @Test
    fun `跳过中文前言取规范行`() {
        val raw = "好的，以下是根据 diff 生成的 commit message：\nfix: 修复空指针"
        assertEquals("fix: 修复空指针", CommitMessageSanitizer.sanitize(raw))
    }

    @Test
    fun `跳过英文前言取规范行`() {
        val raw = "Here is the commit message:\nfix: resolve null pointer"
        assertEquals("fix: resolve null pointer", CommitMessageSanitizer.sanitize(raw))
    }

    @Test
    fun `多个候选时取第一条并去掉序号`() {
        val raw = "以下是两个候选：\n1. fix: 修复空指针\n2. feat: 新增重试机制"
        assertEquals("fix: 修复空指针", CommitMessageSanitizer.sanitize(raw))
    }

    @Test
    fun `去掉列表符号前缀`() {
        assertEquals("fix: 修复空指针", CommitMessageSanitizer.sanitize("- fix: 修复空指针"))
    }

    @Test
    fun `去掉成对中文引号`() {
        assertEquals("fix: 修复空指针", CommitMessageSanitizer.sanitize("“fix: 修复空指针”"))
    }

    @Test
    fun `去掉成对反引号`() {
        assertEquals("fix: 修复空指针", CommitMessageSanitizer.sanitize("`fix: 修复空指针`"))
    }

    @Test
    fun `去掉加粗标记后再识别类型`() {
        assertEquals("fix: 修复空指针", CommitMessageSanitizer.sanitize("**fix: 修复空指针**"))
    }

    @Test
    fun `去掉结尾中文句号`() {
        assertEquals("fix: 修复空指针", CommitMessageSanitizer.sanitize("fix: 修复空指针。"))
    }

    @Test
    fun `保留解释修改原因的正文`() {
        val raw = "fix: 修复空指针\n\n这次修改主要是在判空之后提前返回，避免后续解引用失败。"
        assertEquals(
            "fix: 修复空指针\n\n这次修改主要是在判空之后提前返回，避免后续解引用失败。",
            CommitMessageSanitizer.sanitize(raw)
        )
    }

    @Test
    fun `正文中的要点列表符号被保留`() {
        val raw = "refactor(agent): 按勾选文件生成提交信息\n\n" +
                "- 旧实现取的是默认变更列表，勾选项形同虚设\n" +
                "- 改用提交工作流的 includedChanges，与实际提交范围一致"
        assertEquals(raw, CommitMessageSanitizer.sanitize(raw))
    }

    @Test
    fun `标题与正文之间只保留一个空行`() {
        val raw = "fix: 修复空指针\n\n\n\n避免后续解引用失败"
        assertEquals("fix: 修复空指针\n\n避免后续解引用失败", CommitMessageSanitizer.sanitize(raw))
    }

    @Test
    fun `正文紧跟标题时补一个空行`() {
        val raw = "fix: 修复空指针\n避免后续解引用失败"
        assertEquals("fix: 修复空指针\n\n避免后续解引用失败", CommitMessageSanitizer.sanitize(raw))
    }

    @Test
    fun `多个候选时只保留第一个候选的标题和正文`() {
        val raw = "1. fix: 修复空指针\n\n判空后提前返回，避免解引用失败\n\n" +
                "2. feat: 新增重试机制\n\n网络抖动时自动重试"
        assertEquals(
            "fix: 修复空指针\n\n判空后提前返回，避免解引用失败",
            CommitMessageSanitizer.sanitize(raw)
        )
    }

    @Test
    fun `前言和围栏被去掉且正文保留`() {
        val raw =
            "好的，以下是生成的 commit message：\n```text\nfix: 修复空指针\n\n避免解引用失败\n```"
        assertEquals("fix: 修复空指针\n\n避免解引用失败", CommitMessageSanitizer.sanitize(raw))
    }

    @Test
    fun `正文超过行数上限被截断`() {
        val body = (1..30).joinToString("\n") { "第 $it 行原因说明" }
        val result = CommitMessageSanitizer.sanitize("fix: 修复空指针\n\n$body")
        val bodyLineCount = result.lines().drop(2).size
        assertTrue(
            bodyLineCount <= CommitMessageSanitizer.MAX_BODY_LINES,
            "正文行数 $bodyLineCount 不应超过 ${CommitMessageSanitizer.MAX_BODY_LINES}"
        )
        assertTrue(result.startsWith("fix: 修复空指针\n\n第 1 行原因说明"))
    }

    @Test
    fun `标题超长截断不影响正文`() {
        val raw = "fix: " + "修复提交信息生成逻辑".repeat(20) + "\n\n避免提交信息丢失修改原因"
        val result = CommitMessageSanitizer.sanitize(raw)
        val lines = result.lines()
        assertTrue(lines.first().length <= 72, "标题长度 ${lines.first().length} 不应超过 72")
        assertEquals("避免提交信息丢失修改原因", lines.last())
    }

    @Test
    fun `非规范输出退化为第一条有效行并保留正文`() {
        val raw = "Merge branch 'agent' into master\n\n合并 agent 分支"
        assertEquals(raw, CommitMessageSanitizer.sanitize(raw))
    }

    @Test
    fun `超长 subject 被截断到上限内`() {
        val raw = "fix: " + "修复提交信息生成逻辑".repeat(20)
        val result = CommitMessageSanitizer.sanitize(raw)
        assertTrue(result.length <= 72, "截断后长度 ${result.length} 不应超过 72")
        assertTrue(result.startsWith("fix: "), "截断不应破坏类型前缀")
    }

    @Test
    fun `超长 subject 优先在标点处断开`() {
        val description =
            "修复提交信息生成时的截断逻辑，并且补充单元测试覆盖边界情况，避免输出过长的提交信息影响阅读体验"
        val result = CommitMessageSanitizer.sanitize("fix: $description", maxSubjectLength = 30)
        assertTrue(result.length <= 30, "截断后长度 ${result.length} 不应超过 30")
        assertTrue(result.endsWith("逻辑"), "应在逗号处断开，实际为：$result")
    }

    @Test
    fun `自定义长度上限生效`() {
        val raw = "fix: " + "a".repeat(100)
        assertTrue(CommitMessageSanitizer.sanitize(raw, maxSubjectLength = 20).length <= 20)
    }

    @Test
    fun `未超长的 subject 不被截断`() {
        val raw = "fix: 修复提交信息生成时的截断逻辑"
        assertEquals(raw, CommitMessageSanitizer.sanitize(raw))
    }

    @Test
    fun `空输入返回空字符串`() {
        assertEquals("", CommitMessageSanitizer.sanitize(""))
    }

    @Test
    fun `只有围栏时返回空字符串由调用方回退`() {
        assertEquals("", CommitMessageSanitizer.sanitize("```\n```"))
    }
}
