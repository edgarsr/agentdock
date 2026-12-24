package agentdock.acp

import agentdock.mcp.BuiltInMcpServer
import com.agentclientprotocol.client.Client
import com.agentclientprotocol.client.ClientSession
import com.agentclientprotocol.client.SubagentOperations
import com.agentclientprotocol.client.baseClientSession
import com.agentclientprotocol.common.ClientSessionOperations
import com.agentclientprotocol.common.SessionEvent
import com.agentclientprotocol.model.*
import com.agentclientprotocol.protocol.Protocol
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class PermissionRequest(
    val requestId: String,
    val chatId: String,
    val title: String,
    val options: List<PermissionOption>,
    val subagentPath: List<String> = emptyList(),
    val subagentTitle: String? = null
)

internal class PendingPermission(
    val request: PermissionRequest,
    val response: CompletableDeferred<RequestPermissionResponse>
)

class AcpClientService private constructor(val project: Project) {
    internal data class AdapterRuntimeMetadata(
        val configOptions: List<AcpConfigOption>,
        val configOptionsByModel: Map<String, List<AcpConfigOption>> = emptyMap()
    ) {
        private fun option(vararg categories: String): AcpConfigOption? =
            configOptions.firstOrNull { option -> categories.any(option::matchesCategory) }

        private val modelOption get() = option("model")
        private val modeOption get() = option("mode")
        private val reasoningOption get() = configOptions.findReasoningEffortOption()

        val currentModelId get() = modelOption?.currentValue?.takeIf(String::isNotEmpty)
        val availableModels get() = modelOption?.options.orEmpty().map {
            AcpAdapterConfig.ModelInfo(it.value, it.name, it.description)
        }
        val modelConfigId get() = modelOption?.id
        val currentModeId get() = modeOption?.currentValue?.takeIf(String::isNotEmpty)
        val availableModes get() = modeOption?.options.orEmpty().map {
            AcpAdapterConfig.ModeInfo(it.value, it.name, it.description)
        }
        val currentReasoningEffortId get() = reasoningOption?.currentValue?.takeIf(String::isNotEmpty)
        val availableReasoningEfforts get() = reasoningOption?.options.orEmpty().map {
            AcpAdapterConfig.ModeInfo(it.value, it.name, it.description)
        }

        fun configOptionsForModel(modelId: String?): List<AcpConfigOption> =
            modelId?.let { configOptionsByModel[it] } ?: configOptions
    }

    companion object {
        private const val CLEANUP_JOIN_TIMEOUT_MS = 3000L

        private val instances = ConcurrentHashMap<Project, AcpClientService>()

        private val pendingCleanups: MutableSet<Thread> =
            Collections.newSetFromMap(ConcurrentHashMap())
        private val shutdownTaskRegistered = AtomicBoolean(false)

        // Kept free of side effects: this runs on the EDT from the tool window and the commit action,
        // so registry I/O and adapter initialization belong to AcpStartupActivity instead.
        fun getInstance(project: Project): AcpClientService =
            instances.computeIfAbsent(project) { p ->
                val created = AcpClientService(p)
                Disposer.register(p) { cleanupInBackground(created, p) }
                created
            }

        internal fun stopCustomAdapterInAllProjects(adapterId: String) {
            instances.values.forEach { it.stopSharedProcess(adapterId) }
        }

        /**
         * Project disposal runs on the EDT, and stopping agent processes must never hold the IDE
         * window open. The work is handed to a plain thread that JVM shutdown waits for, so the
         * kill is still guaranteed to be issued
         */
        private fun cleanupInBackground(service: AcpClientService, project: Project) {
            instances.remove(project)
            val lastOwner = instances.isEmpty()
            registerShutdownTaskOnce()

            val thread = Thread({
                try {
                    service.shutdown()
                    if (lastOwner) {
                        AcpProcessRegistry.closeOwnerAndCleanupIfLast()
                    }
                } finally {
                    pendingCleanups.remove(Thread.currentThread())
                }
            }, "AgentDock process cleanup")
            thread.isDaemon = true
            pendingCleanups.add(thread)
            thread.start()
        }

        private fun registerShutdownTaskOnce() {
            if (!shutdownTaskRegistered.compareAndSet(false, true)) return
            runCatching {
                Runtime.getRuntime().addShutdownHook(Thread {
                    pendingCleanups.toList().forEach { thread ->
                        runCatching { thread.join(CLEANUP_JOIN_TIMEOUT_MS) }
                    }
                })
            }
        }
    }
    @Volatile
    internal var logCallback: ((AcpLogEntry) -> Unit)? = null

    fun setOnLogEntry(callback: (AcpLogEntry) -> Unit) {
        logCallback = callback
    }

    internal fun onLogEntry(entry: AcpLogEntry) {
        logCallback?.invoke(entry)
    }

    @Volatile
    internal var permissionRequestHandler: ((PermissionRequest) -> Unit)? = null

    fun setOnPermissionRequest(handler: (PermissionRequest) -> Unit) {
        permissionRequestHandler = handler
    }

    @Volatile
    internal var permissionResolvedHandler: ((String) -> Unit)? = null

    fun setOnPermissionResolved(handler: (String) -> Unit) {
        permissionResolvedHandler = handler
    }

    @Volatile
    internal var elicitationRequestsChangedHandler: ((String, Boolean) -> Unit)? = null

    /** [handler] receives the chat whose pending questions changed, and whether one was added. */
    internal fun setOnElicitationRequestsChanged(handler: (String, Boolean) -> Unit) {
        elicitationRequestsChangedHandler = handler
    }

    @Volatile
    internal var sessionUpdateHandler: ((String, SessionUpdate, Boolean, JsonElement?, List<String>) -> Unit)? = null

    fun setOnSessionUpdate(handler: (String, SessionUpdate, Boolean, JsonElement?, List<String>) -> Unit) {
        sessionUpdateHandler = handler
    }

    @Volatile
    internal var availableCommandsHandler: ((String, List<AvailableCommandPayload>) -> Unit)? = null

    internal fun setOnAvailableCommands(handler: (String, List<AvailableCommandPayload>) -> Unit) {
        availableCommandsHandler = handler
    }

    @Volatile
    internal var adapterInitializationStateHandler: ((String, AdapterInitializationStatus, String?) -> Unit)? = null

    fun setOnAdapterInitializationStateChanged(handler: (String, AdapterInitializationStatus, String?) -> Unit) {
        adapterInitializationStateHandler = handler
    }

    @Volatile
    internal var sessionConfigOptionsHandler: ((String, AdapterRuntimeMetadata, Boolean) -> Unit)? = null

    internal fun setOnSessionConfigOptionsChanged(handler: (String, AdapterRuntimeMetadata, Boolean) -> Unit) {
        sessionConfigOptionsHandler = handler
    }

    /**
     * The handlers above capture the bridge, and through it the JCEF browser. This service outlives
     * the tool window content, so the content has to hand them back when it goes away. The owner
     * check keeps a late disposal of an old bridge from unhooking a newer one.
     */
    @Volatile
    internal var callbackOwner: Any? = null

    internal fun releaseUiCallbacks(owner: Any) {
        if (callbackOwner !== owner) return
        callbackOwner = null
        logCallback = null
        permissionRequestHandler = null
        permissionResolvedHandler = null
        elicitationRequestsChangedHandler = null
        sessionUpdateHandler = null
        availableCommandsHandler = null
        adapterInitializationStateHandler = null
        sessionConfigOptionsHandler = null
    }

    fun activeAdapterName(chatId: String): String? = sessions[chatId]?.activeAdapterNameRef?.get()

    enum class Status { NotStarted, Initializing, Ready, Prompting, Error }
    enum class AdapterInitializationStatus { NotStarted, Initializing, Ready, Failed }

    internal inner class SharedProcess(val adapterName: String) {
        val mutex = Mutex()
        @Volatile var process: Process? = null
        @Volatile var client: Client? = null
        @Volatile var protocol: Protocol? = null
        @Volatile var authMethods: List<AuthMethod> = emptyList()
        @Volatile var logoutAvailable: Boolean = false
        @Volatile var sessionListAvailable: Boolean = false
        @Volatile var sessionDeleteAvailable: Boolean = false
        @Volatile var sessionCloseAvailable: Boolean = false
        @Volatile var mcpHttpAvailable: Boolean = false
        /** The agent takes messages into a running turn through `_session/steering`. */
        @Volatile var steeringSupported: Boolean = false
        @Volatile var protocolScope: CoroutineScope? = null
        @Volatile var isInitialized: Boolean = false
        val configGeneration = AtomicLong(0)

        /** Set once this object leaves [activeProcesses]; it must never start another process. */
        @Volatile var retired: Boolean = false
            private set

        fun markConfigMutated() {
            configGeneration.incrementAndGet()
        }

        /** Publishes a started process, or kills it when this object was retired meanwhile. */
        fun attachProcess(newProcess: Process) {
            synchronized(this) {
                if (!retired) {
                    process = newProcess
                    return
                }
            }
            AcpProcessUtils.destroyProcessTree(newProcess.toHandle())
            throw IllegalStateException("The agent process was stopped during initialization.")
        }

        fun retire() {
            synchronized(this) { retired = true }
            stop()
        }

        fun stop() {
            val runningProcess = process
            val processHandle = runCatching { runningProcess?.toHandle() }.getOrNull()
            val stopped = runCatching {
                processHandle?.let { AcpProcessUtils.destroyProcessTree(it) } ?: run {
                    runningProcess?.destroyForcibly()
                    runningProcess?.waitFor(2, TimeUnit.SECONDS)
                }
                true
            }.getOrDefault(false)
            if (!stopped) {
                runCatching {
                    runningProcess?.destroyForcibly()
                    runningProcess?.waitFor(2, TimeUnit.SECONDS)
                }
            }
            AcpProcessRegistry.unregisterProcess(runningProcess)
            process = null
            client = null
            protocol = null
            authMethods = emptyList()
            logoutAvailable = false
            sessionListAvailable = false
            sessionDeleteAvailable = false
            sessionCloseAvailable = false
            mcpHttpAvailable = false
            steeringSupported = false
            protocolScope?.coroutineContext?.cancel()
            protocolScope = null
            isInitialized = false
            configGeneration.incrementAndGet()
        }
    }

    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal val sessions = ConcurrentHashMap<String, AgentContext>()
    internal val activeProcesses = ConcurrentHashMap<String, SharedProcess>()
    internal val configProbeSessionKeys: MutableSet<String> = ConcurrentHashMap.newKeySet()
    internal val fallbackProbeDirLock = Any()
    internal var activeFallbackProbeCount = 0
    internal val startupInitializationStarted = AtomicBoolean(false)
    internal val adapterInitializationJobs = ConcurrentHashMap<String, Job>()
    internal val adapterInitializationState = ConcurrentHashMap<String, AdapterInitializationStatus>()
    internal val adapterInitializationErrors = ConcurrentHashMap<String, String>()
    internal val adapterInitializationDetails = ConcurrentHashMap<String, String>()
    internal val adapterRuntimeMetadataMap = ConcurrentHashMap<String, AdapterRuntimeMetadata>()
    internal val loginStatusStates = ConcurrentHashMap<String, Boolean>()
    /** Whether each agent advertised `auth.status` when its process last initialized. */
    internal val authStatusAvailability = ConcurrentHashMap<String, Boolean>()
    internal val availableCommandsByAdapter = ConcurrentHashMap<String, List<AvailableCommandPayload>>()
    internal val systemInstructionsInjectedSessionIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
    internal val historySyncAfterInitializationInFlight = AtomicBoolean(false)

    fun status(chatId: String): Status = sessions[chatId]?.statusRef?.get() ?: Status.NotStarted
    fun sessionId(chatId: String): String? = sessions[chatId]?.sessionIdRef?.get()
    fun activeModeId(chatId: String): String? = sessions[chatId]?.activeModeIdRef?.get()
    internal fun sessionRuntimeMetadata(chatId: String): AdapterRuntimeMetadata? =
        sessions[chatId]?.runtimeMetadataRef?.get()
    internal fun pendingPermissionRequests(chatId: String): List<PermissionRequest> =
        sessions[chatId]?.pendingRequests?.values?.map { it.request }.orEmpty()
    fun adapterInitializationStatus(adapterName: String): AdapterInitializationStatus {
        return adapterInitializationState[adapterName] ?: AdapterInitializationStatus.NotStarted
    }
    fun adapterInitializationError(adapterName: String): String? = adapterInitializationErrors[adapterName]
    fun adapterInitializationDetail(adapterName: String): String? = adapterInitializationDetails[adapterName]
    internal fun adapterRuntimeMetadata(adapterName: String): AdapterRuntimeMetadata? = adapterRuntimeMetadataMap[adapterName]
    internal fun allAvailableCommands(): Map<String, List<AvailableCommandPayload>> = availableCommandsByAdapter.toMap()
    fun isAdapterReady(adapterName: String): Boolean {
        val sharedProc = activeProcesses[adapterName] ?: return false
        return sharedProc.isHealthy()
    }

    fun adapterAuthMethods(adapterName: String): List<AuthMethod> =
        activeProcesses[adapterName]?.authMethods.orEmpty()

    fun isAdapterLogoutAvailable(adapterName: String): Boolean =
        activeProcesses[adapterName]?.logoutAvailable == true

    internal fun updateAvailableCommands(adapterName: String, commands: List<AvailableCommandPayload>) {
        availableCommandsByAdapter[adapterName] = commands
        runCatching { availableCommandsHandler?.invoke(adapterName, commands) }
    }

    internal fun updateAdapterInitializationState(
        adapterName: String,
        state: AdapterInitializationStatus,
        error: String? = null,
        detail: String? = null
    ) {
        adapterInitializationState[adapterName] = state
        if (error.isNullOrBlank()) {
            adapterInitializationErrors.remove(adapterName)
        } else {
            adapterInitializationErrors[adapterName] = error
        }
        if (state == AdapterInitializationStatus.Initializing && !detail.isNullOrBlank()) {
            adapterInitializationDetails[adapterName] = detail
        } else if (state != AdapterInitializationStatus.Initializing) {
            adapterInitializationDetails.remove(adapterName)
        }
        runCatching { adapterInitializationStateHandler?.invoke(adapterName, state, error) }
    }

    internal fun SharedProcess.isHealthy(): Boolean = failureReason() == null

    /** Why the process cannot serve requests, or null when it is healthy. */
    internal fun SharedProcess.failureReason(): String? {
        val runningProcess = process ?: return "Connection to the agent process is unavailable."
        if (!runningProcess.isAlive) {
            val exitCode = runCatching { runningProcess.exitValue() }.getOrNull()
            return if (exitCode != null) {
                "Connection to the agent process was lost (exit code $exitCode)."
            } else {
                "Connection to the agent process was lost."
            }
        }
        if (client == null || !isInitialized) {
            return "Agent connection is not initialized."
        }

        val protocolActive = protocolScope?.coroutineContext?.get(Job)?.isActive == true
        if (!protocolActive) {
            return "The ACP transport is no longer active."
        }

        return null
    }

    internal inner class AgentContext(val chatId: String) {
        val lifecycleMutex = Mutex()
        val statusRef = AtomicReference(Status.NotStarted)
        val sessionIdRef = AtomicReference<String?>(null)
        val activeAdapterNameRef = AtomicReference<String?>(null)
        val activeModeIdRef = AtomicReference<String?>(null)
        val activeConfigValues = ConcurrentHashMap<String, String>()
        val runtimeMetadataRef = AtomicReference<AdapterRuntimeMetadata?>(null)
        @Volatile var appliedConfigGeneration: Long = -1L
        @Volatile var configOptionsUpdateInProgress: Boolean = false
        val promptGeneration = AtomicLong(0)
        @Volatile var allowReplayDelivery: Boolean = true
        @Volatile var ignoreUpdatesUntilPrompt: Boolean = false

        /** Kept with the request, so a UI taking the chat over can show the ones still waiting. */
        val pendingRequests = ConcurrentHashMap<String, PendingPermission>()
        val pendingElicitations = linkedMapOf<String, PendingElicitation>()
        // Each SDK operations tree belongs to exactly one attachment, even if a session ID is reused.
        @Volatile var connection = Any()
        val observedToolCallIds = mutableMapOf<List<String>, MutableSet<String>>()

        @OptIn(com.agentclientprotocol.annotations.UnstableApi::class)
        fun deliverSessionUpdate(update: SessionUpdate, isReplay: Boolean, meta: JsonElement?, isPermission: Boolean = false, path: List<String> = emptyList()) {
            synchronized(observedToolCallIds) {
                if (!isReplay && update is SessionUpdate.SubagentUpdate) {
                    val state = update.state.valueOrNull()
                    if (state is StateUpdate.Idle && state.stopReason == IdleStopReason.Cancelled) {
                        cancelPendingElicitations(path + update.sessionId.value)
                    }
                }
                val toolCallId = when (update) {
                    is SessionUpdate.ToolCall -> update.toolCallId.value
                    is SessionUpdate.ToolCallUpdate -> update.toolCallId.value
                    else -> null
                }
                if (!isReplay && toolCallId != null) {
                    val isNew = observedToolCallIds.getOrPut(path) { mutableSetOf() }.add(toolCallId)
                    // Permission metadata describes the grant, not the already reported operation.
                    if (isPermission && !isNew) return
                }
                sessionUpdateHandler?.invoke(chatId, update, isReplay, meta, path)
            }
        }

        @Volatile var sharedProcess: SharedProcess? = null
        @Volatile var session: ClientSession? = null

        fun stop() {
            BuiltInMcpServer.getInstanceOrNull()?.unregisterSession(project, chatId)
            statusRef.set(Status.NotStarted)
            sessionIdRef.get()?.let { systemInstructionsInjectedSessionIds.remove(it) }
            sessionIdRef.set(null)
            activeAdapterNameRef.set(null)
            activeModeIdRef.set(null)
            activeConfigValues.clear()
            runtimeMetadataRef.set(null)
            releaseConnection()
        }

        // A live SDK client retains session IDs until close or forget, even after a raw session/close.
        suspend fun detach() {
            val previous = session
            stop()
            previous?.forget()
        }

        suspend fun markBroken() {
            val previous = session
            releaseConnection()
            previous?.forget()
            statusRef.set(Status.Error)
        }

        /** Detaches the chat from its agent connection; the session identity is kept. */
        private fun releaseConnection() {
            connection = Any()
            synchronized(observedToolCallIds) { observedToolCallIds.clear() }
            session = null
            sharedProcess = null
            promptGeneration.incrementAndGet()
            appliedConfigGeneration = -1L
            configOptionsUpdateInProgress = false
            ignoreUpdatesUntilPrompt = false
            allowReplayDelivery = true
            cancelPendingPermissions()
            cancelPendingElicitations()
        }

        fun cancelPendingPermissions(path: List<String>? = null) {
            // Each request is removed before it completes, so one added meanwhile is never dropped unanswered.
            pendingRequests.forEach { (requestId, pending) ->
                if (path != null && pending.request.subagentPath != path) return@forEach
                if (pendingRequests.remove(requestId)?.response?.complete(RequestPermissionResponse(RequestPermissionOutcome.Cancelled)) == true) {
                    permissionResolvedHandler?.invoke(requestId)
                }
            }
        }

        @OptIn(com.agentclientprotocol.annotations.UnstableApi::class)
        fun cancelPendingElicitations(path: List<String>? = null) {
            val pending = synchronized(pendingElicitations) {
                pendingElicitations.values.filter { path == null || it.request.subagentPath == path }
                    .onEach { pendingElicitations.remove(it.request.requestId) }
            }
            pending.forEach { it.response.complete(CreateElicitationResponse(ElicitationAction.Cancel)) }
            if (pending.isNotEmpty()) elicitationRequestsChangedHandler?.invoke(chatId, false)
        }
    }

    internal fun createAgentContext(chatId: String): AgentContext = AgentContext(chatId)
    internal fun createSharedProcess(adapterName: String): SharedProcess = SharedProcess(adapterName)
    internal fun createSharedSessionOperations(context: AgentContext, loading: Boolean): ClientSessionOperations =
        SharedSessionOperations(context, context.connection, emptyList(), loading)

    @OptIn(com.agentclientprotocol.annotations.UnstableApi::class)
    internal inner class SharedSessionOperations(
        val context: AgentContext,
        val connection: Any,
        val path: List<String>,
        @Volatile private var replaying: Boolean,
        private val deliverReplay: Boolean = context.allowReplayDelivery
    ) : ClientSessionOperations, SubagentOperations {
        private val setup = if (replaying && path.isNotEmpty()) CompletableDeferred<Unit>() else null
        @Volatile private var replayFailed = false
        internal val isReplayFailed: Boolean get() = replayFailed

        internal suspend fun awaitReplaySetup() {
            setup?.await()
        }

        internal fun finishReplaySetup() {
            setup?.complete(Unit)
        }

        override suspend fun createSubagentOperations(sessionId: SessionId): ClientSessionOperations =
            SharedSessionOperations(context, connection, path + sessionId.value, replaying, deliverReplay)

        override suspend fun createElicitation(request: CreateElicitationRequest): CreateElicitationResponse =
            this@AcpClientService.createElicitation(context, connection, path, request)

        override suspend fun requestPermissions(
            toolCall: SessionUpdate.ToolCallUpdate,
            permissions: List<PermissionOption>,
            _meta: JsonElement?
        ): RequestPermissionResponse {
            if (permissions.isEmpty()) {
                return RequestPermissionResponse(RequestPermissionOutcome.Cancelled)
            }

            if (context.connection !== connection) return RequestPermissionResponse(RequestPermissionOutcome.Cancelled)

            // Create a missing operation before showing the dialog, but preserve an existing one.
            context.deliverSessionUpdate(toolCall, false, _meta, isPermission = true, path = path)

            val requestId = java.util.UUID.randomUUID().toString()
            val title = toolCall.title ?: "Action"

            val request = PermissionRequest(
                requestId,
                context.chatId,
                title,
                permissions,
                path,
                subagentTitle(context.chatId, path, runCatching { currentCoroutineContext().baseClientSession }.getOrNull())
            )

            val deferred = CompletableDeferred<RequestPermissionResponse>()
            context.pendingRequests[requestId] = PendingPermission(request, deferred)
            return try {
                if (context.connection !== connection) return RequestPermissionResponse(RequestPermissionOutcome.Cancelled)
                permissionRequestHandler?.invoke(request)
                    ?: deferred.complete(RequestPermissionResponse(RequestPermissionOutcome.Cancelled))
                deferred.await()
            } finally {
                if (context.pendingRequests.remove(requestId) != null) permissionResolvedHandler?.invoke(requestId)
            }
        }

        override suspend fun notify(event: SessionEvent) {
            if (context.connection !== connection) {
                finishReplaySetup()
                return
            }
            try {
                when (event) {
                    is SessionEvent.Setup -> if (replaying) {
                        if (path.isEmpty()) {
                            context.ignoreUpdatesUntilPrompt = true
                            context.allowReplayDelivery = true
                        }
                        replaying = false
                        finishReplaySetup()
                    }
                    is SessionEvent.Update -> {
                        val update = event.update
                        if (path.isNotEmpty()) {
                            if (!replaying || deliverReplay) {
                                context.deliverSessionUpdate(update, replaying, event._meta, path = path)
                            }
                            return
                        }
                        val sessionId = context.sessionIdRef.get() ?: return
                        val adapter = context.activeAdapterNameRef.get() ?: return
                        handleSessionMetadata(adapter, sessionId, update, context, replaying)
                        if (!context.allowReplayDelivery) return
                        if (!replaying && update is SessionUpdate.CurrentModeUpdate) {
                            context.activeModeIdRef.set(update.currentModeId.value)
                        }
                        if (!context.ignoreUpdatesUntilPrompt) {
                            context.deliverSessionUpdate(update, replaying, event._meta)
                        }
                    }
                }
            } catch (t: Throwable) {
                replayFailed = true
                finishReplaySetup()
                throw t
            }
        }
    }

}

internal fun AcpClientService.promptDispatchFailure(chatId: String): String? {
    val context = sessions[chatId] ?: return "No active agent session."
    val session = context.session ?: return "No active agent session."
    val sharedProcess = context.sharedProcess ?: return "Connection to the agent process is unavailable."
    sharedProcess.failureReason()?.let { return it }
    return if (session.sessionId.value.isBlank()) "No active agent session." else null
}

internal fun AcpClientService.cancelDispatchFailure(chatId: String): String? {
    val context = sessions[chatId] ?: return "No active prompt is running."
    val sharedProcess = context.sharedProcess ?: return "Connection to the agent process is unavailable."
    return sharedProcess.failureReason()
}

internal suspend fun AcpClientService.markChatSessionBroken(chatId: String) {
    val context = sessions[chatId] ?: return
    context.lifecycleMutex.withLock {
        context.markBroken()
    }
}
