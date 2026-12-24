package agentdock.acp

import agentdock.history.AgentDockHistoryService
import agentdock.history.HistoryBridge
import agentdock.history.HistoryReplayStore
import agentdock.history.HistorySyncService
import com.agentclientprotocol.model.ContentBlock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds

private val AGENT_CHAT_WAIT_WINDOW = 45.seconds
private const val DEFAULT_LIST_CHATS_LIMIT = 20
private const val MAX_LIST_CHATS_LIMIT = 100
private const val DEFAULT_READ_RECENT_TURNS = 5
private const val MAX_SUMMARY_FILE_PATHS = 8
private const val AGENT_SENDER_NOTE =
    "\n\n<agent-dock-note>The message above is from another AI agent. Both that agent and the user will see your response.</agent-dock-note>"
private val EDIT_TOOL_KINDS = setOf("edit", "delete", "move")
private val agentChatSeq = AtomicLong(0)

internal data class DelegatedTurnResult(
    val status: String,
    val response: String = "",
    val activitySummary: String? = null,
    val error: String? = null
)

internal data class DelegatedTurn(
    val parentChatId: String,
    val targetChatId: String,
    @Volatile var targetTurnNumber: Int,
    val startedAtMillis: Long,
    val completion: CompletableDeferred<DelegatedTurnResult> = CompletableDeferred()
)

internal data class McpAgentChatOutcome(
    val text: String,
    val isError: Boolean = false
)

internal fun AcpBridge.snapshotLivePromptEvents(chatId: String): List<JsonObject> {
    val capture = livePromptCaptures[chatId] ?: return emptyList()
    return synchronized(capture) { capture.events.toList() }
}

internal fun AcpBridge.completeDelegationCancelled(chatId: String, events: List<JsonObject>) {
    val delegation = activeDelegationsByTarget[chatId] ?: return
    val (response, summary) = extractResponseAndSummary(events)
    delegation.completion.complete(
        DelegatedTurnResult(
            status = "cancelled",
            response = response,
            activitySummary = summary
        )
    )
}

internal fun AcpBridge.cancelDelegatedChildren(parentChatId: String) {
    val children = activeDelegationsByTarget.values.filter { it.parentChatId == parentChatId }
    children.forEach { delegation ->
        scope.launch(Dispatchers.Default) {
            cancelRunningPrompt(delegation.targetChatId, rethrowCancelError = false)
        }
    }
}

private fun AcpBridge.isChatBusy(chatId: String): Boolean {
    if (promptJobs[chatId]?.isActive == true) return true
    if (activeDelegationsByTarget.containsKey(chatId)) return true
    val status = service.status(chatId)
    return status == AcpClientService.Status.Prompting || status == AcpClientService.Status.Initializing
}

private fun JsonObjectBuilder.putOptionArray(key: String, options: List<AcpConfigOptionValue>) {
    if (options.isEmpty()) return
    putJsonArray(key) {
        options.forEach { opt ->
            add(buildJsonObject {
                put("id", opt.value)
                put("name", opt.name)
            })
        }
    }
}

internal fun AcpBridge.listAgents(): McpAgentChatOutcome {
    val adapters = AcpAdapterConfig.getAllAdapters().values
        .filter { runCatching { AcpAdapterPaths.isDownloaded(it.id) }.getOrDefault(false) }
        .sortedBy { it.name.lowercase() }

    val payload = buildJsonObject {
        putJsonArray("agents") {
            adapters.forEach { info ->
                val runtime = service.adapterRuntimeMetadata(info.id)
                val cached = if (runtime == null) AcpConfigOptionsCache.readValid(info) else null
                val configOptions = runtime?.configOptions ?: cached?.configOptions.orEmpty()
                add(buildJsonObject {
                    put("id", info.id)
                    put("name", info.name)
                    putOptionArray("models", configOptions.firstOrNull { it.matchesCategory("model") }?.options.orEmpty())
                    putOptionArray("modes", configOptions.firstOrNull { it.matchesCategory("mode") }?.options.orEmpty())
                    putOptionArray("reasoning_efforts", configOptions.findReasoningEffortOption()?.options.orEmpty())
                })
            }
        }
    }
    return McpAgentChatOutcome(payload.toString())
}

internal fun AcpBridge.listChats(
    projectPath: String,
    callerChatId: String,
    query: String?,
    limit: Int?
): McpAgentChatOutcome {
    val boundedLimit = (limit ?: DEFAULT_LIST_CHATS_LIMIT).coerceIn(1, MAX_LIST_CHATS_LIMIT)
    val all = HistorySyncService.getHistoryList(projectPath)
        .filter { !it.conversationId.isNullOrBlank() && it.conversationId != callerChatId && !it.archived }

    val cleanQuery = query?.trim().orEmpty()
    val contentMatches: Map<String, String> = if (cleanQuery.isEmpty()) {
        emptyMap()
    } else {
        val ids = all.mapNotNull { it.conversationId }
        runCatching {
            HistoryReplayStore.searchConversations(projectPath, ids, cleanQuery)
        }.getOrDefault(emptyMap())
    }
    val filtered = if (cleanQuery.isEmpty()) {
        all
    } else {
        all.filter { item ->
            item.title.contains(cleanQuery, ignoreCase = true) ||
                item.conversationId in contentMatches
        }
    }

    val selected = filtered.take(boundedLimit)
    val payload = buildJsonObject {
        putJsonArray("chats") {
            selected.forEach { item ->
                val cid = item.conversationId.orEmpty()
                add(buildJsonObject {
                    put("chat_id", cid)
                    put("title", item.title)
                    put("agent", item.adapterName)
                    put("status", if (isChatBusy(cid)) "busy" else "idle")
                    item.promptCount?.let { put("turns", it) }
                    if (item.updatedAt > 0L) put("updated_at", Instant.ofEpochMilli(item.updatedAt).toString())
                    contentMatches[cid]?.takeIf { it.isNotBlank() }?.let { put("snippet", it) }
                    item.parentChatId?.let { put("parent_chat_id", it) }
                    item.createdByAgent?.let { put("created_by_agent", it) }
                })
            }
        }
    }
    return McpAgentChatOutcome(payload.toString())
}

internal fun AcpBridge.readChat(
    projectPath: String,
    targetChatId: String,
    fromTurn: Int?,
    toTurn: Int?,
    lastTurns: Int? = null
): McpAgentChatOutcome {
    if (lastTurns != null && (fromTurn != null || toTurn != null)) {
        return McpAgentChatOutcome("Use either 'last_turns' or 'from_turn'/'to_turn', not both.", isError = true)
    }
    if (lastTurns != null && lastTurns < 1) {
        return McpAgentChatOutcome("'last_turns' must be >= 1.", isError = true)
    }
    if (fromTurn != null && fromTurn < 1) {
        return McpAgentChatOutcome("'from_turn' must be >= 1.", isError = true)
    }
    if (toTurn != null && toTurn < 1) {
        return McpAgentChatOutcome("'to_turn' must be >= 1.", isError = true)
    }
    if (fromTurn != null && toTurn != null && fromTurn > toTurn) {
        return McpAgentChatOutcome("'from_turn' ($fromTurn) cannot be greater than 'to_turn' ($toTurn).", isError = true)
    }

    val historyItem = HistorySyncService.getHistoryList(projectPath)
        .firstOrNull { it.conversationId == targetChatId }
    var replay = AgentDockHistoryService.loadConversationReplay(projectPath, targetChatId)
    val busy = isChatBusy(targetChatId)

    if (replay == null && historyItem != null && !busy) {
        val lastSession = HistorySyncService.getConversationSessions(projectPath, targetChatId).lastOrNull()
        val sessionId = lastSession?.sessionId ?: historyItem.sessionId.takeIf(String::isNotBlank)
        val adapterName = lastSession?.adapterName ?: historyItem.adapterName.takeIf(String::isNotBlank)
        if (sessionId != null && adapterName != null) {
            val importOutcome = runCatching {
                runBlocking {
                    withTimeout(AGENT_CHAT_WAIT_WINDOW) {
                        withHistoryLoadLock(targetChatId) {
                            AgentDockHistoryService.loadConversationReplay(projectPath, targetChatId)
                                ?.let { return@withHistoryLoadLock it }
                            if (isChatBusy(targetChatId)) {
                                throw IllegalStateException("Chat '$targetChatId' became busy while loading.")
                            }
                            importConversationFromAgent(
                                chatId = targetChatId,
                                projectPath = projectPath,
                                conversationId = targetChatId,
                                sessionId = sessionId,
                                adapterName = adapterName,
                                modeId = lastSession?.modeId,
                                timeout = AGENT_CHAT_WAIT_WINDOW
                            )
                        }
                    }
                }
            }
            if (importOutcome.isFailure) {
                val error = formatAcpError(importOutcome.exceptionOrNull() ?: IllegalStateException("Import failed."))
                return McpAgentChatOutcome("Failed to load unimported chat '$targetChatId': $error", isError = true)
            }
            replay = importOutcome.getOrNull()
        }
    }

    val storedPrompts = replay?.sessions.orEmpty().flatMap { it.prompts }
    if (historyItem == null && storedPrompts.isEmpty() && !busy) {
        return McpAgentChatOutcome("Chat not found: $targetChatId", isError = true)
    }

    val totalTurns = storedPrompts.size
    val selectedIndices: List<Int>
    val omittedRange: String?
    if (totalTurns == 0) {
        selectedIndices = emptyList()
        omittedRange = null
    } else if (lastTurns != null) {
        val start = (totalTurns - lastTurns + 1).coerceAtLeast(1)
        selectedIndices = (start..totalTurns).toList()
        omittedRange = null
    } else if (fromTurn != null || toTurn != null) {
        val start = fromTurn ?: 1
        if (start > totalTurns) {
            return McpAgentChatOutcome("'from_turn' ($start) exceeds total turns ($totalTurns).", isError = true)
        }
        val end = (toTurn ?: totalTurns).coerceAtMost(totalTurns)
        selectedIndices = (start..end).toList()
        omittedRange = null
    } else if (totalTurns <= 1 + DEFAULT_READ_RECENT_TURNS) {
        selectedIndices = (1..totalTurns).toList()
        omittedRange = null
    } else {
        val recentStart = totalTurns - DEFAULT_READ_RECENT_TURNS + 1
        selectedIndices = listOf(1) + (recentStart..totalTurns).toList()
        omittedRange = "2-${recentStart - 1}"
    }

    val payload = buildJsonObject {
        put("chat_id", targetChatId)
        put("title", historyItem?.title ?: "Untitled")
        put("agent", service.activeAdapterName(targetChatId) ?: historyItem?.adapterName.orEmpty())
        put("status", if (busy) "busy" else "idle")
        put("total_turns", totalTurns)
        if (omittedRange != null) put("omitted_turns", omittedRange)
        putJsonArray("turns") {
            selectedIndices.forEach { turnNumber ->
                val entry = storedPrompts[turnNumber - 1]
                val promptText = extractPromptText(entry.blocks)
                val (response, activitySummary) = extractResponseAndSummary(entry.events)
                add(buildJsonObject {
                    put("turn", turnNumber)
                    entry.senderAgentId?.let { put("sender_agent", it) }
                    put("prompt", promptText)
                    put("response", response)
                    if (!activitySummary.isNullOrBlank()) put("activity_summary", activitySummary)
                })
            }
        }
    }
    return McpAgentChatOutcome(payload.toString())
}

internal fun AcpBridge.sendToChat(
    projectPath: String,
    callerChatId: String,
    targetChatId: String,
    prompt: String,
    model: String? = null,
    mode: String? = null,
    reasoningEffort: String? = null
): McpAgentChatOutcome {
    if (activeDelegationsByTarget.containsKey(callerChatId)) {
        return McpAgentChatOutcome(
            "Nested agent delegation is not allowed while responding to another agent.",
            isError = true
        )
    }
    if (targetChatId == callerChatId) {
        return McpAgentChatOutcome("Cannot send a message to the current chat.", isError = true)
    }

    val historyItem = HistorySyncService.getHistoryList(projectPath)
        .firstOrNull { it.conversationId == targetChatId }
    val replay = AgentDockHistoryService.loadConversationReplay(projectPath, targetChatId)
    val lastStoredSession = replay?.sessions?.lastOrNull()
    val sessionsChain = if (replay == null) {
        HistorySyncService.getConversationSessions(projectPath, targetChatId)
    } else {
        emptyList()
    }
    val lastUnimportedSession = sessionsChain.lastOrNull()
    val activeAdapter = service.activeAdapterName(targetChatId)
    val targetAdapterId = activeAdapter
        ?: lastStoredSession?.adapterName
        ?: lastUnimportedSession?.adapterName
        ?: historyItem?.adapterName?.takeIf(String::isNotBlank)
        ?: return McpAgentChatOutcome("Chat not found: $targetChatId", isError = true)

    val existingTurns = replay?.sessions?.sumOf { it.prompts.size } ?: (historyItem?.promptCount ?: 0)
    val targetTurnNumber = existingTurns + 1
    val targetTitle = historyItem?.title?.takeIf(String::isNotBlank) ?: titleFromPrompt(prompt)
    val resumeSessionId = if (service.status(targetChatId) == AcpClientService.Status.Ready) {
        null
    } else {
        lastStoredSession?.sessionId
            ?: lastUnimportedSession?.sessionId
            ?: historyItem?.sessionId?.takeIf(String::isNotBlank)
    }
    val storedConfigValues = lastStoredSession?.prompts?.lastOrNull()?.assistantMeta?.configOptions
        ?.filter { it.id.isNotBlank() && it.value.isNotBlank() }
        ?.associate { it.id to it.value }
        .orEmpty()
        .ifEmpty { historyItem?.configOptions.orEmpty() }
    val configOverrides = RequestedConfigOverrides(model, mode, reasoningEffort)
    validateConfigOverrides(targetAdapterId, service.sessionRuntimeMetadata(targetChatId), configOverrides)
        ?.let { return it }

    return launchAndWaitDelegatedTurn(
        projectPath = projectPath,
        callerChatId = callerChatId,
        targetChatId = targetChatId,
        targetAdapterId = targetAdapterId,
        targetTitle = targetTitle,
        targetTurnNumber = targetTurnNumber,
        prompt = prompt,
        resumeSessionId = resumeSessionId,
        needsImportBeforePrompt = replay == null && resumeSessionId != null,
        importModeId = lastUnimportedSession?.modeId,
        storedConfigValues = storedConfigValues,
        configOverrides = configOverrides,
        isNewChat = false
    )
}

internal fun AcpBridge.startChat(
    projectPath: String,
    callerChatId: String,
    agentId: String,
    title: String?,
    prompt: String,
    model: String?,
    mode: String?,
    reasoningEffort: String?
): McpAgentChatOutcome {
    if (activeDelegationsByTarget.containsKey(callerChatId)) {
        return McpAgentChatOutcome(
            "Nested agent delegation is not allowed while responding to another agent.",
            isError = true
        )
    }
    val adapterInfo = AcpAdapterConfig.getAllAdapters()[agentId]
        ?: return McpAgentChatOutcome("Unknown agent: $agentId. Call list_agents to see available agents.", isError = true)
    if (!runCatching { AcpAdapterPaths.isDownloaded(adapterInfo.id) }.getOrDefault(false)) {
        return McpAgentChatOutcome("Agent '${adapterInfo.id}' is not installed.", isError = true)
    }

    val configOverrides = RequestedConfigOverrides(model, mode, reasoningEffort)
    validateConfigOverrides(adapterInfo.id, null, configOverrides)?.let { return it }

    val targetChatId = "${System.currentTimeMillis()}-${agentChatSeq.incrementAndGet()}"
    val targetTitle = title?.replace(Regex("\\s+"), " ")?.trim()?.takeIf(String::isNotEmpty)
        ?: titleFromPrompt(prompt)

    return launchAndWaitDelegatedTurn(
        projectPath = projectPath,
        callerChatId = callerChatId,
        targetChatId = targetChatId,
        targetAdapterId = adapterInfo.id,
        targetTitle = targetTitle,
        targetTurnNumber = 1,
        prompt = prompt,
        resumeSessionId = null,
        needsImportBeforePrompt = false,
        importModeId = null,
        storedConfigValues = emptyMap(),
        configOverrides = configOverrides,
        isNewChat = true
    )
}

internal fun AcpBridge.waitForChat(
    callerChatId: String,
    targetChatId: String
): McpAgentChatOutcome {
    val key = callerChatId to targetChatId
    val delegation = recentDelegationsByKey[key]
        ?: activeDelegationsByTarget[targetChatId]?.takeIf { it.parentChatId == callerChatId }
        ?: return McpAgentChatOutcome("No active or pending request for chat '$targetChatId'.", isError = true)

    return awaitDelegatedTurn(delegation)
}

private data class RequestedConfigOverrides(
    val model: String? = null,
    val mode: String? = null,
    val reasoningEffort: String? = null
) {
    val isEmpty: Boolean get() = model == null && mode == null && reasoningEffort == null
}

private fun AcpBridge.launchAndWaitDelegatedTurn(
    projectPath: String,
    callerChatId: String,
    targetChatId: String,
    targetAdapterId: String,
    targetTitle: String,
    targetTurnNumber: Int,
    prompt: String,
    resumeSessionId: String?,
    needsImportBeforePrompt: Boolean,
    importModeId: String?,
    storedConfigValues: Map<String, String>,
    configOverrides: RequestedConfigOverrides,
    isNewChat: Boolean
): McpAgentChatOutcome {
    val callerAdapterId = service.activeAdapterName(callerChatId).orEmpty()
    val startedAt = System.currentTimeMillis()
    val delegation = DelegatedTurn(
        parentChatId = callerChatId,
        targetChatId = targetChatId,
        targetTurnNumber = targetTurnNumber,
        startedAtMillis = startedAt
    )

    // Atomically check busy state, claim the delegation, and register the prompt job
    // against concurrent user sendPrompt calls on the same targetChatId.
    val claimed = withChatDelivery(targetChatId) {
        if (isChatBusy(targetChatId)) {
            false
        } else {
            activeDelegationsByTarget[targetChatId] = delegation
            recentDelegationsByKey[callerChatId to targetChatId] = delegation
            launchPromptExecution(
                chatId = targetChatId,
                blocks = listOf(ContentBlock.Text(prompt), ContentBlock.Text(AGENT_SENDER_NOTE)),
                prepareSession = {
                    prepareDelegatedSession(
                        projectPath = projectPath,
                        delegation = delegation,
                        callerAdapterId = callerAdapterId,
                        targetAdapterId = targetAdapterId,
                        targetTitle = targetTitle,
                        prompt = prompt,
                        resumeSessionId = resumeSessionId,
                        needsImportBeforePrompt = needsImportBeforePrompt,
                        importModeId = importModeId,
                        storedConfigValues = storedConfigValues,
                        configOverrides = configOverrides,
                        isNewChat = isNewChat
                    )
                },
                onPromptDone = { eventsSnapshot ->
                    val (response, summary) = extractResponseAndSummary(eventsSnapshot)
                    delegation.completion.complete(
                        DelegatedTurnResult(
                            status = "completed",
                            response = response,
                            activitySummary = summary
                        )
                    )
                },
                onPromptError = { errorMessage ->
                    delegation.completion.complete(
                        DelegatedTurnResult(status = "error", error = errorMessage)
                    )
                },
                onPromptCancelled = { eventsSnapshot ->
                    val (response, summary) = extractResponseAndSummary(eventsSnapshot)
                    delegation.completion.complete(
                        DelegatedTurnResult(
                            status = "cancelled",
                            response = response,
                            activitySummary = summary
                        )
                    )
                },
                onFinally = {
                    activeDelegationsByTarget.remove(targetChatId, delegation)
                    if (!delegation.completion.isCompleted) {
                        delegation.completion.complete(DelegatedTurnResult(status = "cancelled"))
                    }
                }
            )
            true
        }
    }

    if (!claimed) {
        return McpAgentChatOutcome(
            "Target chat '$targetChatId' is currently busy. Wait until it finishes before sending a message.",
            isError = true
        )
    }

    emitAgentCall(
        chatId = callerChatId,
        targetChatId = targetChatId,
        targetAgentId = targetAdapterId,
        targetTitle = targetTitle
    )

    return awaitDelegatedTurn(delegation)
}

private suspend fun AcpBridge.prepareDelegatedSession(
    projectPath: String,
    delegation: DelegatedTurn,
    callerAdapterId: String,
    targetAdapterId: String,
    targetTitle: String,
    prompt: String,
    resumeSessionId: String?,
    needsImportBeforePrompt: Boolean,
    importModeId: String?,
    storedConfigValues: Map<String, String>,
    configOverrides: RequestedConfigOverrides,
    isNewChat: Boolean
): String? {
    val targetChatId = delegation.targetChatId
    val callerChatId = delegation.parentChatId
    val isReady = service.status(targetChatId) == AcpClientService.Status.Ready
    val loadedExistingSession = !isNewChat && !isReady && resumeSessionId != null

    if (loadedExistingSession && needsImportBeforePrompt) {
        val imported = withHistoryLoadLock(targetChatId) {
            importConversationFromAgent(
                chatId = targetChatId,
                projectPath = projectPath,
                conversationId = targetChatId,
                sessionId = resumeSessionId,
                adapterName = targetAdapterId,
                modeId = importModeId
            )
        }
        imported?.sessions?.sumOf { it.prompts.size }?.let { importedCount ->
            delegation.targetTurnNumber = importedCount + 1
        }
    } else if (loadedExistingSession) {
        pushStatus(targetChatId, "initializing")
        suppressReplayForChatIds.add(targetChatId)
        try {
            val loaded = withTimeoutOrNull(AcpBridge.START_AGENT_TIMEOUT) {
                service.loadSession(
                    chatId = targetChatId,
                    adapterName = targetAdapterId,
                    sessionId = resumeSessionId
                )
                true
            }
            if (loaded == null) {
                throw IllegalStateException("Target chat session did not load in time.")
            }
        } finally {
            suppressReplayForChatIds.remove(targetChatId)
        }
    } else if (!isReady) {
        pushStatus(targetChatId, "initializing")
    }

    val baseConfigValues = when {
        isNewChat -> AcpAgentPreferencesStore.load().agents[targetAdapterId]?.configOptions.orEmpty()
        isReady -> service.sessionRuntimeMetadata(targetChatId)?.configOptions
            ?.mapNotNull { opt -> opt.currentValue.takeIf(String::isNotBlank)?.let { opt.id to it } }
            ?.toMap()
            .orEmpty()
            .ifEmpty { storedConfigValues }
        else -> storedConfigValues
    }
    val effectiveConfigValues = resolveConfigValues(
        adapterId = targetAdapterId,
        sessionMetadata = service.sessionRuntimeMetadata(targetChatId),
        baseValues = baseConfigValues,
        overrides = configOverrides
    )
    // Start a new session, re-apply config on an already-ready session, or restore/override
    // config options on a freshly loaded existing session.
    if (!loadedExistingSession || effectiveConfigValues.isNotEmpty()) {
        val started = withTimeoutOrNull(AcpBridge.START_AGENT_TIMEOUT) {
            service.startAgent(
                chatId = targetChatId,
                adapterName = targetAdapterId,
                preferredConfigValues = effectiveConfigValues
            )
            true
        }
        if (started == null) {
            throw IllegalStateException("Agent '$targetAdapterId' did not become ready in time.")
        }
    }

    service.promptDispatchFailure(targetChatId)?.let { failure ->
        service.markChatSessionBroken(targetChatId)
        throw IllegalStateException(failure)
    }

    val sessionId = service.sessionId(targetChatId).orEmpty()
    pushSessionId(targetChatId, sessionId.takeIf(String::isNotBlank))
    pushMode(targetChatId, service.activeModeId(targetChatId))

    if (isNewChat && sessionId.isNotBlank()) {
        AgentDockHistoryService.upsertRuntimeSessionMetadata(
            projectPath = projectPath,
            conversationId = targetChatId,
            sessionId = sessionId,
            adapterName = targetAdapterId,
            promptCount = 0,
            titleCandidate = targetTitle,
            touchUpdatedAt = true,
            parentChatId = callerChatId,
            createdByAgent = callerAdapterId.takeIf(String::isNotBlank)
        )
        HistoryBridge.pushProjectHistoryList(service.project, projectPath)
    } else if (!isNewChat) {
        val linked = runCatching {
            AgentDockHistoryService.linkConnectedConversations(projectPath, callerChatId, targetChatId)
        }.getOrDefault(false)
        if (linked) {
            HistoryBridge.pushProjectHistoryList(service.project, projectPath)
        }
    }

    val rawBlocks = listOf(buildJsonObject {
        put("type", "text")
        put("text", prompt)
    })
    val captureId = beginLivePromptCapture(
        chatId = targetChatId,
        blocks = rawBlocks,
        forkBase = null,
        senderAgentId = callerAdapterId.takeIf(String::isNotBlank),
        parentChatId = if (isNewChat) callerChatId else null,
        createdByAgent = if (isNewChat) callerAdapterId.takeIf(String::isNotBlank) else null
    )

    // Deliver the incoming user prompt live to any open tab or embedded block watching targetChatId.
    withChatDelivery(targetChatId) {
        val userChunk = buildJsonObject {
            put("chatId", targetChatId)
            put("role", "user")
            put("type", "text")
            put("text", prompt)
            put("timestamp", delegation.startedAtMillis)
            if (callerAdapterId.isNotBlank()) put("senderAgentId", callerAdapterId)
        }.toString()
        dispatchContentChunkJson(userChunk)
    }

    return captureId
}

private fun AcpBridge.awaitDelegatedTurn(delegation: DelegatedTurn): McpAgentChatOutcome {
    val result = runBlocking {
        withTimeoutOrNull(AGENT_CHAT_WAIT_WINDOW) {
            delegation.completion.await()
        }
    }
    if (result == null) {
        val elapsed = ((System.currentTimeMillis() - delegation.startedAtMillis).coerceAtLeast(0L)) / 1000L
        val payload = buildJsonObject {
            put("status", "running")
            put("chat_id", delegation.targetChatId)
            put("turn", delegation.targetTurnNumber)
            put("elapsed_seconds", elapsed)
            put("hint", "The agent is still working. Call wait_for_chat with this chat_id to continue waiting.")
        }
        return McpAgentChatOutcome(payload.toString())
    }

    recentDelegationsByKey.remove(delegation.parentChatId to delegation.targetChatId, delegation)
    val payload = buildJsonObject {
        put("status", result.status)
        put("chat_id", delegation.targetChatId)
        put("turn", delegation.targetTurnNumber)
        if (result.response.isNotEmpty() || result.status == "completed") {
            put("response", result.response)
        }
        if (!result.activitySummary.isNullOrBlank()) {
            put("activity_summary", result.activitySummary)
        }
        if (!result.error.isNullOrBlank()) {
            put("error", result.error)
        }
    }
    return McpAgentChatOutcome(payload.toString(), isError = result.status == "error")
}

private fun AcpBridge.validateConfigOverrides(
    adapterId: String,
    sessionMetadata: AcpClientService.AdapterRuntimeMetadata?,
    overrides: RequestedConfigOverrides
): McpAgentChatOutcome? {
    if (overrides.isEmpty) return null
    return try {
        resolveConfigValues(adapterId, sessionMetadata, emptyMap(), overrides)
        null
    } catch (e: IllegalArgumentException) {
        McpAgentChatOutcome(e.message ?: "Invalid configuration option.", isError = true)
    }
}

private fun AcpBridge.resolveConfigValues(
    adapterId: String,
    sessionMetadata: AcpClientService.AdapterRuntimeMetadata?,
    baseValues: Map<String, String>,
    overrides: RequestedConfigOverrides
): Map<String, String> {
    if (overrides.isEmpty) return baseValues
    val result = LinkedHashMap<String, String>(baseValues)
    val adapterInfo = AcpAdapterConfig.getAllAdapters()[adapterId]
    val configOptions = sessionMetadata?.configOptions
        ?: service.adapterRuntimeMetadata(adapterId)?.configOptions
        ?: adapterInfo?.let(AcpConfigOptionsCache::readValid)?.configOptions
        ?: emptyList()

    fun putResolved(
        option: AcpConfigOption?,
        fallbackId: String,
        label: String,
        requested: String?,
        allowUnmatched: Boolean = false
    ) {
        val clean = requested?.trim()?.takeIf(String::isNotBlank) ?: return
        val optionId = option?.id ?: fallbackId
        val matchedValue = option?.options?.firstOrNull {
            it.value.equals(clean, ignoreCase = true) || it.name.equals(clean, ignoreCase = true)
        }?.value
        if (matchedValue != null) {
            result[optionId] = matchedValue
        } else if (!allowUnmatched && option != null && option.type == "select" && option.options.isNotEmpty()) {
            val valid = option.options.joinToString(", ") { it.value }
            throw IllegalArgumentException("Invalid $label '$clean' for agent '$adapterId'. Valid values: $valid.")
        } else {
            result[optionId] = clean
        }
    }

    putResolved(configOptions.firstOrNull { it.matchesCategory("model") }, "model", "model", overrides.model)
    putResolved(configOptions.firstOrNull { it.matchesCategory("mode") }, "mode", "mode", overrides.mode)
    putResolved(
        configOptions.findReasoningEffortOption(),
        "reasoning_effort",
        "reasoning_effort",
        overrides.reasoningEffort,
        // Available reasoning_effort values can depend on the newly requested model.
        allowUnmatched = overrides.model != null
    )

    return result
}

private fun titleFromPrompt(prompt: String): String {
    val clean = prompt.replace(Regex("\\s+"), " ").trim()
    return when {
        clean.isEmpty() -> "Agent chat"
        clean.length <= 64 -> clean
        else -> "${clean.take(64)}..."
    }
}

private fun extractPromptText(blocks: List<JsonObject>): String = blocks.mapNotNull { block ->
    when ((block["type"] as? JsonPrimitive)?.contentOrNull) {
        "text", null -> (block["text"] as? JsonPrimitive)?.contentOrNull
        "quote" -> (block["quote"] as? JsonPrimitive)?.contentOrNull?.let { "> $it" }
        "code_ref" -> (block["path"] as? JsonPrimitive)?.contentOrNull?.let { "@$it" }
        "file" -> (block["name"] as? JsonPrimitive)?.contentOrNull?.let { "[file: $it]" }
        "image" -> "[image]"
        else -> null
    }
}.joinToString("").trim()

private fun extractResponseAndSummary(events: List<JsonObject>): Pair<String, String?> {
    val textBuilder = StringBuilder()
    var sawNonTextSinceLastText = false
    val toolKindsById = LinkedHashMap<String, String>()
    val toolStatusById = HashMap<String, String>()
    val editPathsById = LinkedHashMap<String, LinkedHashSet<String>>()
    var anonToolCounter = 0

    for (event in events) {
        if ("subagentPath" in event) continue
        val type = (event["type"] as? JsonPrimitive)?.contentOrNull ?: continue
        when (type) {
            "text" -> {
                val text = (event["text"] as? JsonPrimitive)?.contentOrNull ?: continue
                if (text.isEmpty()) continue
                if (sawNonTextSinceLastText && textBuilder.isNotEmpty() &&
                    !textBuilder.endsWith("\n") && !text.startsWith("\n")
                ) {
                    textBuilder.append("\n\n")
                }
                textBuilder.append(text)
                sawNonTextSinceLastText = false
            }
            "tool_call", "tool_call_update" -> {
                if (textBuilder.isNotEmpty()) sawNonTextSinceLastText = true
                val id = (event["toolCallId"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
                    ?: "anon-${++anonToolCounter}"
                var parsedRaw: JsonObject? = null
                fun rawObj(): JsonObject? {
                    if (parsedRaw == null) {
                        val rawJsonStr = (event["toolRawJson"] as? JsonPrimitive)?.contentOrNull
                        parsedRaw = rawJsonStr?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }
                    }
                    return parsedRaw
                }

                val topKind = (event["toolKind"] as? JsonPrimitive)?.contentOrNull?.lowercase()?.takeIf(String::isNotBlank)
                val kind = topKind
                    ?: (if (toolKindsById[id] == null) (rawObj()?.get("kind") as? JsonPrimitive)?.contentOrNull?.lowercase()?.takeIf(String::isNotBlank) else null)
                if (kind != null) {
                    toolKindsById[id] = kind
                } else {
                    toolKindsById.putIfAbsent(id, "other")
                }

                val status = ((event["toolStatus"] as? JsonPrimitive)?.contentOrNull
                    ?: (rawObj()?.get("status") as? JsonPrimitive)?.contentOrNull)
                    ?.lowercase()
                    ?.takeIf(String::isNotBlank)
                if (status != null) {
                    toolStatusById[id] = status
                }

                if (toolKindsById[id] in EDIT_TOOL_KINDS && toolStatusById[id] == "completed") {
                    val paths = extractChangedPaths(rawObj())
                    if (paths.isNotEmpty()) {
                        editPathsById.computeIfAbsent(id) { LinkedHashSet() }.addAll(paths)
                    }
                }
            }
            else -> {
                if (textBuilder.isNotEmpty()) sawNonTextSinceLastText = true
            }
        }
    }

    var readCount = 0
    var searchCount = 0
    var executeCount = 0
    var fetchCount = 0
    var editCount = 0
    var otherCount = 0
    val changedFiles = LinkedHashSet<String>()

    for ((id, kind) in toolKindsById) {
        when (kind) {
            "read" -> readCount++
            "search" -> searchCount++
            "execute" -> executeCount++
            "fetch" -> fetchCount++
            "edit", "delete", "move" -> if (toolStatusById[id] == "completed") {
                editCount++
                editPathsById[id]?.let(changedFiles::addAll)
            }
            else -> otherCount++
        }
    }

    val parts = buildList {
        if (readCount > 0) add("read $readCount ${if (readCount == 1) "file" else "files"}")
        if (searchCount > 0) add("searched $searchCount ${if (searchCount == 1) "time" else "times"}")
        if (executeCount > 0) add("ran $executeCount ${if (executeCount == 1) "command" else "commands"}")
        if (fetchCount > 0) add("fetched $fetchCount ${if (fetchCount == 1) "resource" else "resources"}")
        if (changedFiles.isNotEmpty()) {
            val shown = changedFiles.take(MAX_SUMMARY_FILE_PATHS).joinToString(", ")
            val extra = if (changedFiles.size > MAX_SUMMARY_FILE_PATHS) ", +${changedFiles.size - MAX_SUMMARY_FILE_PATHS} more" else ""
            add("changed ${changedFiles.size} ${if (changedFiles.size == 1) "file" else "files"} ($shown$extra)")
        } else if (editCount > 0) {
            add("changed $editCount ${if (editCount == 1) "file" else "files"}")
        }
        if (otherCount > 0) add("used $otherCount ${if (otherCount == 1) "tool" else "tools"}")
    }

    val summary = parts.takeIf { it.isNotEmpty() }?.joinToString(", ")
    return textBuilder.toString().trim() to summary
}

private fun extractChangedPaths(rawObj: JsonObject?): List<String> {
    if (rawObj == null) return emptyList()
    val paths = linkedSetOf<String>()
    (rawObj["content"] as? JsonArray)?.forEach { item ->
        val obj = item as? JsonObject ?: return@forEach
        (obj["path"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotBlank)?.let(paths::add)
    }
    (rawObj["locations"] as? JsonArray)?.forEach { item ->
        val obj = item as? JsonObject ?: return@forEach
        (obj["path"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotBlank)?.let(paths::add)
    }
    (rawObj["rawInput"] as? JsonObject)?.let { input ->
        listOf("path", "file_path", "filePath", "target_file").forEach { key ->
            (input[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotBlank)?.let(paths::add)
        }
    }
    return paths.toList()
}
