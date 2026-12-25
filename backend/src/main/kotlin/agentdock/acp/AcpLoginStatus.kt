package agentdock.acp

import com.agentclientprotocol.protocol.Protocol
import com.agentclientprotocol.rpc.MethodName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlin.time.Duration.Companion.seconds

internal object AcpLoginStatus {
    private const val ACP_METHOD = "acp"
    private const val ANTIGRAVITY_METHOD = "antigravityCliModels"
    private const val CODEX_METHOD = "codexCliLoginStatus"
    private const val GROK_METHOD = "grokCliStatus"
    private const val COPILOT_RPC_METHOD = "copilotRpcAuthStatus"
    private const val QODER_METHOD = "qoderCliStatus"
    private const val STATUS_TIMEOUT_SECONDS = 10L

    /** Whether [resolve] can tell the status; null until an ACP agent's process has reported its capabilities. */
    fun isSupported(adapterInfo: AcpAdapterConfig.AdapterInfo, service: AcpClientService): Boolean? =
        if (adapterInfo.loginStatusMethod == ACP_METHOD && adapterInfo.loginStatusRequest == null) {
            service.authStatusAvailability[adapterInfo.id]
        } else {
            true
        }

    /** Blocks for the non-ACP methods; call from an IO context. */
    suspend fun resolve(
        adapterInfo: AcpAdapterConfig.AdapterInfo,
        service: AcpClientService
    ): Boolean? = when (adapterInfo.loginStatusMethod) {
        ACP_METHOD -> if (isSupported(adapterInfo, service) == false) null else resolveAcp(adapterInfo, service)
        ANTIGRAVITY_METHOD -> runCliStatusCommand(adapterInfo, listOf("models"))?.let(::parseAntigravityLoginStatus)
        CODEX_METHOD -> resolveCodex(adapterInfo)
        GROK_METHOD -> resolveGrok(adapterInfo)
        COPILOT_RPC_METHOD -> AcpCopilotAuthenticationRpc.fetchLoginStatus(adapterInfo.id)
        QODER_METHOD -> resolveQoder(adapterInfo)
        else -> null
    }

    private suspend fun resolveAcp(
        adapterInfo: AcpAdapterConfig.AdapterInfo,
        service: AcpClientService
    ): Boolean? = try {
        AcpAuthenticationService.initializedProcess(adapterInfo.id, service).protocol
            ?.takeIf { isSupported(adapterInfo, service) == true }
            ?.let { request(adapterInfo, it) }
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }

    /**
     * Sends the draft-RFD `auth/status` request raw: Kotlin SDK 0.37.0 models an older response
     * shape (`authenticated`) than adapters send (`state`).
     */
    suspend fun request(adapterInfo: AcpAdapterConfig.AdapterInfo, protocol: Protocol): Boolean? =
        withTimeoutOrNull(STATUS_TIMEOUT_SECONDS.seconds) {
            protocol.sendRequestRaw(
                MethodName(adapterInfo.loginStatusRequest ?: "auth/status"),
                JsonObject(emptyMap())
            )
        }?.let(::parseAcpLoginStatus)

    private fun resolveCodex(adapterInfo: AcpAdapterConfig.AdapterInfo): Boolean? =
        runCliStatusCommand(adapterInfo, listOf("login", "status"))?.let(::parseCodexLoginStatus)

    private fun resolveGrok(adapterInfo: AcpAdapterConfig.AdapterInfo): Boolean? =
        runCliStatusCommand(adapterInfo, listOf("status"))?.let(::parseGrokLoginStatus)

    private fun resolveQoder(adapterInfo: AcpAdapterConfig.AdapterInfo): Boolean? =
        runCliStatusCommand(adapterInfo, listOf("status"))?.let(::parseQoderLoginStatus)

    private fun runCliStatusCommand(
        adapterInfo: AcpAdapterConfig.AdapterInfo,
        args: List<String>
    ): String? = runAdapterCliCommand(adapterInfo.id, args, STATUS_TIMEOUT_SECONDS.seconds)
        ?.let { it.stdout + "\n" + it.stderr }
}

/** `agy models` lists one model per line as `id<TAB>name`, or asks to sign in; anything else, such as a network error, is unknown. */
internal fun parseAntigravityLoginStatus(output: String): Boolean? = when {
    output.contains("Please sign in", ignoreCase = true) -> false
    output.lineSequence().any { it.trim().contains('\t') } -> true
    else -> null
}

/**
 * `auth/status` answers a `state` of `authenticated`, `unauthenticated`, or `unknown`, which is no result.
 * Extension methods may answer the older boolean `authenticated` instead.
 */
internal fun parseAcpLoginStatus(response: JsonElement): Boolean? {
    val status = response as? JsonObject ?: return null
    return when ((status["state"] as? JsonPrimitive)?.contentOrNull) {
        "authenticated" -> true
        "unauthenticated" -> false
        else -> (status["authenticated"] as? JsonPrimitive)?.booleanOrNull
    }
}

internal fun parseCodexLoginStatus(output: String): Boolean? {
    val lines = output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    return when {
        lines.any { it.equals("Not logged in", ignoreCase = true) } -> false
        lines.any { it.startsWith("Logged in", ignoreCase = true) } -> true
        else -> null
    }
}

internal fun parseGrokLoginStatus(output: String): Boolean? = when {
    output.contains("Not logged in", ignoreCase = true) -> false
    output.contains("Logged in", ignoreCase = true) -> true
    else -> null
}

internal fun parseQoderLoginStatus(output: String): Boolean =
    !output.contains("Account: Not logged in", ignoreCase = true)
