package agentdock.acp

import agentdock.history.AgentDockHistoryService
import com.agentclientprotocol.model.SessionModeState
import com.agentclientprotocol.protocol.JsonRpcException
import com.agentclientprotocol.protocol.Protocol
import com.agentclientprotocol.rpc.ACPJson
import com.agentclientprotocol.rpc.JsonRpcErrorCode
import com.agentclientprotocol.rpc.MethodName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val PROBE_SESSION_OPERATION_TIMEOUT = 3.seconds

internal suspend fun AcpClientService.fetchAdapterRuntimeMetadata(
    protocol: Protocol,
    adapterInfo: AcpAdapterConfig.AdapterInfo,
    onConfigMutated: (() -> Unit)? = null
): AcpClientService.AdapterRuntimeMetadata = withProbeSession(protocol, adapterInfo) { result, sessionId ->
    val modes = (result["modes"] as? JsonObject)?.takeIf { adapterInfo.legacyModes }
        ?.let { runCatching { ACPJson.decodeFromJsonElement(SessionModeState.serializer(), it) }.getOrNull() }
    val configMetadata = runtimeMetadataFromSessionResponseJson(result)
        .withLegacyMode(adapterInfo, modes?.toConfigOption())
    val cached = protocol.collectConfigOptionsCatalog(
        sessionId = sessionId,
        adapterInfo = adapterInfo,
        adapterVersion = AcpConfigOptionsCache.adapterVersion(adapterInfo),
        initialMetadata = configMetadata,
        existingCache = AcpConfigOptionsCache.readValid(adapterInfo),
        onConfigMutated = onConfigMutated
    )
    AcpConfigOptionsCache.write(cached)
    cached.toRuntimeMetadata()
}

/** Sends the adapter's `usageRequest`, which needs a session; null when the agent is not running. */
internal suspend fun AcpClientService.requestUsage(adapterInfo: AcpAdapterConfig.AdapterInfo): JsonObject? {
    val method = adapterInfo.usageRequest ?: return null
    val protocol = activeProcesses[adapterInfo.id]?.takeIf { it.isHealthy() }?.protocol ?: return null
    return withProbeSession(protocol, adapterInfo) { _, sessionId ->
        protocol.sendRequestRaw(MethodName(method), buildJsonObject { put("sessionId", sessionId) }) as? JsonObject
    }
}

/** Runs [block] with the `session/new` response and the id of a temporary session, which is deleted afterwards. */
private suspend fun <T> AcpClientService.withProbeSession(
    protocol: Protocol,
    adapterInfo: AcpAdapterConfig.AdapterInfo,
    block: suspend (JsonObject, String) -> T
): T {
    val defaultProbePath = AcpAdapterPaths.getProbeSessionDir().absolutePath
    var fallbackProbeDir: File? = null
    try {
        val (probeProjectPath, result) = try {
            defaultProbePath to protocol.newSessionRaw(defaultProbePath)
        } catch (error: Exception) {
            if (error is CancellationException || error.isAuthRequiredError()) throw error
            val dir = acquireProjectFallbackProbeDir(excludePath = defaultProbePath) ?: throw error
            fallbackProbeDir = dir
            val fallbackPath = dir.absolutePath
            fallbackPath to protocol.newSessionRaw(fallbackPath)
        }
        val sessionId = result["sessionId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (sessionId.isEmpty()) {
            throw IllegalStateException("ACP session/new response did not include sessionId")
        }
        val probeSessionKey = configProbeSessionKey(adapterInfo.id, sessionId)
        configProbeSessionKeys.add(probeSessionKey)

        try {
            return block(result, sessionId)
        } finally {
            try {
                withContext(NonCancellable) {
                    cleanupProbeSessions(protocol, adapterInfo, probeProjectPath, sessionId)
                }
            } finally {
                configProbeSessionKeys.remove(probeSessionKey)
            }
        }
    } finally {
        fallbackProbeDir?.let(::releaseProjectFallbackProbeDir)
    }
}

internal fun AcpClientService.deleteLeftoverProjectProbeDir() {
    val dir = AcpAdapterPaths.getProjectFallbackProbeSessionDir(project.basePath) ?: return
    synchronized(fallbackProbeDirLock) {
        if (activeFallbackProbeCount == 0 && dir.isDirectory) {
            runCatching { dir.deleteRecursively() }
        }
    }
}

private fun AcpClientService.acquireProjectFallbackProbeDir(excludePath: String): File? {
    val dir = AcpAdapterPaths.getProjectFallbackProbeSessionDir(project.basePath) ?: return null
    if (dir.absolutePath == excludePath) return null
    return synchronized(fallbackProbeDirLock) {
        if (!dir.isDirectory && !dir.mkdirs()) return null
        activeFallbackProbeCount++
        dir
    }
}

private fun AcpClientService.releaseProjectFallbackProbeDir(dir: File) {
    synchronized(fallbackProbeDirLock) {
        if (activeFallbackProbeCount > 0) activeFallbackProbeCount--
        if (activeFallbackProbeCount == 0) {
            runCatching { dir.deleteRecursively() }
        }
    }
}

private fun Throwable.isAuthRequiredError(): Boolean =
    (this as? JsonRpcException)?.code == JsonRpcErrorCode.AUTH_REQUIRED.code

private suspend fun AcpClientService.cleanupProbeSessions(
    protocol: Protocol,
    adapterInfo: AcpAdapterConfig.AdapterInfo,
    probeProjectPath: String,
    currentSessionId: String
) {
    val sessionIds = linkedSetOf<String>()
    try {
        withTimeoutOrNull(PROBE_SESSION_OPERATION_TIMEOUT) {
            listHistorySessions(
                adapterInfo = adapterInfo,
                projectPath = probeProjectPath,
                allowInitializingProcess = true,
                preserveNativeCwd = true
            )
        }.orEmpty()
            .mapTo(sessionIds) { it.sessionId }
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        // The current session can still be deleted when session/list is unavailable.
    }
    sessionIds.remove(currentSessionId)
    sessionIds.add(currentSessionId)
    val sessionDeleteAvailable = canDeleteHistorySession(adapterInfo.id)
    val sessionCloseAvailable = canCloseHistorySession(adapterInfo.id)

    sessionIds.forEach { sessionId ->
        try {
            withTimeoutOrNull(PROBE_SESSION_OPERATION_TIMEOUT) {
                when {
                    adapterInfo.sessionDeleteMethod == "acp" -> {
                        val deleted = sessionDeleteAvailable && protocol.deleteAcpSession(adapterInfo, sessionId)
                        deleted || (sessionCloseAvailable && protocol.closeAcpSession(sessionId))
                    }
                    adapterInfo.restartAfterProbe ->
                        AgentDockHistoryService.registerEphemeralSession(project.basePath, adapterInfo.id, sessionId)
                    else -> AgentDockHistoryService.deleteSessionImmediately(
                        projectPath = probeProjectPath,
                        sessionId = sessionId,
                        adapterName = adapterInfo.id,
                        waitTimeout = if (sessionId == currentSessionId) 1.seconds else Duration.ZERO,
                        pollInterval = 100.milliseconds
                    )
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Continue so one failed deletion does not prevent the remaining probes from being removed.
        }
    }
}
