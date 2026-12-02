package com.fish.codeagent.commands

/** Reserved system slash commands and built-in starter custom command templates. */
internal object BuiltinCustomCommands {
    val RESERVED_SYSTEM_COMMANDS: Set<String> = setOf(
        "goal", "plan", "compact", "changes", "review", "rules", "skills",
        "memory", "agents", "hooks", "tasks", "commands", "permissions", "checkpoints", "new",
    )

    val BUILTIN_ORDER: Map<String, Int> = mapOf("explain" to 0, "fix-bug" to 1, "pr-summary" to 2, "add-tests" to 3)

    val BUILTIN_COMMANDS: List<CustomCommand> = listOf(
        CustomCommand(
            name = "explain",
            description = "剖析代码结构、核心逻辑与上下游调用链路（Plan 只读）",
            argumentHint = "<文件路径、符号名或问题>",
            mode = CommandMode.PLAN,
            template = """
                请只读分析目标代码并给出清晰、有条理的技术讲解：
                1. 概述职责边界与整体数据/控制流。
                2. 标出关键文件、核心函数与上下游调用关系。
                3. 指出潜在边界条件、隐含假设或容易踩坑之处。

                分析目标：
                ${'$'}ARGUMENTS
            """.trimIndent(),
            scope = CommandScope.BUILTIN,
        ),
        CustomCommand(
            name = "fix-bug",
            description = "定位 Bug 根因、实施最小改动修复并验证结果",
            argumentHint = "<报错日志、复现路径或问题现象>",
            mode = CommandMode.AGENT,
            template = """
                请按以下步骤排查并修复问题：
                1. 先定位问题涉及的源码与调用路径，确认真正根因（禁止盲目猜测）。
                2. 制定最小必要改动方案，避免影响无关模块。
                3. 完成修复后运行相关构建或单元测试进行验证，并汇总改动与验证结果。

                问题描述：
                ${'$'}ARGUMENTS
            """.trimIndent(),
            scope = CommandScope.BUILTIN,
        ),
        CustomCommand(
            name = "pr-summary",
            description = "基于当前 Git 变更生成结构化 PR 摘要与风险清单（Plan 只读）",
            argumentHint = "[基准分支或重点关注项]",
            mode = CommandMode.PLAN,
            template = """
                请检查当前工作区的 Git 状态与 diff（只读），生成一份高质量的 Pull Request 摘要：
                - **变更目标**：一句话概括本次改动解决了什么问题。
                - **核心改动**：按模块列出关键文件与实现要点。
                - **风险与验证**：指出潜在回归风险、兼容性注意事项及建议验证步骤。

                补充上下文：
                ${'$'}ARGUMENTS
            """.trimIndent(),
            scope = CommandScope.BUILTIN,
        ),
        CustomCommand(
            name = "add-tests",
            description = "为指定模块或改动补充高价值单元测试与边界覆盖",
            argumentHint = "<目标文件、类或功能点>",
            mode = CommandMode.AGENT,
            template = """
                请为以下目标设计并编写高质量的自动化测试：
                1. 先阅读目标实现及现有测试风格，保持框架与命名一致。
                2. 覆盖核心正常路径、关键边界条件与异常防御分支。
                3. 运行测试套件确认新增与既有测试全部通过。

                测试目标：
                ${'$'}ARGUMENTS
            """.trimIndent(),
            scope = CommandScope.BUILTIN,
        ),
    )
}
