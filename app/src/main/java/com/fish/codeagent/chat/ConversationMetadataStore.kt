package com.fish.codeagent.chat

import com.fish.codeagent.chat.data.ConversationEntity
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.data.MessageStatus
import com.fish.codeagent.common.SafeFileIo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Serializable
private data class ConversationMetaPayload(val pinnedIds: List<Long> = emptyList())

/** Lightweight JSON store under `filesDir/conv_meta.json` for pinned conversation IDs. */
class ConversationMetadataStore(
    private val filesDir: File,
    eagerLoad: Boolean = true,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val lock = Any()
    private val metaFile: File get() = File(filesDir, FILE_NAME)

    @Volatile
    private var loaded: Boolean = eagerLoad
    private val _pinnedIds = MutableStateFlow(if (eagerLoad) loadPinnedIdsLocked() else emptySet())
    val pinnedIds: StateFlow<Set<Long>> = _pinnedIds.asStateFlow()

    suspend fun ensureLoaded() {
        if (loaded) return
        withContext(Dispatchers.IO) { synchronized(lock) { ensureLoadedLocked() } }
    }

    fun isPinned(conversationId: Long): Boolean = conversationId in _pinnedIds.value

    suspend fun isPinnedAsync(conversationId: Long): Boolean {
        ensureLoaded()
        return isPinned(conversationId)
    }

    fun togglePin(conversationId: Long): Boolean = synchronized(lock) {
        ensureLoadedLocked()
        val nextPinned = conversationId !in _pinnedIds.value
        setPinnedLocked(conversationId, nextPinned)
        nextPinned
    }

    suspend fun togglePinAsync(conversationId: Long): Boolean = withContext(Dispatchers.IO) { togglePin(conversationId) }

    fun setPinned(conversationId: Long, pinned: Boolean) = synchronized(lock) {
        ensureLoadedLocked()
        setPinnedLocked(conversationId, pinned)
    }

    suspend fun setPinnedAsync(conversationId: Long, pinned: Boolean) = withContext(Dispatchers.IO) {
        setPinned(conversationId, pinned)
    }

    fun remove(conversationId: Long) = setPinned(conversationId, false)

    suspend fun removeAsync(conversationId: Long) = withContext(Dispatchers.IO) { remove(conversationId) }

    fun sortWithPins(
        conversations: List<ConversationEntity>,
        pinned: Set<Long> = _pinnedIds.value,
    ): List<ConversationEntity> {
        if (pinned.isEmpty()) return conversations
        val (pinnedList, normalList) = conversations.partition { it.id in pinned }
        return pinnedList + normalList
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        _pinnedIds.value = loadPinnedIdsLocked()
        loaded = true
    }

    private fun setPinnedLocked(conversationId: Long, pinned: Boolean) {
        val current = _pinnedIds.value
        val updated = if (pinned) current + conversationId else current - conversationId
        if (updated == current) return
        _pinnedIds.value = updated
        persistLocked(updated)
    }

    private fun loadPinnedIdsLocked(): Set<Long> {
        val raw = SafeFileIo.readTextBoundedStrict(metaFile, MAX_META_BYTES) ?: return emptySet()
        return SafeFileIo.safeRunCatching {
            json.decodeFromString<ConversationMetaPayload>(raw).pinnedIds.toSet()
        }.getOrDefault(emptySet())
    }

    private fun persistLocked(ids: Set<Long>) {
        SafeFileIo.safeRunCatching {
            SafeFileIo.writeTextAtomically(
                metaFile,
                json.encodeToString(ConversationMetaPayload(pinnedIds = ids.sorted())),
                preservePermissions = false,
            )
        }
    }

    companion object {
        const val FILE_NAME = "conv_meta.json"
        private const val MAX_META_BYTES = 512 * 1024
    }
}

/** Formats a conversation and its messages into clean, portable Markdown transcript text. */
object ConversationMarkdownExporter {
    fun format(
        conversation: ConversationEntity,
        messages: List<MessageEntity>,
        exportedAtMs: Long = System.currentTimeMillis(),
    ): String = buildString {
        val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        val modeLabel = when {
            !conversation.agentMode -> "纯对话"
            conversation.planMode -> "Agent · Plan 模式"
            else -> "Agent 执行模式"
        }
        appendLine("# ${conversation.title.ifBlank { ChatRepository.DEFAULT_TITLE }}")
        appendLine()
        appendLine("- 工作区：`${conversation.workspaceId}`")
        appendLine("- 模式：$modeLabel")
        appendLine("- 导出时间：${dateFormat.format(Date(exportedAtMs))}")
        appendLine()
        appendLine("---")

        if (messages.isEmpty()) {
            appendLine()
            appendLine("_（暂无消息记录）_")
            return@buildString
        }
        for (msg in messages) {
            appendLine()
            when (msg.role) {
                MessageRole.USER -> {
                    appendLine("## 用户\n")
                    if (msg.content.isNotBlank()) appendLine(msg.content.trim())
                    val attachments = ImageAttachmentHelper.decodePathsJson(msg.attachmentsJson)
                    if (attachments.isNotEmpty()) {
                        appendLine("\n_附件：${attachments.joinToString(", ") { File(it).name }}_")
                    }
                }
                MessageRole.ASSISTANT -> {
                    appendLine("## Assistant\n")
                    if (msg.reasoning.isNotBlank()) {
                        appendLine("<details>\n<summary>思考过程</summary>\n\n${msg.reasoning.trim()}\n\n</details>\n")
                    }
                    when {
                        msg.content.isNotBlank() -> appendLine(msg.content.trim())
                        msg.toolCallsJson.isNotBlank() -> appendLine("_（调用工具中…）_")
                    }
                }
                MessageRole.TOOL -> {
                    val statusTag = when {
                        msg.status == MessageStatus.REJECTED -> "已拒绝"
                        msg.toolSuccess -> "成功"
                        else -> "失败"
                    }
                    appendLine("### 工具：`${msg.toolName.ifBlank { "tool" }}` ($statusTag)\n")
                    if (msg.toolDiff.isNotBlank()) {
                        val diffFence = safeFence(msg.toolDiff)
                        appendLine("${diffFence}diff\n${msg.toolDiff.trimEnd()}\n$diffFence\n")
                    }
                    if (msg.content.isNotBlank()) {
                        val clipped = msg.content.trim().take(MAX_TOOL_OUTPUT_CHARS)
                        val fence = safeFence(clipped)
                        appendLine("${fence}text\n$clipped")
                        if (msg.content.length > MAX_TOOL_OUTPUT_CHARS) appendLine("... (已截断)")
                        appendLine(fence)
                    }
                }
                MessageRole.COMPACT -> {
                    appendLine("> **[上下文压缩摘要]**")
                    msg.content.trim().lines().forEach { appendLine("> $it") }
                }
            }
        }
    }.trimEnd() + "\n"

    private fun safeFence(body: String): String {
        var maxRun = 2
        var cur = 0
        for (ch in body) {
            if (ch == '`') {
                if (++cur > maxRun) maxRun = cur
            } else {
                cur = 0
            }
        }
        return "`".repeat(maxRun + 1)
    }

    private const val MAX_TOOL_OUTPUT_CHARS = 4000
}
