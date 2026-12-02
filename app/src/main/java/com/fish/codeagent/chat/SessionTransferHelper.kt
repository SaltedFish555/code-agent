package com.fish.codeagent.chat

import com.fish.codeagent.BuildConfig
import com.fish.codeagent.chat.data.ConversationEntity
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.data.MessageStatus
import com.fish.codeagent.chat.llm.ToolCallPayload
import com.fish.codeagent.common.SafeFileIo
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.io.InputStreamReader

@Serializable
data class SessionExportMeta(
    val exportedAt: Long = System.currentTimeMillis(),
    val appVersion: String = BuildConfig.VERSION_NAME,
    val pinned: Boolean = false,
    val sourceConversationId: Long = 0L,
)

@Serializable
data class ExportedConversation(
    val title: String,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val workspaceId: String = "default",
    val agentMode: Boolean = true,
    val planMode: Boolean = false,
    val lastPromptTokens: Int = 0,
    val totalPromptTokens: Long = 0L,
    val totalCompletionTokens: Long = 0L,
    val compactedSummary: String = "",
    val compactedBeforeMessageIndex: Int = -1,
)

@Serializable
data class ExportedMessage(
    val role: String,
    val content: String,
    val reasoning: String = "",
    val status: String = MessageStatus.DONE,
    val createdAt: Long = 0L,
    val toolCallsJson: String = "",
    val toolCallId: String = "",
    val toolName: String = "",
    val toolDiff: String = "",
    val toolSuccess: Boolean = true,
    val attachmentsJson: String = "",
)

@Serializable
data class SessionBundle(
    val schemaVersion: Int = SessionTransferHelper.CURRENT_SCHEMA_VERSION,
    val meta: SessionExportMeta = SessionExportMeta(),
    val conversation: ExportedConversation,
    val messages: List<ExportedMessage> = emptyList(),
)

/**
 * Versioned JSON bundle exporter/importer and full-text search snippet formatter for chat sessions.
 */
object SessionTransferHelper {
    const val CURRENT_SCHEMA_VERSION = 1
    const val MAX_IMPORT_CHARS = 10 * 1024 * 1024
    const val MAX_IMPORT_MESSAGES = 5_000
    private const val MAX_TITLE_CHARS = 48

    private val VALID_ROLES = setOf(
        MessageRole.USER,
        MessageRole.ASSISTANT,
        MessageRole.TOOL,
        MessageRole.COMPACT,
    )

    private val VALID_STATUSES = setOf(
        MessageStatus.DONE,
        MessageStatus.STOPPED,
        MessageStatus.ERROR,
        MessageStatus.REJECTED,
        MessageStatus.STREAMING,
    )

    private val SAFE_WORKSPACE_REGEX = Regex("^[A-Za-z0-9._-]+$")
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val FILENAME_UNSAFE_REGEX = Regex("[^A-Za-z0-9\\u4E00-\\u9FA5._-]+")

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    fun exportJsonBundle(
        conversation: ConversationEntity,
        messages: List<MessageEntity>,
        meta: SessionExportMeta = SessionExportMeta(sourceConversationId = conversation.id),
    ): String {
        val compactedIdx = if (conversation.compactedBeforeMessageId > 0L) {
            messages.indexOfLast { it.id <= conversation.compactedBeforeMessageId }
        } else {
            -1
        }
        val bundle = SessionBundle(
            schemaVersion = CURRENT_SCHEMA_VERSION,
            meta = meta,
            conversation = ExportedConversation(
                title = conversation.title.ifBlank { ChatRepository.DEFAULT_TITLE },
                createdAt = conversation.createdAt,
                updatedAt = conversation.updatedAt,
                workspaceId = conversation.workspaceId.ifBlank { "default" },
                agentMode = conversation.agentMode,
                planMode = conversation.planMode,
                lastPromptTokens = conversation.lastPromptTokens,
                totalPromptTokens = conversation.totalPromptTokens,
                totalCompletionTokens = conversation.totalCompletionTokens,
                compactedSummary = conversation.compactedSummary,
                compactedBeforeMessageIndex = compactedIdx,
            ),
            messages = messages.map { msg ->
                ExportedMessage(
                    role = msg.role,
                    content = msg.content,
                    reasoning = msg.reasoning,
                    status = if (msg.status == MessageStatus.STREAMING) MessageStatus.STOPPED else msg.status,
                    createdAt = msg.createdAt,
                    toolCallsJson = msg.toolCallsJson,
                    toolCallId = msg.toolCallId,
                    toolName = msg.toolName,
                    toolDiff = msg.toolDiff,
                    toolSuccess = msg.toolSuccess,
                    // Never export raw internal device attachment paths.
                    attachmentsJson = "",
                )
            },
        )
        return json.encodeToString(bundle)
    }

    fun readBoundedText(input: InputStream, maxChars: Int = MAX_IMPORT_CHARS): Result<String> = SafeFileIo.safeRunCatching {
        val sb = StringBuilder()
        val buf = CharArray(8192)
        InputStreamReader(input, Charsets.UTF_8).use { reader ->
            while (true) {
                val n = reader.read(buf)
                if (n < 0) break
                require(sb.length + n <= maxChars) { "导入 JSON 体积过大（上限 ${maxChars / (1024 * 1024)}MB）" }
                sb.append(buf, 0, n)
            }
        }
        sb.toString()
    }

    fun parseJsonBundle(rawJson: String): Result<SessionBundle> = SafeFileIo.safeRunCatching {
        val trimmed = rawJson.trim()
        require(trimmed.isNotEmpty()) { "导入内容不能为空" }
        require(trimmed.length <= MAX_IMPORT_CHARS) { "导入 JSON 体积过大（上限 10MB）" }
        val parsed = try {
            json.decodeFromString<SessionBundle>(trimmed)
        } catch (e: Exception) {
            throw IllegalArgumentException("JSON 格式无效：${e.message ?: "解析失败"}", e)
        }
        require(parsed.schemaVersion in 1..CURRENT_SCHEMA_VERSION) {
            "不支持的会话包版本：schemaVersion=${parsed.schemaVersion}"
        }
        require(parsed.messages.size <= MAX_IMPORT_MESSAGES) { "导入消息数量过多（上限 $MAX_IMPORT_MESSAGES 条）" }
        parsed.messages.firstOrNull { it.role !in VALID_ROLES }?.let {
            throw IllegalArgumentException("包含未知消息角色：${it.role}")
        }
        val safeTitle = parsed.conversation.title.replace('\r', ' ').replace('\n', ' ').trim()
            .take(MAX_TITLE_CHARS).ifEmpty { ChatRepository.DEFAULT_TITLE }
        val safeWorkspace = parsed.conversation.workspaceId.trim().takeIf {
            it.isNotEmpty() && SAFE_WORKSPACE_REGEX.matches(it) && it != "." && it != ".."
        } ?: "default"
        val normalizedMessages = parsed.messages.map { msg ->
            msg.copy(
                status = when {
                    msg.status == MessageStatus.STREAMING -> MessageStatus.STOPPED
                    msg.status in VALID_STATUSES -> msg.status
                    else -> MessageStatus.DONE
                },
                toolCallsJson = sanitizeToolCallsJson(msg.toolCallsJson),
                // Security: always strip untrusted local file paths from imported sessions.
                attachmentsJson = "",
            )
        }
        val validCompactedIdx = parsed.conversation.compactedBeforeMessageIndex
            .takeIf { it in normalizedMessages.indices } ?: -1
        parsed.copy(
            conversation = parsed.conversation.copy(
                title = safeTitle,
                workspaceId = safeWorkspace,
                planMode = parsed.conversation.agentMode && parsed.conversation.planMode,
                compactedSummary = if (validCompactedIdx >= 0) parsed.conversation.compactedSummary else "",
                compactedBeforeMessageIndex = validCompactedIdx,
            ),
            messages = normalizedMessages,
        )
    }

    private fun sanitizeToolCallsJson(raw: String): String {
        if (raw.isBlank()) return ""
        return SafeFileIo.safeRunCatching {
            val calls = json.decodeFromString<List<ToolCallPayload>>(raw)
            if (calls.isEmpty()) "" else json.encodeToString(calls)
        }.getOrDefault("")
    }

    suspend fun importJsonBundle(rawJson: String, repository: ChatRepository): Result<Long> {
        val bundle = parseJsonBundle(rawJson).getOrElse { return Result.failure(it) }
        return SafeFileIo.safeRunCatching { repository.importSessionBundle(bundle) }
    }

    fun buildSearchSnippet(
        content: String,
        query: String,
        radius: Int = 28,
    ): String {
        val compact = content.replace('\r', ' ').replace('\n', ' ').replace(WHITESPACE_REGEX, " ").trim()
        if (compact.isEmpty()) return ""
        val q = query.trim()
        if (q.isEmpty()) return compact.take(radius * 2)
        val idx = compact.indexOf(q, ignoreCase = true)
        if (idx < 0) return compact.take(radius * 2)
        val start = (idx - radius).coerceAtLeast(0)
        val end = (idx + q.length + radius).coerceAtMost(compact.length)
        val prefix = if (start > 0) "…" else ""
        val suffix = if (end < compact.length) "…" else ""
        return prefix + compact.substring(start, end).trim() + suffix
    }

    fun sanitizeFileName(title: String): String {
        val cleaned = title.trim().replace(FILENAME_UNSAFE_REGEX, "_").trim('_').take(40)
        return (cleaned.ifEmpty { "session" }) + ".json"
    }
}
