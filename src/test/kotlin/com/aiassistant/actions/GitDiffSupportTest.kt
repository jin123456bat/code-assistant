package com.aiassistant.actions

import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * git 命令执行与 diff 截断测试。
 *
 * 集成部分使用真实 git 进程和临时仓库，不 mock：
 * 重点验证「命令失败时不能把 fatal 错误文本当成 diff 发给模型」
 * 以及「git diff HEAD 能同时覆盖 staged + unstaged 修改」。
 */
class GitDiffSupportTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun git(dir: File, vararg args: String) = GitDiffSupport.runGit(dir.absolutePath, *args)

    private fun createRepo(name: String): File {
        val dir = tempFolder.newFolder(name)
        git(dir, "init")
        git(dir, "config", "user.email", "test@example.com")
        git(dir, "config", "user.name", "Test")
        return dir
    }

    // ═══════════════════════════ git 命令执行 ═══════════════════════════

    @Test
    fun `git 版本命令成功并返回内容`() {
        val result = git(tempFolder.root, "--version")
        assertTrue(result.isSuccess, "git --version 应成功，输出：${result.output}")
        assertTrue(result.contentOrNull()?.contains("git version") == true)
    }

    @Test
    fun `非 git 目录执行 diff 不产出可用内容`() {
        val plainDir = tempFolder.newFolder("plain")
        val result = git(plainDir, "diff", "--staged")
        assertFalse(result.isSuccess, "非 git 目录的 diff 不应成功")
        assertNull(result.contentOrNull(), "fatal 错误文本不能被当作 diff 内容")
    }

    @Test
    fun `git 可执行文件不存在时返回失败而不是抛异常`() {
        val result = GitDiffSupport.runGit(
            basePath = tempFolder.root.absolutePath,
            executable = "/nonexistent/git-binary",
            args = arrayOf("--version")
        )
        assertFalse(result.isSuccess)
        assertNull(result.contentOrNull())
    }

    @Test
    fun `rev-parse 在无提交的仓库中失败`() {
        val repo = createRepo("empty-repo")
        assertFalse(git(repo, "rev-parse", "--verify", "HEAD").isSuccess)
        assertFalse(git(repo, "diff", "HEAD").isSuccess)
    }

    @Test
    fun `rev-parse 在已有提交的仓库中成功`() {
        val repo = createRepo("committed-repo")
        File(repo, "a.txt").writeText("one\n")
        git(repo, "add", "a.txt")
        git(repo, "commit", "-m", "init")
        assertTrue(git(repo, "rev-parse", "--verify", "HEAD").isSuccess)
    }

    @Test
    fun `diff HEAD 同时包含已暂存和未暂存的修改`() {
        val repo = createRepo("mixed-repo")
        val file = File(repo, "a.txt")
        file.writeText("one\n")
        git(repo, "add", "a.txt")
        git(repo, "commit", "-m", "init")

        // 先改一版并 add（staged），再改一版不 add（unstaged）
        file.writeText("two\n")
        git(repo, "add", "a.txt")
        file.writeText("three\n")

        val headDiff = git(repo, "diff", "HEAD", "--", "a.txt").contentOrNull().orEmpty()
        assertTrue(headDiff.contains("+three"), "diff HEAD 应反映工作区最终内容：$headDiff")
        assertFalse(headDiff.contains("+two"), "diff HEAD 不应包含被覆盖的中间版本")

        // 对照：旧的 --staged 方案只能看到中间版本，与实际提交内容不一致
        val stagedDiff = git(repo, "diff", "--staged", "--", "a.txt").contentOrNull().orEmpty()
        assertTrue(stagedDiff.contains("+two"), "对照组应只包含 staged 内容")
    }

    // ═══════════════════════════ diff 截断 ═══════════════════════════

    private fun fileDiff(path: String, addedLines: Int): String = buildString {
        append("diff --git a/$path b/$path\n")
        append("--- a/$path\n")
        append("+++ b/$path\n")
        append("@@ -0,0 +1,$addedLines @@\n")
        repeat(addedLines) { append("+line-$it\n") }
    }

    @Test
    fun `空 diff 返回空字符串`() {
        assertEquals("", GitDiffSupport.truncateDiff(""))
    }

    @Test
    fun `未超限的单文件 diff 保留全部内容`() {
        val result = GitDiffSupport.truncateDiff(fileDiff("a.kt", 3))
        assertTrue(result.contains("diff --git a/a.kt"))
        assertTrue(result.contains("+line-0"))
        assertTrue(result.contains("+line-2"))
        assertFalse(result.contains("omitted"))
    }

    @Test
    fun `变更行数多的文件优先保留`() {
        val diff = fileDiff("small.kt", 2) + fileDiff("big.kt", 50)
        val result = GitDiffSupport.truncateDiff(diff, maxFiles = 1)
        assertTrue(result.contains("diff --git a/big.kt"), "应保留变更行数最多的文件")
        assertFalse(result.contains("diff --git a/small.kt"), "变更行数少的文件应被丢弃")
    }

    @Test
    fun `超过文件数上限时追加中文标注`() {
        val diff = fileDiff("a.kt", 2) + fileDiff("b.kt", 3) + fileDiff("c.kt", 4)
        val result = GitDiffSupport.truncateDiff(diff, maxFiles = 2)
        assertTrue(result.contains("共 3 个文件变更"), "标注应包含实际文件总数：$result")
        assertTrue(result.contains("仅展示前 2 个文件"))
    }

    @Test
    fun `文件数未超上限时不追加标注`() {
        val result = GitDiffSupport.truncateDiff(fileDiff("a.kt", 2), maxFiles = 30)
        assertFalse(result.contains("个文件变更"))
    }

    @Test
    fun `单文件超过行数上限时被截断`() {
        val result = GitDiffSupport.truncateDiff(fileDiff("big.kt", 600), maxLinesPerFile = 500)
        assertTrue(result.contains("more lines omitted"))
        assertTrue(result.contains("+line-0"))
        assertFalse(result.contains("+line-599"), "超出 500 行的内容应被丢弃")
    }

    // ═══════════════════════════ 未跟踪文件识别 ═══════════════════════════

    @Test
    fun `未跟踪文件被识别而已跟踪文件被排除`() {
        val repo = createRepo("untracked-repo")
        File(repo, "tracked.txt").writeText("one\n")
        git(repo, "add", "tracked.txt")
        git(repo, "commit", "-m", "init")
        File(repo, "tracked.txt").writeText("two\n")
        File(repo, "new.txt").writeText("brand new\n")

        val result = GitDiffSupport.findUntrackedPaths(
            repo.absolutePath,
            listOf("tracked.txt", "new.txt")
        )
        assertEquals(setOf("new.txt"), result)
    }

    @Test
    fun `已 add 的新文件不算未跟踪文件`() {
        val repo = createRepo("staged-new-file-repo")
        File(repo, "a.txt").writeText("one\n")
        git(repo, "add", "a.txt")
        git(repo, "commit", "-m", "init")
        File(repo, "added.txt").writeText("added\n")
        git(repo, "add", "added.txt")

        val result = GitDiffSupport.findUntrackedPaths(repo.absolutePath, listOf("added.txt"))
        assertTrue(result.isEmpty(), "已 add 的文件会出现在 git diff HEAD 中，不能重复追加：$result")
    }

    @Test
    fun `被 ignore 的文件不算未跟踪变更`() {
        val repo = createRepo("ignored-repo")
        File(repo, ".gitignore").writeText("*.log\n")
        File(repo, "debug.log").writeText("noise\n")
        File(repo, "new.txt").writeText("content\n")

        val result = GitDiffSupport.findUntrackedPaths(
            repo.absolutePath,
            listOf("debug.log", "new.txt")
        )
        assertEquals(setOf("new.txt"), result)
    }

    @Test
    fun `空路径列表直接返回空集合`() {
        assertTrue(
            GitDiffSupport.findUntrackedPaths(tempFolder.root.absolutePath, emptyList()).isEmpty()
        )
    }

    @Test
    fun `非 git 目录查询未跟踪文件返回空集合`() {
        val plainDir = tempFolder.newFolder("plain-untracked")
        assertTrue(
            GitDiffSupport.findUntrackedPaths(plainDir.absolutePath, listOf("a.txt")).isEmpty()
        )
    }
}
