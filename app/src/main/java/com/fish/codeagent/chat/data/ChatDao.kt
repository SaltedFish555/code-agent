package com.fish.codeagent.chat.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface ChatDao {
    @Query("SELECT * FROM conversations ORDER BY updatedAt DESC")
    fun observeConversations(): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversations WHERE id = :id LIMIT 1")
    suspend fun getConversation(id: Long): ConversationEntity?

    @Insert
    suspend fun insertConversation(entity: ConversationEntity): Long

    @Query("UPDATE conversations SET title = :title, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateConversationHeader(id: Long, title: String, updatedAt: Long)

    @Query("UPDATE conversations SET updatedAt = :updatedAt WHERE id = :id")
    suspend fun touchConversation(id: Long, updatedAt: Long)

    @Query("UPDATE conversations SET workspaceId = :workspaceId WHERE id = :id")
    suspend fun updateConversationWorkspace(id: Long, workspaceId: String)

    @Query("UPDATE conversations SET agentMode = :agentMode WHERE id = :id")
    suspend fun updateConversationAgentMode(id: Long, agentMode: Boolean)

    @Query("UPDATE conversations SET planMode = :planMode WHERE id = :id")
    suspend fun updateConversationPlanMode(id: Long, planMode: Boolean)

    @Query(
        """
        UPDATE conversations
        SET lastPromptTokens = :lastPromptTokens,
            totalPromptTokens = totalPromptTokens + :addPromptTokens,
            totalCompletionTokens = totalCompletionTokens + :addCompletionTokens
        WHERE id = :id
        """,
    )
    suspend fun recordConversationUsage(
        id: Long,
        lastPromptTokens: Int,
        addPromptTokens: Long,
        addCompletionTokens: Long,
    )

    @Query(
        """
        UPDATE conversations
        SET compactedSummary = :summary,
            compactedBeforeMessageId = :beforeMessageId,
            lastPromptTokens = :estimatedPromptTokens,
            updatedAt = :updatedAt
        WHERE id = :id
        """,
    )
    suspend fun updateConversationCompaction(
        id: Long,
        summary: String,
        beforeMessageId: Long,
        estimatedPromptTokens: Int,
        updatedAt: Long,
    )

    @Query("DELETE FROM conversations WHERE id = :id")
    suspend fun deleteConversation(id: Long)

    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY id ASC")
    fun observeMessages(conversationId: Long): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY id ASC")
    suspend fun getMessages(conversationId: Long): List<MessageEntity>

    @Query(
        """
        SELECT m.* FROM messages m
        INNER JOIN (
            SELECT conversationId, MAX(id) AS maxId
            FROM messages
            WHERE content LIKE '%' || REPLACE(REPLACE(REPLACE(:query, '\', '\\'), '%', '\%'), '_', '\_') || '%' ESCAPE '\'
            GROUP BY conversationId
        ) latest ON m.id = latest.maxId
        ORDER BY m.createdAt DESC
        LIMIT 50
        """,
    )
    suspend fun searchMessages(query: String): List<MessageEntity>

    @Insert
    suspend fun insertMessage(entity: MessageEntity): Long

    @Update
    suspend fun updateMessage(entity: MessageEntity)

    @Query("DELETE FROM messages WHERE conversationId = :conversationId AND id > :afterMessageId")
    suspend fun deleteMessagesAfter(conversationId: Long, afterMessageId: Long)

    @Query("DELETE FROM messages WHERE id = :id")
    suspend fun deleteMessageById(id: Long)

    @Query("UPDATE messages SET status = :newStatus WHERE status = :streamingStatus")
    suspend fun markOrphanStreaming(
        streamingStatus: String = MessageStatus.STREAMING,
        newStatus: String = MessageStatus.STOPPED,
    )

    @Transaction
    suspend fun insertImportedSessionAtomic(
        conversation: ConversationEntity,
        messages: List<MessageEntity>,
        compactedBeforeIndex: Int,
        compactedSummary: String,
        estimatedPromptTokens: Int,
        updatedAt: Long,
    ): Long {
        val newConvId = insertConversation(conversation)
        var remappedCompactedBeforeId = 0L
        messages.forEachIndexed { index, msg ->
            val insertedId = insertMessage(msg.copy(id = 0L, conversationId = newConvId))
            if (compactedBeforeIndex >= 0 && index == compactedBeforeIndex) {
                remappedCompactedBeforeId = insertedId
            }
        }
        if (compactedSummary.isNotBlank() && remappedCompactedBeforeId > 0L) {
            updateConversationCompaction(
                id = newConvId,
                summary = compactedSummary,
                beforeMessageId = remappedCompactedBeforeId,
                estimatedPromptTokens = estimatedPromptTokens.coerceAtLeast(0),
                updatedAt = updatedAt,
            )
        }
        return newConvId
    }

    @Transaction
    suspend fun forkConversationAtomic(
        source: ConversationEntity,
        rows: List<MessageEntity>,
        forkedTitle: String,
        upToMessageId: Long,
        now: Long,
    ): Long {
        val newConvId = insertConversation(
            ConversationEntity(
                title = forkedTitle,
                createdAt = now,
                updatedAt = now,
                workspaceId = source.workspaceId,
                agentMode = source.agentMode,
                planMode = source.planMode,
                lastPromptTokens = source.lastPromptTokens,
            ),
        )
        var remappedCompactedBeforeId = 0L
        for (row in rows) {
            val newMsgId = insertMessage(row.copy(id = 0L, conversationId = newConvId))
            if (source.compactedBeforeMessageId > 0L && row.id <= source.compactedBeforeMessageId) {
                remappedCompactedBeforeId = newMsgId
            }
        }
        if (source.compactedSummary.isNotBlank() &&
            source.compactedBeforeMessageId in 1L..upToMessageId &&
            remappedCompactedBeforeId > 0L
        ) {
            updateConversationCompaction(
                id = newConvId,
                summary = source.compactedSummary,
                beforeMessageId = remappedCompactedBeforeId,
                estimatedPromptTokens = source.lastPromptTokens,
                updatedAt = now,
            )
        }
        return newConvId
    }

    @Transaction
    suspend fun applyUserEditAtomic(
        conversationId: Long,
        updatedTarget: MessageEntity,
        isFirstUser: Boolean,
        autoTitle: String,
        now: Long,
    ) {
        updateMessage(updatedTarget)
        deleteMessagesAfter(conversationId, updatedTarget.id)
        val conv = getConversation(conversationId)
        if (conv != null && conv.compactedBeforeMessageId >= updatedTarget.id) {
            updateConversationCompaction(conversationId, "", 0L, 0, now)
        }
        if (isFirstUser) {
            updateConversationHeader(conversationId, autoTitle, now)
        } else {
            touchConversation(conversationId, now)
        }
    }

    @Transaction
    suspend fun applyRegenerateRewindAtomic(
        conversationId: Long,
        anchorUserId: Long,
        now: Long,
    ) {
        deleteMessagesAfter(conversationId, anchorUserId)
        val conv = getConversation(conversationId)
        if (conv != null && conv.compactedBeforeMessageId > anchorUserId) {
            updateConversationCompaction(conversationId, "", 0L, 0, now)
        }
        touchConversation(conversationId, now)
    }
}
