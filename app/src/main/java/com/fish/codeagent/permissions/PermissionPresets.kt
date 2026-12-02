package com.fish.codeagent.permissions

data class PermissionPreset(
    val id: String,
    val title: String,
    val description: String,
    val effect: PermissionEffect,
    val toolName: String,
    val pattern: String,
    val note: String,
) {
    fun buildRule(scope: PermissionScope): PermissionRule = PermissionRule(
        id = "preset_${scope.id}_$id",
        effect = effect,
        toolName = toolName,
        pattern = pattern,
        note = note,
        enabled = true,
        scope = scope,
        presetId = id,
    )

    fun displaySpec(): String = PermissionSpecCodec.format(toolName, pattern)
}

object PermissionPresets {
    val all: List<PermissionPreset> = listOf(
        PermissionPreset(
            id = "allow_pytest",
            title = "允许 pytest 测试命令",
            description = "自动放行 pytest 单元测试命令，减少重复弹窗确认",
            effect = PermissionEffect.ALLOW,
            toolName = "run_command",
            pattern = "pytest *",
            note = "允许运行 pytest 测试",
        ),
        PermissionPreset(
            id = "allow_npm_test",
            title = "允许 npm test 测试命令",
            description = "自动放行 npm test 命令执行前端/Node 测试套件",
            effect = PermissionEffect.ALLOW,
            toolName = "run_command",
            pattern = "npm test *",
            note = "允许运行 npm test 测试",
        ),
        PermissionPreset(
            id = "deny_lockfiles",
            title = "禁止修改 *.lock 锁文件",
            description = "拦截对任意目录 *.lock 依赖锁文件的编辑、写入、补丁与删除操作",
            effect = PermissionEffect.DENY,
            toolName = "edit_file|write_file|apply_patch|delete_file|move_file",
            pattern = "**/*.lock",
            note = "禁止直接修改依赖锁文件，请通过包管理器更新",
        ),
        PermissionPreset(
            id = "ask_git_push",
            title = "推送 git push* 必须确认",
            description = "即使开启全自动或本会话放行，执行 git push* 时仍强制弹窗人工确认",
            effect = PermissionEffect.ASK,
            toolName = "run_command",
            pattern = "git push*",
            note = "推送远端仓库前需人工二次确认",
        ),
        PermissionPreset(
            id = "deny_env_files",
            title = "禁止读取或写入 .env 文件",
            description = "阻止工具读写工作区内任意 .env 敏感配置文件",
            effect = PermissionEffect.DENY,
            toolName = "read_file|edit_file|write_file|apply_patch|delete_file|move_file",
            pattern = "**/.env*",
            note = "禁止访问 .env 环境变量与凭据文件",
        ),
    )

    fun find(id: String): PermissionPreset? = all.firstOrNull { it.id == id }
}
