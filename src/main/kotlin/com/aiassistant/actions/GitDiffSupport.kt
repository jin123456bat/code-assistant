package com.aiassistant.actions

import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * git 命令执行结果。
 *
 * stderr 被合并进 [output]（便于排错），所以**不能**用「输出非空」判断是否有 diff：
 * 非 git 目录、权限问题等场景会输出 `fatal: ...`，必须先看退出码。
 */
data class GitCommandResult(val exitCode: Int, val output: String) {

    val isSuccess: Boolean get() = exitCode == 0

    /** 仅在命令成功且输出非空白时返回输出，否则返回 null（调用方据此走降级路径） */
    fun contentOrNull(): String? = output.takeIf { isSuccess && it.isNotBlank() }
}

/** git 命令执行与 diff 文本截断，均为不依赖 IDE 的纯逻辑，便于单元测试 */
object GitDiffSupport {

    /** 进程无法启动、被中断或超时时使用的退出码（git 自身不会返回负数） */
    const val EXIT_PROCESS_FAILED = -1

    private const val GIT_TIMEOUT_SECONDS = 10L

    fun runGit(basePath: String, vararg args: String): GitCommandResult =
        runGit(basePath, "git", args)

    /**
     * 在指定目录执行 git 命令，stderr 合并进 stdout 返回。
     *
     * 输出由守护线程读取：diff 可能远大于管道缓冲区（通常 64KB），
     * 如果先 waitFor 再读会双方互等；主线程只负责超时控制。
     */
    fun runGit(basePath: String, executable: String, args: Array<out String>): GitCommandResult {
        val process = try {
            ProcessBuilder(executable, "-C", basePath, *args)
                .redirectErrorStream(true)
                .start()
        } catch (_: Exception) {
            return GitCommandResult(EXIT_PROCESS_FAILED, "")
        }

        val output = StringBuilder()
        val reader = thread(start = true, isDaemon = true, name = "code-assistant-git-output") {
            try {
                process.inputStream.bufferedReader().use { output.append(it.readText()) }
            } catch (_: Exception) {
                // 进程被强制销毁时流会抛出异常，已读到的内容保留即可
            }
        }

        val finished = try {
            process.waitFor(GIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }

        if (!finished) {
            process.destroyForcibly()
            reader.join(1000)
            return GitCommandResult(EXIT_PROCESS_FAILED, output.toString())
        }

        // 进程退出后读线程只会短暂收尾，join 提供 happens-before 保证
        reader.join(2000)
        val exitCode = try {
            process.exitValue()
        } catch (_: Exception) {
            EXIT_PROCESS_FAILED
        }
        return GitCommandResult(exitCode, output.toString())
    }

    /**
     * 找出 [paths] 中**未跟踪**（untracked）的文件，即从未 `git add` 过的新文件。
     *
     * 用途：`git diff HEAD` / `git diff --staged` 都不会输出未跟踪文件的内容，
     * 勾选了新文件时需要单独补一段 new file diff，否则模型只能看到文件名。
     *
     * `--exclude-standard` 让 .gitignore 排除的文件不参与（它们不属于待提交内容）。
     * 命令失败（非 git 目录、git 不可用）时返回空集合，调用方按「没有未跟踪文件」继续。
     *
     * @return 相对仓库根目录的路径集合，路径分隔符与 git 输出一致（`/`）
     */
    fun findUntrackedPaths(basePath: String, paths: List<String>): Set<String> {
        if (paths.isEmpty()) return emptySet()
        val result = runGit(
            basePath,
            "ls-files", "--others", "--exclude-standard", "--", *paths.toTypedArray()
        )
        val content = result.contentOrNull() ?: return emptySet()
        return content.lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    /**
     * 超大 diff 截断：
     * 1. 按 `diff --git` 头拆分成单文件块
     * 2. 统计每块变更行数（排除 +++ / --- 文件头）
     * 3. 每块最多保留 [maxLinesPerFile] 行，超出部分用省略说明代替
     * 4. 按变更行数降序保留前 [maxFiles] 块
     * 5. 有文件被丢弃时追加中文标注，让模型知道输入不完整
     */
    fun truncateDiff(diffContent: String, maxFiles: Int = 30, maxLinesPerFile: Int = 500): String {
        if (diffContent.isBlank()) return ""

        val fileDiffs = diffContent.split(Regex("(?=diff --git )")).filter { it.isNotBlank() }
        if (fileDiffs.isEmpty()) return ""

        data class GitFileDiff(val block: String, val changedLineCount: Int)

        val entries = fileDiffs.map { block ->
            val lines = block.lines()
            val changedCount = lines.count { it.startsWith("+") && !it.startsWith("+++") }
                .plus(lines.count { it.startsWith("-") && !it.startsWith("---") })

            val displayBlock = if (maxLinesPerFile > 0 && lines.size > maxLinesPerFile) {
                lines.take(maxLinesPerFile).joinToString("\n") +
                        "\n... (${lines.size - maxLinesPerFile} more lines omitted)"
            } else {
                block
            }
            GitFileDiff(displayBlock, changedCount)
        }

        val truncatedBody = entries.sortedByDescending { it.changedLineCount }
            .take(maxFiles)
            .joinToString("\n") { "${it.block}\n" }

        if (entries.size > maxFiles) {
            return truncatedBody + "\n... (共 ${entries.size} 个文件变更，仅展示前 $maxFiles 个文件的 diff)\n"
        }
        return truncatedBody
    }
}
