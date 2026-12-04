package com.aiassistant.actions

/**
 * commit prompt 模板拆分。
 *
 * 模板中的 `{diff}` 是 diff 内容占位符。拆分时把占位符前后的指令文本放进 system，
 * diff 本身放进 user，让模型区分「指令」和「数据」，降低 diff 里的文本被当成指令执行的概率。
 */
object CommitPromptSupport {

    const val DIFF_PLACEHOLDER = "{diff}"

    /**
     * @param template 用户自定义模板或默认模板
     * @param fallbackTemplate 拆分后指令为空时使用的默认模板（本身也允许含占位符）
     * @param diffText diff 数据，原样放入 user
     * @return system 指令与 user 数据；两者都不会残留 `{diff}` 占位符
     */
    fun split(template: String, fallbackTemplate: String, diffText: String): Pair<String, String> {
        val before = template.substringBefore(DIFF_PLACEHOLDER)
        val after = template.substringAfter(DIFF_PLACEHOLDER, "")
        val system = (before + after).replace(DIFF_PLACEHOLDER, "").trim()
        val effectiveSystem = system.ifBlank {
            // 回退模板同样要移除占位符，否则 system 里会出现字面量 {diff}
            fallbackTemplate.replace(DIFF_PLACEHOLDER, "").trim()
        }
        return Pair(effectiveSystem, diffText)
    }
}
