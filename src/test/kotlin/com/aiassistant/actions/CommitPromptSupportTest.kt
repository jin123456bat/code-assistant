package com.aiassistant.actions

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * prompt 模板拆分测试。
 *
 * 模板被拆成 system（指令）+ user（diff 数据）两个角色，
 * 拆分后 system 中不应残留 {diff} 占位符。
 */
class CommitPromptSupportTest {

    @Test
    fun `占位符前后的指令都被保留在 system 中`() {
        val (system, user) = CommitPromptSupport.split(
            template = "生成 commit message。\n\n{diff}\n\n要求：使用中文。",
            fallbackTemplate = "fallback",
            diffText = "DIFF_CONTENT"
        )
        assertTrue(system.contains("生成 commit message。"))
        assertTrue(system.contains("要求：使用中文。"))
        assertEquals("DIFF_CONTENT", user)
    }

    @Test
    fun `system 中不残留占位符`() {
        val (system, _) = CommitPromptSupport.split(
            template = "生成 commit message。\n{diff}\n要求：使用中文。",
            fallbackTemplate = "fallback",
            diffText = "DIFF_CONTENT"
        )
        assertFalse(system.contains("{diff}"), "system 不应包含 {diff} 占位符")
    }

    @Test
    fun `diff 内容只出现在 user 中`() {
        val (system, user) = CommitPromptSupport.split(
            template = "生成 commit message。{diff}",
            fallbackTemplate = "fallback",
            diffText = "DIFF_CONTENT"
        )
        assertFalse(system.contains("DIFF_CONTENT"))
        assertEquals("DIFF_CONTENT", user)
    }

    @Test
    fun `模板只有占位符时回退到默认指令且不含占位符`() {
        val (system, user) = CommitPromptSupport.split(
            template = "{diff}",
            fallbackTemplate = "默认指令\n{diff}\n默认要求",
            diffText = "DIFF_CONTENT"
        )
        assertTrue(system.contains("默认指令"))
        assertTrue(system.contains("默认要求"))
        assertFalse(system.contains("{diff}"), "回退模板中的占位符也必须被移除")
        assertEquals("DIFF_CONTENT", user)
    }

    @Test
    fun `模板不含占位符时作为完整指令使用`() {
        val (system, user) = CommitPromptSupport.split(
            template = "生成中文 commit message，只输出一行。",
            fallbackTemplate = "fallback",
            diffText = "DIFF_CONTENT"
        )
        assertEquals("生成中文 commit message，只输出一行。", system)
        assertEquals("DIFF_CONTENT", user)
    }

    @Test
    fun `占位符出现多次时只替换第一处其余被移除`() {
        val (system, _) = CommitPromptSupport.split(
            template = "指令一{diff}指令二{diff}指令三",
            fallbackTemplate = "fallback",
            diffText = "DIFF_CONTENT"
        )
        assertFalse(system.contains("{diff}"))
        assertTrue(system.contains("指令一"))
        assertTrue(system.contains("指令三"))
    }
}
