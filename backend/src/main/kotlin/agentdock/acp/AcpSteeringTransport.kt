package agentdock.acp

import com.agentclientprotocol.model.AcpMethod
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.protocol.Protocol
import com.agentclientprotocol.rpc.*
import com.agentclientprotocol.transport.FrameListener
import com.agentclientprotocol.transport.Transport
import kotlinx.serialization.json.*
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

// ACP v1 doesn't guarantee a user-message echo. Insert a local update at the
// acknowledgement's position, before the SDK splits responses from prompt output.
internal val steeringUpdateType = "_agentdock/steer/${UUID.randomUUID()}"

internal class AcpSteeringTransport(private val delegate: Transport) : Transport by delegate {
    private val pending = ConcurrentHashMap<RequestId, JsonRpcNotification>()

    init {
        delegate.onClose { pending.clear() }
    }

    override fun send(frame: TransportFrame) {
        val request = (frame as? TransportFrame.Single)?.message
        if (request is JsonRpcNotification && request.method == AcpMethod.MetaMethods.CancelRequest.methodName) {
            val id = (request.params as? JsonObject)?.get("requestId")
            if (id != null) pending.remove(ACPJson.decodeFromJsonElement(RequestId.serializer(), id))
        }
        if (request !is JsonRpcRequest || request.method != LOCAL_STEER) return delegate.send(frame)

        // Only the ACP params go on the wire. Keep the original UI blocks locally.
        val envelope = requireNotNull(request.params).jsonObject
        val params = envelope.getValue("params").jsonObject
        val wireRequest = request.copy(method = MethodName("_session/steering"), params = params)
        pending[request.id] = JsonRpcNotification(AcpMethod.ClientMethods.V1.SessionUpdate.methodName, buildJsonObject {
            put("sessionId", params.getValue("sessionId"))
            putJsonObject("update") {
                put("sessionUpdate", steeringUpdateType)
                put("blocks", envelope.getValue("blocks"))
            }
        })
        try {
            delegate.send(TransportFrame.Single(wireRequest))
        } catch (error: Throwable) {
            pending.remove(request.id)
            throw error
        }
    }

    override fun onFrame(handler: FrameListener) {
        delegate.onFrame receive@{ frame ->
            if (pending.isEmpty()) return@receive handler(frame)
            when (frame) {
                is TransportFrame.Single -> {
                    acknowledgement(frame)?.let(handler)
                    handler(frame)
                }
                is TransportFrame.Batch -> handler(TransportFrame.Batch(buildList {
                    for (entry in frame.entries) {
                        acknowledgement(entry)?.let { add(it) }
                        add(entry)
                    }
                }))
                is TransportFrame.Malformed -> handler(frame)
            }
        }
    }

    private fun acknowledgement(entry: TransportFrame.Entry): TransportFrame.Single? {
        val response = (entry as? TransportFrame.Single)?.message as? JsonRpcResponse ?: return null
        val update = pending.remove(response.id) ?: return null
        return if (response is JsonRpcSuccessResponse && injected(response.result)) TransportFrame.Single(update) else null
    }

    companion object {
        private val LOCAL_STEER = MethodName("_agentdock/steer")

        private fun injected(result: JsonElement) =
            (result as? JsonObject)?.get("outcome") == JsonPrimitive("injected")

        suspend fun steer(protocol: Protocol, sessionId: String, params: JsonObject, blocks: JsonArray): Boolean =
            injected(protocol.sendRequestRaw(LOCAL_STEER, buildJsonObject {
                put("params", params)
                put("blocks", blocks)
            }, SessionId(sessionId)))
    }
}
