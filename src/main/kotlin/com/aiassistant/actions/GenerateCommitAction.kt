package com.aiassistant.actions

import com.aiassistant.AiAssistantBundle
import com.aiassistant.AppLogger
import com.aiassistant.AppSettingsService
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.VcsDataKeys
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.CurrentContentRevision
import com.intellij.openapi.vcs.changes.ui.ChangesTree
import com.intellij.ui.EditorTextField
import com.intellij.vcs.commit.CommitWorkflowUi
import com.intellij.vcsUtil.VcsUtil
import com.aiassistant.ui.chat.DiffKind
import com.aiassistant.ui.chat.DiffLine
import com.aiassistant.ui.chat.SimpleDiff
import com.google.gson.Gson
import java.awt.Component
import java.awt.Container
import java.net.HttpURLConnection
import java.net.URI
import java.util.Locale
import javax.swing.SwingUtilities

/** 勾选的未版本控制目录展开后最多接受的文件数，防止误勾大目录时读取海量文件 */
private const val MAX_UNVERSIONED_FILES = 200

class GenerateCommitAction : AnAction() {

    // @Volatile：update() 在 EDT 读，后台线程写（正常路径最后一步 + catch 分支），需要可见性保证
    @Volatile private var isGenerating = false
    @Volatile private var lastClickTime = 0L
    private var loggedCommitPanelFallback = false

    /**
     * 提交窗口勾选范围的读取结果。
     *
     * 把「用户一个都没勾」和「认不出提交面板」区分开：前者是正常状态；后者如果静默退化成
     * 「整个默认变更列表」，就会把用户没有勾选的代码一起发给模型。
     */
    private sealed interface CommitSelection {
        /** 已识别提交面板；[changes] 为空表示用户没有勾选任何文件，[source] 用于生成时的日志 */
        data class Resolved(val changes: List<Change>, val source: String) : CommitSelection

        /** 所有已知途径都失败，无法确定勾选范围 */
        data object Unavailable : CommitSelection
    }

    override fun update(e: AnActionEvent) {
        val project = e.project
        val controlComponent = e.getData(VcsDataKeys.COMMIT_MESSAGE_CONTROL) as? Component

        // 可见：只要有 commit 对话框就显示；可用的前提是用户已勾选文件
        e.presentation.isVisible = controlComponent != null

        val canGenerate = if (controlComponent != null && project != null) {
            when (val selection = getCheckedChanges(e, controlComponent, project)) {
                is CommitSelection.Resolved -> selection.changes.isNotEmpty()
                // 认不出提交面板时保持可点击，让用户看到明确提示，而不是一个永远灰色的按钮
                CommitSelection.Unavailable -> true
            }
        } else {
            false
        }
        e.presentation.isEnabled = canGenerate && !isGenerating
        if (isGenerating) e.presentation.text = AiAssistantBundle.message("action.generate.progress")
        else e.presentation.text = AiAssistantBundle.message("action.generate.commit")
    }

    override fun actionPerformed(e: AnActionEvent) {
        // 文档 §五：生成中重复点击由 1.5s 防抖 + isGenerating 禁用按钮双重保护
        // isGenerating 通过 update() 禁用按钮，防抖在 actionPerformed 中拦截，二者协同确保不重复触发
        if (isGenerating) return
        val now = System.currentTimeMillis()
        if (now - lastClickTime < 1500) return
        lastClickTime = now

        val project = e.project ?: return
        val commitMessageControl = e.getData(VcsDataKeys.COMMIT_MESSAGE_CONTROL) ?: return
        val apiKey = try {
            AppSettingsService.getInstance().getApiKey()
        } catch (ex: Exception) { null }

        if (apiKey.isNullOrBlank()) {
            Messages.showWarningDialog(project, AiAssistantBundle.message("action.generate.nokey"), "Code Assistant")
            return
        }

        // EDT 上取 editor，避免后台线程操作 Swing 组件
        val controlComponent = commitMessageControl as? Component ?: run {
            Messages.showWarningDialog(project, AiAssistantBundle.message("action.generate.setfailed"), "Code Assistant")
            return
        }
        // 只取用户勾选的变更，认不出提交面板时明确报错，绝不退化为整个默认变更列表
        val selection = when (val result = getCheckedChanges(e, controlComponent, project)) {
            is CommitSelection.Resolved -> result
            CommitSelection.Unavailable -> {
                Messages.showWarningDialog(
                    project,
                    AiAssistantBundle.message("action.generate.noselection"),
                    "Code Assistant"
                )
                return
            }
        }
        val selectedChanges = selection.changes
        if (selectedChanges.isEmpty()) {
            Messages.showWarningDialog(
                project,
                AiAssistantBundle.message("action.generate.nochanges"),
                "Code Assistant"
            )
            return
        }
        val editor = findEditorField(controlComponent) ?: run {
            Messages.showWarningDialog(project, AiAssistantBundle.message("action.generate.setfailed"), "Code Assistant")
            return
        }

        isGenerating = true

        ProgressManager.getInstance().run(object : Task.Backgroundable(project, AiAssistantBundle.message("action.generate.progress"), false) {
            override fun run(indicator: ProgressIndicator) {
                val app = ApplicationManager.getApplication()
                try {
                    val isMerge = isMergeCommit(project)
                    // 只记录数量与来源，便于核对「是否只发送了勾选的文件」；不记录代码内容
                    AppLogger.info(
                        "生成提交信息：${selectedChanges.size} 个勾选变更，来源 ${selection.source}"
                    )
                    // 文档 §九 Merge Commit：diff 内容仍然正常采集（包含冲突解决后的变更）
                    val diffText = buildDiff(project, selectedChanges)
                    // 文档 §九 空 diff（无变更）：buildDiff() 可能因为所有文件被二进制过滤等原因返回空字符串，
                    // 此时不发起 API 调用
                    if (diffText.isBlank()) {
                        showNotification(project, AiAssistantBundle.message("action.generate.nochanges"))
                        isGenerating = false
                        return
                    }
                    // 文档 §九 Merge Commit：合并提交不强行要求 Conventional Commits 格式，
                    // 始终使用专用 merge prompt 模板（不受用户自定义 prompt 影响）
                    val mergeSystemPrompt = if (isMerge) {
                        val isChinese = Locale.getDefault().language.startsWith("zh")
                        if (isChinese) {
                            AppSettingsService.DEFAULT_MERGE_COMMIT_PROMPT_ZH
                        } else {
                            AppSettingsService.DEFAULT_MERGE_COMMIT_PROMPT
                        }
                    } else null
                    val (systemPrompt, userPrompt) = if (isMerge) {
                        // 文档 §九 Merge Commit：使用专门的 merge prompt 模板，diff 内容正常采集
                        Pair(mergeSystemPrompt!!, diffText)
                    } else {
                        buildPrompt(diffText)
                    }
                    // 文档 §一 流程图：清空编辑器前先检查取消状态，避免清空后用户取消导致数据丢失
                    indicator.checkCanceled()
                    app.invokeAndWait {
                        app.runWriteAction { editor.document?.setText("") }
                    }
                    val message =
                        callDeepSeek(apiKey, systemPrompt, userPrompt, indicator) { delta ->
                        app.invokeLater {
                            app.runWriteAction {
                                try {
                                    editor.document?.insertString(editor.document.textLength, delta)
                                } catch (_: Exception) {
                                }
                            }
                        }
                    }
                    if (message == null) {
                        showNotification(project, AiAssistantBundle.message("action.generate.failed"))
                        isGenerating = false
                        return
                    }
                    // ponytail: 流式完成后兜底覆盖，防止 invokeLater 异步插入丢失内容
                    // 仅在用户未手动编辑时才做最终覆盖，否则保留用户编辑
                    // 流式期间编辑器里是模型的原始增量输出，完成后统一替换为清洗结果：
                    // 去掉前言、代码围栏、多余候选和结尾句号，避免杂质被直接提交
                    val cleanedMessage =
                        CommitMessageSanitizer.sanitize(message).ifBlank { message.trim() }
                    app.invokeAndWait {
                        app.runWriteAction {
                            val doc = editor.document ?: return@runWriteAction
                            val currentText = doc.text
                            // 文档内容与流式写入一致或为流式写入的子串（用户未编辑），才做最终覆盖
                            if (currentText.length <= cleanedMessage.length || currentText.startsWith(
                                    cleanedMessage.take(currentText.length)
                                )
                            ) {
                                doc.setText(cleanedMessage)
                            }
                            // 否则保留用户的编辑
                        }
                    }
                    // 文档 §一 流程图：isGenerating = false 放在 Task.Backgroundable 的最后一步
                    isGenerating = false
                } catch (ex: ProcessCanceledException) {
                    // 任务被取消（如 IDE 关闭），必须在 catch 中重置标志
                    isGenerating = false
                    throw ex
                } catch (ex: Exception) {
                    AppLogger.requestFailed(0, ex.message ?: "Connection failed")
                    showNotification(project, ex.message ?: "Unknown error")
                    isGenerating = false
                }
            }
        })
    }

    /**
     * 只对用户在 IDEA 提交对话框中勾选的文件生成 diff。
     * 优先尝试 git diff（更准确的 unified diff），失败时降级到 ContentRevision 方案。
     *
     * 文档 §三 三个降级分支:
     * 1. 首选: git diff HEAD -- <勾选文件>（同时覆盖 staged + unstaged）
     * 2. 降级: 仓库还没有任何提交时，依次尝试 git diff --staged / git diff
     * 3. 最终降级: SimpleDiff（Myers LCS 算法）+ ContentRevision
     *
     * 为什么首选 `diff HEAD` 而不是「--staged 优先、空了再看工作区」：
     * IDEA 提交的是勾选文件的**工作区当前内容**，文件 add 之后再继续修改时，
     * `--staged` 只能看到旧版本，生成的 message 会漏掉最新改动。
     */
    private fun buildDiff(project: Project, changes: List<Change>): String {
        if (changes.isEmpty()) return ""

        val basePath = project.basePath
        // 提取勾选文件的相对路径，同时过滤二进制文件（文档 §三限制表：检测 null 字符后跳过）
        val nonBinaryChanges = changes.filter { change ->
            val beforeContent = readContent(change.beforeRevision)
            val afterContent = readContent(change.afterRevision)
            // readContent 对 null 字符返回 null，只要不是两边都失败就保留
            beforeContent != null || afterContent != null
        }
        val relativePaths = nonBinaryChanges.mapNotNull { change ->
            val vf = change.afterRevision?.file ?: change.beforeRevision?.file ?: return@mapNotNull null
            toRelativePath(vf.path, basePath)
        }

        // 文档 §三：先检查 git 命令是否可用（git --version），不可用则直接降级到 SimpleDiff
        val gitAvailable =
            basePath != null && GitDiffSupport.runGit(basePath, "--version").isSuccess

        if (!gitAvailable) {
            // 文档 §三：git 命令不可用，降级到 SimpleDiff（Myers LCS 算法）+ ContentRevision
            return buildSimpleDiffForChanges(changes)
        }

        // 走到这里说明 git 可用，basePath 已被编译器推断为非空
        if (relativePaths.isNotEmpty()) {
            // 文档 §三限制表：路径列表最多 50 个文件，防止 git 命令行参数溢出
            val pathArgs = relativePaths.take(50).toTypedArray()
            val hasHead = GitDiffSupport.runGit(basePath, "rev-parse", "--verify", "HEAD").isSuccess
            val diffBases: List<Array<String>> = if (hasHead) {
                listOf(arrayOf("diff", "HEAD"))
            } else {
                // 新仓库还没有 HEAD，已 add 的新文件只能通过 --staged 看到
                listOf(arrayOf("diff", "--staged"), arrayOf("diff"))
            }

            for (baseArgs in diffBases) {
                // 命令失败（非 git 目录、权限问题等）时 contentOrNull() 返回 null，
                // 不会把 fatal:/error: 错误文本当成 diff 发给模型
                val diffContent = GitDiffSupport.runGit(basePath, *baseArgs, "--", *pathArgs)
                    .contentOrNull() ?: continue
                // 未跟踪的新文件（从未 git add）不会出现在任何 git diff 输出里，
                // 需要单独补一段 new file diff，否则模型只能看到文件名、看不到新增内容
                val untrackedPaths = GitDiffSupport.findUntrackedPaths(basePath, relativePaths)
                val untrackedDiff = buildUntrackedDiff(nonBinaryChanges, untrackedPaths, basePath)
                val completeDiff = if (untrackedDiff.isEmpty()) {
                    diffContent
                } else {
                    diffContent.trimEnd() + "\n" + untrackedDiff
                }
                val fileList = relativePaths.joinToString("\n") { "  - $it" }
                // --stat 与 diff 使用同一基准，保证摘要和正文一致
                val stat = GitDiffSupport.runGit(basePath, *baseArgs, "--stat", "--", *pathArgs)
                    .contentOrNull().orEmpty()
                val recentCommits = GitDiffSupport.runGit(basePath, "log", "--oneline", "-5")
                    .contentOrNull().orEmpty()
                return buildGitDiffResult(fileList, stat, recentCommits, completeDiff)
            }
        }

        // 文档 §一 降级分支3（最终降级）: SimpleDiff（Myers LCS 算法）+ ContentRevision
        // 也会走到这里的场景：tracked 文件没有任何变更（例如只有未跟踪的新文件）
        // 文档 §七：SimpleDiff 仅做行级比较，不包含 --stat 摘要和 git log 风格参考
        return buildSimpleDiffForChanges(changes)
    }

    /** 把绝对路径转成仓库相对路径，与 `git ls-files` 的输出保持一致 */
    private fun toRelativePath(absolutePath: String, basePath: String?): String =
        if (basePath != null && absolutePath.startsWith(basePath)) {
            absolutePath.removePrefix(basePath).removePrefix("/")
        } else {
            absolutePath
        }

    /**
     * 为勾选的未跟踪新文件生成 `diff --git` + `new file mode` 形式的新增文件 diff。
     * 使用与 git 一致的文件头，超大 diff 截断（[GitDiffSupport.truncateDiff]）才能正确按文件拆分。
     */
    private fun buildUntrackedDiff(
        changes: List<Change>,
        untrackedPaths: Set<String>,
        basePath: String
    ): String {
        if (untrackedPaths.isEmpty()) return ""
        return changes.mapNotNull { change ->
            // beforeRevision 非空说明是已跟踪文件的修改，git diff 已经覆盖
            if (change.beforeRevision != null) return@mapNotNull null
            val file = change.afterRevision?.file ?: return@mapNotNull null
            val relativePath = toRelativePath(file.path, basePath)
            if (relativePath !in untrackedPaths) return@mapNotNull null
            val content = readContent(change.afterRevision) ?: return@mapNotNull null
            newFileDiffBlock(relativePath, content)
        }.joinToString("\n")
    }

    /** 新增文件的 unified diff，最多保留前 500 行（文档 §九） */
    private fun newFileDiffBlock(path: String, content: String): String {
        val lines = content.lines()
        return buildString {
            append("diff --git a/$path b/$path\n")
            append("new file mode 100644\n")
            append("--- /dev/null\n")
            append("+++ b/$path\n")
            append("@@ -0,0 +1,${lines.size} @@\n")
            lines.take(500).forEach { append("+$it\n") }
            if (lines.size > 500) {
                append("... (${lines.size - 500} more lines omitted)\n")
            }
        }
    }

    /**
     * 基于 git diff 输出构建完整的 diff 文本，包含文件列表、--stat 摘要和 git log 风格参考。
     * 同时应用文档 §九 超大 Diff 五级截断策略。
     */
    private fun buildGitDiffResult(
        fileList: String,
        stat: String,
        recentCommits: String,
        diffContent: String
    ): String {
        // 文档 §九 超大 Diff 策略：先检查完整文本是否在 50000 字符上限内
        val prefix = buildString {
            append("Changed files:\n$fileList\n\n")
            if (stat.isNotBlank()) append("Changes summary:\n$stat\n\n")
        }
        val suffix =
            if (recentCommits.isNotBlank()) "\n\nRecent commits for style reference:\n$recentCommits" else ""
        val fullText = prefix + "Git diff:\n" + diffContent + suffix

        if (fullText.length <= 50000) return fullText

        // 超出 50000 字符：优先保留 --stat，按变更行数降序取前30文件，
        // 每文件截断到前500行，尾部标注
        val truncatedDiff = GitDiffSupport.truncateDiff(diffContent)
        val truncatedText = prefix + "Git diff:\n" + truncatedDiff + suffix

        if (truncatedText.length <= 50000) return truncatedText

        // 截断后仍超 50000 字符 → 仅发送 --stat 摘要
        return buildString {
            append("Changed files:\n$fileList\n\n")
            if (stat.isNotBlank()) append("Changes summary:\n$stat\n\n")
            append("(diff 内容过大（截断后 ${truncatedText.length} 字符仍超 50,000 上限），此条提交信息生成仅基于变更摘要)")
            if (recentCommits.isNotBlank()) append("\n\nRecent commits for style reference:\n$recentCommits")
        }
    }

    /**
     * 使用 [SimpleDiff]（Myers LCS 算法）+ IntelliJ ContentRevision 生成 unified diff。
     * 只处理传入的 [changes]，即用户在提交对话框中勾选的文件。
     * 五级截断策略（文档 §九）：按变更行数降序取前30文件，每文件截断到前500行，尾部标注，超50000字符则仅发送文件列表。
     * 文档 §七：SimpleDiff 仅做行级比较，不包含 --stat 摘要和 git log 风格参考。
     */
    private fun buildSimpleDiffForChanges(changes: List<Change>): String {
        if (changes.isEmpty()) return ""

        // 收集每个文件的 diff 片段及其变更行数（ADD + DEL 行数），用于后续排序
        data class FileDiffEntry(val path: String, val diffBlock: String, val changedLineCount: Int)

        val allEntries = mutableListOf<FileDiffEntry>()

        for (change in changes) {
            val beforeRev = change.beforeRevision
            val afterRev = change.afterRevision
            val path = (afterRev?.file?.path ?: beforeRev?.file?.path) ?: continue

            val before = readContent(beforeRev)
            val after = readContent(afterRev)

            val block = buildString {
                when {
                    before == null && after != null -> {
                        // 新文件：与 git 分支共用同一段 new file diff（截断到前 500 行）
                        append(newFileDiffBlock(path, after))
                    }
                    after == null && before != null -> {
                        // 删除文件：截断到前 500 行
                        val lines = before.lines()
                        append("--- a/$path\n")
                        append("+++ /dev/null\n")
                        append("@@ -1,${lines.size} +0,0 @@\n")
                        val displayLines = lines.take(500)
                        displayLines.forEach { append("-$it\n") }
                        if (lines.size > 500) {
                            append("... (${lines.size - 500} more lines omitted)\n")
                        }
                    }
                    before != null && after != null -> {
                        // 修改文件：截断到前 500 行
                        val diffLines = SimpleDiff.diff(before.lines(), after.lines())
                        if (diffLines.isEmpty()) return@buildString

                        append("--- a/$path\n")
                        append("+++ b/$path\n")
                        val displayLines = diffLines.take(500)
                        for (line in displayLines) {
                            when (line.kind) {
                                DiffKind.CTX -> append(" ${line.content}\n")
                                DiffKind.DEL -> append("-${line.content}\n")
                                DiffKind.ADD -> append("+${line.content}\n")
                            }
                        }
                        if (diffLines.size > 500) {
                            append("... (${diffLines.size - 500} more diff lines omitted)\n")
                        }
                    }
                }
            }

            if (block.isNotBlank()) {
                // 统计变更行数（ADD + DEL）
                val changedCount = block.lines().count { it.startsWith("+") || it.startsWith("-") }
                allEntries.add(FileDiffEntry(path, block, changedCount))
            }
        }

        // 第二级：按变更行数降序排序，取前 30 个文件
        val topEntries = allEntries.sortedByDescending { it.changedLineCount }.take(30)

        val totalFiles = allEntries.size
        val fileList = allEntries.joinToString("\n") { "  - ${it.path}" }

        val diffBody = topEntries.joinToString("\n") { "${it.diffBlock}\n" }

        // 第四级：尾部标注
        val annotation = if (allEntries.size > 30) {
            "\n... (共 ${totalFiles} 个文件变更，仅展示前 30 个文件的 diff)\n"
        } else ""

        val fullText = buildString {
            append("Changed files:\n")
            append(fileList)
            append("\n\nGit diff:\n")
            append(diffBody)
            append(annotation)
        }

        // 第五级：截断后仍超 50000 字符，仅发送 --stat 风格摘要，不发送逐文件 diff
        // 文档 §九 第 5 级：仅发送 --stat 摘要，不发送逐文件 diff
        // SimpleDiff 降级路径虽无 git --stat，但用已统计的变更数据构建等价的统计摘要
        if (fullText.length <= 50000) return fullText

        return buildString {
            append("Changed files:\n")
            for (entry in allEntries.sortedByDescending { it.changedLineCount }) {
                append("  - ${entry.path} (+${entry.changedLineCount} lines)\n")
            }
            append("\n(diff 内容过大（总字符数 ${fullText.length}），此条提交信息生成仅基于变更摘要)")
        }
    }

    private fun readContent(revision: com.intellij.openapi.vcs.changes.ContentRevision?): String? {
        if (revision == null) return null
        return try {
            val content = revision.content
            if (content != null && content.contains(' ')) null else content as? String
        } catch (_: Exception) { null }
    }

    /**
     * 构建 prompt（不含 merge 逻辑，merge 场景由调用方处理），返回 (systemPrompt, userPrompt)。
     * systemPrompt 包含角色指令和行为约束，userPrompt 仅包含 diff 数据，
     * 分别放入 API 的 system/user role，提高模型指令遵循度。
     *
     * 流程（文档 §一）：
     * 1. 读取用户自定义 prompt（{diff} 占位符）
     * 2. 未自定义 → 根据系统语言选择中/英文默认 prompt
     * 3. 拆分: systemPrompt（指令）+ userPrompt（diff 数据）
     *
     * @param diffText diff 文本内容
     */
    private fun buildPrompt(diffText: String): Pair<String, String> {
        val customPrompt = try {
            AppSettingsService.getInstance().getPrompt()
        } catch (_: Exception) { null }

        // 文档 §一：读取用户自定义 prompt，未自定义 → 根据系统语言选择中/英文默认 prompt
        val isChinese = Locale.getDefault().language.startsWith("zh")
        val defaultTemplate = if (isChinese) {
            AppSettingsService.DEFAULT_COMMIT_PROMPT_ZH
        } else {
            AppSettingsService.DEFAULT_COMMIT_PROMPT
        }
        val template = if (!customPrompt.isNullOrBlank()) customPrompt else defaultTemplate

        // 分离系统指令和用户数据（diff 内容本身），文档 §四 消息角色分离：
        // {diff} 前后的文本都是指令部分，拼接后作为 system prompt，diff 数据放入 user。
        // 拆分逻辑见 CommitPromptSupport（含占位符残留、空指令回退等边界处理）
        return CommitPromptSupport.split(template, defaultTemplate, diffText)
    }

    /**
     * 检测当前是否为 merge commit 场景（文档 §九：Merge Commit）。
     * 检测条件：
     * 1. .git/MERGE_HEAD 文件存在 — 表示正在执行 git merge
     * 2. 或 git diff --staged 包含 merge 特征 — 冲突标记或 combine diff 格式
     */
    private fun isMergeCommit(project: Project): Boolean {
        val basePath = project.basePath ?: return false

        // 条件1：检查 .git/MERGE_HEAD 是否存在（git merge 进行中）
        val mergeHeadFile = java.io.File(basePath, ".git/MERGE_HEAD")
        if (mergeHeadFile.exists()) return true

        // 条件2：检查 staged diff 是否包含 merge 特征
        try {
            val stagedDiff =
                GitDiffSupport.runGit(basePath, "diff", "--staged").contentOrNull().orEmpty()
            if (stagedDiff.isNotBlank()) {
                // 冲突解决标记：<<<<<<< / ======= / >>>>>>>
                if (stagedDiff.contains("<<<<<<<") ||
                    stagedDiff.contains("=======") ||
                    stagedDiff.contains(">>>>>>>")
                ) {
                    return true
                }
                // combine diff 格式（多父 commit diff）：git diff --cc 或 "index .." 多父模式
                if (stagedDiff.contains("diff --cc ") || stagedDiff.contains("index ..")) {
                    return true
                }
            }
        } catch (_: Exception) {
            // 检查失败，保守假设非 merge
        }
        return false
    }

    private fun callDeepSeek(
        apiKey: String,
        systemPrompt: String,
        userPrompt: String,
        indicator: ProgressIndicator? = null,
        onDelta: ((String) -> Unit)? = null
    ): String? {
        val model = try {
            AppSettingsService.getInstance().getModel()
        } catch (_: Exception) {
            null
        } ?: "deepseek-v4-pro"
        val requestBody = Gson().toJson(mapOf(
            "model" to model,
            "messages" to listOf(
                mapOf("role" to "system", "content" to systemPrompt),
                mapOf("role" to "user", "content" to userPrompt)
            ),
            "stream" to true
        ))

        val uri = URI.create("https://api.deepseek.com/v1/chat/completions")
        val conn = (uri.toURL().openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 60_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Authorization", "Bearer $apiKey")
        }

        val result = StringBuilder()
        try {
            conn.outputStream.use { it.write(requestBody.toByteArray(Charsets.UTF_8)) }
            val statusCode = conn.responseCode

            if (statusCode != HttpURLConnection.HTTP_OK) {
                val errorBody = conn.errorStream?.bufferedReader()?.readText() ?: ""
                AppLogger.requestFailed(statusCode, errorBody)
                return null
            }

            conn.inputStream.bufferedReader().use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    // 定期检查取消状态，确保 isGenerating 能及时被 finally 重置
                    indicator?.checkCanceled()
                    val l = line ?: continue
                    if (!l.startsWith("data: ")) continue
                    val data = l.removePrefix("data: ")
                    if (data == "[DONE]") break
                    try {
                        val chunk = Gson().fromJson(data, Map::class.java) as? Map<*, *> ?: continue
                        val choices = chunk["choices"] as? List<*> ?: continue
                        val choice = choices.firstOrNull() as? Map<*, *> ?: continue
                        val delta = choice["delta"] as? Map<*, *> ?: continue
                        val content = delta["content"] as? String ?: continue
                        result.append(content)
                        onDelta?.invoke(content)
                    } catch (_: Exception) { /* skip malformed SSE line */ }
                }
            }
            if (result.isEmpty()) {
                AppLogger.requestFailed(200, "stream result empty — no content deltas received")
                return null
            }
            return result.toString()
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 读取用户在提交窗口中**勾选**的变更（不是全部未提交变更）。
     *
     * 按可靠性依次尝试：
     * 1. `VcsDataKeys.COMMIT_WORKFLOW_UI` —— 官方入口。模态 Commit 对话框和非模态 Commit
     *    工具窗口的 workflow handler 都会把它放进 dataContext，
     *    `includedChanges` / `includedUnversionedFiles` 就是本次实际要提交的内容。
     * 2. 组件树中的 `ChangesTree.includedSet` —— 勾选状态的真实持有者。
     *    注意不能只沿 parent 链向上找：非模态提交窗口里 changes 树和 message 输入框是兄弟节点，
     *    旧实现正是因为只向上找、找不到就退回 defaultChangeList，导致全量 diff 被发给模型。
     * 3. 旧版 `CheckinProjectPanel.getSelectedChanges()`（反射，该类在 vcs-impl）。
     *
     * 三条路都失败时返回 [CommitSelection.Unavailable]，由调用方提示用户；
     * 已识别面板但用户没勾选时返回 `Resolved(emptyList())`，同样不再退回 defaultChangeList。
     */
    private fun getCheckedChanges(
        e: AnActionEvent,
        controlComponent: Component,
        project: Project
    ): CommitSelection {
        val workflowUi = try {
            VcsDataKeys.COMMIT_WORKFLOW_UI.getData(e.dataContext)
        } catch (_: Exception) {
            null
        }
        if (workflowUi != null) {
            try {
                return CommitSelection.Resolved(readIncludedChanges(workflowUi), "CommitWorkflowUi")
            } catch (ex: Exception) {
                AppLogger.warn("getCheckedChanges: read CommitWorkflowUi failed: ${ex.message}")
            }
        }

        findChangesTree(controlComponent)?.let { tree ->
            val included = try {
                tree.includedSet
            } catch (ex: Exception) {
                AppLogger.warn("getCheckedChanges: read ChangesTree.includedSet failed: ${ex.message}")
                null
            }
            if (included != null) {
                val changes = included.filterIsInstance<Change>()
                val unversioned = toUnversionedChanges(included.filterIsInstance<FilePath>())
                return CommitSelection.Resolved(changes + unversioned, "ChangesTree.includedSet")
            }
        }

        findCheckinProjectPanel(controlComponent)?.let { panel ->
            try {
                val method = panel.javaClass.getMethod("getSelectedChanges")
                val changes =
                    (method.invoke(panel) as? Collection<*>)?.filterIsInstance<Change>().orEmpty()
                return CommitSelection.Resolved(changes, "CheckinProjectPanel")
            } catch (ex: Exception) {
                AppLogger.warn("getCheckedChanges: CheckinProjectPanel reflection failed: ${ex.message}")
            }
        }

        // 仅首次记录，避免 update() 高频调用刷屏
        if (!loggedCommitPanelFallback) {
            AppLogger.info("getCheckedChanges: no known commit panel found for project ${project.name}")
            loggedCommitPanelFallback = true
        }
        return CommitSelection.Unavailable
    }

    /**
     * 勾选变更 + 勾选的未版本控制文件（后者不在 Change 列表里，需要包装成新增文件）。
     *
     * 这里用反射读 `getIncludedChanges` / `getIncludedUnversionedFiles`：直接写
     * `workflowUi.includedChanges` 在本项目的编译 classpath（IC 2024.3）下编译不过
     * （Unresolved reference），而字节码里的 getter 是存在的。运行时读取失败会抛给调用方，
     * 由它继续尝试 ChangesTree 途径。
     */
    private fun readIncludedChanges(workflowUi: CommitWorkflowUi): List<Change> {
        val changes =
            invokeIncludedCollection(workflowUi, "getIncludedChanges").filterIsInstance<Change>()
        val unversionedPaths = invokeIncludedCollection(workflowUi, "getIncludedUnversionedFiles")
            .filterIsInstance<FilePath>()
        return changes + toUnversionedChanges(unversionedPaths)
    }

    private fun invokeIncludedCollection(target: Any, methodName: String): Collection<*> {
        val method = target.javaClass.methods.firstOrNull {
            it.name == methodName &&
                    it.parameterCount == 0 &&
                    Collection::class.java.isAssignableFrom(it.returnType)
        } ?: throw NoSuchMethodException("${target.javaClass.name}.$methodName")
        return method.invoke(target) as? Collection<*> ?: emptyList<Any>()
    }

    /**
     * 未版本控制文件（Unversioned Files）没有对应的 Change，这里包装成「新增文件」，
     * 否则用户只勾选了新文件时会得到空 diff。目录会展开成其中的文件（勾选新建包目录很常见）。
     */
    private fun toUnversionedChanges(paths: List<FilePath>): List<Change> {
        if (paths.isEmpty()) return emptyList()
        val result = mutableListOf<Change>()
        val queue = ArrayDeque(paths)
        while (queue.isNotEmpty() && result.size < MAX_UNVERSIONED_FILES) {
            val path = queue.removeFirst()
            val virtualFile = path.virtualFile
            when {
                virtualFile == null -> result += Change(null, CurrentContentRevision(path))
                virtualFile.isDirectory -> virtualFile.children.forEach {
                    queue.addLast(
                        VcsUtil.getFilePath(
                            it
                        )
                    )
                }

                else -> result += Change(null, CurrentContentRevision(path))
            }
        }
        return result
    }

    /**
     * 在提交窗口中找勾选树。先沿 parent 链向上（命中即返回），
     * 找不到再从窗口根节点深度优先向下找，覆盖「树与输入框是兄弟节点」的新版布局。
     */
    private fun findChangesTree(controlComponent: Component): ChangesTree? {
        var parent: Container? = controlComponent.parent
        while (parent != null) {
            if (parent is ChangesTree) return parent
            parent = parent.parent
        }
        val root = SwingUtilities.getWindowAncestor(controlComponent) ?: controlComponent
        return findChangesTreeDepthFirst(root)
    }

    private fun findChangesTreeDepthFirst(component: Component): ChangesTree? {
        if (component is ChangesTree) return component
        if (component is Container) {
            for (child in component.components) {
                findChangesTreeDepthFirst(child)?.let { return it }
            }
        }
        return null
    }

    /** 旧版模态 Commit 对话框的面板，沿 parent 链向上查找 */
    private fun findCheckinProjectPanel(controlComponent: Component): Container? {
        var parent: Container? = controlComponent.parent
        while (parent != null) {
            if (parent.javaClass.name.contains("CheckinProjectPanel")) return parent
            parent = parent.parent
        }
        return null
    }

    private fun findEditorField(component: Component): EditorTextField? {
        if (component is EditorTextField) return component
        if (component is Container) {
            for (child in component.components) {
                val found = findEditorField(child)
                if (found != null) return found
            }
        }
        return null
    }

    private fun showNotification(project: Project, message: String) {
        ApplicationManager.getApplication().invokeLater {
            Messages.showInfoMessage(project, message, "Code Assistant")
        }
    }
}
