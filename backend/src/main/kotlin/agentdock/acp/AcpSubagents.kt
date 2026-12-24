@file:OptIn(com.agentclientprotocol.annotations.UnstableApi::class)

package agentdock.acp

import com.agentclientprotocol.client.BaseClientSession
import com.agentclientprotocol.client.ClientSubagentSession
import com.agentclientprotocol.model.ContentBlock
import com.agentclientprotocol.model.EmbeddedResourceResource
import com.agentclientprotocol.model.MaybeUndefined
import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.StateUpdate
import kotlinx.serialization.json.*

internal fun SessionUpdate.isSubagentEvent() =
    this is SessionUpdate.SubagentUpdate || this is SessionUpdate.SessionMessage || this is SessionUpdate.SessionMessageChunk

internal fun scopedToolId(path: List<String>, id: String): String =
    if (path.isEmpty() && !id.startsWith("acp:")) id else "acp:" + Json.encodeToString(path + id)

internal fun JsonObject.inSubagent(path: List<String>): JsonObject =
    if (path.isEmpty()) this else JsonObject(this + ("subagentPath" to Json.encodeToJsonElement(path)))

internal fun AcpBridge.dispatchScopedChunk(chatId: String, event: JsonObject) {
    dispatchContentChunkJson(JsonObject(event + ("chatId" to JsonPrimitive(chatId))).toString())
}

internal fun AcpBridge.handleSubagentEvent(
    chatId: String, rootId: String, adapter: String, path: List<String>, update: SessionUpdate, replay: Boolean
) {
    val event = when (update) {
        is SessionUpdate.SubagentUpdate -> {
            val child = path + update.sessionId.value
            val patch = Json.encodeToJsonElement(update).jsonObject
            buildJsonObject {
                put("role", "assistant")
                put("type", "subagent")
                put("subagent", JsonObject(patch.filterKeys { it in setOf("title", "description", "state", "capabilities") }))
            }.inSubagent(child)
        }
        is SessionUpdate.SessionMessage -> {
            if (path.isEmpty()) return
            val recipientId = update.recipientSessionId.valueOrNull()?.value
            if (update.recipientSessionId != MaybeUndefined.Undefined && recipientId != path.last()) return
            buildJsonObject {
                put("role", "assistant")
                put("type", "session_message")
                put("sessionMessage", buildJsonObject {
                    put("sessionUpdate", "session_message")
                    put("messageId", update.messageId.value)
                    if (update.senderSessionId != MaybeUndefined.Undefined) {
                        put("senderSessionId", update.senderSessionId.valueOrNull()?.value)
                    }
                    if (update.recipientSessionId != MaybeUndefined.Undefined) {
                        put("recipientSessionId", recipientId)
                    }
                    if (update.content != MaybeUndefined.Undefined) {
                        val blocks = update.content.valueOrNull()?.map(::sessionMessageContentBlock)
                        put("content", blocks?.let(::JsonArray) ?: JsonNull)
                    }
                })
                put("sourceSessionId", path.last())
            }.inSubagent(path)
        }
        is SessionUpdate.SessionMessageChunk -> {
            if (path.isEmpty()) return
            buildJsonObject {
                put("role", "assistant")
                put("type", "session_message")
                put("sessionMessage", buildJsonObject {
                    put("sessionUpdate", "session_message_chunk")
                    put("messageId", update.messageId.value)
                    put("content", sessionMessageContentBlock(update.content))
                })
                put("sourceSessionId", path.last())
            }.inSubagent(path)
        }
        is SessionUpdate.AgentMessageChunk -> storedEventFromContentBlock("assistant", update.content, false)?.inSubagent(path)
        is SessionUpdate.AgentThoughtChunk -> storedEventFromContentBlock("assistant", update.content, true)?.inSubagent(path)
        is SessionUpdate.UserMessageChunk -> storedEventFromContentBlock("user", update.content, false)?.inSubagent(path)
        else -> if (isPlanUpdate(update, null)) buildStoredPlanChunk(update, null)?.inSubagent(path) else null
    } ?: return
    recordStoredEvent(chatId, rootId, adapter, event, replay)
    if (!replay) {
        markLivePromptVisibleAssistantOutput(chatId)
        dispatchScopedChunk(chatId, event)
    }
}

private fun sessionMessageContentBlock(content: ContentBlock): JsonObject = when (content) {
    is ContentBlock.Text -> buildJsonObject {
        put("type", "text")
        put("text", content.text)
    }
    is ContentBlock.Image -> buildJsonObject {
        put("type", "image")
        put("data", content.data)
        put("mimeType", content.mimeType)
    }
    is ContentBlock.Audio -> buildJsonObject {
        put("type", "audio")
        put("data", content.data)
        put("mimeType", content.mimeType)
    }
    is ContentBlock.ResourceLink -> buildJsonObject {
        put("type", "text")
        put("text", content.title?.takeIf(String::isNotBlank)?.let { "$it (${content.uri})" } ?: "[${content.name}](${content.uri})")
    }
    is ContentBlock.Resource -> when (val res = content.resource) {
        is EmbeddedResourceResource.TextResourceContents -> buildJsonObject {
            put("type", "text")
            put("text", res.text)
        }
        is EmbeddedResourceResource.BlobResourceContents -> buildJsonObject {
            put("type", "text")
            put("text", "[Resource: ${res.uri}]")
        }
    }
}

internal fun AcpClientService.subagentTitle(
    chatId: String,
    path: List<String>,
    current: BaseClientSession? = null
): String? {
    if (path.isEmpty()) return null
    val root = sessions[chatId]?.session
    if (root != null) {
        var parent: BaseClientSession = root
        val titles = mutableListOf<String>()
        for (id in path) {
            val child = parent.subagents.firstOrNull { it.sessionId.value == id } ?: break
            child.title?.takeIf(String::isNotBlank)?.let(titles::add)
            parent = child
        }
        if (titles.isNotEmpty()) return titles.joinToString(" / ")
    }
    return (current as? ClientSubagentSession)?.title?.takeIf(String::isNotBlank)
}

// History cannot grant controls or confirm that work is still running.
internal fun AcpClientService.subagentStates(chatId: String): List<JsonObject> = buildList {
    fun visit(parent: BaseClientSession, path: List<String>) {
        for (child in parent.subagents) {
            val ids = path + child.sessionId.value
            add(buildJsonObject {
                put("subagentPath", Json.encodeToJsonElement(ids))
                put("state", Json.encodeToJsonElement<StateUpdate?>(child.state))
                put("canCancel", child.canCancel)
                child.title?.let { put("title", it) }
                child.description?.let { put("description", it) }
            })
            visit(child, ids)
        }
    }
    sessions[chatId]?.session?.let { visit(it, emptyList()) }
}

internal suspend fun AcpClientService.cancelSubagent(chatId: String, path: List<String>) {
    val context = sessions[chatId] ?: return
    val connection = context.connection
    var parent: BaseClientSession = context.session ?: return
    for (id in path) {
        parent = parent.subagents.firstOrNull { it.sessionId.value == id } ?: return
    }
    val child = parent as? ClientSubagentSession ?: return
    if (!child.canCancel || context.connection !== connection) return
    try {
        child.cancel()
    } finally {
        // The SDK settles permissions itself when cancel is sent.
        if (context.connection === connection) context.cancelPendingElicitations(path)
    }
}
