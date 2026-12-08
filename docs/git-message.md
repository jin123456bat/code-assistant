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
  ├── getCheckedChanges(event, controlComponent, project)
  │     ├── 首选: VcsDataKeys.COMMIT_WORKFLOW_UI → includedChanges + includedUnversionedFiles
  │     ├── 次之: 组件树中的 ChangesTree.includedSet（向上 parent 链 + 从窗口根节点向下找）
  │     ├── 再次: 反射 CheckinProjectPanel.getSelectedChanges()（旧版模态对话框）
  │     └── 全部失败 → CommitSelection.Unavailable，提示用户，**不退回 defaultChangeList**
  │
  ├── findEditorField(controlComponent) → 递归找 EditorTextField
  ├── isGenerating = true（锁定按钮）
  │
  └── Task.Backgroundable（后台任务）
        │
        ├── buildDiff(project, selectedChanges)
        │     ├── 首选: git diff HEAD -- <勾选文件>（同时覆盖 staged + unstaged）
        │     ├── 补充: git ls-files --others --exclude-standard 找出未跟踪新文件，追加 new file diff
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

| 类名                       | 文件                                  | 职责                                                           |
|--------------------------|-------------------------------------|--------------------------------------------------------------|
| `GenerateCommitAction`   | `actions/GenerateCommitAction.kt`   | 主 Action 类，继承 `AnAction`，注册在 `Vcs.MessageActionGroup`        |
| `CommitSelection`        | `actions/GenerateCommitAction.kt`   | 勾选范围读取结果：`Resolved(changes)`（空=用户没勾）/ `Unavailable`（认不出提交面板） |
| `CommitMessageSanitizer` | `actions/CommitMessageSanitizer.kt` | 输出清洗：去前言/围栏/多余候选/引号，保留 subject + body，subject 超长截断（纯函数，可单测）  |
| `CommitPromptSupport`    | `actions/CommitPromptSupport.kt`    | prompt 模板拆分为 system + user，保证 system 不残留 `{diff}`（纯函数，可单测）   |
| `GitDiffSupport`         | `actions/GitDiffSupport.kt`         | git 命令执行（含退出码、超时）+ 未跟踪文件识别 + 超大 diff 截断（不依赖 IDE，可单测）         |
| `GitCommandResult`       | `actions/GitDiffSupport.kt`         | git 命令结果：`exitCode` + `output`，`contentOrNull()` 只在成功时返回输出   |
| `SimpleDiff`             | `ui/chat/SimpleDiff.kt`             | 行级 diff 工具，Myers LCS 算法，输出 unified diff 格式                   |
| `DiffLine` / `DiffKind`  | `ui/chat/SimpleDiff.kt`             | diff 行数据类和枚举（ADD/DEL/CTX）                                    |

## 三、Diff 构建策略

### 优先级

```
1. git diff HEAD -- <用户勾选的文件>
   └── 同时覆盖 staged + unstaged，与 IDEA 实际提交的「勾选文件工作区内容」一致
2. 勾选中存在未跟踪新文件（从未 git add）时，额外补一段 new file diff
   └── git diff 的任何形式都不会输出未跟踪文件内容，不补的话模型只能看到文件名
3. 仓库还没有任何提交（rev-parse --verify HEAD 失败）时，依次尝试：
   git diff --staged -- <勾选文件> → git diff -- <勾选文件>
   └── 新仓库已 add 的文件只能通过 --staged 看到
4. git 命令不可用、退出码非 0 或 diff 为空 → SimpleDiff（Myers LCS 算法） + ContentRevision
```

### 未跟踪新文件

```
git ls-files --others --exclude-standard -- <勾选文件>   → 未跟踪路径集合
  ├── --exclude-standard：被 .gitignore 排除的文件不算待提交内容
  ├── 已 add 的新文件不在结果里（它已经出现在 git diff HEAD 中，不能重复追加）
  └── 命中集合的新增文件 → newFileDiffBlock()：diff --git 头 + new file mode + ---/+++ + 前 500 行
```

使用标准 `diff --git` 文件头是为了让超大 diff 截断（`GitDiffSupport.truncateDiff`）能按文件正确拆分。
命令失败时返回空集合，按「没有未跟踪文件」继续，不影响主流程。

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
| 输出结构           | 第一行 subject → 空一行 → body；不写 footer                                                            |
| subject 格式     | `<type>(<scope>): <description>`；scope 可省略，只有能从文件路径明确判断模块时才保留，不允许编造                           |
| type 取值        | feat / fix / refactor / perf / docs / style / test / build / ci / chore / revert，无法判断时用 chore |
| description    | 动词开头，≤ 50 字，结尾不加句号；概括「做了什么」，不罗列文件名、不照抄 diff 行                                                 |
| body（为什么这么改）   | 2~4 句，需要分点时用以 `- ` 开头的要点；写清要解决的问题、不改的后果、关键实现取舍、对调用方或外部行为的影响                                   |
| body 边界        | 只写 diff 能支撑的依据，不编造需求背景、issue 编号、测试结果或性能数据；不复述 subject、不逐行翻译 diff                              |
| 破坏性变更          | 在 type 或 scope 后加 `!`（如 `feat(api)!: ...`），并在 body 说明影响，不另起 BREAKING CHANGE 段落                |
| Recent commits | 仅作格式与语言参考，不复述其内容，不模仿 `WIP:` 等不规范前缀                                                            |
| 信息不足           | 输入被截断或只有文件清单 / --stat 摘要时给概括性描述，body 只写一句，不编造类名、函数名或行为                                        |

模板末尾保留 `{diff}` 占位符，拆分后 diff 进入 user 消息。

> 输出示例：
>
> ```
> fix(agent): 提交信息只基于勾选的文件生成
>
> 旧实现只沿组件 parent 链查找提交面板，新版非模态提交窗口里找不到，
> 于是退回默认变更列表，把用户没勾选的改动也发给了模型。
> 现在改读 CommitWorkflowUi 的 includedChanges，与本次实际提交范围一致。
> ```
>
> 破坏性变更仍用 `!` 而不是 `BREAKING CHANGE:` 段落，影响描述放在 body 里（见 §五 清洗规则）。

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

| 步骤 | 处理                                                                                                    |
|----|-------------------------------------------------------------------------------------------------------|
| 1  | 丢弃 ```` ``` ```` / `~~~` 围栏行（围栏内的内容保留）；空行保留，它是 subject 与 body 的分界                                     |
| 2  | 找 subject：第一条符合 Conventional Commits 的行（先去掉 `1.`、`-` 等序号与成对引号/反引号/加粗），找不到则取第一条有效行，此前的「好的，以下是…」等前言随之丢弃 |
| 3  | subject 去掉结尾句号，超过 72 字符时截断，优先在标点或空格处断开                                                                |
| 4  | 提取 body：subject 之后的内容原样保留（列表符号 `- ` 属于有效排版），去掉成对包裹符号                                                  |
| 5  | body 中再出现一条符合规范的 subject 行 → 判定为模型的第二个候选，正文在那里截断                                                      |
| 6  | 前导空行丢弃、连续空行折叠、末尾空行去掉；subject 与 body 之间固定补一个空行；body 最多保留 12 行                                          |

完全提取不到内容时返回空字符串，调用方回退为原始输出的 `trim()`，不会把提交框清空。

merge 场景同样经过清洗，但因为 merge message 通常不带 type 前缀，走第 2 步的「取第一条有效行」分支，
body 也照常保留。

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

| 状态       | 行为                                                                |
|----------|-------------------------------------------------------------------|
| 可见       | 有 commit 对话框时始终显示                                                 |
| 启用       | 已勾选文件且未在生成中；认不出提交面板时也保持可点（见下）                                     |
| 禁用       | 已识别提交面板但未勾选任何文件，或正在生成中                                            |
| 生成中      | 按钮文字变为 "正在生成提交信息..."，禁用                                           |
| 无法识别勾选范围 | 点击后弹出 `action.generate.noselection` 警告并写日志，**不发起 API 调用、不退回全量变更** |

### 用户勾选文件

只把用户勾选的文件发给模型，读取按以下优先级：

1. **`VcsDataKeys.COMMIT_WORKFLOW_UI`**（官方入口，首选）
   `AbstractCommitWorkflowHandler.uiDataSnapshot()` 会把 `COMMIT_WORKFLOW_HANDLER` /
   `COMMIT_WORKFLOW_UI` 放进提交面板的 dataContext，模态对话框与非模态 Commit 工具窗口都适用。
   读取 `getIncludedChanges()` + `getIncludedUnversionedFiles()`（反射调用：直接属性访问在本项目
   编译 classpath 下编译不过，字节码 getter 存在），与本次实际提交范围一致。
2. **组件树中的 `ChangesTree.includedSet`**
   先沿 parent 链向上找，找不到再从 `SwingUtilities.getWindowAncestor()` 根节点深度优先向下找。
   **必须向下找**：非模态提交窗口（`ChangesViewCommitPanel`）里 changes 树和 message 输入框是
   兄弟节点，只向上找永远找不到。
3. **旧版 `CheckinProjectPanel.getSelectedChanges()`**（反射，`vcs-impl` 模块）

三条途径都失败 → `CommitSelection.Unavailable`，提示用户并记录日志。
已识别面板但用户一个都没勾 → `Resolved(emptyList())`，按钮禁用。

> **历史问题**：旧实现在所有反射路径失败后退回 `ChangeListManager.defaultChangeList.changes`，
> 而新版提交窗口里它要找的 `CheckinProjectPanel` / `ChangesBrowser` / `CommitChangeListPanel`
> 都不在 parent 链上，于是**每次生成都把默认变更列表的全部文件 diff 发给模型**。
> 现在任何失败都只会导致「不生成」，不会再退化为全量 diff。

未版本控制文件（Unversioned Files）不在 `Change` 列表里，会被包装成「新增文件」的 `Change`
（`Change(null, CurrentContentRevision(path))`）；勾选目录时展开为其中的文件，上限 200 个。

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

- 已识别提交面板，`getCheckedChanges()` 返回 `Resolved(emptyList())`
- 按钮禁用（`changes.isEmpty()`）
- 不发起任何操作

### 无法识别勾选范围

提交面板结构与已知实现都不匹配（例如未来的 IDE 大版本改动）时：

- `getCheckedChanges()` 返回 `CommitSelection.Unavailable`，按钮保持可点
- 点击后弹出警告（`action.generate.noselection`），并写一条 `AppLogger.info` 日志
- 不发起 API 调用，也不会退回默认变更列表的全量 diff

## 十、已知限制

- 仅支持 Git VCS，其他版本控制系统（SVN、Mercurial）不支持
- 仅支持 DeepSeek Chat API（`/v1/chat/completions`），不支持其他 LLM 提供商
- 勾选范围依赖平台提交面板的 dataContext 与组件结构，IDE 大版本改动后可能退化为「无法识别勾选范围」
- **hunk 级部分勾选按整个文件处理**：在 diff 预览里只勾选部分代码块时，
  `includedChanges` / `includedSet` 给出的仍是整个 `Change`，目前不会按 hunk 裁剪 diff
- 无手动停止生成按钮（生成过程中无法中断）
- 无历史记录（每次生成的 message 不保存历史）
- 请求体未设置 `temperature` / `max_tokens`，同一 diff 多次生成的措辞可能不同
- merge 检测条件 2 用 `stagedDiff.contains("=======")` 等子串匹配，文档分隔线、
  Markdown setext 标题等内容可能误判为 merge，从而改用 merge prompt 并忽略自定义 prompt
- 超大 diff 截断按变更行数降序保留文件，lock 文件、生成代码等大体积变更可能挤掉业务改动的上下文
- 用户自定义的 commit prompt 仍要求「只输出一行」时，模型会照做；清洗器不会凭空补 body

## 十一、测试

| 测试类                          | 覆盖内容                                                                                                                                          |
|------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------|
| `CommitMessageSanitizerTest` | 前言/围栏/序号/引号/加粗清洗、候选选择、**body（修改原因）保留与折叠**、多候选截断、body 行数上限、merge 输出退化、subject 超长截断、空输入                                                         |
| `CommitPromptSupportTest`    | 指令与 diff 分离、占位符残留、多次占位符、空指令回退                                                                                                                 |
| `GitDiffSupportTest`         | 真实 git 进程：非 git 目录失败不产出可用内容、可执行文件缺失不抛异常、无 HEAD 检测、`diff HEAD` 覆盖 staged + unstaged；**未跟踪文件识别（排除已跟踪/已 add/被 ignore）**；diff 截断的排序、文件数与行数上限、尾部标注 |

勾选范围读取（`getCheckedChanges`）依赖真实 IDE 提交窗口的 dataContext 与组件树，目前没有自动化测试，
需要在 `runIde` 里手工验证：只勾选部分文件 → 生成的 message 不应提及未勾选的文件。
每次生成都会写一条日志（只含数量与来源，不含代码内容），可据此核对：

```
生成提交信息：2 个勾选变更，来源 CommitWorkflowUi
```
