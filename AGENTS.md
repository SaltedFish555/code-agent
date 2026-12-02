# AGENTS.md

本文件为在本仓库（`code-agent`，Android 端本地编码 Agent 应用）中工作的 Coding Agent 提供架构导航、公共组件约定、安全/并发红线与验证门禁。

---

## 1. 项目概览与技术栈

- **定位**：运行在 Android 设备上的本地 AI 编程助手，集成 OpenAI 兼容 LLM 流式对话、工具调用、子代理、后台任务、内置 PRoot/Debian Linux 运行时、终端模拟器、Git/代码大纲/离线诊断、MCP、Skills、Memory、自定义斜杠命令、Hooks 与声明式权限引擎。
- **平台与工具链**：
  - `applicationId`: `com.fish.codeagent`
  - `minSdk = 26`（Android 8.0），`targetSdk = 36`，`compileSdk = 37`，Java 17，ABI 仅 `arm64-v8a`
  - Kotlin `2.4.21`、AGP `9.2.1`、KSP `2.3.14`、Jetpack Compose（Material 3）、Coroutines、Kotlinx Serialization、OkHttp 5、Room、DataStore Preferences、Termux Terminal Emulator
  - 依赖版本集中管理在 `gradle/libs.versions.toml`；手动 DI 装配入口为 `app/src/main/java/com/fish/codeagent/AppContainer.kt`。

---

## 2. 常用构建、测试与原生编译命令

```bash
# 全量编译 + 单元测试（逐任务加 --rerun 确保 0 警告核查与真实重跑）
./gradlew :app:compileDebugKotlin --rerun \
          :app:compileDebugUnitTestKotlin --rerun \
          :app:compileDebugAndroidTestKotlin --rerun \
          :app:testDebugUnitTest --rerun --console=plain

# 打包 Debug APK 与 Lint 检查（必须 0 Error，app/src/** 0 Warning）
./gradlew :app:assembleDebug :app:lintDebug --console=plain

# 跑单个测试类
./gradlew :app:testDebugUnitTest --tests 'com.fish.codeagent.permissions.PermissionRuleEngineTest' --console=plain

# 修改 scripts/native/{ca_sandbox.c,landlock_wrap.c} 后重编原生沙箱 .so
./scripts/build-sandbox-native.sh
```

**原生 `.so` 校验要求**：修改 `scripts/native/*.c` 后必须使用本机 Android NDK 重新编译 `app/src/main/assets/sandbox/libca_sandbox.so` 和 `app/src/main/jniLibs/arm64-v8a/liblandlock_wrap.so`，并用 `llvm-readelf -l -d` 确认：
1. 所有 `PT_LOAD` 段均满足 **16KB 页对齐**（`Align >= 0x4000`）；
2. `libca_sandbox.so` 保持 **零 `DT_NEEDED` 依赖**（仅允许弱符号 `__errno_location`），避免破坏 guest glibc/musl 加载。

---

## 3. 目录与模块职责

源码根路径：`app/src/main/java/com/fish/codeagent/`

| 目录 / 文件 | 核心职责 |
|---|---|
| `CodeAgentApp.kt`, `MainActivity.kt`, `AppContainer.kt` | 应用入口、深度链接处理、单例手动依赖注入与生命周期关闭 |
| `common/` | **跨模块唯一公共基础层**（文件 I/O、路径软链隔离、网络安全与取消、YAML Frontmatter） |
| `ui/` & `ui/components/` | Compose 导航（`AppNavHost`）、主题与跨管理面板共享 UI 组件（`ManagerUiComponents`） |
| `agent/` & `agent/tools/` | Agent 主循环、流式步骤、上下文压缩、历史构建、检查点回滚、工具策略/审批、内置文件/补丁/命令/联网工具 |
| `chat/`（含 `data/`, `llm/`, `ui/`） | 会话 ViewModel/协调器/Repository、Room 数据库与迁移、OpenAI 兼容 SSE 客户端、图片附件、会话导入导出、聊天 UI |
| `settings/` | DataStore 持久化、Android KeyStore `SecretCipher` 加密、模型配置与设置页 UI |
| `runtime/` | Debian Rootfs 下载/断点续传/校验/解压、PRoot 命令组装、`LinuxRuntime` 进程执行与超时清理 |
| `sandbox/` | 沙箱策略、本地 HTTP/CONNECT 代理（`SandboxNetworkProxy`）、高危命令分类、敏感文件探测与遮罩 |
| `permissions/` | Claude Code 风格声明式权限规则引擎、Shell 词法解析器、模式匹配与规则管理 UI |
| `hooks/` | `SessionStart` / `PreToolUse` / `PostToolUse` / `Stop` Hook 引擎、协议序列化与预设 |
| `terminal/` | Termux 前台终端服务（`TerminalService`）、终端视图与扩展按键栏 |
| `workspace/` | 多工作区管理、`WorkspacePathGuard`、Git 状态/Diff/提交/分支暂存、项目规则与内置代码编辑器 |
| `intel/` | 多语言符号大纲 `repo_map` 与离线只读 `diagnostics` 诊断工具 |
| `mcp/` | Streamable HTTP / Stdio MCP 客户端、会话管理与工具桥接 |
| `memory/` | 全局与项目持久化记忆存储（Markdown + Frontmatter）与 `memory` 工具 |
| `skills/` | 内置/全局/项目技能发现、加载（`load_skill`）与管理 UI |
| `commands/` | 自定义斜杠命令模板解析、参数展开与管理 UI |
| `subagent/` | 子代理定义存储、隔离执行器与权限/Hook 门禁 |
| `tasks/` | 后台长时进程管理、环形缓冲 + 磁盘分页日志与 `task_manage` 工具 |
| `goal/` | 自主 `/goal` 模式策略、自审循环与 Todo 持久化/进度条 |
| `review/` | 自动 Code Review 引擎与高危操作 `GuardianReviewer` 二次审批 |
| `scripts/` | 原生 C 沙箱源码（`scripts/native/`）与构建/部署脚本 |

---

## 4. 必须复用的公共基础设施（禁止重复造轮子）

新增或修改功能时，**优先复用以下单一事实来源**，禁止在各业务包内重新抄写同类工具：

- **文件 I/O、原子写、限长读、Shell 转义、禁用集合**：`common/SafeFileIo.kt`
  - `readUpToBytes` / `readFileUpToBytes` / `readTextBounded` / `readTextBoundedStrict`
  - `readLineBounded`（流式非预读，适用于 SSE/stdio）/ `readLineTruncated` / `isLikelyBinary`
  - `writeBytesAtomically` / `writeTextAtomically` / `writeOwnerOnlyText`（UUID 临时文件、fsync、`ATOMIC_MOVE`、保留 POSIX/+x 权限、拒绝覆写软链）
  - `safeRunCatching`（自动重抛 `CancellationException`）、`shellQuote`、`backupCorruptFile`、`readDisabledIdSet` / `writeDisabledIdSet`、`readWorkspaceDisabledIdMap` / `writeWorkspaceDisabledIdMap`
- **路径与软链隔离**：`common/PathConfinement.kt`
  - `resolveCanonicalLeftToRight`、`isConfinedWithin`、`createDirectoriesConfined`、`isNonSymlinkChild`
- **网络安全、Header 校验、即时取消与 Fence 剥离**：`common/NetworkSafety.kt`
  - `isExplicitLoopbackHost`、`unwrapIpv4MappedIpv6`、`isBlockedNonPublicAddress`
  - `isValidHeaderName` / `isValidHeaderValue` / `sanitizeHeaders`
  - `withImmediateCancellation`、`stripMarkdownFence`
- **YAML Frontmatter 解析与格式化**：`common/YamlFrontmatter.kt`
  - 支持 BOM/CRLF、0 缩进与缩进序列、显式空列表 `[]` 与缺省键区分、单遍转义/反转义
- **管理面板 Compose 基础组件**：`ui/components/ManagerUiComponents.kt`
  - `StatusBadgeChip`、`ManagerSheetTopBar`、`ManagerAddButton`、`ManagerErrorBanner`、`ManagerEmptyState`、`ManagerSectionHeader`、`ManagerItemCard`、`ConfirmDeleteDialog`
- **沙箱执行参数组装**：`runtime/ProotCommand.kt` 的 `SandboxExecOptions.forWorkspace(...)`
- **工具 JSON Schema 声明**：`agent/tools/AgentTool.kt` 的 `toolDef` / `prop` / `enumProp`

---

## 5. 不可破坏的安全、并发与兼容性红线

1. **Android `minSdk = 26` 兼容**：
   - 严禁调用 API 33+ 的 `InputStream.readNBytes(Int)` 等高版本 API（会导致 Android 8–12 运行时 `NoSuchMethodError`），统一用 `SafeFileIo.readUpToBytes`。
2. **路径穿越、软链与敏感文件保护**：
   - 严禁在软链展开前调用 `Path.normalize()`（否则 `symlink/..` 会被词法折叠导致逃逸），严禁将 POSIX 路径中的 `\` 替换为 `/`；统一通过 `PathConfinement` 逐段从左到右解析。
   - 敏感文件判定须同时检查**逻辑相对路径**与**规范真实路径**；Git Diff / Commit Message / Code Review 向外部 LLM 发送内容前，必须过滤 `SensitiveFileGuard` 命中项（**含重命名 `RENAMED` / `COPIED` 的 `oldPath`**）。
   - 所有目录递归遍历必须防软链环（维护已访问 canonical 目录集合并设深度上限）。
3. **Shell 权限、沙箱与信任边界**：
   - Shell 命令拆段、引号/转义、`$'\''`（ANSI-C）、`\<LF>` 续行符、独立 `&` 后台符、输出重定向、包装命令（`env`/`command`/`exec`）统一走 `PermissionShellParser`（`QuoteScannerState`），禁止另起简陋正则。
   - 项目级规则/Hook（`.codeagent/`、`.claude/`）**绝不能覆盖或禁用用户全局规则**（合并键带 scope 前缀），且 Agent 修改 `.codeagent/`、`.claude/` 须拦截自动放行；来自未信任仓库的自定义命令不得突破 Plan 模式升级为 Goal/Agent 模式。
   - Plan / `READ_ONLY` 模式下的 `run_command`、Shell Hook、Diagnostics 强制 `SandboxNetworkMode.OFFLINE`；`MemoryTool` 的 `save`/`delete` 视为写操作，禁止并入只读并行批或绕过审批。
   - 子代理必须经过 `PermissionRuleEngine` 与 `HookEngine` 且禁止启动后台任务；Stdio MCP 必须运行在当前活跃工作区沙箱内（工作区或沙箱策略变更时自动失效重连），密钥通过 `0600` 临时文件注入而非暴露在 argv；远端 MCP 声明的 `annotations.readOnlyHint: true` 仅可收紧、**不可覆盖用户 `readOnlyHint = false` 实现提权**。
4. **SSRF 与外部数据边界**：
   - 联网工具与本地代理须先解析并钉扎 IP（防 DNS Rebinding），校验 IPv4-mapped IPv6 / NAT64 / 内网 / 链路本地 / 云元数据地址，禁用自动跳转并逐跳复验；所有网络/文件读取必须有明确字节/行数上限，防止大响应或超长单行引发 OOM / Room `CursorWindow` 崩溃。
   - 外部文本拼入系统提示词（Memory、Skills、Code Review Diff、Guardian 审批上下文）须对闭合包装 XML 标签做中和转义。
5. **协程取消、并发安全与主线程纪律**：
   - 严禁在 `suspend` 函数中用裸 `runCatching` 或 `catch (e: Exception)` 吞掉 `CancellationException`——统一使用 `SafeFileIo.safeRunCatching` 或显式 `catch (e: CancellationException) { throw e }`。
   - 严禁对阻塞式 OkHttp/进程 I/O 使用单参数 `Job.invokeOnCompletion`（默认 `onCancelling = false`，取消时会挂死至读超时）——统一使用 `NetworkSafety.withImmediateCancellation`。
   - 严禁在主线程（含 `AppContainer` 构造、`init`、Composable 体内、ViewModel 主协程）执行磁盘扫描、文件读写、Base64 编解码或同步网络调用；Compose 状态收集统一使用 `collectAsStateWithLifecycle()`。
   - 涉及会话切换、工作区切换、附件导入、删除会话的异步任务须用代际版本号 / 串行取消 / `stopAndJoin` 防止旧任务晚到覆写新状态或触发 Room 外键冲突。
6. **密钥、存储与数据库**：
   - `SecretCipher` 仅在永久失效异常（`KeyPermanentlyInvalidatedException` / `UnrecoverableKeyException` / `InvalidKeyException`）时重置 KeyStore 密钥；瞬时失败必须抛异常中止保存，绝不静默覆盖为空。
   - `SettingsStore` 修改单条 ModelProfile 或 MCP Server 时须在 wire JSON 层原样保留其他未修改条目的密文，避免瞬时解密失败清空无关密钥。
   - 会话 JSON 导入/导出剥离非法 `attachmentsJson`；`ImageAttachmentHelper.isPathAllowed` 在目录未配置时必须 fail-closed。
   - `ChatDao` 存在多个测试 Fake 实现，修改 `ChatDao` 抽象方法时必须同步更新全部测试 Fake；新增表结构变更须提供完整 Room Migration。
7. **Android 组件与 Release 混淆**：
   - `AgentRunService` / `TerminalService` 使用 `START_NOT_STICKY`，严格处理 Android 12+ 前台服务启停竞态（入口先 `startForeground()` 再检查停止条件），避免僵尸常驻通知。
   - 外部 Intent 启动须捕获 `ActivityNotFoundException`；剪贴板/分享文本须控 Binder 长度上限。
   - 新增 `@Serializable` 自定义 `KSerializer` 或枚举类时，确认 `app/proguard-rules.pro` 覆盖完整。

---

## 6. 代码规范与提交前检查清单

- **文件体量与职责**：单个主源码 `.kt` 文件目标 **300–500 行**，硬上限 **`<= 800` 行**；职责膨胀时优先按内聚边界拆分，避免堆砌巨型文件或超长参数列表。
- **可读性优先**：保持标准惯用 Kotlin 排版，**禁止为了压行数用分号把多条语句挤在同一行或压缩超宽单行逻辑/Compose 表达式**，多参数内部调用保留具名参数。
- **静态卫生**：主代码中保持 **0 处 `!!`**、**0 处 `GlobalScope`**、**0 处 `runBlocking`**、**0 Kotlin 编译警告**、**0 `lintDebug` 错误与 `app/src/**` 警告**。
- **测试要求**：每次修复 Bug 或安全边界改动，必须补充对应的自动化回归单测（`app/src/test/**`），并执行第 2 节中的全量 `--rerun` 编译、单测与 `lintDebug` 验证通过后再提交。
