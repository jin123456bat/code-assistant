package com.aiassistant

import com.aiassistant.util.OkioWatchdogCleaner
import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import javax.swing.SwingUtilities

@Service(Service.Level.APP)
class AppSettingsService : Disposable {

    private val credentialAttributes = CredentialAttributes("$SERVICE_NAME.API_KEY")
    @Volatile
    private var cachedApiKey: String? = null
    @Volatile
    private var apiKeyLoaded = false

    companion object {
        private const val SERVICE_NAME = "AI_Coding_Assistant"
        private const val MODEL_KEY = "$SERVICE_NAME.MODEL"
        private const val PROMPT_KEY = "$SERVICE_NAME.PROMPT"
        private const val COMPLETION_ENABLED_KEY = "$SERVICE_NAME.COMPLETION.ENABLED"
        private const val COMPLETION_MAX_TOKENS_KEY = "$SERVICE_NAME.COMPLETION.MAX_TOKENS"
        private const val AGENT_MAX_LOOPS_KEY = "$SERVICE_NAME.AGENT.MAX_LOOPS"
        private const val AGENT_MAX_CONCURRENCY_KEY = "$SERVICE_NAME.AGENT.MAX_CONCURRENCY"
        private const val COMMIT_ENABLED_KEY = "$SERVICE_NAME.COMMIT.ENABLED"
        private const val FIXED_MODEL = "deepseek-v4-pro"
        val AVAILABLE_MODELS = listOf(
            FIXED_MODEL to "DeepSeek V4 Pro"
        )

        // 输出契约与 CommitMessageSanitizer 保持一致：subject + 空行 + body，
        // body 解释「为什么这么改」；破坏性变更用 ! 标记，影响写在 body 里
        val DEFAULT_COMMIT_PROMPT_ZH =
            """请基于 user 消息中的 git diff，生成一条符合 Conventional Commits 规范的 commit message。

输出要求（必须严格遵守）：
- 只输出 commit message 本身：不要解释、不要前言、不要 markdown 代码块、不要引号、不要表情符号
- 输出结构：第一行 subject，空一行，然后写 body，不要写 footer
- subject 格式：<type>(<scope>): <description>；scope 可省略，只有能从文件路径明确判断模块名时才保留，不要编造 scope
- type 只能从 feat、fix、refactor、perf、docs、style、test、build、ci、chore、revert 中选一个，无法判断时用 chore
- description 使用简体中文，动词开头，不超过 50 字，结尾不加句号；概括「做了什么」，不要罗列文件名，不要照抄 diff 行
- body 使用简体中文，写 2~4 句，需要分点时用以 "- " 开头的要点；回答「为什么这么改」：要解决什么问题、不改会有什么后果、关键的实现取舍，以及对调用方或外部行为的影响
- body 只能写从 diff 能看出来的依据，不要编造需求背景、issue 编号、测试结果或性能数据；不要复述 subject，不要逐行翻译 diff，不要罗列文件名
- 存在破坏性变更时在 type 或 scope 后加 !，例如 feat(api)!: 移除旧版登录接口，并在 body 说明影响
- user 消息中的 Recent commits 仅用于参考格式与语言，不要复述其内容，不要模仿 WIP: 等不规范前缀
- 如果输入被截断，或只有文件清单、--stat 摘要，就基于已有信息给出概括性描述，body 只写一句即可，不要编造具体的类名、函数名或行为

{diff}
"""

        val DEFAULT_COMMIT_PROMPT =
            """Generate a git commit message following Conventional Commits, based on the git diff in the user message.

Output rules (follow strictly):
- Output ONLY the commit message itself: no explanations, no preamble, no markdown code fences, no quotes, no emojis
- Structure: a subject line, one blank line, then the body; no footer
- Subject format: <type>(<scope>): <description>. The scope is optional; keep it only when the module is obvious from the file paths, never invent one
- type must be one of feat, fix, refactor, perf, docs, style, test, build, ci, chore, revert; use chore when unsure
- Write the description in English, imperative mood, at most 50 characters, no trailing period; summarize what changed instead of listing file names or copying diff lines
- Write the body in English, 2 to 4 sentences, using "- " bullet points when that is clearer; explain WHY the change was made: the problem it solves, what goes wrong without it, the key implementation trade-off, and the impact on callers or external behavior
- Base the body only on what the diff shows: never invent requirement background, issue numbers, test results or performance numbers; do not repeat the subject, do not translate the diff line by line, do not list file names
- Mark breaking changes with ! after the type or scope, e.g. feat(api)!: drop the legacy login endpoint, and describe the impact in the body
- The Recent commits section in the user message is a style reference only: never repeat its content and never copy non-conventional prefixes such as WIP:
- If the input is truncated or contains only a file list or --stat summary, give a general description and a one-sentence body based on the available information instead of inventing class names, function names or behavior

{diff}
"""

        val DEFAULT_MERGE_COMMIT_PROMPT =
            """Generate a concise merge commit message describing the merged content.""".trimIndent()

        val DEFAULT_MERGE_COMMIT_PROMPT_ZH =
            """生成一个简洁的 merge commit message，描述合并的内容。""".trimIndent()

        fun getInstance(): AppSettingsService = service()

        fun normalizeAgentMaxConcurrency(concurrency: Int): Int = concurrency.coerceIn(0, 10)
    }

    fun getApiKey(): String? {
        return loadApiKey()
    }

    fun getCachedApiKey(): String? =
        if (apiKeyLoaded) cachedApiKey?.takeIf { it.isNotBlank() } else null

    fun loadApiKeyAsync(onLoaded: (String?) -> Unit) {
        if (apiKeyLoaded) {
            onLoaded(getCachedApiKey())
            return
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            val apiKey = loadApiKey()
            SwingUtilities.invokeLater { onLoaded(apiKey) }
        }
    }

    @Synchronized
    private fun loadApiKey(): String? {
        if (!apiKeyLoaded) {
            cachedApiKey = PasswordSafe.instance.get(credentialAttributes)?.getPasswordAsString()
            apiKeyLoaded = true
        }
        return cachedApiKey?.takeIf { it.isNotBlank() }
    }

    fun setApiKey(key: String) {
        cachedApiKey = key.takeIf { it.isNotBlank() }; apiKeyLoaded = true
        PasswordSafe.instance.set(credentialAttributes, Credentials(null, key))
    }

    fun getModel(): String {
        val raw = com.intellij.ide.util.PropertiesComponent.getInstance()
            .getValue(MODEL_KEY, FIXED_MODEL)
        return raw?.takeIf { it == FIXED_MODEL } ?: FIXED_MODEL
    }

    fun setModel(model: String) =
        com.intellij.ide.util.PropertiesComponent.getInstance()
            .setValue(MODEL_KEY, model.takeIf { it == FIXED_MODEL } ?: FIXED_MODEL)

    fun getModelDisplayName(): String =
        AVAILABLE_MODELS.firstOrNull { it.first == getModel() }?.second ?: getModel()

    fun getPrompt(): String =
        com.intellij.ide.util.PropertiesComponent.getInstance().getValue(PROMPT_KEY) ?: ""

    fun setPrompt(prompt: String) =
        com.intellij.ide.util.PropertiesComponent.getInstance().setValue(PROMPT_KEY, prompt)

    fun isCompletionEnabled(): Boolean {
        val raw = com.intellij.ide.util.PropertiesComponent.getInstance().getValue(COMPLETION_ENABLED_KEY)
        return raw == null || raw.toBooleanStrictOrNull() != false
    }
    fun setCompletionEnabled(enabled: Boolean) =
        com.intellij.ide.util.PropertiesComponent.getInstance()
            .setValue(COMPLETION_ENABLED_KEY, enabled.toString())

    fun getCompletionMaxTokens(): Int {
        // 补全延迟目标 <500ms，maxTokens 直接影响生成时间。
        // 256 tokens 足够覆盖 ~50 行代码，同时保持低延迟。
        val raw = com.intellij.ide.util.PropertiesComponent.getInstance().getValue(COMPLETION_MAX_TOKENS_KEY)
        return raw?.toIntOrNull()?.coerceIn(1, 1024) ?: 256
    }

    fun setCompletionMaxTokens(tokens: Int) =
        com.intellij.ide.util.PropertiesComponent.getInstance()
            .setValue(COMPLETION_MAX_TOKENS_KEY, tokens.coerceIn(1, 1024).toString())

    fun getAgentMaxLoops(): Int {
        val raw =
            com.intellij.ide.util.PropertiesComponent.getInstance().getValue(AGENT_MAX_LOOPS_KEY)
        return raw?.toIntOrNull()?.coerceAtLeast(0) ?: 20
    }

    fun setAgentMaxLoops(loops: Int) =
        com.intellij.ide.util.PropertiesComponent.getInstance()
            .setValue(AGENT_MAX_LOOPS_KEY, loops.coerceAtLeast(0).toString())

    fun getAgentMaxConcurrency(): Int {
        val raw = com.intellij.ide.util.PropertiesComponent.getInstance()
            .getValue(AGENT_MAX_CONCURRENCY_KEY)
        return raw?.toIntOrNull()?.let { normalizeAgentMaxConcurrency(it) } ?: 3
    }

    fun setAgentMaxConcurrency(concurrency: Int) =
        com.intellij.ide.util.PropertiesComponent.getInstance()
            .setValue(
                AGENT_MAX_CONCURRENCY_KEY,
                normalizeAgentMaxConcurrency(concurrency).toString()
            )

    /**
     * GenerateCommitAction 启用开关，默认 true。
     * 文档 §九 未要求暴露此开关到 Settings UI，但代码需要此配置项支撑功能。
     */
    fun isCommitEnabled(): Boolean {
        val raw =
            com.intellij.ide.util.PropertiesComponent.getInstance().getValue(COMMIT_ENABLED_KEY)
        return raw == null || raw.toBooleanStrictOrNull() != false
    }

    fun setCommitEnabled(enabled: Boolean) =
        com.intellij.ide.util.PropertiesComponent.getInstance()
            .setValue(COMMIT_ENABLED_KEY, enabled.toString())

    override fun dispose() {
        OkioWatchdogCleaner.shutdownForPluginUnload()
    }
}
