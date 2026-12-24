package agentdock.acp

import kotlinx.serialization.json.JsonObject
import agentdock.history.ConversationAssistantMetadata
import agentdock.history.AgentDockHistoryService
import agentdock.history.ForkConversationBase

internal fun AcpBridge.beginLivePromptCapture(
    chatId: String,
    blocks: List<JsonObject>,
    forkBase: ForkConversationBase?,
    senderAgentId: String? = null,
    parentChatId: String? = null,
    createdByAgent: String? = null
): String? {
    val projectPath = service.project.basePath.orEmpty()
    val sessionId = service.sessionId(chatId).orEmpty()
    val adapterName = service.activeAdapterName(chatId).orEmpty()
    if (projectPath.isBlank() || sessionId.isBlank() || adapterName.isBlank()) return null

    val captureId = "prompt-${System.nanoTime()}"
    val capture = LivePromptCapture(
        captureId = captureId,
        projectPath = projectPath,
        conversationId = chatId,
        sessionId = sessionId,
        adapterName = adapterName,
        blocks = blocks,
        forkBase = forkBase,
        startedAtMillis = System.currentTimeMillis(),
        assistantMeta = buildAssistantMetadata(
            adapterName = adapterName,
            chatId = chatId
        ),
        senderAgentId = senderAgentId,
        parentChatId = parentChatId,
        createdByAgent = createdByAgent
    )
    livePromptCaptures.put(chatId, capture)?.let { previous ->
        synchronized(previous) {
            previous.closed = true
        }
    }
    return captureId
}

internal fun AcpBridge.refreshLivePromptAssistantMetadata(chatId: String, expectedCaptureId: String? = null) {
    val capture = livePromptCaptures[chatId] ?: return
    if (expectedCaptureId != null && capture.captureId != expectedCaptureId) return
    val metadata = buildAssistantMetadata(
        adapterName = capture.adapterName,
        chatId = chatId,
        promptStartedAtMillis = capture.startedAtMillis
    ) ?: return
    synchronized(capture) {
        if (capture.closed) return
        capture.assistantMeta = metadata
    }
}

internal fun AcpBridge.appendLivePromptTextEvent(chatId: String, text: String, expectedCaptureId: String? = null) {
    val capture = livePromptCaptures[chatId] ?: return
    if (expectedCaptureId != null && capture.captureId != expectedCaptureId) return
    synchronized(capture) {
        if (capture.closed) return
        capture.events.add(buildStoredContentChunk("assistant", "text", text = text))
    }
}

internal fun AcpBridge.markLivePromptVisibleAssistantOutput(chatId: String, expectedCaptureId: String? = null) {
    val capture = livePromptCaptures[chatId] ?: return
    if (expectedCaptureId != null && capture.captureId != expectedCaptureId) return
    synchronized(capture) {
        if (capture.closed) return
        capture.hasVisibleAssistantOutput = true
    }
}

internal fun AcpBridge.ensureLivePromptNoResponseFallback(
    chatId: String,
    fallbackText: String,
    expectedCaptureId: String? = null
): Boolean {
    val capture = livePromptCaptures[chatId] ?: return false
    return (expectedCaptureId == null || capture.captureId == expectedCaptureId) && synchronized(capture) {
        if (capture.closed) return false
        if (capture.hasVisibleAssistantOutput) return false
        capture.events.add(buildStoredContentChunk("assistant", "text", text = fallbackText))
        capture.hasVisibleAssistantOutput = true
        true
    }
}

internal fun AcpBridge.flushLivePromptCapture(
    chatId: String,
    expectedCaptureId: String? = null
): ConversationAssistantMetadata? {
    val capture = livePromptCaptures[chatId] ?: return null
    if (expectedCaptureId != null && capture.captureId != expectedCaptureId) return null
    val snapshot = synchronized(capture) {
        if (capture.closed) return null
        capture.closed = true
        if (capture.blocks.isEmpty() && capture.events.isEmpty()) {
            capture.historyPersisted = true
            livePromptCaptures.remove(chatId, capture)
            return null
        }
        LivePromptCaptureSnapshot(
            projectPath = capture.projectPath,
            conversationId = capture.conversationId,
            sessionId = capture.sessionId,
            adapterName = capture.adapterName,
            blocks = capture.blocks,
            forkBase = capture.forkBase,
            events = capture.events.toList(),
            startedAtMillis = capture.startedAtMillis,
            assistantMeta = capture.assistantMeta,
            contextTokensUsed = capture.contextTokensUsed,
            contextWindowSize = capture.contextWindowSize,
            senderAgentId = capture.senderAgentId,
            parentChatId = capture.parentChatId,
            createdByAgent = capture.createdByAgent
        )
    }

    val durationSeconds = ((System.currentTimeMillis() - snapshot.startedAtMillis).coerceAtLeast(0L)) / 1000.0
    val assistantMeta = buildAssistantMetadata(
        adapterName = snapshot.adapterName,
        chatId = chatId,
        promptStartedAtMillis = snapshot.startedAtMillis,
        durationSeconds = durationSeconds,
        contextTokensUsed = snapshot.contextTokensUsed,
        contextWindowSize = snapshot.contextWindowSize
    ) ?: snapshot.assistantMeta?.copy(
        promptStartedAtMillis = snapshot.startedAtMillis,
        durationSeconds = durationSeconds,
        contextTokensUsed = snapshot.contextTokensUsed,
        contextWindowSize = snapshot.contextWindowSize
    )

    if (lateHistoryEventQueues.containsKey(chatId)) flushLateHistoryEvents(chatId)
    AgentDockHistoryService.appendConversationPrompt(
        projectPath = snapshot.projectPath,
        conversationId = snapshot.conversationId,
        sessionId = snapshot.sessionId,
        adapterName = snapshot.adapterName,
        blocks = snapshot.blocks,
        events = snapshot.events,
        assistantMeta = assistantMeta,
        forkBase = snapshot.forkBase,
        senderAgentId = snapshot.senderAgentId,
        parentChatId = snapshot.parentChatId,
        createdByAgent = snapshot.createdByAgent
    )
    historyRevisions.merge(chatId, 1L, Long::plus)

    while (true) {
        val lateEvents = synchronized(capture) {
            if (capture.lateEvents.isEmpty()) {
                capture.historyPersisted = true
                livePromptCaptures.remove(chatId, capture)
                null
            } else {
                capture.lateEvents.toList().also { capture.lateEvents.clear() }
            }
        } ?: break

        lateEvents.forEach { event ->
            AgentDockHistoryService.updateLastConversationPromptEvents(
                projectPath = snapshot.projectPath,
                conversationId = snapshot.conversationId,
                sessionId = snapshot.sessionId,
                adapterName = snapshot.adapterName
            ) { events -> upsertStoredToolEvent(events, event) }
        }
    }

    return assistantMeta
}

private data class LivePromptCaptureSnapshot(
    val projectPath: String,
    val conversationId: String,
    val sessionId: String,
    val adapterName: String,
    val blocks: List<JsonObject>,
    val forkBase: ForkConversationBase?,
    val events: List<JsonObject>,
    val startedAtMillis: Long,
    val assistantMeta: ConversationAssistantMetadata?,
    val contextTokensUsed: Long?,
    val contextWindowSize: Long?,
    val senderAgentId: String? = null,
    val parentChatId: String? = null,
    val createdByAgent: String? = null
)
