package agentdock.history

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.time.Instant

@Serializable
data class SessionMeta(
    val sessionId: String,
    val adapterName: String,
    val conversationId: String? = null,
    val sessionCount: Int = 1,
    val promptCount: Int? = null,
    val modelId: String? = null,
    val modeId: String? = null,
    val configOptions: Map<String, String> = emptyMap(),
    val projectPath: String,
    val title: String,
    val filePath: String,
    val dataFilePath: String? = null,
    val createdAt: Long = Instant.now().toEpochMilli(),
    val updatedAt: Long = Instant.now().toEpochMilli(),
    val deletable: Boolean = true,
    val allAdapterNames: List<String> = emptyList(),
    val pinned: Boolean = false,
    val archived: Boolean = false,
    val group: String? = null,
    val hasNotes: Boolean = false,
    val parentChatId: String? = null,
    val createdByAgent: String? = null,
    val connectedChatIds: List<String> = emptyList()
)

@Serializable
data class ProcessedFileState(
    val filePath: String,
    val toolCallIds: List<String> = emptyList()
)

@Serializable
data class ConversationConfigOptionMetadata(
    val id: String,
    val name: String,
    val value: String,
    val displayValue: String = ""
)

@Serializable
data class ConversationAssistantMetadata(
    val agentId: String? = null,
    val agentName: String? = null,
    val promptStartedAtMillis: Long? = null,
    val durationSeconds: Double? = null,
    val contextTokensUsed: Long? = null,
    val contextWindowSize: Long? = null,
    val configOptions: List<ConversationConfigOptionMetadata> = emptyList()
)

@Serializable
data class ConversationPromptReplayEntry(
    val blocks: List<JsonObject> = emptyList(),
    val events: List<JsonObject> = emptyList(),
    val assistantMeta: ConversationAssistantMetadata? = null,
    val senderAgentId: String? = null
)

@Serializable
data class ConversationSessionReplayEntry(
    val sessionId: String,
    val adapterName: String,
    val prompts: List<ConversationPromptReplayEntry> = emptyList()
)

@Serializable
data class ConversationReplayData(
    val sessions: List<ConversationSessionReplayEntry> = emptyList()
)

@Serializable
data class ConversationNotesData(
    val text: String = "",
    val attachments: List<JsonObject> = emptyList(),
    val bookmarks: List<JsonObject> = emptyList(),
    val formatting: JsonArray? = null
)

data class ForkConversationBase(
    val sourceConversationId: String,
    val promptCount: Int
)

@Serializable
data class DeleteConversationFailure(
    val conversationId: String,
    val message: String
)

@Serializable
data class DeleteConversationsResult(
    val success: Boolean,
    val failures: List<DeleteConversationFailure> = emptyList()
)

@Serializable
internal data class HistorySessionChangesEntry(
    val keptToolCallIds: List<String> = emptyList(),
    val processedFileStates: List<ProcessedFileState> = emptyList(),
    val updatedAt: Long = Instant.now().toEpochMilli()
)

@Serializable
internal data class HistorySessionIndexEntry(
    val sessionId: String,
    val adapterName: String,
    val configOptions: Map<String, String> = emptyMap(),
    val createdAt: Long,
    val updatedAt: Long,
    val sourceFilePath: String? = null,
    val changes: HistorySessionChangesEntry? = null
)

@Serializable
internal data class HistoryConversationIndexEntry(
    val id: String,
    val title: String = "",
    val titleUserSet: Boolean = false,
    val pinned: Boolean = false,
    val archived: Boolean = false,
    /** The user's group of the conversation; `null` while ungrouped. */
    val group: String? = null,
    val promptCount: Int? = null,
    val transcriptPath: String? = null,
    val usedAdapterNames: List<String> = emptyList(),
    val sessions: List<HistorySessionIndexEntry> = emptyList(),
    /** Timestamps for conversations persisted from notes/bookmarks before any agent session exists. */
    val createdAt: Long? = null,
    val updatedAt: Long? = null,
    val parentChatId: String? = null,
    val createdByAgent: String? = null,
    val connectedChatIds: List<String> = emptyList()
)

@Serializable
internal data class EphemeralSessionEntry(
    val sessionId: String,
    val adapterName: String,
    val createdAt: Long = Instant.now().toEpochMilli()
)

internal data class AvailableSessionMetaResult(
    val sessions: List<SessionMeta>,
    val scannedAdapters: Set<String>
)
