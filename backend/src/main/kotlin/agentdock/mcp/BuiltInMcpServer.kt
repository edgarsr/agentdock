package agentdock.mcp

import agentdock.acp.AcpBridge
import agentdock.acp.AcpNodeRuntimeResolver
import agentdock.acp.McpAgentChatOutcome
import agentdock.acp.listAgents
import agentdock.acp.listChats
import agentdock.acp.readChat
import agentdock.acp.sendToChat
import agentdock.acp.startChat
import agentdock.acp.waitForChat
import agentdock.history.HistoryBridge
import agentdock.history.HistoryImageStore
import agentdock.history.HistoryReplayStore
import agentdock.history.HistoryStorage
import agentdock.settings.GlobalSettings
import agentdock.settings.GlobalSettingsStore
import agentdock.utils.atomicWriteText
import com.agentclientprotocol.model.EnvVariable
import com.agentclientprotocol.model.HttpHeader
import com.agentclientprotocol.model.McpServer
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.util.ConcurrencyUtil
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Built-in local MCP server exposing plugin tools (bookmarks, inline HTML rendering) to ACP agents.
 *
 * Runs lazily on `127.0.0.1` only while enabled in settings. Agents advertising HTTP MCP connect
 * directly; others use a tiny inline Node.js stdio bridge that forwards JSON-RPC to the same endpoint.
 */
@Service(Service.Level.APP)
internal class BuiltInMcpServer : Disposable {

    private data class SessionBinding(
        val project: Project,
        val projectPath: String,
        val conversationId: String
    )

    private data class ToolResult(
        val text: String,
        val isError: Boolean = false
    )

    private var server: HttpServer? = null
    private val sessionsByToken = ConcurrentHashMap<String, SessionBinding>()
    private val tokenBySessionKey = ConcurrentHashMap<Pair<Project, String>, String>()

    fun registerSession(project: Project, conversationId: String, supportsHttp: Boolean): McpServer? {
        if (project.isDisposed || !isEnabled(GlobalSettingsStore.load())) return null
        val projectPath = project.basePath ?: System.getProperty("user.dir")
        val port = ensureStarted() ?: return null

        val token = generateToken()
        val key = project to conversationId
        tokenBySessionKey.put(key, token)?.let(sessionsByToken::remove)
        sessionsByToken[token] = SessionBinding(project, projectPath, conversationId)

        val url = "http://127.0.0.1:$port$MCP_PATH"
        if (supportsHttp) {
            return McpServer.Http(
                name = SERVER_NAME,
                url = url,
                headers = listOf(HttpHeader("Authorization", "Bearer $token"))
            )
        }

        return McpServer.Stdio(
            name = SERVER_NAME,
            command = AcpNodeRuntimeResolver.resolveNodeCommand(),
            args = listOf("-e", STDIO_BRIDGE_SCRIPT),
            env = listOf(
                EnvVariable("MCP_BRIDGE_URL", url),
                EnvVariable("MCP_BRIDGE_TOKEN", token)
            )
        )
    }

    fun unregisterSession(project: Project, conversationId: String) {
        tokenBySessionKey.remove(project to conversationId)?.let(sessionsByToken::remove)
    }

    @Synchronized
    private fun ensureStarted(): Int? {
        server?.let { return it.address.port }
        val pool = Executors.newCachedThreadPool(
            ConcurrencyUtil.newNamedThreadFactory("AgentDock Built-in MCP", true, Thread.NORM_PRIORITY)
        )
        val created = runCatching {
            HttpServer.create(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0), 0).apply {
                createContext(MCP_PATH, ::handle)
                executor = pool
                start()
            }
        }.getOrElse {
            pool.shutdownNow()
            return null
        }
        server = created
        return created.address.port
    }

    @Synchronized
    fun stop() {
        sessionsByToken.clear()
        tokenBySessionKey.clear()
        val current = server
        server = null
        current?.stop(0)
        (current?.executor as? ExecutorService)?.shutdownNow()
    }

    override fun dispose() {
        stop()
    }

    private fun handle(exchange: HttpExchange) {
        try {
            if (exchange.requestURI.path != MCP_PATH) {
                sendEmpty(exchange, 404)
                return
            }
            val token = exchange.requestHeaders.getFirst("Authorization")
                ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
                ?.substring(7)
                ?.trim()
            val binding = token?.let(sessionsByToken::get)
            if (binding == null || binding.project.isDisposed) {
                sendJson(exchange, 401, jsonRpcError(JsonNull, -32001, "Unauthorized or expired session"))
                return
            }

            if (exchange.requestMethod.equals("POST", ignoreCase = true)) {
                handlePost(exchange, binding)
            } else {
                exchange.responseHeaders.set("Allow", "POST")
                sendEmpty(exchange, 405)
            }
        } catch (_: Exception) {
            runCatching { sendJson(exchange, 500, jsonRpcError(JsonNull, -32603, "Internal server error")) }
        } finally {
            exchange.close()
        }
    }

    private fun handlePost(exchange: HttpExchange, binding: SessionBinding) {
        val body = readLimitedBody(exchange) ?: run {
            sendJson(exchange, 413, jsonRpcError(JsonNull, -32600, "Request body too large"))
            return
        }
        val request = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: run {
            sendJson(exchange, 200, jsonRpcError(JsonNull, -32700, "Parse error"))
            return
        }

        val id = request["id"]
        val method = request["method"].stringOrNull()
        if (id == null || id is JsonNull) {
            sendEmpty(exchange, 202)
            return
        }
        if (method.isNullOrBlank()) {
            sendJson(exchange, 200, jsonRpcError(id, -32600, "Invalid Request"))
            return
        }

        val params = request["params"] as? JsonObject
        val response = when (method) {
            "initialize" -> jsonRpcResult(id, buildInitializeResult(params))
            "ping" -> jsonRpcResult(id, buildJsonObject {})
            "tools/list" -> jsonRpcResult(id, buildJsonObject {
                put("tools", JsonArray(enabledTools(GlobalSettingsStore.load())))
            })
            "tools/call" -> jsonRpcResult(id, handleToolCall(binding, params))
            else -> jsonRpcError(id, -32601, "Method not found: $method")
        }
        sendJson(exchange, 200, response)
    }

    private fun buildInitializeResult(params: JsonObject?): JsonObject {
        val requestedVersion = params?.get("protocolVersion").stringOrNull()?.takeIf(String::isNotBlank)
        val enabled = enabledTools(GlobalSettingsStore.load()).mapNotNull { it["name"].stringOrNull() }.toSet()
        val instructions = buildList {
            add("MCP server provided by Agent Dock, the JetBrains IDE GUI plugin through which the user is communicating with you over ACP (Agent Client Protocol).")
            if (enabled.any { it in BOOKMARK_TOOL_NAMES }) {
                add("Manages bookmarks and notes in the active chat. Read bookmarks or notes when the user references them or asks; only add, update, or remove bookmarks when the user asks.")
            }
            if ("embed_html" in enabled) {
                add("Can embed self-contained HTML inline in the chat via embed_html.")
            }
            if (enabled.any { it in AGENT_CHAT_TOOL_NAMES }) {
                add("Can inspect or communicate with other chats and agents in this project. When the user asks to consult or message another agent or chat, prefer these tools over built-in subagents. You may suggest consulting another agent or chat, but only call send_to_chat or start_chat when the user explicitly asks or agrees.")
            }
        }.joinToString(" ")
        return buildJsonObject {
            put("protocolVersion", requestedVersion ?: McpProtocol.VERSION)
            putJsonObject("capabilities") {
                putJsonObject("tools") {}
            }
            putJsonObject("serverInfo") {
                put("name", SERVER_NAME)
                put("version", "1.0.0")
            }
            if (instructions.isNotEmpty()) put("instructions", instructions)
        }
    }

    private fun handleToolCall(binding: SessionBinding, params: JsonObject?): JsonObject {
        val name = params?.get("name").stringOrNull().orEmpty()
        val args = params?.get("arguments") as? JsonObject ?: buildJsonObject {}
        val result = when {
            name !in TOOL_NAMES -> ToolResult("Unknown tool: $name", isError = true)
            !isToolEnabled(name, GlobalSettingsStore.load()) -> ToolResult("Tool is disabled: $name", isError = true)
            name == "list_bookmarks" -> listBookmarks(binding)
            name == "add_bookmark" -> addBookmark(binding, args)
            name == "add_image_bookmark" -> addImageBookmark(binding, args)
            name == "update_bookmark" -> updateBookmark(binding, args)
            name == "remove_bookmark" -> removeBookmark(binding, args)
            name == "read_chat_notes" -> readChatNotes(binding)
            name == "embed_html" -> renderHtml(binding, args)
            name == "list_agents" -> withBridge(binding) { it.listAgents() }
            name == "list_chats" -> listChats(binding, args)
            name == "read_chat" -> readChat(binding, args)
            name == "send_to_chat" -> sendToChat(binding, args)
            name == "start_chat" -> startChat(binding, args)
            name == "wait_for_chat" -> waitForChat(binding, args)
            else -> ToolResult("Unknown tool: $name", isError = true)
        }
        return buildJsonObject {
            putJsonArray("content") {
                add(buildJsonObject {
                    put("type", "text")
                    put("text", result.text)
                })
            }
            put("isError", result.isError)
        }
    }

    private fun mutateBookmarks(
        binding: SessionBinding,
        errorMessage: String,
        transform: (List<JsonObject>) -> Pair<List<JsonObject>?, ToolResult>
    ): ToolResult {
        val outcome = HistoryReplayStore.updateConversationBookmarks(binding.projectPath, binding.conversationId, transform)
            ?: return ToolResult(errorMessage, isError = true)
        outcome.first?.let { HistoryBridge.pushConversationBookmarks(binding.project, binding.conversationId, it) }
        return outcome.second
    }

    private fun listBookmarks(binding: SessionBinding): ToolResult {
        val projectBookmarks = HistoryReplayStore.loadProjectBookmarks(binding.projectPath)
            .map { JsonObject(it + ("global" to JsonPrimitive(true))) }
        val localBookmarks = HistoryReplayStore.loadConversationNotes(binding.projectPath, binding.conversationId)
            .bookmarks.map(::formatBookmarkForAgent)
        return ToolResult(JsonArray(projectBookmarks + localBookmarks).toString())
    }

    private fun readChatNotes(binding: SessionBinding): ToolResult {
        val text = HistoryReplayStore.loadConversationNotes(binding.projectPath, binding.conversationId).text.trim()
        return ToolResult(text.ifEmpty { "This chat has no notes." })
    }

    private fun addBookmark(binding: SessionBinding, args: JsonObject): ToolResult {
        val target = args["target"].stringOrNull()?.trim().orEmpty()
        if (target.isEmpty()) return ToolResult("'target' is required and cannot be blank.", isError = true)
        val title = args["title"].stringOrNull()?.trim().orEmpty()
        val openIn = parseOpenIn(args["openIn"]) ?: return ToolResult("'openIn' must be 'ide' or 'browser'.", isError = true)
        val (kind, normalizedTarget) = resolveBookmarkTarget(binding.conversationId, target)
        val created = buildBookmarkJson(UUID.randomUUID().toString(), kind, title, normalizedTarget, openIn)
        return mutateBookmarks(binding, "Could not save bookmark for this conversation.") { existing ->
            (existing + created) to ToolResult(created.toString())
        }
    }

    private fun addImageBookmark(binding: SessionBinding, args: JsonObject): ToolResult {
        val rawPath = args["path"].stringOrNull()?.trim().orEmpty()
        if (rawPath.isEmpty()) return ToolResult("'path' is required and cannot be blank.", isError = true)
        val title = args["title"].stringOrNull()?.trim().orEmpty()

        val requested = File(rawPath)
        val file = if (requested.isAbsolute) requested else File(binding.projectPath, rawPath)
        if (!file.isFile) return ToolResult("Image file not found: $rawPath", isError = true)
        val size = file.length()
        if (size <= 0L) return ToolResult("Image file is empty.", isError = true)
        if (size > MAX_IMAGE_BYTES) return ToolResult("Image file exceeds 10 MB limit.", isError = true)

        val bytes = runCatching { file.inputStream().use { it.readNBytes(MAX_IMAGE_BYTES + 1) } }.getOrNull()
            ?: return ToolResult("Could not read image file.", isError = true)
        if (bytes.isEmpty()) return ToolResult("Image file is empty.", isError = true)
        if (bytes.size > MAX_IMAGE_BYTES) return ToolResult("Image file exceeds 10 MB limit.", isError = true)

        val extension = HistoryImageStore.detectImageExtension(bytes)
            ?: return ToolResult("Unsupported image format. Supported formats: PNG, JPEG, GIF, WebP.", isError = true)

        return mutateBookmarks(binding, "Could not save image bookmark for this conversation.") { existing ->
            val ref = HistoryImageStore.storeBookmarkImageBytes(binding.projectPath, binding.conversationId, bytes, extension)
                ?: return@mutateBookmarks null to ToolResult("Could not store image for this conversation.", isError = true)
            val created = buildBookmarkJson(UUID.randomUUID().toString(), "image", title, ref, null)
            (existing + created) to ToolResult(formatBookmarkForAgent(created).toString())
        }
    }

    private fun renderHtml(binding: SessionBinding, args: JsonObject): ToolResult {
        val rawHtml = args["html"].stringOrNull().orEmpty()
        val rawPath = args["path"].stringOrNull()?.trim().orEmpty()
        val hasHtml = rawHtml.isNotBlank()
        val hasPath = rawPath.isNotEmpty()
        if (!hasHtml && !hasPath) return ToolResult("Provide either 'html' or 'path'.", isError = true)
        if (hasHtml && hasPath) return ToolResult("Provide either 'html' or 'path', not both.", isError = true)

        val file = if (hasHtml) {
            if (rawHtml.toByteArray(Charsets.UTF_8).size > MAX_HTML_BYTES) {
                return ToolResult("HTML content exceeds 2 MB limit.", isError = true)
            }
            val previewsDir = runCatching {
                HistoryStorage.conversationPreviewsDir(binding.projectPath, binding.conversationId)
            }.getOrElse { return ToolResult("Could not prepare preview storage for this chat.", isError = true) }
            val target = File(previewsDir, "${UUID.randomUUID()}.html")
            runCatching { target.atomicWriteText(normalizeHtmlDocument(rawHtml)) }
                .getOrElse { return ToolResult("Could not save HTML preview file.", isError = true) }
            target
        } else {
            val requested = File(rawPath)
            val existing = if (requested.isAbsolute) requested else File(binding.projectPath, rawPath)
            if (!existing.isFile) return ToolResult("HTML file not found: $rawPath", isError = true)
            val ext = existing.name.substringAfterLast('.', "").lowercase()
            if (ext != "html" && ext != "htm") return ToolResult("Only .html and .htm files can be rendered.", isError = true)
            val size = existing.length()
            if (size <= 0L) return ToolResult("HTML file is empty.", isError = true)
            if (size > MAX_HTML_BYTES) return ToolResult("HTML file exceeds 2 MB limit.", isError = true)
            existing
        }

        val canonicalPath = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
        AcpBridge.emitHtmlPreview(binding.project, binding.conversationId, canonicalPath)
        val payload = buildJsonObject {
            put("rendered", true)
            put("path", canonicalPath)
        }
        return ToolResult(payload.toString())
    }

    private fun withBridge(binding: SessionBinding, action: (AcpBridge) -> McpAgentChatOutcome): ToolResult {
        val bridge = AcpBridge.activeFor(binding.project)
            ?: return ToolResult("Project UI bridge is not active.", isError = true)
        val outcome = action(bridge)
        return ToolResult(outcome.text, outcome.isError)
    }

    private fun listChats(binding: SessionBinding, args: JsonObject): ToolResult {
        val query = args["query"].stringOrNull()
        val limit = args["limit"].intOrNull()
        return withBridge(binding) { it.listChats(binding.projectPath, binding.conversationId, query, limit) }
    }

    private fun readChat(binding: SessionBinding, args: JsonObject): ToolResult {
        val chatId = args["chat_id"].stringOrNull()?.trim().orEmpty()
        if (chatId.isEmpty()) return ToolResult("'chat_id' is required.", isError = true)
        val fromTurn = args["from_turn"].intOrNull()
        val toTurn = args["to_turn"].intOrNull()
        val lastTurns = args["last_turns"].intOrNull()
        return withBridge(binding) { it.readChat(binding.projectPath, chatId, fromTurn, toTurn, lastTurns) }
    }

    private fun sendToChat(binding: SessionBinding, args: JsonObject): ToolResult {
        val chatId = args["chat_id"].stringOrNull()?.trim().orEmpty()
        val prompt = args["prompt"].stringOrNull()?.trim().orEmpty()
        if (chatId.isEmpty()) return ToolResult("'chat_id' is required.", isError = true)
        if (prompt.isEmpty()) return ToolResult("'prompt' is required and cannot be blank.", isError = true)
        val model = args["model"].stringOrNull()?.trim()?.takeIf(String::isNotEmpty)
        val mode = args["mode"].stringOrNull()?.trim()?.takeIf(String::isNotEmpty)
        val reasoningEffort = args["reasoning_effort"].stringOrNull()?.trim()?.takeIf(String::isNotEmpty)
        return withBridge(binding) {
            it.sendToChat(binding.projectPath, binding.conversationId, chatId, prompt, model, mode, reasoningEffort)
        }
    }

    private fun startChat(binding: SessionBinding, args: JsonObject): ToolResult {
        val agent = args["agent"].stringOrNull()?.trim().orEmpty()
        val prompt = args["prompt"].stringOrNull()?.trim().orEmpty()
        if (agent.isEmpty()) return ToolResult("'agent' is required.", isError = true)
        if (prompt.isEmpty()) return ToolResult("'prompt' is required and cannot be blank.", isError = true)
        val model = args["model"].stringOrNull()?.trim()?.takeIf(String::isNotEmpty)
        val mode = args["mode"].stringOrNull()?.trim()?.takeIf(String::isNotEmpty)
        val reasoningEffort = args["reasoning_effort"].stringOrNull()?.trim()?.takeIf(String::isNotEmpty)
        return withBridge(binding) {
            it.startChat(binding.projectPath, binding.conversationId, agent, prompt, model, mode, reasoningEffort)
        }
    }

    private fun waitForChat(binding: SessionBinding, args: JsonObject): ToolResult {
        val chatId = args["chat_id"].stringOrNull()?.trim().orEmpty()
        if (chatId.isEmpty()) return ToolResult("'chat_id' is required.", isError = true)
        return withBridge(binding) { it.waitForChat(binding.conversationId, chatId) }
    }

    private fun normalizeHtmlDocument(html: String): String {
        val trimmed = html.trimStart()
        return when {
            DOCTYPE_REGEX.containsMatchIn(trimmed) -> html
            HTML_TAG_REGEX.containsMatchIn(trimmed) -> "<!DOCTYPE html>\n$html"
            else -> "<!DOCTYPE html>\n<html><head><meta charset=\"utf-8\"></head><body>\n$html\n</body></html>"
        }
    }

    private fun updateBookmark(binding: SessionBinding, args: JsonObject): ToolResult {
        val id = args["id"].stringOrNull()?.trim().orEmpty()
        if (id.isEmpty()) return ToolResult("'id' is required.", isError = true)

        val newTarget = args["target"]?.let {
            it.stringOrNull()?.trim()?.takeIf(String::isNotEmpty)
                ?: return ToolResult("'target' cannot be blank.", isError = true)
        }
        val newTitle = args["title"]?.let { it.stringOrNull()?.trim().orEmpty() }
        val newOpenIn = args["openIn"]?.let {
            parseOpenIn(it) ?: return ToolResult("'openIn' must be 'ide' or 'browser'.", isError = true)
        }

        return mutateBookmarks(binding, "Could not update bookmark for this conversation.") { existing ->
            val index = existing.indexOfFirst { it["id"].stringOrNull() == id }
            if (index < 0) return@mutateBookmarks null to ToolResult("Bookmark not found: $id", isError = true)
            val current = existing[index]
            if (current["kind"].stringOrNull() == "image") {
                return@mutateBookmarks null to ToolResult(
                    "Image bookmarks cannot be edited; use remove_bookmark to delete them.",
                    isError = true
                )
            }
            val target = newTarget ?: current["target"].stringOrNull().orEmpty()
            val title = newTitle ?: current["title"].stringOrNull().orEmpty()
            val openIn = newOpenIn ?: current["openIn"].stringOrNull()
            val (kind, normalizedTarget) = resolveBookmarkTarget(binding.conversationId, target)
            val updatedItem = buildBookmarkJson(id, kind, title, normalizedTarget, openIn)
            val next = existing.toMutableList().apply { set(index, updatedItem) }
            next to ToolResult(updatedItem.toString())
        }
    }

    private fun removeBookmark(binding: SessionBinding, args: JsonObject): ToolResult {
        val id = args["id"].stringOrNull()?.trim().orEmpty()
        if (id.isEmpty()) return ToolResult("'id' is required.", isError = true)

        return mutateBookmarks(binding, "Could not remove bookmark for this conversation.") { existing ->
            val next = existing.filterNot { it["id"].stringOrNull() == id }
            if (next.size == existing.size) {
                null to ToolResult("Bookmark not found: $id", isError = true)
            } else {
                next to ToolResult(buildJsonObject {
                    put("removed", true)
                    put("id", id)
                }.toString())
            }
        }
    }

    private fun parseOpenIn(element: JsonElement?): String? {
        if (element == null || element is JsonNull) return ""
        val value = element.stringOrNull()?.trim()?.lowercase() ?: return null
        return when (value) {
            "", "ide", "browser" -> value
            else -> null
        }
    }

    private fun resolveBookmarkTarget(conversationId: String, target: String): Pair<String, String> = when {
        WEB_URL_REGEX.containsMatchIn(target) -> "url" to target
        PROMPT_TARGET_REGEX.matches(target) -> "chat" to "chat:$conversationId$target"
        CHAT_TARGET_REGEX.matches(target) -> "chat" to target
        else -> "file" to target
    }

    private fun buildBookmarkJson(id: String, kind: String, title: String, target: String, openIn: String?): JsonObject =
        buildJsonObject {
            put("id", id)
            put("kind", kind)
            put("title", title)
            put("target", target)
            if (kind == "file" && openIn == "browser") put("openIn", "browser")
        }

    private fun formatBookmarkForAgent(bookmark: JsonObject): JsonObject {
        if (bookmark["kind"].stringOrNull() != "image") return bookmark
        return buildJsonObject {
            bookmark["id"]?.let { put("id", it) }
            put("kind", "image")
            put("title", bookmark["title"].stringOrNull().orEmpty())
        }
    }

    private fun jsonRpcResult(id: JsonElement, result: JsonObject): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("result", result)
    }

    private fun jsonRpcError(id: JsonElement, code: Int, message: String): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        putJsonObject("error") {
            put("code", code)
            put("message", message)
        }
    }

    private fun readLimitedBody(exchange: HttpExchange): String? {
        val bytes = exchange.requestBody.use { it.readNBytes(MAX_BODY_BYTES + 1) }
        return if (bytes.size > MAX_BODY_BYTES) null else bytes.toString(Charsets.UTF_8)
    }

    private fun sendJson(exchange: HttpExchange, status: Int, payload: JsonObject) {
        val bytes = payload.toString().toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun sendEmpty(exchange: HttpExchange, status: Int) {
        exchange.sendResponseHeaders(status, -1)
    }

    private fun generateToken(): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(24).also(random::nextBytes))

    companion object {
        private const val SERVER_NAME = "agent-dock"
        private const val MCP_PATH = "/mcp"
        private const val MAX_HTML_BYTES = 2 * 1024 * 1024
        private const val MAX_BODY_BYTES = MAX_HTML_BYTES + 64 * 1024
        private const val MAX_IMAGE_BYTES = 10 * 1024 * 1024
        private val WEB_URL_REGEX = Regex("^https?://", RegexOption.IGNORE_CASE)
        private val PROMPT_TARGET_REGEX = Regex("^#[1-9]\\d*$")
        private val CHAT_TARGET_REGEX = Regex("^chat:[^#\\s]+(?:#[1-9]\\d*)?$", RegexOption.IGNORE_CASE)
        private val DOCTYPE_REGEX = Regex("^<!doctype\\b", RegexOption.IGNORE_CASE)
        private val HTML_TAG_REGEX = Regex("<html(?:\\s|>)", RegexOption.IGNORE_CASE)
        private val random = SecureRandom()

        // Single-line, double-quote-free Node.js stdio-to-HTTP bridge using built-in `http` (bypasses proxy env vars).
        private val STDIO_BRIDGE_SCRIPT =
            "const h=require('http'),u=new URL(process.env.MCP_BRIDGE_URL),t=process.env.MCP_BRIDGE_TOKEN;" +
                "let b='',q=Promise.resolve();" +
                "const post=s=>new Promise((ok,fail)=>{const req=h.request({hostname:u.hostname,port:u.port,path:u.pathname,method:'POST'," +
                "headers:{'Content-Type':'application/json','Content-Length':Buffer.byteLength(s),Authorization:'Bearer '+t}}," +
                "res=>{let d='';res.setEncoding('utf8');res.on('data',c=>d+=c);res.on('end',()=>ok({st:res.statusCode,d}))});" +
                "req.on('error',fail);req.end(s)});" +
                "process.stdin.setEncoding('utf8');" +
                "process.stdin.on('data',c=>{b+=c;const ls=b.split(/\\r?\\n/);b=ls.pop()||'';" +
                "for(const l of ls){const s=l.trim();if(!s)continue;" +
                "q=q.then(async()=>{const {st,d}=await post(s);if(st!==202&&d)process.stdout.write(d.replace(/\\r?\\n/g,' ')+'\\n')})" +
                ".catch(e=>{try{const m=JSON.parse(s);if(m.id!==undefined)process.stdout.write(JSON.stringify({jsonrpc:'2.0',id:m.id,error:{code:-32603,message:String(e)}})+'\\n')}catch{}})}});" +
                "process.stdin.on('end',()=>q.finally(()=>process.exit(0)))"

        private val TOOL_DEFINITIONS: List<JsonObject> = Json.parseToJsonElement(
            """
            [
              {
                "name": "list_bookmarks",
                "description": "List all bookmarks visible in the current conversation: project-wide bookmarks (marked with global: true, read-only here) and conversation bookmarks (URLs, files, chat/prompt links like chat:<conversationId>#3, and image bookmark metadata).",
                "inputSchema": { "type": "object", "properties": {} }
              },
              {
                "name": "add_bookmark",
                "description": "Add a bookmark to the current conversation when requested by the user. Supports web URLs (http/https), project or local file paths (optionally with :line), prompt references (#<1-based prompt number>), and chat links (chat:<conversationId> or chat:<conversationId>#<N>).",
                "inputSchema": {
                  "type": "object",
                  "properties": {
                    "target": { "type": "string", "description": "Web URL (https://...), file path (optionally ending in :line), prompt reference (#3), or chat link (chat:<conversationId> or chat:<conversationId>#3)." },
                    "title": { "type": "string", "description": "Optional custom label. Leave empty to use the default formatted label." },
                    "openIn": { "type": "string", "enum": ["ide", "browser"], "description": "For file bookmarks only: open in the IDE (default) or in a web browser." }
                  },
                  "required": ["target"]
                }
              },
              {
                "name": "add_image_bookmark",
                "description": "Add an image bookmark (PNG, JPEG, GIF, or WebP) to the current conversation from a local file path when requested by the user.",
                "inputSchema": {
                  "type": "object",
                  "properties": {
                    "path": { "type": "string", "description": "Absolute or project-relative path to a local image file." },
                    "title": { "type": "string", "description": "Optional custom label." }
                  },
                  "required": ["path"]
                }
              },
              {
                "name": "update_bookmark",
                "description": "Update an existing non-image bookmark's target, title, or openIn mode by its id (from list_bookmarks).",
                "inputSchema": {
                  "type": "object",
                  "properties": {
                    "id": { "type": "string", "description": "Bookmark id returned by list_bookmarks or add_bookmark." },
                    "target": { "type": "string", "description": "New URL, file path, prompt reference (#N), or chat link (chat:<conversationId> or chat:<conversationId>#N)." },
                    "title": { "type": "string", "description": "New custom label, or empty string to use the default label." },
                    "openIn": { "type": "string", "enum": ["ide", "browser"], "description": "For file bookmarks only: 'ide' or 'browser'." }
                  },
                  "required": ["id"]
                }
              },
              {
                "name": "remove_bookmark",
                "description": "Remove a bookmark from the current conversation by its id (from list_bookmarks).",
                "inputSchema": {
                  "type": "object",
                  "properties": {
                    "id": { "type": "string", "description": "Bookmark id to remove." }
                  },
                  "required": ["id"]
                }
              },
              {
                "name": "read_chat_notes",
                "description": "Read the current chat's notes when requested or referenced by the user.",
                "inputSchema": { "type": "object", "properties": {} }
              },
              {
                "name": "embed_html",
                "description": "Embed self-contained HTML inline in the chat. Use (1) sparingly, for compact UI elements or design comparisons when interactive HTML works better than plain text or static images, (2) when you already have an HTML file worth showing, or (3) when the user asks to render HTML. Do not use for general written communication. Pass 'html' for new snippets (saved automatically and returned as 'path' for later edits) or 'path' for an existing .html/.htm file. The canvas inherits the chat UI theme by default; set explicit background and text colors when showing a specific light or dark design.",
                "inputSchema": {
                  "type": "object",
                  "properties": {
                    "html": { "type": "string", "description": "Self-contained HTML content to save and render inline. Mutually exclusive with 'path'." },
                    "path": { "type": "string", "description": "Absolute or project-relative path to an existing local .html or .htm file. Mutually exclusive with 'html'." }
                  }
                }
              },
              {
                "name": "list_agents",
                "description": "List installed AI agents in this IDE along with their cached model, mode, and reasoning_effort IDs (when available) for use with start_chat or send_to_chat.",
                "inputSchema": { "type": "object", "properties": {} }
              },
              {
                "name": "list_chats",
                "description": "List or search other chats in the current project by title or full conversation text. Returns chat_id, title, agent, status ('idle' or 'busy'), turn count, last update time, and matching text snippets when 'query' is provided. Useful for finding past discussions or checking whether an issue was already investigated.",
                "inputSchema": {
                  "type": "object",
                  "properties": {
                    "query": { "type": "string", "description": "Optional search text to filter chats by title or content." },
                    "limit": { "type": "integer", "description": "Maximum number of chats to return (default 20, max 100)." }
                  }
                }
              },
              {
                "name": "read_chat",
                "description": "Read turns from another chat in the current project (prompts, final responses, and concise activity summaries). Use 'last_turns' to read only the latest N turns (e.g. last_turns=1 for just the latest turn), or 'from_turn'/'to_turn' for a specific 1-based range. Without parameters, returns all turns when there are 6 or fewer; otherwise returns turn 1 plus the last 5 turns with 'omitted_turns'.",
                "inputSchema": {
                  "type": "object",
                  "properties": {
                    "chat_id": { "type": "string", "description": "Target chat ID from list_chats." },
                    "last_turns": { "type": "integer", "description": "Optional number of most recent turns to read (>= 1; e.g. 1 for only the latest turn). Cannot be combined with 'from_turn' or 'to_turn'." },
                    "from_turn": { "type": "integer", "description": "Optional 1-based start turn number (>= 1). Cannot be combined with 'last_turns'." },
                    "to_turn": { "type": "integer", "description": "Optional 1-based inclusive end turn number (>= 1). Cannot be combined with 'last_turns'." }
                  },
                  "required": ["chat_id"]
                }
              },
              {
                "name": "send_to_chat",
                "description": "Send a prompt to an existing idle chat in the current project and wait up to ~45s for its response. Call read_chat first if you have not already read the chat's recent turns. Only call when the user explicitly asks or agrees (you may suggest it first). Omit model, mode, and reasoning_effort unless the user specifically asks to change them; the chat's previous settings are preserved automatically. If the response returns status 'running', call wait_for_chat to continue waiting. When discussing disagreements with another agent, stop after 2-3 exchanges and summarize the differences for the user.",
                "inputSchema": {
                  "type": "object",
                  "properties": {
                    "chat_id": { "type": "string", "description": "Target idle chat ID from list_chats." },
                    "prompt": { "type": "string", "description": "Prompt text to send to the target chat." },
                    "model": { "type": "string", "description": "Optional model ID or name (only set when the user asks to change it)." },
                    "mode": { "type": "string", "description": "Optional mode ID or name (only set when the user asks to change it)." },
                    "reasoning_effort": { "type": "string", "description": "Optional reasoning effort ID or name (only set when the user asks to change it)." }
                  },
                  "required": ["chat_id", "prompt"]
                }
              },
              {
                "name": "start_chat",
                "description": "Start a new chat with a specified installed agent (ID from list_agents) in the current project, send the initial prompt, and wait up to ~45s for its response. Only call when the user explicitly asks or agrees (you may suggest it first). Omit model, mode, and reasoning_effort unless the user specifically asks for them; user defaults are applied automatically. If the response returns status 'running', call wait_for_chat to continue waiting.",
                "inputSchema": {
                  "type": "object",
                  "properties": {
                    "agent": { "type": "string", "description": "Installed agent ID from list_agents." },
                    "prompt": { "type": "string", "description": "Initial prompt text for the new chat." },
                    "model": { "type": "string", "description": "Optional model ID or name (only set when requested by the user)." },
                    "mode": { "type": "string", "description": "Optional mode ID or name (only set when requested by the user)." },
                    "reasoning_effort": { "type": "string", "description": "Optional reasoning effort ID or name (only set when requested by the user)." }
                  },
                  "required": ["agent", "prompt"]
                }
              },
              {
                "name": "wait_for_chat",
                "description": "Continue waiting (up to ~45s per call) for an in-progress send_to_chat or start_chat turn that returned status 'running'. Repeat until status is 'completed', 'cancelled', or 'error'.",
                "inputSchema": {
                  "type": "object",
                  "properties": {
                    "chat_id": { "type": "string", "description": "The chat_id returned by send_to_chat or start_chat." }
                  },
                  "required": ["chat_id"]
                }
              }
            ]
            """.trimIndent()
        ).jsonArray.map { it.jsonObject }

        private val BOOKMARK_TOOL_NAMES = setOf(
            "list_bookmarks", "add_bookmark", "add_image_bookmark", "update_bookmark", "remove_bookmark", "read_chat_notes"
        )
        private val AGENT_CHAT_TOOL_NAMES = setOf(
            "list_agents", "list_chats", "read_chat", "send_to_chat", "start_chat", "wait_for_chat"
        )
        private val TOOL_NAMES: Set<String> = TOOL_DEFINITIONS.mapNotNull { it["name"].stringOrNull() }.toSet()

        private fun JsonElement?.stringOrNull(): String? = (this as? JsonPrimitive)?.contentOrNull
        private fun JsonElement?.intOrNull(): Int? = (this as? JsonPrimitive)?.intOrNull

        private fun enabledTools(settings: GlobalSettings): List<JsonObject> {
            val disabled = settings.builtInMcp.disabledTools.toSet()
            return TOOL_DEFINITIONS.filter { tool ->
                val name = tool["name"].stringOrNull() ?: return@filter false
                name !in disabled && (settings.notesPanelEnabled || name !in BOOKMARK_TOOL_NAMES)
            }
        }

        private fun isToolEnabled(name: String, settings: GlobalSettings): Boolean =
            settings.builtInMcp.enabled &&
                name !in settings.builtInMcp.disabledTools &&
                (settings.notesPanelEnabled || name !in BOOKMARK_TOOL_NAMES)

        fun isEnabled(settings: GlobalSettings): Boolean =
            settings.builtInMcp.enabled

        fun getInstance(): BuiltInMcpServer =
            ApplicationManager.getApplication().getService(BuiltInMcpServer::class.java)

        fun getInstanceOrNull(): BuiltInMcpServer? =
            ApplicationManager.getApplication()?.takeIf { !it.isDisposed }?.getService(BuiltInMcpServer::class.java)
    }
}
