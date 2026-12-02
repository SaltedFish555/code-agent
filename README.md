# Code Agent

运行在 Android 设备上的本地 AI 编程助手（Local Coding Agent）。集成了 OpenAI 兼容多模型流式对话、完整工具调用闭环、内置 PRoot / Debian Linux 运行时、Termux 终端、多工作区 Git 管理、MCP 协议、Skills / Memory / Hooks / 声明式权限引擎与多层原生沙箱隔离。

## 核心特性

### 1. 智能体引擎与交互体验
- **OpenAI 兼容流式引擎**：支持多 Model Profile 切换、Reasoning Effort 调节、图片多模态附件（带 EXIF 校正与压缩）、断点重试与即时取消。
- **Agent 模式与纯聊天模式**：支持工具调用、只读并行批执行、实时 Steering 插话排队、主动 `ask_user` 交互提问、上下文自动压缩（`ContextCompactor`）与 Token 用量统计。
- **Plan 模式与 `/goal` 自主闭环**：支持只读规划后一键批准执行，以及 `/goal` 多轮自审与持久化 Todo 进度条。
- **子代理与后台任务**：支持按角色派生隔离的子代理（`spawn_subagent`），以及可查看分页日志、发送 stdin 与随时终止的后台长时任务（`task_manage`）。
- **检查点回滚与会话流转**：支持每轮文件修改快照、多轮时间轴回滚、会话分支（Fork）、跨会话全文检索与 JSON/Markdown 导入导出。

### 2. 内置 Linux 运行时与代码工程能力
- **内置 Debian Rootfs + PRoot**：支持在线断点续传下载（SHA-256 校验）与本地导入，无需 Root 权限即可在 Android 设备运行真实 Linux 命令与开发工具链。
- **内置终端模拟器**：基于 Termux Terminal Emulator，提供前台终端服务与扩展按键栏。
- **多工作区与 Git 管理**：支持多项目目录管理、远程仓库克隆、状态/Diff 预览、AI 生成 Commit Message、分支切换/暂存（Stash）与内置语法高亮代码编辑器。
- **代码智能（Code Intelligence）**：内置多语言符号大纲提取（`repo_map`）与只读离线项目诊断（`diagnostics`）。
- **可扩展生态**：
  - **MCP**：支持 Streamable HTTP 与沙箱化 Stdio MCP Server，自动发现并桥接工具。
  - **Skills & Custom Commands**：支持内置/全局/项目级技能（`load_skill`）与自定义斜杠命令模板。
  - **Memory**：支持全局与项目级持久化 Markdown 记忆。

### 3. 安全、权限与多层沙箱
- **原生 + 内核级沙箱隔离**：结合 `Landlock`（`liblandlock_wrap.so`，支持 ABI v4 TCP 规则）与零依赖 `LD_PRELOAD` 拦截库（`libca_sandbox.so`），配合本地域名白名单代理（`SandboxNetworkProxy`）与敏感文件遮罩（`SensitiveFileGuard`）。
- **声明式权限引擎与 Hooks**：支持 Claude Code 风格的 `ALLOW` / `ASK` / `DENY` 规则、一键审批记忆、`SessionStart` / `PreToolUse` / `PostToolUse` / `Stop` Hook 以及高危操作二次审批（`GuardianReviewer`）。
- **本地加密存储**：所有 API Key、MCP Token 与自定义 Header 均通过 Android KeyStore（AES-256-GCM）本地加密存储。

## 环境要求

- **Android 设备**：Android 8.0+（`minSdk = 26`，`arm64-v8a` 架构）
- **开发构建环境**：JDK 17、Android SDK（`compileSdk = 37`）
- **重编原生沙箱库（可选）**：Android NDK（仓库已内置预编译且满足 16KB 页对齐的 `arm64-v8a` `.so`）

## 快速开始

### 1. 克隆项目

```bash
git clone https://github.com/SaltedFish555/code-agent.git
cd code-agent
```

### 2. 构建与运行测试

```bash
# 全量编译 + 单元测试
./gradlew :app:compileDebugKotlin --rerun \
          :app:compileDebugUnitTestKotlin --rerun \
          :app:compileDebugAndroidTestKotlin --rerun \
          :app:testDebugUnitTest --rerun --console=plain

# 构建 Debug APK 与 Lint 检查
./gradlew :app:assembleDebug :app:lintDebug --console=plain
```

### 3. 安装到已连接的 Android 设备

```bash
./scripts/deploy.sh
```

### 4. 重新编译原生沙箱库（仅修改 `scripts/native/*.c` 时需要）

```bash
./scripts/build-sandbox-native.sh
```

## 项目结构

```text
app/src/main/java/com/fish/codeagent/
├── AppContainer.kt         # 手动依赖注入装配入口
├── common/                 # 跨模块公共基础层（安全 I/O、路径软链隔离、网络安全、YAML）
├── agent/                  # Agent 主循环、流式步骤、上下文压缩、检查点、内置工具
├── chat/                   # Room 数据库、OpenAI 兼容 SSE 客户端、会话状态与聊天 UI
├── settings/               # DataStore、Android KeyStore 加密、模型与沙箱设置 UI
├── runtime/                # Debian Rootfs 安装器、PRoot 命令组装、Linux 进程执行器
├── sandbox/                # 沙箱策略、本地代理、高危命令分类、敏感文件保护
├── permissions/            # 声明式权限规则引擎、Shell 词法解析器与规则管理
├── hooks/                  # 生命周期 Hook 引擎、协议序列化与预设
├── terminal/               # Termux 前台终端服务与终端 UI
├── workspace/              # 多工作区管理、路径守卫、Git 管理与代码编辑器
├── intel/                  # 多语言符号大纲（repo_map）与离线诊断（diagnostics）
├── mcp/                    # Streamable HTTP / Stdio MCP 客户端与工具桥接
├── memory/                 # 持久化记忆存储与工具
├── skills/                 # 技能发现、加载与管理
├── commands/               # 自定义斜杠命令模板解析与展开
├── subagent/               # 子代理定义、隔离执行器与权限门禁
├── tasks/                  # 后台长时任务管理与分页日志
├── goal/                   # /goal 自主自审模式与 Todo 追踪
├── review/                 # 自动 Code Review 与高危操作 Guardian 审批
└── ui/                     # Compose 导航、主题与共享管理面板组件
scripts/
├── native/                 # 原生 C 沙箱源码（ca_sandbox.c, landlock_wrap.c）
├── build-sandbox-native.sh # NDK 交叉编译 16KB 对齐沙箱 .so
├── build-libtermux.sh      # 编译 16KB 对齐 libtermux.so
├── fetch-proot.sh          # 下载并校验 PRoot / talloc / shmem
└── deploy.sh               # 编译并通过 ADB 安装启动
```

更详细的架构约束与开发规范见 [AGENTS.md](./AGENTS.md)。

## 开源协议

本项目基于 [MIT License](./LICENSE) 开源。
