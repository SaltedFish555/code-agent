package com.fish.codeagent.resilience

import com.fish.codeagent.agent.tools.AgentTool
import com.fish.codeagent.agent.tools.ToolContext
import com.fish.codeagent.agent.tools.ToolPreview
import com.fish.codeagent.agent.tools.ToolResult
import com.fish.codeagent.agent.tools.ToolRisk
import com.fish.codeagent.chat.data.ChatDao
import com.fish.codeagent.chat.data.ConversationEntity
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.llm.FunctionDefinition
import com.fish.codeagent.chat.llm.ToolDefinition
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class InstrumentedTool(
    override val name: String,
    override val risk: ToolRisk,
    private val onExecute: suspend (JsonObject) -> ToolResult,
) : AgentTool {
    override fun definition(): ToolDefinition = ToolDefinition(
        function = FunctionDefinition(
            name = name,
            description = "Test tool $name",
            parameters = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {})
            },
        ),
    )

    override suspend fun preview(args: JsonObject, ctx: ToolContext): ToolPreview =
        ToolPreview(name, args.toString())

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult =
        try {
            onExecute(args)
        } catch (e: CancellationException) {
            throw e
        }
}

internal class InMemoryChatDao : ChatDao {
    private var nextConvId = 1L
    private var nextMsgId = 1L
    private val convs = MutableStateFlow<List<ConversationEntity>>(emptyList())
    private val msgs = MutableStateFlow<List<MessageEntity>>(emptyList())

    override fun observeConversations(): Flow<List<ConversationEntity>> = convs
    override suspend fun getConversation(id: Long): ConversationEntity? = convs.value.firstOrNull { it.id == id }
    override suspend fun insertConversation(entity: ConversationEntity): Long {
        val id = nextConvId++
        convs.value = convs.value + entity.copy(id = id)
        return id
    }
    override suspend fun updateConversationHeader(id: Long, title: String, updatedAt: Long) {
        convs.value = convs.value.map { if (it.id == id) it.copy(title = title, updatedAt = updatedAt) else it }
    }
    override suspend fun touchConversation(id: Long, updatedAt: Long) {
        convs.value = convs.value.map { if (it.id == id) it.copy(updatedAt = updatedAt) else it }
    }
    override suspend fun updateConversationWorkspace(id: Long, workspaceId: String) {
        convs.value = convs.value.map { if (it.id == id) it.copy(workspaceId = workspaceId) else it }
    }
    override suspend fun updateConversationAgentMode(id: Long, agentMode: Boolean) {
        convs.value = convs.value.map { if (it.id == id) it.copy(agentMode = agentMode) else it }
    }
    override suspend fun updateConversationPlanMode(id: Long, planMode: Boolean) {
        convs.value = convs.value.map { if (it.id == id) it.copy(planMode = planMode) else it }
    }
    override suspend fun recordConversationUsage(id: Long, lastPromptTokens: Int, addPromptTokens: Long, addCompletionTokens: Long) {
        convs.value = convs.value.map {
            if (it.id == id) it.copy(
                lastPromptTokens = lastPromptTokens,
                totalPromptTokens = it.totalPromptTokens + addPromptTokens,
                totalCompletionTokens = it.totalCompletionTokens + addCompletionTokens,
            ) else it
        }
    }
    override suspend fun updateConversationCompaction(id: Long, summary: String, beforeMessageId: Long, estimatedPromptTokens: Int, updatedAt: Long) {
        convs.value = convs.value.map {
            if (it.id == id) it.copy(
                compactedSummary = summary,
                compactedBeforeMessageId = beforeMessageId,
                lastPromptTokens = estimatedPromptTokens,
                updatedAt = updatedAt,
            ) else it
        }
    }
    override suspend fun deleteConversation(id: Long) {
        convs.value = convs.value.filterNot { it.id == id }
        msgs.value = msgs.value.filterNot { it.conversationId == id }
    }
    override fun observeMessages(conversationId: Long): Flow<List<MessageEntity>> =
        msgs.map { list -> list.filter { it.conversationId == conversationId } }
    override suspend fun getMessages(conversationId: Long): List<MessageEntity> =
        msgs.value.filter { it.conversationId == conversationId }
    override suspend fun searchMessages(query: String): List<MessageEntity> =
        msgs.value.filter { it.content.contains(query, ignoreCase = true) }.sortedByDescending { it.createdAt }.take(50)
    override suspend fun insertMessage(entity: MessageEntity): Long {
        val id = nextMsgId++
        msgs.value = msgs.value + entity.copy(id = id)
        return id
    }
    override suspend fun updateMessage(entity: MessageEntity) {
        msgs.value = msgs.value.map { if (it.id == entity.id) entity else it }
    }
    override suspend fun deleteMessagesAfter(conversationId: Long, afterMessageId: Long) {
        msgs.value = msgs.value.filterNot { it.conversationId == conversationId && it.id > afterMessageId }
    }
    override suspend fun deleteMessageById(id: Long) {
        msgs.value = msgs.value.filterNot { it.id == id }
    }
    override suspend fun markOrphanStreaming(streamingStatus: String, newStatus: String) {
        msgs.value = msgs.value.map { if (it.status == streamingStatus) it.copy(status = newStatus) else it }
    }
}
