package agentdock.acp

import com.intellij.openapi.project.ProjectManager
import kotlinx.serialization.json.*
import java.io.BufferedInputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.time.YearMonth
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Fetches usage/quota data from different AI provider adapters.
 */
internal object AcpUsageDataFetcher {
    private const val LOCAL_USAGE_TIMEOUT_SECONDS = 30L
    // Shortest interval between requests to a provider; frequent polling gets blocked.
    private val MIN_USAGE_REQUEST_INTERVAL = 10.seconds
    /** Age up to which cached data is good enough when the user opens a view showing it. */
    val VIEW_MAX_AGE = 2.minutes
    private const val SUBSCRIPTION_FALLBACK_JSON = """{"authType":"subscription"}"""
    private val SUPPORTED_USAGE_ADAPTERS = setOf(
        "claude-code",
        "codex",
        "antigravity",
        "github-copilot-cli",
        "cursor-cli",
        "grok-build",
    )
    private data class UsageCacheEntry(val attemptedAtNanos: Long, val value: String)

    private val usageCache = ConcurrentHashMap<String, UsageCacheEntry>()
    private val usageCacheLocks = ConcurrentHashMap<String, Any>()

    fun supportsUsageData(adapterId: String): Boolean = adapterId in SUPPORTED_USAGE_ADAPTERS

    private fun hasQuotaPayload(value: String): Boolean =
        value.isNotBlank() && value != SUBSCRIPTION_FALLBACK_JSON

    fun discardCachedUsage(adapterId: String) {
        val lock = usageCacheLocks.computeIfAbsent(adapterId) { Any() }
        synchronized(lock) {
            usageCache.computeIfPresent(adapterId) { _, cached -> cached.copy(value = "") }
        }
    }

    /**
     * Returns the adapter's usage JSON, or an empty string for adapters without usage data.
     * A cached value younger than [maxAge] is returned without a request; an older one is passed to [onStale] first.
     * Empty or quota-less cached responses are only held for [MIN_USAGE_REQUEST_INTERVAL], and bypassed when [retryIfEmpty] is set.
     */
    fun fetchUsageData(
        adapterId: String,
        maxAge: Duration,
        onStale: ((String) -> Unit)? = null,
        retryIfEmpty: Boolean = false
    ): String {
        if (!supportsUsageData(adapterId)) return ""
        if (runCatching { !AcpAdapterPaths.isDownloaded(adapterId) }.getOrDefault(true)) return ""
        if (adapterId == "antigravity" && !isAntigravityLoginConfirmed()) return ""
        val lock = usageCacheLocks.computeIfAbsent(adapterId) { Any() }
        return synchronized(lock) {
            val now = System.nanoTime()
            val cached = usageCache[adapterId]
            if (cached != null) {
                val freshForNanos = when {
                    hasQuotaPayload(cached.value) -> maxOf(maxAge, MIN_USAGE_REQUEST_INTERVAL).inWholeNanoseconds
                    retryIfEmpty -> 0L
                    else -> MIN_USAGE_REQUEST_INTERVAL.inWholeNanoseconds
                }
                if (now - cached.attemptedAtNanos < freshForNanos) {
                    return@synchronized cached.value
                }
            }
            cached?.value?.takeIf { it.isNotBlank() }?.let { onStale?.invoke(it) }
            val value = when (adapterId) {
                "claude-code" -> fetchClaudeUsageDataUncached()
                "codex" -> fetchCodexUsageDataUncached()
                "antigravity" -> fetchAntigravityUsageDataUncached()
                "github-copilot-cli" -> fetchCopilotUsageDataUncached(adapterId)
                "cursor-cli" -> fetchCursorUsageDataUncached()
                "grok-build" -> fetchGrokUsageDataUncached()
                else -> ""
            }
            usageCache[adapterId] = UsageCacheEntry(System.nanoTime(), value)
            value
        }
    }

    private fun fetchClaudeUsageDataUncached(): String {
        val accessToken = try {
            readTargetFile("~/.claude/.credentials.json")
                ?.let { Json.parseToJsonElement(it).jsonObject["claudeAiOauth"]?.jsonObject?.get("accessToken")?.jsonPrimitive?.content }
        } catch (_: Exception) { null }

        if (accessToken == null) return """{"authType":"api_key"}"""

        return try {
            val conn = java.net.URI("https://api.anthropic.com/api/oauth/usage").toURL()
                .openConnection() as java.net.HttpURLConnection
            conn.requestMethod = "GET"
            conn.setRequestProperty("Authorization", "Bearer $accessToken")
            conn.setRequestProperty("anthropic-beta", "oauth-2025-04-20")
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("User-Agent", "claude-code/2.1.71")
            conn.connectTimeout = 5000
            conn.readTimeout = 5000

            if (conn.responseCode == 200) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val obj = Json.parseToJsonElement(body).jsonObject
                JsonObject(obj + ("authType" to JsonPrimitive("subscription"))).toString()
            } else SUBSCRIPTION_FALLBACK_JSON
        } catch (_: Exception) { SUBSCRIPTION_FALLBACK_JSON }
    }

    private fun fetchCodexUsageDataUncached(): String {
        val authJson = try {
            val text = readTargetFile("~/.codex/auth.json") ?: return ""
            Json.parseToJsonElement(text).jsonObject
        } catch (_: Exception) { return "" }

        if (authJson["auth_mode"]?.jsonPrimitive?.content == "apikey") return """{"authType":"api_key"}"""

        val accessToken = authJson["tokens"]?.jsonObject?.get("access_token")?.jsonPrimitive?.content ?: return ""

        return try {
            val conn = java.net.URI("https://chatgpt.com/backend-api/wham/usage").toURL()
                .openConnection() as java.net.HttpURLConnection
            conn.requestMethod = "GET"
            conn.setRequestProperty("Authorization", "Bearer $accessToken")
            conn.setRequestProperty("Accept", "*/*")
            conn.setRequestProperty("User-Agent", "Mozilla/5.0")
            conn.connectTimeout = 5000
            conn.readTimeout = 5000

            if (conn.responseCode == 200) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val obj = Json.parseToJsonElement(body).jsonObject
                JsonObject(obj + ("authType" to JsonPrimitive("subscription"))).toString()
            } else SUBSCRIPTION_FALLBACK_JSON
        } catch (_: Exception) { SUBSCRIPTION_FALLBACK_JSON }
    }

    private fun fetchCursorUsageDataUncached(): String {
        val accessToken = readCursorAccessToken() ?: return ""
        val cookie = cursorSessionCookie(accessToken) ?: return ""
        return try {
            val conn = java.net.URI("https://cursor.com/api/usage-summary").toURL()
                .openConnection() as java.net.HttpURLConnection
            conn.requestMethod = "GET"
            conn.setRequestProperty("Cookie", cookie)
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", "Mozilla/5.0")
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            if (conn.responseCode == 200) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else ""
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * `agy --print` opens a browser sign-in page when the user is not signed in, so usage is requested only after
     * the plugin's login status check found the user signed in.
     */
    private fun isAntigravityLoginConfirmed(): Boolean = ProjectManager.getInstance().openProjects.any { project ->
        !project.isDisposed && AcpClientService.getInstance(project).loginStatusStates["antigravity"] == true
    }

    private fun fetchAntigravityUsageDataUncached(): String {
        val result = runAdapterCliCommand(
            adapterId = "antigravity",
            args = listOf("--output-format", "json", "--print", "/usage"),
            timeout = LOCAL_USAGE_TIMEOUT_SECONDS.seconds
        )
        return if (result?.exitCode == 0) {
            normalizeAntigravityUsage(result.stdout)
        } else {
            ""
        }
    }

    private fun normalizeAntigravityUsage(rawJson: String): String {
        return runCatching {
            val root = Json.parseToJsonElement(rawJson.trim()).jsonObject
            if (root["status"]?.jsonPrimitive?.contentOrNull != "SUCCESS") return ""
            if (!root["conversation_id"]?.jsonPrimitive?.contentOrNull.isNullOrEmpty()) return ""
            if (root["num_turns"]?.jsonPrimitive?.intOrNull != 0) return ""
            val usage = root["usage"] as? JsonObject ?: return ""
            if (usage["total_tokens"]?.jsonPrimitive?.longOrNull != 0L) return ""
            val command = root["command"] as? JsonObject ?: return ""
            if (command["name"]?.jsonPrimitive?.contentOrNull != "usage") return ""
            val data = command["data"] as? JsonObject ?: return ""
            val groups = data["groups"] as? JsonArray ?: return ""
            val hasQuota = groups.any { groupElement ->
                val group = groupElement as? JsonObject ?: return@any false
                val buckets = group["buckets"] as? JsonArray ?: return@any false
                buckets.any { bucketElement ->
                    val remaining = (bucketElement as? JsonObject)
                        ?.get("remaining_fraction")
                        ?.jsonPrimitive
                        ?.doubleOrNull
                    remaining != null && remaining.isFinite() && remaining in 0.0..1.0
                }
            }
            if (!hasQuota) return ""
            buildJsonObject { put("quota", data) }.toString()
        }.getOrDefault("")
    }

    private fun fetchGrokUsageDataUncached(): String {
        val output = runAdapterCliCommand(
            adapterId = "grok-build",
            args = listOf("usage", "--json"),
            timeout = LOCAL_USAGE_TIMEOUT_SECONDS.seconds
        )?.takeIf { it.exitCode == 0 }?.stdout ?: return ""
        val status = runCatching {
            Json.parseToJsonElement(output).jsonObject["status"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()
        return if (status == "ok") output else ""
    }

    private fun fetchCopilotUsageDataUncached(adapterId: String): String {
        val adapterInfo = runCatching { AcpAdapterConfig.getAdapterInfo(adapterId) }.getOrNull() ?: return ""
        val adapterRoot = AcpAdapterPaths.getDownloadPath(adapterId)
        val launchPath = resolveAdapterLaunchPath(adapterRoot, adapterInfo) ?: return ""
        val runtime = AcpNodeRuntimeResolver.resolveAvailable() ?: return ""

        val commandLine = com.intellij.execution.configurations.GeneralCommandLine(runtime.node)
            .withParameters(launchPath, "--server", "--stdio", "--log-level", "none")
            .withEnvironment(AcpProcessEnvironment.baseEnvironment())
            .withParentEnvironmentType(com.intellij.execution.configurations.GeneralCommandLine.ParentEnvironmentType.CONSOLE)
            .let { AcpNodeRuntimeResolver.applyTo(it, runtime) }
            .withWorkDirectory(adapterRoot)
        val process = runCatching { commandLine.createProcess() }.getOrNull() ?: return ""
        val responses = LinkedBlockingQueue<JsonObject>()
        val reader = Thread {
            runCatching {
                val input = BufferedInputStream(process.inputStream)
                while (true) {
                    readCopilotRpcMessage(input)?.let(responses::offer) ?: break
                }
            }
        }.apply { isDaemon = true; start() }
        val errThread = Thread {
            runCatching { process.errorStream.bufferedReader().useLines { lines -> lines.forEach { _ -> } } }
        }.apply { isDaemon = true; start() }

        return try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LOCAL_USAGE_TIMEOUT_SECONDS)
            sendCopilotRpcRequest(process, 1, "connect")
            awaitCopilotRpcResult(responses, 1, deadline) ?: return ""
            sendCopilotRpcRequest(process, 2, "account.getQuota")
            val quotaResult = awaitCopilotRpcResult(responses, 2, deadline) ?: return ""
            sendCopilotRpcRequest(process, 3, "account.getCurrentAuth")
            val authResult = awaitCopilotRpcResult(responses, 3, deadline)
            normalizeCopilotQuota(quotaResult, authResult)
        } catch (_: Exception) {
            ""
        } finally {
            process.destroy()
            if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
            reader.join(1000)
            errThread.join(1000)
        }
    }

    private fun sendCopilotRpcRequest(process: Process, id: Int, method: String) {
        val content = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", method)
            putJsonObject("params") {}
        }.toString().toByteArray(StandardCharsets.UTF_8)
        val header = "Content-Length: ${content.size}\r\n\r\n".toByteArray(StandardCharsets.UTF_8)
        process.outputStream.write(header)
        process.outputStream.write(content)
        process.outputStream.flush()
    }

    private fun awaitCopilotRpcResult(
        responses: LinkedBlockingQueue<JsonObject>,
        id: Int,
        deadline: Long
    ): JsonObject? {
        while (true) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) return null
            val message = responses.poll(remaining, TimeUnit.NANOSECONDS) ?: return null
            if (message["id"]?.jsonPrimitive?.intOrNull != id) continue
            if (message["error"] != null) return null
            return message["result"] as? JsonObject
        }
    }

    private fun readCopilotRpcMessage(input: BufferedInputStream): JsonObject? {
        var contentLength: Int? = null
        while (true) {
            val line = readCopilotRpcHeaderLine(input) ?: return null
            if (line.isEmpty()) break
            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                contentLength = line.substringAfter(':').trim().toIntOrNull()
            }
        }
        val length = contentLength?.takeIf { it > 0 } ?: return null
        val bytes = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(bytes, offset, length - offset)
            if (read < 0) return null
            offset += read
        }
        return Json.parseToJsonElement(String(bytes, StandardCharsets.UTF_8)) as? JsonObject
    }

    private fun readCopilotRpcHeaderLine(input: BufferedInputStream): String? {
        val bytes = mutableListOf<Byte>()
        while (true) {
            val next = input.read()
            if (next < 0) return null
            if (next == '\n'.code) {
                if (bytes.lastOrNull() == '\r'.code.toByte()) bytes.removeAt(bytes.lastIndex)
                return bytes.toByteArray().toString(StandardCharsets.UTF_8)
            }
            bytes += next.toByte()
        }
    }

    private fun normalizeCopilotQuota(quotaResult: JsonObject, authResult: JsonObject?): String {
        val snapshots = quotaResult["quotaSnapshots"] as? JsonObject ?: return ""
        val authInfo = authResult?.get("authInfo") as? JsonObject
        val copilotUser = authInfo?.get("copilotUser") as? JsonObject
        val isFreePlan = copilotUser
            ?.get("access_type_sku")
            ?.jsonPrimitive
            ?.contentOrNull
            ?.contains("free", ignoreCase = true) == true
        val planQuota = snapshots["premium_interactions"] as? JsonObject
        val chatQuota = snapshots["chat"] as? JsonObject
        val planEntitlement = planQuota
            ?.get("entitlementRequests")
            ?.jsonPrimitive
            ?.doubleOrNull
        val chatEntitlement = chatQuota
            ?.get("entitlementRequests")
            ?.jsonPrimitive
            ?.doubleOrNull
        val quota = when {
            chatQuota != null && (isFreePlan || (planEntitlement ?: 0.0) <= 0.0 && (chatEntitlement ?: 0.0) > 0.0) -> chatQuota
            planQuota != null -> planQuota
            chatQuota != null -> chatQuota
            else -> snapshots.values.firstOrNull { it is JsonObject } as? JsonObject ?: return ""
        }
        val nextReset = YearMonth.now(ZoneOffset.UTC)
            .plusMonths(1)
            .atDay(1)
            .atStartOfDay(ZoneOffset.UTC)
            .toInstant()
            .toString()
        val normalizedQuota = JsonObject(quota + ("resetDate" to JsonPrimitive(nextReset)))

        return buildJsonObject {
            put("quota", normalizedQuota)
        }.toString()
    }

    private fun readTargetFile(rawPath: String): String? {
        val resolved = rawPath.replace("~", System.getProperty("user.home"))
        val file = File(resolved)
        return if (!file.exists()) null else file.readText()
    }

    private fun readCursorAccessToken(): String? {
        for (file in cursorAuthFiles()) {
            val token = runCatching {
                Json.parseToJsonElement(file.readText()).jsonObject["accessToken"]?.jsonPrimitive?.content
            }.getOrNull()?.takeIf { it.isNotBlank() }
            if (token != null) return token
        }
        return null
    }

    private fun cursorAuthFiles(): List<File> {
        val home = System.getProperty("user.home")
        val appData = System.getenv("APPDATA")
        val preferred = when (AcpExecutionMode.hostPlatform()) {
            "windows" -> listOfNotNull(
                appData?.let { File(it, "Cursor/auth.json") },
                File(home, "AppData/Roaming/Cursor/auth.json")
            )
            "macos" -> listOf(File(home, ".cursor/auth.json"))
            else -> listOf(File(home, ".config/cursor/auth.json"))
        }
        return (preferred + listOf(
            File(home, ".cursor/auth.json"),
            File(home, ".config/cursor/auth.json")
        ) + listOfNotNull(appData?.let { File(it, "Cursor/auth.json") }))
            .distinctBy { it.absolutePath }
            .filter { it.isFile }
    }

    private fun cursorSessionCookie(accessToken: String): String? {
        val payload = accessToken.split('.').getOrNull(1) ?: return null
        val padded = payload + "=".repeat((4 - payload.length % 4) % 4)
        val claims = runCatching {
            Json.parseToJsonElement(String(Base64.getUrlDecoder().decode(padded), StandardCharsets.UTF_8)).jsonObject
        }.getOrNull() ?: return null
        val sub = claims["sub"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val userId = sub.substringAfterLast('|').ifBlank { sub }
        return "WorkosCursorSessionToken=$userId%3A%3A$accessToken"
    }
}
