package com.fish.codeagent.memory

enum class MemoryScope(val id: String, val displayName: String) {
    GLOBAL("global", "全局"),
    PROJECT("project", "当前项目");

    companion object {
        fun fromId(id: String?): MemoryScope? =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) }
    }
}

enum class MemoryType(
    val id: String,
    val displayName: String,
    val shortLabel: String,
    val hint: String,
    val defaultScope: MemoryScope,
    val promptPriority: Int,
) {
    USER("user", "用户画像", "User", "用户角色、技术偏好与沟通风格", MemoryScope.GLOBAL, 1),
    FEEDBACK("feedback", "行为反馈", "Feedback", "用户明确纠正或确认的做法与工作约定", MemoryScope.GLOBAL, 0),
    PROJECT("project", "项目上下文", "Project", "非代码自明的项目决策、状态、约束与目标", MemoryScope.PROJECT, 2),
    REFERENCE("reference", "外部参考", "Reference", "外部系统、文档或看板入口指针（不存密钥）", MemoryScope.PROJECT, 3);

    companion object {
        fun fromId(id: String?): MemoryType? =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) }
    }
}

data class MemoryEntry(
    val id: String,
    val name: String,
    val description: String,
    val type: MemoryType,
    val scope: MemoryScope,
    val content: String,
    val updatedAt: Long,
    val fileName: String,
)
