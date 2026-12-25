package agentdock.acp

import agentdock.history.HistoryBridge
import agentdock.history.HistoryConversationIndexService
import agentdock.history.normalizeHistoryTitle
import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.model.AvailableCommandInput
import com.agentclientprotocol.model.SessionUpdate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// The SDK routes an update to exactly one of notify, the active prompt flow or the
// unconnected-session handler (including raw config probes).
@OptIn(UnstableApi::class)
internal suspend fun AcpClientService.handleSessionMetadata(
    adapterName: String,
    sessionId: String,
    update: SessionUpdate,
    context: AcpClientService.AgentContext? = null,
    isReplay: Boolean = false
) {
    when (update) {
        is SessionUpdate.AvailableCommandsUpdate -> {
            // Once initialized, only usage requests open probe sessions, which lack the project's own commands.
            if (configProbeSessionKeys.contains(configProbeSessionKey(adapterName, sessionId)) &&
                activeProcesses[adapterName]?.isInitialized == true
            ) return
            val commands = update.availableCommands.mapNotNull { command ->
                val name = command.name.trim().ifEmpty { return@mapNotNull null }
                val hint = (command.input as? AvailableCommandInput.Unstructured)?.hint?.trim()
                AvailableCommandPayload(name, command.description.trim(), hint?.takeIf(String::isNotEmpty))
            }
            updateAvailableCommands(adapterName, commands)
        }
        is SessionUpdate.ConfigOptionUpdate -> {
            if (isReplay || configProbeSessionKeys.contains(configProbeSessionKey(adapterName, sessionId))) return
            val metadata = update.configOptions.runtimeMetadata() ?: return
            withContext(Dispatchers.IO) {
                val adapterInfo = AcpAdapterPaths.getAdapterInfo(adapterName)
                if (context == null) {
                    AcpConfigOptionsCache.updateFromSnapshot(adapterInfo, metadata)
                } else if (context.sessionIdRef.get() == sessionId) {
                    updateSessionRuntimeMetadata(
                        adapterInfo, metadata, context,
                        applyCurrentValues = !context.ignoreUpdatesUntilPrompt &&
                            context.statusRef.get() != AcpClientService.Status.Initializing
                    )
                }
            }
        }
        is SessionUpdate.CurrentModeUpdate -> {
            if (!isReplay) context?.recordLegacyMode(adapterName, update.currentModeId.value)
        }
        is SessionUpdate.SessionInfoUpdate -> {
            if (isReplay || configProbeSessionKeys.contains(configProbeSessionKey(adapterName, sessionId))) return
            val title = normalizeHistoryTitle(update.title) ?: return
            val projectPath = project.basePath?.takeIf(String::isNotBlank) ?: return
            withContext(Dispatchers.IO) {
                if (HistoryConversationIndexService.updateSessionTitle(projectPath, adapterName, sessionId, title)) {
                    HistoryBridge.pushProjectHistoryList(project, projectPath)
                }
            }
        }
        else -> Unit
    }
}
