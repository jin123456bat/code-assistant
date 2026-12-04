# Git Commit Message 自动生成

基于 DeepSeek Chat API 的 Git commit message 自动生成功能。在 IntelliJ IDEA 的 Commit 对话框中，点击按钮即可基于
`git diff` 生成符合 Conventional Commits 规范的提交信息。

## 一、核心流程

```
用户在 Commit 对话框中点击 "Generate Commit Message" 按钮
  │
  ▼
GenerateCommitAction.actionPerformed()
  │
  ├── 防抖: 1.5 秒内不重复触发
  ├── 检查 API Key → 未配置时弹出警告
  │
  ├── getCheckedChanges(controlComponent, project)
  │     ├── 反射遍历组件树 → 找到 CheckinProjectPanel
  │     ├── 调用 getSelectedChanges() → 获取用户勾选的文件
  │     └── 降级 → ChangeListManager.defaultChangeList.changes
  │
  ├── findEditorField(controlComponent) → 递归找 EditorTextField
  ├── isGenerating = true（锁定按钮）
  │
  └── Task.Backgroundable（后台任务）
        │
        ├── buildDiff(project, selectedChanges)
        │     ├── 首选: git diff HEAD -- <勾选文件>（同时覆盖 staged + unstaged）
        │     ├── 降级: 无 HEAD 的新仓库依次尝试 git diff --staged / git diff
        │     ├── 附: 同一基准的 --stat 摘要 + git log --oneline -5 风格参考
        │     ├── 命令退出码非 0 时不使用其输出（避免 fatal 错误文本被当作 diff）
        │     └── 最终降级: SimpleDiff（Myers LCS 算法）+ ContentRevision
        │
        ├── buildPrompt(diffText)
        │     ├── 读取用户自定义 prompt（{diff} 占位符）
        │     ├── 未自定义 → 根据系统语言选择中/英文默认 prompt
        │     └── CommitPromptSupport.split() → systemPrompt（指令）+ userPrompt（diff 数据）
        │
        ├── indicator.checkCanceled()  // 清空前检查取消，防止编辑器内容被清空后任务取消导致数据丢失
        ├── invokeAndWait { editor.document.setText("") }  // 清空
        │
        └── callDeepSeek(apiKey, systemPrompt, userPrompt, onDelta)
              ├── POST https://api.deepseek.com/v1/chat/completions
              ├── 流式 (stream=true, SSE 解析)
              ├── 连接超时 15s, 读取超时 60s
              ├── onDelta → invokeLater → insertString() 实时写入
              └── 完成后 CommitMessageSanitizer.sanitize() 清洗 → invokeAndWait → setText() 覆盖
```

## 二、关键类

| 类名                       | 文件                                  | 职责                                                         |
|--------------------------|-------------------------------------|------------------------------------------------------------|
| `GenerateCommitAction`   | `actions/GenerateCommitAction.kt`   | 主 Action 类，继承 `AnAction`，注册在 `Vcs.MessageActionGroup`      |
| `CommitMessageSanitizer` | `actions/CommitMessageSanitizer.kt` | 输出清洗：去前言/围栏/序号/引号，只保留一行 subject，超长截断（纯函数，可单测）              |
| `CommitPromptSupport`    | `actions/CommitPromptSupport.kt`    | prompt 模板拆分为 system + user，保证 system 不残留 `{diff}`（纯函数，可单测） |
| `GitDiffSupport`         | `actions/GitDiffSupport.kt`         | git 命令执行（含退出码、超时）+ 超大 diff 截断（不依赖 IDE，可单测）                 |
| `GitCommandResult`       | `actions/GitDiffSupport.kt`         | git 命令结果：`exitCode` + `output`，`contentOrNull()` 只在成功时返回输出 |
| `SimpleDiff`             | `ui/chat/SimpleDiff.kt`             | 行级 diff 工具，Myers LCS 算法，输出 unified diff 格式                 |
| `DiffLine` / `DiffKind`  | `ui/chat/SimpleDiff.kt`             | diff 行数据类和枚举（ADD/DEL/CTX）                                  |

## 三、Diff 构建策略

### 优先级

```
1. git diff HEAD -- <用户勾选的文件>
   └── 同时覆盖 staged + unstaged，与 IDEA 实际提交的「勾选文件工作区内容」一致
2. 仓库还没有任何提交（rev-parse --verify HEAD 失败）时，依次尝试：
   git diff --staged -- <勾选文件> → git diff -- <勾选文件>
   └── 新仓库已 add 的文件只能通过 --staged 看到
3. git 命令不可用、退出码非 0 或 diff 为空 → SimpleDiff（Myers LCS 算法） + ContentRevision
```

> 不使用「`--staged` 优先、为空再看工作区」的两段式：文件 add 之后继续修改时，
> `--staged` 只能看到旧版本，生成的 message 会漏掉最新改动。

### 命令执行约定

- stderr 合并进 stdout 便于排错，但**不能用「输出非空」判断是否有 diff**：
  非 git 目录、权限问题等场景会输出 `fatal: ...`。
- `GitCommandResult.contentOrNull()` 只在退出码为 0 且输出非空白时返回内容，
  其余情况返回 `null`，调用方据此走降级路径。
- 输出由守护线程读取（diff 可能远大于 64KB 管道缓冲区），主线程负责 10s 超时控制。

### 增强信息

除了 diff 内容本身，还附加以下信息帮助 LLM 生成更准确的 message：

1. **`git diff --stat`** — 变更文件摘要
2. **`git log --oneline -5`** — 最近 5 条 commit 日志（作为项目风格参考）

### 限制

| 限制项             | 值                  |
|-----------------|--------------------|
| 最多处理文件数（路径列表）   | 50 个               |
| 最多 diff 文件数（内容） | 30 个               |
| 总大小上限           | 50,000 字符          |
| 二进制文件           | 不处理（检测 null 字符后跳过） |

**路径列表截断说明**：当用户勾选文件数超过 50 个时，路径列表按用户勾选文件的原始顺序取前 50 个。该截断发生在
git diff 命令执行前，仅影响传递给 `git diff` 的路径参数数量，不影响 diff 内容的后续截断策略（详见 §九
超大 Diff）。

## 四、Prompt 模板

### 默认 Prompt 的输出契约

中/英文默认模板分别定义在 `AppSettingsService.DEFAULT_COMMIT_PROMPT_ZH` / `DEFAULT_COMMIT_PROMPT`，
两者契约一致，仅 description 语言不同：

| 约束             | 内容                                                                                            |
|----------------|-----------------------------------------------------------------------------------------------|
| 输出内容           | 只输出 commit message 本身：不要解释、前言、markdown 代码块、引号、表情符号                                            |
| 行数             | 只输出一行 subject，不写 body / footer                                                                |
| 格式             | `<type>(<scope>): <description>`；scope 可省略，只有能从文件路径明确判断模块时才保留，不允许编造                           |
| type 取值        | feat / fix / refactor / perf / docs / style / test / build / ci / chore / revert，无法判断时用 chore |
| description    | 动词开头，≤ 50 字，结尾不加句号；概括「做了什么、为什么」，不罗列文件名、不照抄 diff 行                                             |
| 破坏性变更          | 在 type 或 scope 后加 `!`（如 `feat(api)!: ...`），不另起 BREAKING CHANGE 段落                             |
| Recent commits | 仅作格式与语言参考，不复述其内容，不模仿 `WIP:` 等不规范前缀                                                            |
| 信息不足           | 输入被截断或只有文件清单 / --stat 摘要时给概括性描述，不编造类名、函数名或行为                                                  |

模板末尾保留 `{diff}` 占位符，拆分后 diff 进入 user 消息。

> 破坏性变更用 `!` 而不是 `BREAKING CHANGE:` 段落，是因为输出清洗只保留 subject 行（见 §五）。

### 自定义 Prompt

用户可在 **Settings > Tools > Code Assistant** 中自定义 prompt 模板，使用 `{diff}` 作为 diff
文本的占位符。例如：

```
根据以下 diff 生成中文 commit message，格式：<type>: <简要描述>
- type: feat/fix/refactor/chore/docs/test
- 描述不超过 50 字
- 如有破坏性变更，用 BREAKING CHANGE: 标注

{diff}
```

### 消息角色分离

API 调用时，prompt 被拆分为两个角色：

- **`system`** — 指令部分（`{diff}` 之前和之后的文本拼接，中间的 `{diff}` 占位符被替换为 diff 内容后放入
  `user`）
- **`user`** — 数据部分（diff 内容本身）

这样分离能让 LLM 更好地区分"指令"和"数据"，减少 prompt injection 风险。

拆分由 `CommitPromptSupport.split()` 完成，另外保证两点：

- system 中不残留字面量 `{diff}`（包括占位符出现多次、回退到默认模板的情况）
- 拆分后指令为空（例如用户只填了 `{diff}`）时回退到默认模板，且同样移除占位符

## 五、API 调用

### 端点

```
POST https://api.deepseek.com/v1/chat/completions
Authorization: Bearer <API Key>
Content-Type: application/json
```

### 请求体

```json
{
  "model": "deepseek-v4-pro",
  "messages": [
    {
      "role": "system",
      "content": "根据以下 git diff 生成简洁的中文 git commit message..."
    },
    {
      "role": "user",
      "content": "diff --git a/UserService.kt b/UserService.kt\n..."
    }
  ],
  "stream": true
}
```

### 流式处理

- **协议**: SSE（Server-Sent Events），`data: {...}` 格式
- **写入策略**:
    1. 每个 delta chunk → `invokeLater` + `runWriteAction` → `insertString()` 追加到编辑器
  2. 流完成后 → `CommitMessageSanitizer.sanitize()` 清洗 → `invokeAndWait` + `setText()` 覆盖
     （用户中途手动编辑过时保留用户内容）
- **超时**: 连接 15s，读取 60s

### 输出清洗

prompt 的输出契约只能降低杂质出现的概率，`CommitMessageSanitizer` 提供确定性兜底：

| 步骤 | 处理                                                        |
|----|-----------------------------------------------------------|
| 1  | 丢弃空行和 ```` ``` ```` / `~~~` 围栏行（围栏内的内容保留）                 |
| 2  | 去掉列表序号与符号（`1.`、`2)`、`-`、`*`），去掉成对引号、反引号、`**` 加粗           |
| 3  | 取第一条符合 Conventional Commits 的行，跳过「好的，以下是…」等前言；找不到则取第一条有效行 |
| 4  | 只保留这一行 subject，丢弃解释性正文和其余候选                               |
| 5  | 去掉结尾句号                                                    |
| 6  | 超过 72 字符时截断，优先在标点或空格处断开                                   |

完全提取不到内容时返回空字符串，调用方回退为原始输出的 `trim()`，不会把提交框清空。

merge 场景同样经过清洗，但因为 merge message 通常不带 type 前缀，走第 3 步的「取第一条有效行」分支。

### 错误处理

- **API Key 未配置**: 弹出警告对话框
- **网络错误**: 在 UI 线程显示错误
- **生成中重复点击**: 1.5s 防抖 + `isGenerating` 禁用按钮

## 六、用户交互

### 按钮位置

按钮通过 `plugin.xml` 注册在 `Vcs.MessageActionGroup` 中，自动出现在 IntelliJ IDEA Commit
对话框的消息输入框旁边：

```xml

<action id="AiAssistant.GenerateCommit" class="com.aiassistant.actions.GenerateCommitAction"
        text="%action.generate.commit">
    <!-- 实际文本值来自 messages_*.properties 中的 action.generate.commit 键 -->
    <add-to-group group-id="Vcs.MessageActionGroup" anchor="last" />
</action>
```

### 按钮状态

| 状态  | 行为                                                               |
|-----|------------------------------------------------------------------|
| 可见  | 有 commit 对话框时始终显示                                                |
| 启用  | `getCheckedChanges().isNotEmpty() && !isGenerating`（已勾选文件且未在生成中） |
| 禁用  | 未勾选任何文件时灰色不可点击                                                   |
| 生成中 | 按钮文字变为 "正在生成提交信息..."，禁用                                          |

### 用户勾选文件

获取用户在 Commit 对话框中勾选的文件：

1. 反射遍历组件树 → 找到 `CheckinProjectPanel` 类（`vcs-impl` 模块，仅运行时访问）
2. 调用 `getSelectedChanges()` 方法获取勾选文件列表
3. 如反射失败（新版 Commit UI） → 尝试 `ChangesBrowser` / `CommitChangeListPanel`
4. 所有反射路径失败 → 降级到 `ChangeListManager.defaultChangeList.changes`

### 流式写入

生成过程中，commit message 会实时流式写入编辑器，用户可以看到逐字生成的过程。生成完成后用户可以手动修改。

## 七、SimpleDiff 降级方案

当 `git` 命令不可用时（如非 Git VCS、git 未安装），使用纯 Kotlin 实现的 `SimpleDiff`：

- **算法**: Myers LCS（最长公共子序列）
- **输出格式**: Unified diff（与 `git diff` 格式一致）
- **差异化**: `SimpleDiff` 仅做行级比较，不包含 `--stat` 摘要和 `git log` 风格参考

```kotlin
// SimpleDiff 核心接口
data class DiffLine(val kind: DiffKind, val content: String)
enum class DiffKind { ADD, DEL, CTX }

fun diff(oldLines: List<String>, newLines: List<String>): List<DiffLine>
fun toUnifiedDiff(oldName: String, newName: String, diff: List<DiffLine>): String
```

## 八、配置项

| 配置项           | 存储方式                  | 默认值               | 说明                         |
|---------------|-----------------------|-------------------|----------------------------|
| Commit Prompt | `PropertiesComponent` | `""`（空=使用默认）      | 自定义 prompt 模板，`{diff}` 占位符 |
| API Key       | `PasswordSafe`        | —                 | 与 Agent、补全共用               |
| Model         | `PropertiesComponent` | `deepseek-v4-pro` | 与 Agent、补全共用               |

## 九、边界情况处理

### 空 diff（无变更）

当所有变更文件被取消勾选，或 diff 内容为空时：

- 按钮仍可见但点击后弹出提示：`"没有检测到代码变更，请勾选需要提交的文件"`
- 不发起 API 调用
- `isGenerating` 保持 `false`

### Merge Commit

检测到 merge commit 场景（`.git/MERGE_HEAD` 存在或 `git diff --staged` 包含 merge 特征）时：

- 使用专门的 merge prompt 模板：`"生成一个简洁的 merge commit message，描述合并的内容"`
- 不强行要求 Conventional Commits 格式
- diff 内容仍然正常采集（包含冲突解决后的变更）

### 超大 Diff（超出 Token 限制）

当 diff 总字符数超过 50,000 上限时：

1. 优先保留 `git diff --stat` 摘要（变更文件列表 + 增删行数统计）
2. 选取前 30 个文件的 diff 内容（按变更行数降序）
3. 每个文件的 diff 截断到前 500 行
4. 尾部标注：`... (共 {totalFiles} 个文件变更，仅展示前 30 个文件的 diff)`
5. 如果截断后仍超过 50,000 字符 → 仅发送 `--stat` 摘要，不发送逐文件 diff

### 无 Staged Changes 且无 Unstaged Changes

（新仓库、刚 commit 完）时：

- `getCheckedChanges()` 返回空列表
- 按钮隐藏（`changes.isNotEmpty()` = false）
- 不发起任何操作

## 十、已知限制

- 仅支持 Git VCS，其他版本控制系统（SVN、Mercurial）不支持
- 仅支持 DeepSeek Chat API（`/v1/chat/completions`），不支持其他 LLM 提供商
- 新版 IntelliJ IDEA Commit UI 的勾选文件获取依赖反射，可能存在兼容性风险
- 无手动停止生成按钮（生成过程中无法中断）
- 无历史记录（每次生成的 message 不保存历史）
- 请求体未设置 `temperature` / `max_tokens`，同一 diff 多次生成的措辞可能不同
- merge 检测条件 2 用 `stagedDiff.contains("=======")` 等子串匹配，文档分隔线、
  Markdown setext 标题等内容可能误判为 merge，从而改用 merge prompt 并忽略自定义 prompt
- 超大 diff 截断按变更行数降序保留文件，lock 文件、生成代码等大体积变更可能挤掉业务改动的上下文
- 勾选文件中同时存在 tracked 修改和未跟踪新文件时，走 git 分支后新文件只出现在
  `Changed files` 列表中，其内容不进入 diff（仅当 tracked 变更为空走 SimpleDiff 时才包含内容）

## 十一、测试

| 测试类                          | 覆盖内容                                                                                                        |
|------------------------------|-------------------------------------------------------------------------------------------------------------|
| `CommitMessageSanitizerTest` | 前言/围栏/序号/引号/加粗清洗、候选选择、正文丢弃、merge 输出退化、超长截断、空输入                                                              |
| `CommitPromptSupportTest`    | 指令与 diff 分离、占位符残留、多次占位符、空指令回退                                                                               |
| `GitDiffSupportTest`         | 真实 git 进程：非 git 目录失败不产出可用内容、可执行文件缺失不抛异常、无 HEAD 检测、`diff HEAD` 覆盖 staged + unstaged；diff 截断的排序、文件数与行数上限、尾部标注 |
