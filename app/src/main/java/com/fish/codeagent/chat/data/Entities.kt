package com.fish.codeagent.chat.data

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

object MessageRole {
    const val USER = "user"
    const val ASSISTANT = "assistant"
    const val TOOL = "tool"
    const val COMPACT = "compact"
}

object MessageStatus {
    const val STREAMING = "streaming"
    const val DONE = "done"
    const val STOPPED = "stopped"
    const val ERROR = "error"
    const val REJECTED = "rejected"
}

@Entity(tableName = "conversations")
data class ConversationEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val workspaceId: String = "default",
    val agentMode: Boolean = true,
    val planMode: Boolean = false,
    val lastPromptTokens: Int = 0,
    val totalPromptTokens: Long = 0L,
    val totalCompletionTokens: Long = 0L,
    val compactedSummary: String = "",
    val compactedBeforeMessageId: Long = 0L,
)

@Entity(
    tableName = "messages",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversationId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("conversationId")],
)
data class MessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val conversationId: Long,
    val role: String,
    val content: String,
    val reasoning: String = "",
    val status: String = MessageStatus.DONE,
    val createdAt: Long,
    val toolCallsJson: String = "",
    val toolCallId: String = "",
    val toolName: String = "",
    val toolDiff: String = "",
    val toolSuccess: Boolean = true,
    val attachmentsJson: String = "",
)
