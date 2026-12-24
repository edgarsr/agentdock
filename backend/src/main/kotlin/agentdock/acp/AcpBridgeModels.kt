package agentdock.acp

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import agentdock.history.ConversationAssistantMetadata
import agentdock.history.ConversationPromptReplayEntry
import agentdock.history.ForkConversationBase

@Serializable
internal data class AdapterModelPayload(
    val modelId: String,
    val name: String,
    val description: String
)

@Serializable
internal data class AdapterModePayload(
    val id: String,
    val name: String,
    val description: String
)

@Serializable
internal data class AdapterReasoningEffortPayload(
    val id: String,
    val name: String,
    val description: String
)

@Serializable
internal data class SessionConfigOptionsPayload(
    val chatId: String,
    val configOptions: List<AcpConfigOption>,
    val configOptionsByModel: Map<String, List<AcpConfigOption>>,
    val applyCurrentValues: Boolean
)

@Serializable
internal data class AdapterAuthMethodPayload(
    val id: String,
    val name: String,
    val description: String
)

@Serializable
internal data class AdapterPayload(
    val id: String,
    val name: String,
    val iconPath: String,
    val isLastUsed: Boolean = false,
    val currentModelId: String,
    val availableModels: List<AdapterModelPayload>,
    val currentModeId: String,
    val availableModes: List<AdapterModePayload>,
    val currentReasoningEffortId: String,
    val availableReasoningEfforts: List<AdapterReasoningEffortPayload>,
    val configOptions: List<AcpConfigOption>,
    val configOptionsByModel: Map<String, List<AcpConfigOption>> = emptyMap(),
    val modelByMode: Map<String, String> = emptyMap(),
    val effortByModel: Map<String, String> = emptyMap(),
    val downloaded: Boolean? = null,
    val downloadedKnown: Boolean = false,
    val downloadPath: String = "",
    val loginMethod: String?,
    val authMethods: List<AdapterAuthMethodPayload>,
    val authenticating: Boolean,
    val authenticatingMethodId: String,
    val authError: String,
    val loginStatusSupported: Boolean = false,
    val loggedIn: Boolean? = null,
    val logoutAvailable: Boolean,
    val steeringSupported: Boolean = false,
    val initializing: Boolean,
    val initializationDetail: String,
    val initializationError: String,
    val ready: Boolean? = null,
    val readyKnown: Boolean = false,
    val installedVersion: String? = null,
    val agentVersion: String? = null,
    val latestVersion: String? = null,
    val updateSupported: Boolean = false,
    val updateChecking: Boolean = false,
    val updateKnown: Boolean = false,
    val updateAvailable: Boolean = false,
    val refreshing: Boolean = false,
    val downloading: Boolean,
    val downloadStatus: String,
    val cliAvailable: Boolean,
    val cliResumeAvailable: Boolean,
    val custom: Boolean = false
)

@Serializable
internal data class SaveConversationTranscriptPayload(
    val requestId: String,
    val conversationId: String,
    val text: String
)

@Serializable
internal data class AvailableCommandPayload(
    val name: String,
    val description: String,
    val inputHint: String? = null
)

@Serializable
internal data class SaveConversationTranscriptResultPayload(
    val requestId: String,
    val conversationId: String,
    val success: Boolean,
    val filePath: String? = null,
    val error: String? = null
)

@Serializable
internal data class FileChangeOperationPayload(
    val oldText: String,
    val newText: String
)

@Serializable
internal data class FileChangeStatsRequestFilePayload(
    val filePath: String,
    val status: String,
    val operations: List<FileChangeOperationPayload>,
    val allowDeleted: Boolean
)

@Serializable
internal data class FileChangeStatsRequestPayload(
    val requestId: String,
    val files: List<FileChangeStatsRequestFilePayload>
)

@Serializable
internal data class FileChangeStatsPayload(
    val filePath: String,
    val status: String,
    val additions: Int,
    val deletions: Int
)

@Serializable
internal data class FileChangeStatsResultPayload(
    val requestId: String,
    val files: List<FileChangeStatsPayload>
)

@Serializable
internal data class AttachChatRequest(
    val chatId: String,
    /** The project of the stored conversation; blank for the open project. */
    val projectPath: String = "",
    /** When set, only the requester matching this ID consumes the snapshot (used by embedded agent call blocks). */
    val requestId: String? = null
)

/** The prompt the agent is still answering, in the stored form of a finished one. */
@Serializable
internal data class LivePromptPayload(
    val sessionId: String,
    val adapterName: String,
    val prompt: ConversationPromptReplayEntry
)

/**
 * What a UI taking a chat over needs from the backend, apart from the stored conversation, which is
 * encoded on its own; the chat's later events follow as usual.
 */
@Serializable
internal data class ChatAttachedPayload(
    val chatId: String,
    val requestId: String? = null,
    val livePrompt: LivePromptPayload? = null,
    val status: String? = null,
    val sessionId: String? = null,
    val subagentStates: List<JsonObject> = emptyList(),
    val permissions: List<JsonObject> = emptyList(),
    val elicitations: List<ElicitationRequestPayload> = emptyList()
)

internal val adapterJson = Json { encodeDefaults = true }

internal data class AdapterDownloadProbeState(
    val downloaded: Boolean? = null,
    val downloadedKnown: Boolean = false,
    val installedVersion: String? = null
)

internal data class LivePromptCapture(
    val captureId: String,
    val projectPath: String,
    val conversationId: String,
    val sessionId: String,
    val adapterName: String,
    val blocks: List<JsonObject>,
    val forkBase: ForkConversationBase?,
    val startedAtMillis: Long,
    var assistantMeta: ConversationAssistantMetadata?,
    val senderAgentId: String? = null,
    val parentChatId: String? = null,
    val createdByAgent: String? = null,
    @Volatile var closed: Boolean = false,
    var hasVisibleAssistantOutput: Boolean = false,
    var historyPersisted: Boolean = false,
    var contextTokensUsed: Long? = null,
    var contextWindowSize: Long? = null,
    val events: MutableList<JsonObject> = mutableListOf(),
    val lateEvents: MutableList<JsonObject> = mutableListOf()
)

internal data class LateHistoryEvent(
    val sessionId: String,
    val adapterName: String,
    val event: JsonObject
)

internal data class ReplaySessionCapture(
    val sessionId: String,
    val adapterName: String,
    val subagentPrompts: MutableMap<String, ReplayPromptCapture> = mutableMapOf(),
    val prompts: MutableList<ReplayPromptCapture> = mutableListOf()
)

internal data class ReplayPromptCapture(
    val sourceMessageId: String? = null,
    val blocks: MutableList<JsonObject> = mutableListOf(),
    val events: MutableList<JsonObject> = mutableListOf(),
    var assistantMeta: ConversationAssistantMetadata? = null
)

internal data class HistoryReplayCapture(
    val projectPath: String,
    val conversationId: String,
    var currentSessionId: String? = null,
    var currentAdapterName: String? = null,
    val sessions: MutableList<ReplaySessionCapture> = mutableListOf()
)

@Serializable
internal data class FileSearchItem(val path: String, val name: String)

@Serializable
internal data class FileSearchRequestPayload(val requestId: String, val query: String = "")

@Serializable
internal data class FileSearchResultPayload(val requestId: String, val files: List<FileSearchItem>)
