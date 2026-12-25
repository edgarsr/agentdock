package agentdock.acp

import kotlinx.serialization.json.JsonObject

internal fun AcpClientService.updateMetadataFromConfigOptionResponse(
    adapterName: String,
    response: JsonObject,
    context: AcpClientService.AgentContext
) {
    val adapterInfo = AcpAdapterPaths.getAdapterInfo(adapterName)
    updateSessionRuntimeMetadata(
        adapterInfo,
        runtimeMetadataFromSetConfigOptionResponseJson(response),
        context
    )
}

internal fun AcpClientService.updateSessionRuntimeMetadata(
    adapterInfo: AcpAdapterConfig.AdapterInfo,
    reportedMetadata: AcpClientService.AdapterRuntimeMetadata,
    context: AcpClientService.AgentContext,
    applyCurrentValues: Boolean = true
): AcpClientService.AdapterRuntimeMetadata {
    val freshMetadata = reportedMetadata.withLegacyMode(adapterInfo, context.runtimeMetadataRef.get()?.modeOption)
    val cachedCatalog = AcpConfigOptionsCache.updateFromSnapshot(adapterInfo, freshMetadata)
        .toRuntimeMetadata()
    val optionsByModel = cachedCatalog.configOptionsByModel.toMutableMap()
    freshMetadata.currentModelId?.let { modelId ->
        optionsByModel[modelId] = freshMetadata.configOptions
    }
    val metadata = freshMetadata.copy(configOptionsByModel = optionsByModel)
    context.runtimeMetadataRef.set(metadata)
    context.activeModeIdRef.set(metadata.currentModeId)
    context.activeConfigValues.clear()
    context.activeConfigValues.putAll(metadata.configOptions.associate { it.id to it.currentValue })
    if (!context.configOptionsUpdateInProgress) {
        publishSessionConfigOptions(context, applyCurrentValues)
    }
    return metadata
}

/** Keeps the mode current for an agent that never reports it in `configOptions`. */
internal fun AcpClientService.AgentContext.recordLegacyMode(adapterName: String, modeId: String) {
    if (!AcpAdapterPaths.getAdapterInfo(adapterName).legacyModes) return
    activeModeIdRef.set(modeId)
    val metadata = runtimeMetadataRef.updateAndGet { current ->
        current?.copy(configOptions = current.configOptions.map {
            if (it.matchesCategory("mode")) it.copy(currentValue = modeId) else it
        })
    }
    metadata?.modeOption?.let { activeConfigValues[it.id] = modeId }
}

internal fun AcpClientService.publishSessionConfigOptions(
    context: AcpClientService.AgentContext,
    applyCurrentValues: Boolean = true
) {
    context.runtimeMetadataRef.get()?.let { metadata ->
        runCatching { sessionConfigOptionsHandler?.invoke(context.chatId, metadata, applyCurrentValues) }
    }
}
