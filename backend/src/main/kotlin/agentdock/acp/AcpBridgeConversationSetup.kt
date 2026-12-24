package agentdock.acp

import agentdock.history.HistoryBridge
import agentdock.history.HistoryConversationIndexService
import com.agentclientprotocol.model.ContentBlock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import kotlin.time.Duration.Companion.seconds

private data class PermissionDecisionPayload(
    val requestId: String,
    val decision: String
)

private val PROMPT_HEALTH_POLL_INTERVAL = 5.seconds
private val CANCEL_REQUEST_TIMEOUT = 10.seconds
private val CANCELLED_PROMPT_RESPONSE_TIMEOUT = 10.seconds
private val PREVIOUS_PROMPT_SETTLE_TIMEOUT = 30.seconds

internal fun AcpBridge.pushConversationError(chatId: String, error: Throwable) {
    pushContentChunk(chatId, "assistant", "text", text = "[Error: ${formatAcpError(error)}]")
}

internal fun AcpBridge.pushConversationError(chatId: String, message: String) {
    pushContentChunk(chatId, "assistant", "text", text = "[Error: $message]")
}

internal fun AcpBridge.pushBridgeOperationResult(
    requestId: String?,
    chatId: String?,
    operation: String,
    ok: Boolean,
    error: String? = null
) {
    if (requestId.isNullOrBlank()) return
    pushBridgeOperationResult(
        BridgeOperationResultPayload(
            requestId = requestId,
            chatId = chatId.orEmpty(),
            operation = operation,
            ok = ok,
            error = error
        )
    )
}

private fun parsePermissionDecisionPayload(payload: String): PermissionDecisionPayload? {
    return runCatching {
        val obj = Json.parseToJsonElement(payload).jsonObject
        val requestId = obj["requestId"]?.jsonPrimitive?.content?.trim().orEmpty()
        val decision = obj["decision"]?.jsonPrimitive?.content?.trim().orEmpty()
        if (requestId.isBlank() || decision.isBlank()) null else PermissionDecisionPayload(requestId, decision)
    }.getOrNull()
}

internal fun AcpBridge.startInitialAdapterRefresh() {
    if (initialAdapterRefreshStarted.compareAndSet(false, true)) {
        refreshAdapters(AcpAdapterConfig.getAllAdapters().values.map { it.id })
    } else {
        scope.launch(Dispatchers.IO) { pushAdapters() }
    }
}

internal fun AcpBridge.completeCancelledPromptWhenAgentSettles(
    chatId: String,
    cancelledJob: Job?,
    expectedCaptureId: String? = null
) {
    scope.launch(Dispatchers.Default) {
        val promptSettled = cancelledJob == null ||
            withTimeoutOrNull(CANCELLED_PROMPT_RESPONSE_TIMEOUT) { cancelledJob.join() } != null

        if (promptSettled) {
            withChatDelivery(chatId) {
                val activeJob = promptJobs[chatId]
                if (activeJob != null && activeJob !== cancelledJob) return@withChatDelivery
                flushLivePromptCapture(chatId, expectedCaptureId)?.let {
                    pushPromptDoneChunk(chatId, it, outcome = "cancelled")
                }
                pushStatus(chatId, "ready")
            }
        } else {
            val stillCurrent = withChatDelivery(chatId) {
                val activeJob = promptJobs[chatId]
                if (activeJob != null && activeJob !== cancelledJob) return@withChatDelivery false
                promptJobs.remove(chatId, cancelledJob)
                failLivePrompt(
                    chatId,
                    "\n\n[Warning: The cancel request was sent, but the AI agent did not finish the cancelled prompt within 10 seconds.]\n\n",
                    expectedCaptureId
                )
                true
            }
            if (stillCurrent) {
                service.markChatSessionBroken(chatId)
            }
        }
    }
}

internal suspend fun AcpBridge.cancelRunningPrompt(
    chatId: String,
    rethrowCancelError: Boolean = false
) {
    var cancelledJob: Job? = null
    var expectedCaptureId: String? = null
    var snapshotBeforeCancel: List<JsonObject> = emptyList()

    // Coordinate with launchPromptExecution's transition into service.prompt(...) under the
    // same per-chat lock so a cancel arriving right before prompt dispatch always cancels the Job.
    withChatDelivery(chatId) {
        cancelledJob = promptJobs[chatId]?.takeIf { it.isActive }
        expectedCaptureId = livePromptCaptures[chatId]?.captureId
        if (activeDelegationsByTarget.containsKey(chatId)) {
            snapshotBeforeCancel = snapshotLivePromptEvents(chatId)
        }
        val job = cancelledJob
        if (job != null && job !in promptDispatchedJobs) {
            job.cancel(CancellationException("Cancelled by user"))
        }
    }
    try {
        withTimeout(CANCEL_REQUEST_TIMEOUT) {
            service.cancel(chatId)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (rethrowCancelError) throw e
    }
    // Unblock any parent agent waiting on this delegated turn immediately once cancel is sent.
    completeDelegationCancelled(chatId, snapshotBeforeCancel)
    if (cancelledJob != null) {
        withChatDelivery(chatId) {
            val activeJob = promptJobs[chatId]
            if ((activeJob == null || activeJob === cancelledJob) &&
                livePromptCaptures[chatId]?.captureId == expectedCaptureId &&
                expectedCaptureId != null
            ) {
                pushContentChunk(chatId, "assistant", "text", text = "\n\n[Cancelled]\n\n")
                appendLivePromptTextEvent(chatId, "\n\n[Cancelled]\n\n", expectedCaptureId)
            }
        }
        completeCancelledPromptWhenAgentSettles(chatId, cancelledJob, expectedCaptureId)
    }
}

/**
 * Shared prompt execution lifecycle for both user-initiated and agent-delegated turns:
 * waits for any cancelling turn to settle, prepares the session, streams prompt events,
 * runs the session health watcher once prompting starts, and cleans up consistently.
 */
internal fun AcpBridge.launchPromptExecution(
    chatId: String,
    blocks: List<ContentBlock>,
    previousPromptJob: Job? = null,
    initialCaptureId: String? = null,
    prepareSession: suspend () -> String?,
    onPromptDone: ((List<JsonObject>) -> Unit)? = null,
    onPromptError: ((String) -> Unit)? = null,
    onPromptCancelled: ((List<JsonObject>) -> Unit)? = null,
    onFinally: () -> Unit = {}
): Job {
    awaitingBackgroundOutput.remove(chatId)
    lateinit var job: Job
    job = scope.launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
        var captureId = initialCaptureId
        var watcher: Job? = null
        try {
            if (previousPromptJob != null) {
                val previousPromptSettled = withTimeoutOrNull(PREVIOUS_PROMPT_SETTLE_TIMEOUT) {
                    previousPromptJob.join()
                    true
                } ?: false
                if (!previousPromptSettled) {
                    throw IllegalStateException(
                        "Previous prompt did not finish after cancellation. Start a new session or restart the agent."
                    )
                }
            }
            captureId = prepareSession()
            refreshLivePromptAssistantMetadata(chatId, captureId)
            pushAdapters(includeRuntimeChecks = false)
            withChatDelivery(chatId) {
                ensureActive()
                pushStatus(chatId, "prompting")
                promptDispatchedJobs.add(job)
            }
            watcher = scope.launch(Dispatchers.Default) {
                while (job.isActive) {
                    delay(PROMPT_HEALTH_POLL_INTERVAL)
                    if (!job.isActive) break
                    if (service.status(chatId) != AcpClientService.Status.Prompting) break
                    val failure = service.promptDispatchFailure(chatId) ?: continue
                    service.markChatSessionBroken(chatId)
                    failLivePrompt(chatId, "[Error: $failure]", captureId)
                    job.cancel(CancellationException(failure))
                    break
                }
            }
            service.prompt(chatId, blocks).collect { event ->
                when (event) {
                    AcpEvent.PromptDone -> {
                        val eventsSnapshot = withChatDelivery(chatId) {
                            flushPendingHtmlPreviews(chatId)
                            if (captureId != null && livePromptCaptures[chatId]?.captureId == captureId) {
                                service.sessionId(chatId)?.let { awaitingBackgroundOutput[chatId] = it }
                            }
                            val fallbackText = "[The AI agent ended the turn without providing a response.]"
                            if (ensureLivePromptNoResponseFallback(chatId, fallbackText, captureId)) {
                                pushContentChunk(chatId, "assistant", "text", text = fallbackText)
                            }
                            val snapshot = if (onPromptDone != null) snapshotLivePromptEvents(chatId) else emptyList()
                            flushLivePromptCapture(chatId, captureId)?.let {
                                pushPromptDoneChunk(chatId, it, outcome = "success")
                            }
                            pushStatus(chatId, "ready")
                            snapshot
                        }
                        HistoryBridge.pushProjectHistoryList(service.project, service.project.basePath)
                        onPromptDone?.invoke(eventsSnapshot)
                    }
                    is AcpEvent.Error -> {
                        failLivePrompt(chatId, "[Error: ${event.message}]", captureId)
                        HistoryBridge.pushProjectHistoryList(service.project, service.project.basePath)
                        onPromptError?.invoke(event.message)
                    }
                }
            }
        } catch (e: CancellationException) {
            val eventsSnapshot = if (onPromptCancelled != null) snapshotLivePromptEvents(chatId) else emptyList()
            // The bridges are torn down with their UI (a Split Mode reconnect or project
            // close), so this prompt never finishes: keep what was captured in history.
            if (!scope.isActive) runCatching { flushLivePromptCapture(chatId, captureId) }
            if (service.status(chatId) == AcpClientService.Status.Error) {
                pushStatus(chatId, "error")
            } else {
                pushStatus(chatId, "ready")
            }
            onPromptCancelled?.invoke(eventsSnapshot)
            throw e
        } catch (e: Exception) {
            if (previousPromptJob != null) {
                service.markChatSessionBroken(chatId)
            }
            val errorMessage = formatAcpError(e)
            if (captureId != null) {
                failLivePrompt(chatId, "[Error: $errorMessage]", captureId)
            } else {
                pushConversationError(chatId, errorMessage)
                pushStatus(chatId, "error")
            }
            HistoryBridge.pushProjectHistoryList(service.project, service.project.basePath)
            onPromptError?.invoke(errorMessage)
        } finally {
            watcher?.cancel()
        }
    }
    promptJobs[chatId] = job
    job.invokeOnCompletion {
        promptDispatchedJobs.remove(job)
        promptJobs.remove(chatId, job)
        onFinally()
    }
    job.start()
    return job
}

/** Shows [message] in the chat and ends the live prompt with an error. */
internal fun AcpBridge.failLivePrompt(chatId: String, message: String, captureId: String? = null) = withChatDelivery(chatId) {
    pushContentChunk(chatId, "assistant", "text", text = message)
    appendLivePromptTextEvent(chatId, message, captureId)
    flushLivePromptCapture(chatId, captureId)?.let {
        pushPromptDoneChunk(chatId, it, outcome = "error")
    }
    pushStatus(chatId, "error")
}


internal fun AcpBridge.installConversationQueries() {
    host.register("startAgent") { payload ->
        val parsed = parseStartRequestPayload(payload)
        val chatId = parsed.chatId
        val adapterName = parsed.adapterId
        if (chatId != null) {
            pushBridgeOperationResult(parsed.requestId, chatId, "start_agent", ok = true)
            scope.launch(Dispatchers.Default) {
                pushStatus(chatId, "initializing")
                try {
                    withTimeout(AcpBridge.START_AGENT_TIMEOUT) {
                        service.startAgent(
                            chatId,
                            adapterName,
                            parsed.configValues
                        )
                    }
                    pushAdapters()
                    pushStatus(chatId, service.status(chatId).name.lowercase())
                    pushSessionId(chatId, service.sessionId(chatId))
                    pushMode(chatId, service.activeModeId(chatId))
                } catch (e: Exception) {
                    pushStatus(chatId, "error")
                    pushContentChunk(chatId, "assistant", "text", text = "[Error: ${formatAcpError(e)}]")
                }
            }
        } else {
            pushBridgeOperationResult(parsed.requestId, null, "start_agent", ok = false, error = "Invalid start request.")
        }
    }

    host.register("listAdapters") { adapterIdToRefresh ->
        if (adapterIdToRefresh.isBlank()) startInitialAdapterRefresh() else refreshAdapters(listOf(adapterIdToRefresh))
    }

    host.register("sendPrompt") { payload ->
        val parsed = parseBlocksPayload(payload)
        val chatId = parsed.chatId
        val blocks = parsed.blocks
        if (chatId != null && blocks.isNotEmpty()) {
            val dispatchFailure = service.promptDispatchFailure(chatId)
            if (dispatchFailure != null) {
                pushBridgeOperationResult(parsed.requestId, chatId, "send_prompt", ok = false, error = dispatchFailure)
                scope.launch(Dispatchers.Default) {
                    service.markChatSessionBroken(chatId)
                    pushConversationError(chatId, dispatchFailure)
                    pushStatus(chatId, "error")
                }
                return@register
            }

            val rejectedAsDelegated = withChatDelivery(chatId) {
                if (activeDelegationsByTarget.containsKey(chatId)) {
                    true
                } else {
                    pushBridgeOperationResult(parsed.requestId, chatId, "send_prompt", ok = true)
                    val captureId = beginLivePromptCapture(chatId, parsed.rawBlocks, parsed.forkBase)
                    val previousPromptJob = promptJobs[chatId]?.takeIf { it.isActive }
                    launchPromptExecution(
                        chatId = chatId,
                        blocks = blocks,
                        previousPromptJob = previousPromptJob,
                        initialCaptureId = captureId,
                        prepareSession = {
                            // Prompt dispatch is the final configuration barrier: the configuration
                            // captured at submission must be applied before the agent receives the prompt.
                            val started = withTimeoutOrNull(AcpBridge.START_AGENT_TIMEOUT) {
                                service.startAgent(
                                    chatId = chatId,
                                    adapterName = parsed.adapterId,
                                    preferredConfigValues = parsed.configValues
                                )
                                true
                            }
                            if (started == null) {
                                throw IllegalStateException(
                                    "The agent did not become ready within ${AcpBridge.START_AGENT_TIMEOUT.inWholeSeconds}s."
                                )
                            }
                            captureId
                        },
                        onFinally = {
                            recentDelegationsByKey.keys.removeIf { it.first == chatId }
                        }
                    )
                    false
                }
            }
            if (rejectedAsDelegated) {
                pushBridgeOperationResult(
                    parsed.requestId,
                    chatId,
                    "send_prompt",
                    ok = false,
                    error = "This chat is currently running a delegated agent request."
                )
            }
        } else {
            pushBridgeOperationResult(parsed.requestId, chatId, "send_prompt", ok = false, error = "Invalid prompt request.")
        }
    }

    host.register("steerPrompt") { payload ->
        val parsed = parseBlocksPayload(payload)
        val chatId = parsed.chatId
        if (chatId == null || parsed.blocks.isEmpty()) {
            pushBridgeOperationResult(parsed.requestId, chatId, "steer_prompt", ok = false, error = "Invalid message.")
            return@register
        }
        scope.launch(Dispatchers.Default) {
            val injected = try {
                service.steer(chatId, parsed)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            pushBridgeOperationResult(
                parsed.requestId, chatId, "steer_prompt", ok = injected,
                error = if (injected) null else "The agent did not take the message into its running turn."
            )
        }
    }

    host.register("cancelSubagent") { payload ->
        val data = runCatching { Json.parseToJsonElement(payload).jsonObject }.getOrNull() ?: return@register
        val chatId = (data["chatId"] as? JsonPrimitive)?.contentOrNull ?: return@register
        val path = runCatching { Json.decodeFromJsonElement<List<String>>(data.getValue("path")) }.getOrNull() ?: return@register
        scope.launch {
            try {
                service.cancelSubagent(chatId, path)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A failed child cancellation must leave the parent and sibling sessions running.
            }
        }
    }

    host.register("cancelPrompt") { payload ->
        val parsed = parseCancelPayload(payload)
        val chatId = parsed.chatId.orEmpty()
        if (chatId.isNotEmpty()) {
            val dispatchFailure = service.cancelDispatchFailure(chatId)
            if (dispatchFailure != null) {
                val message = "Cancel request could not be delivered. $dispatchFailure"
                pushBridgeOperationResult(parsed.requestId, chatId, "cancel_prompt", ok = false, error = message)
                scope.launch(Dispatchers.Default) {
                    service.markChatSessionBroken(chatId)
                    pushStatus(chatId, "error")
                }
                return@register
            }

            scope.launch(Dispatchers.Default) {
                try {
                    cancelDelegatedChildren(chatId)
                    cancelRunningPrompt(chatId, rethrowCancelError = true)
                    pushBridgeOperationResult(parsed.requestId, chatId, "cancel_prompt", ok = true)
                } catch (e: Exception) {
                    val message = "Cancel request failed. ${formatAcpError(e)}"
                    service.markChatSessionBroken(chatId)
                    pushStatus(chatId, "error")
                    pushBridgeOperationResult(parsed.requestId, chatId, "cancel_prompt", ok = false, error = message)
                }
            }
        } else {
            pushBridgeOperationResult(parsed.requestId, parsed.chatId, "cancel_prompt", ok = false, error = "Invalid cancel request.")
        }
    }

    host.register("stopAgent") { chatIdPayload ->
        val chatId = chatIdPayload.trim()
        if (chatId.isNotEmpty()) {
            scope.launch(Dispatchers.Default) {
                stopConversation(chatId)
            }
        }
    }

    host.register("respondPermission") { payload ->
        parsePermissionDecisionPayload(payload)?.let { request ->
            scope.launch(Dispatchers.Default) {
                service.respondToPermissionRequest(request.requestId, request.decision)
            }
        }
    }

    host.register("respondElicitation") { payload ->
        val response = runCatching { adapterJson.decodeFromString<ElicitationResponsePayload>(payload) }.getOrNull()
        if (response != null) {
            scope.launch(Dispatchers.Default) {
                val error = withChatDelivery(response.chatId) {
                    service.respondToElicitation(response) { request, content ->
                        val event = buildElicitationAnswerEvent(request, content).inSubagent(request.subagentPath)
                        recordStoredEvent(
                            response.chatId, service.sessionId(response.chatId).orEmpty(),
                            service.activeAdapterName(response.chatId).orEmpty(),
                            event, isReplay = false
                        )
                        dispatchContentChunkJson(JsonObject(event + ("chatId" to JsonPrimitive(response.chatId))).toString())
                    }
                }
                pushBridgeOperationResult(response.requestId, response.chatId, "respond_elicitation", error == null, error)
            }
        }
    }

    installConversationHistoryQueries()
}

internal suspend fun AcpBridge.stopConversation(chatId: String, awaitPrompt: Boolean = false) {
    cancelDelegatedChildren(chatId)
    val snapshotEvents = snapshotLivePromptEvents(chatId)
    if (awaitPrompt) {
        historyLoadMutexes[chatId]?.mutex?.withLock { }
        val promptJob = promptJobs[chatId]
        withTimeout(CANCEL_REQUEST_TIMEOUT) { service.cancel(chatId) }
        withTimeout(CANCELLED_PROMPT_RESPONSE_TIMEOUT) { promptJob?.join() }
    }
    service.stopAgent(chatId)
    completeDelegationCancelled(chatId, snapshotEvents)
    recentDelegationsByKey.keys.removeIf { it.first == chatId || it.second == chatId }
    awaitingBackgroundOutput.remove(chatId)
    livePromptCaptures.remove(chatId)
    historyReplayCaptures.remove(chatId)
    synchronized(HistoryConversationIndexService) { lateHistoryEventQueues.remove(chatId) }
    forgetToolCallKeys(chatId)
    lastStatusByChatId.remove(chatId)
    historyRevisions.remove(chatId)
    chatDeliveryLocks.remove(chatId)
}
