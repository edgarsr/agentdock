package agentdock.bridge.frontend

import agentdock.IdeTheme
import agentdock.acp.AcpAudioPlayer
import agentdock.acp.ideTerminalBridge
import agentdock.rpc.AgentDockRpcApi
import agentdock.rpc.BridgeCommand
import agentdock.rpc.LocalBridgeHost
import agentdock.rpc.TerminalCapability
import agentdock.rpc.TerminalLaunchRequest
import agentdock.rpc.UiMessage
import agentdock.ui.AgentDockUiHost
import agentdock.utils.jsCallback
import agentdock.utils.jsStringLiteral
import com.intellij.ide.BrowserUtil
import com.intellij.ide.ui.LafManagerListener
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectCloseListener
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.SystemInfo
import com.intellij.platform.project.projectId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.awt.Desktop
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** A page that can show the UI: [JcefUi] or [WebUi]. Only one of a project's pages shows it at a time. */
internal interface UiSink {
    /** Runs a script in the page; the page may be gone, in which case it is dropped. */
    fun eval(js: String)

    /** Loads the page again, so its ready handshake reconstructs the state. */
    fun reload()

    /** Another page took the UI: this one shows that and offers to take it back. */
    fun supersede()

    /** Answers the commands that concern this page itself; returns `true` when it did. */
    fun handleLocally(name: String, payload: String): Boolean = false
}

/**
 * The client half of the bridge.
 *
 * All of the plugin's JavaScript enters the IDE here: the page calls
 * `window.__agentDockInvoke(name, payload)`, its [UiSink] passes the call to [dispatch], and this
 * decides whether the client answers the command itself or the backend does. Messages coming the
 * other way are applied to the page showing the UI, the settings cache or the status bar widget.
 */
internal class FrontendBridge(
    private val project: Project,
    private val scope: CoroutineScope,
) : Disposable {

    private val commands = FrontendCommands()
    private val audio = AcpAudioPlayer(scope)
    private val audioInput = AudioInputBridge(commands, ::eval, scope)
    private val audioOutput = AudioOutputBridge(commands, ::eval, scope)
    private val terminal = project.ideTerminalBridge()
    private val connection = BridgeConnection(project, scope, ::apply) { sink?.reload() }
    /** The page showing the UI. */
    @Volatile
    private var sink: UiSink? = null
    /**
     * The page's open chats, drafts and queued prompts, which only the page knows. Kept in memory
     * here, so a reloaded page gets them back while the backend restores the conversations.
     */
    @Volatile
    private var uiWorkspace = ""
    /** Conversations whose notes were saved directly after the last [uiWorkspace] snapshot. */
    private val savedNotesSinceWorkspace = ConcurrentHashMap.newKeySet<String>()

    fun install() {
        installLocalCommands()
        audioInput.install()
        audioOutput.install()
        val bus = ApplicationManager.getApplication().messageBus.connect(this)
        bus.subscribe(LafManagerListener.TOPIC, LafManagerListener {
            eval(IdeTheme.generateCssUpdateScript())
            eval(jsCallback("__onThemeChanged"))
            val theme = (if (IdeTheme.isDarkTheme()) "dark" else "light").jsStringLiteral()
            eval(jsCallback("__agentDockInvoke", "'themeChanged'", theme))
        })
        bus.subscribe(ProjectCloseListener.TOPIC, object : ProjectCloseListener {
            override fun projectClosing(project: Project) {
                if (project == this@FrontendBridge.project) flushDirtyNotes()
            }
        })
        connection.open()
    }

    /** Set by "Open in browser" until a browser page takes the UI. */
    private var browserExpected = false

    /**
     * Makes [next] the page showing the UI, or none; the page that showed it until now is superseded.
     * With [toBrowser], the browser page that connects next gets it.
     */
    fun attach(next: UiSink?, toBrowser: Boolean = false) {
        val previous = synchronized(this) {
            browserExpected = toBrowser
            sink.also { sink = next }
        }
        if (previous != null && previous !== next) previous.supersede()
    }

    /**
     * Lets [next] show the UI unless another page does; returns whether it shows it. A browser page
     * gets it only after "Open in browser", so after an IDE restart the UI stays in the IDE.
     */
    @Synchronized
    fun claim(next: UiSink): Boolean {
        if (sink == null && (next !is WebUi || browserExpected)) {
            sink = next
            browserExpected = false
        }
        return sink === next
    }

    /** Clears [page] as the active sink without notifying it, e.g. when its browser disconnected. */
    @Synchronized
    fun detach(page: UiSink) {
        if (sink === page) sink = null
    }

    fun isActive(page: UiSink): Boolean = sink === page

    val shownInBrowser: Boolean get() = sink is WebUi

    /** Returns `false` when no page shows the UI. */
    fun eval(js: String): Boolean {
        val sink = sink ?: return false
        sink.eval(js)
        return true
    }

    fun dispatch(from: UiSink, raw: String?) {
        val request = raw?.takeIf { it.isNotBlank() } ?: return
        dispatch(from, runCatching { Json.parseToJsonElement(request) }.getOrNull() ?: return)
    }

    /** Handles a `{n, p}` command sent by the page [from]; only the page showing the UI reaches the rest of the IDE. */
    fun dispatch(from: UiSink, request: JsonElement) {
        val parsed = request as? JsonObject ?: return
        val name = (parsed["n"] as? JsonPrimitive)?.content ?: return
        val payload = (parsed["p"] as? JsonPrimitive)?.content.orEmpty()

        if (from.handleLocally(name, payload) || from !== sink || commands.handleLocally(name, payload)) return
        if (name == "saveConversationNotes") {
            runCatching { Json.parseToJsonElement(payload).jsonObject["conversationId"]?.jsonPrimitive?.contentOrNull }
                .getOrNull()?.let(savedNotesSinceWorkspace::add)
        }
        connection.invokeCommand(name, payload)
    }

    private fun apply(message: UiMessage) {
        when (message.topic) {
            UiMessage.TOPIC_JS -> eval(message.payload)
            UiMessage.TOPIC_FRONTEND_CAPABILITIES -> reportTerminalCapability()
            UiMessage.TOPIC_TERMINAL -> {
                val request = runCatching { Json.decodeFromString<TerminalLaunchRequest>(message.payload) }.getOrNull()
                    ?: return
                val terminal = terminal ?: return
                ApplicationManager.getApplication().invokeLater({ terminal.open(request) }, ModalityState.any())
            }
            UiMessage.TOPIC_OPEN_BINARY_FILE -> handleBinaryFile(message.payload)
        }
    }

    private fun reportTerminalCapability() {
        scope.launch(Dispatchers.IO) {
            val capability = TerminalCapability(
                available = terminal != null,
                shellPath = terminal?.resolveShellPath().orEmpty(),
            )
            connection.invokeCommand("terminalCapability", Json.encodeToString(capability))
        }
    }

    private fun installLocalCommands() {
        commands.register("playSound") { sound ->
            when (sound) {
                "responseComplete" -> audio.playResponseCompleteSound()
                "permissionRequest" -> audio.playPermissionRequestSound()
                "backgroundResumed" -> audio.playBackgroundResumedSound()
            }
        }

        commands.register("openUrl", ::openUrl)
        if (LocalBridgeHost.getInstanceOrNull(project) == null) {
            commands.register("openFile", ::openRemoteFile)
        }

        commands.register("saveUiWorkspace") { json ->
            uiWorkspace = json
            savedNotesSinceWorkspace.clear()
        }
        commands.register("loadUiWorkspace") {
            eval(jsCallback("__onUiWorkspace", uiWorkspace.jsStringLiteral()))
        }

        commands.register("readBrowserAddress") { AgentDockWebServer.getInstance().pushAddress(project) }

        commands.register("setAttentionBadge") { payload ->
            ApplicationManager.getApplication().invokeLater({
                if (!project.isDisposed) {
                    AgentDockUiHost.getInstance(project)
                        .setAttention(payload.substringBefore(' '), payload.endsWith(" processing"))
                }
            }, ModalityState.any())
        }
    }

    fun openUrl(url: String) {
        if (url.isBlank()) return
        ApplicationManager.getApplication().invokeLater({
            runCatching { BrowserUtil.browse(url) }
        }, ModalityState.any())
    }

    private fun handleBinaryFile(canonicalPath: String) {
        if (canonicalPath.isBlank()) return
        if (shownInBrowser) {
            eval("window.dispatchEvent(new CustomEvent('agent-dock-download-file',{detail:${canonicalPath.jsStringLiteral()}}));")
            return
        }
        if (LocalBridgeHost.getInstanceOrNull(project) != null) {
            scope.launch(Dispatchers.IO) { openInOsDefaultApp(File(canonicalPath)) }
            return
        }
        if (FrontendSettings.current.browserAccessEnabled) {
            AgentDockWebServer.getInstance().localResourceAddress(project, "files/local", canonicalPath)?.let(::openUrl)
        }
    }

    private fun openInOsDefaultApp(ioFile: File) {
        if (!ioFile.isFile) return
        if (ioFile.extension.lowercase() in EXECUTABLE_EXTENSIONS) return
        if (!SystemInfo.isWindows && ioFile.canExecute()) return
        val opened = runCatching {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
                Desktop.getDesktop().open(ioFile)
                true
            } else {
                false
            }
        }.getOrDefault(false)
        if (!opened) BrowserUtil.browse(ioFile.toURI().toString())
    }

    private fun openRemoteFile(payload: String) {
        val obj = runCatching { Json.parseToJsonElement(payload).jsonObject }.getOrNull() ?: return
        val filePath = obj["filePath"]?.jsonPrimitive?.content.orEmpty()
        if (filePath.isBlank()) return
        val osDefault = obj["osDefault"]?.jsonPrimitive?.booleanOrNull ?: false
        if (!osDefault) {
            connection.invokeCommand("openFile", payload)
            return
        }
        val browserResource = obj["browserResource"]?.jsonPrimitive?.contentOrNull
        val fallbackPayload = JsonObject(obj + ("osDefault" to JsonPrimitive(false))).toString()
        if (!FrontendSettings.current.browserAccessEnabled) {
            if (browserResource != "file") connection.invokeCommand("openFile", fallbackPayload)
            return
        }
        if (browserResource == "html" || browserResource == "file") {
            val prefix = if (browserResource == "html") "html/local" else "files/local"
            AgentDockWebServer.getInstance().localResourceAddress(project, prefix, filePath)?.let(::openUrl)
            return
        }
        scope.launch(Dispatchers.IO) {
            val relativePath = runCatching {
                AgentDockRpcApi.getInstance().resolveProjectRelativePath(project.projectId(), filePath)
            }.getOrNull()
            val url = relativePath?.let { AgentDockWebServer.getInstance().fileAddress(project, it) }
            if (url != null) openUrl(url) else connection.invokeCommand("openFile", fallbackPayload)
        }
    }

    private fun flushDirtyNotes() {
        val raw = uiWorkspace
        if (raw.isBlank()) return
        val root = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return
        val chatStates = root["chatStates"] as? JsonObject ?: return
        val chatsById = (root["chats"] as? JsonArray).orEmpty().mapNotNull { entry ->
            val chat = entry as? JsonObject ?: return@mapNotNull null
            val id = chat["conversationId"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            id to chat
        }.toMap()
        val pending = chatStates.entries.mapNotNull { (conversationId, value) ->
            if (conversationId in savedNotesSinceWorkspace) return@mapNotNull null
            val state = value as? JsonObject ?: return@mapNotNull null
            if (state["notesDirty"]?.jsonPrimitive?.booleanOrNull != true) return@mapNotNull null
            val attachments = (state["notesAttachments"] as? JsonArray).orEmpty()
                .filter { (it as? JsonObject)?.get("isInline")?.jsonPrimitive?.booleanOrNull != false }
            val bookmarks = (state["notesBookmarks"] as? JsonArray) ?: JsonArray(emptyList())
            val chat = chatsById[conversationId]
            val projectPath = (chat?.get("historySession") as? JsonObject)?.get("projectPath")?.jsonPrimitive?.contentOrNull
            val adapterName = chat?.get("agentId")?.jsonPrimitive?.contentOrNull
            val payload = buildJsonObject {
                projectPath?.takeIf { it.isNotBlank() }?.let { put("projectPath", it) }
                adapterName?.takeIf { it.isNotBlank() }?.let { put("adapterName", it) }
                put("conversationId", conversationId)
                put("text", state["notesText"]?.jsonPrimitive?.contentOrNull.orEmpty())
                (state["notesFormatting"] as? JsonArray)?.let { put("formatting", it) }
                put("attachments", JsonArray(attachments))
                put("bookmarks", bookmarks)
            }
            savedNotesSinceWorkspace.add(conversationId)
            BridgeCommand("saveConversationNotes", payload.toString())
        }
        connection.flushOnClose(pending)
    }

    override fun dispose() {
        // The web browser page of a closed project says the IDE is not reachable.
        (sink as? WebUi)?.close()
        sink = null
        audioInput.dispose()
        audioOutput.dispose()
        Disposer.dispose(connection)
    }

    private companion object {
        val EXECUTABLE_EXTENSIONS = setOf(
            "exe", "bat", "cmd", "com", "msi", "msp", "scr", "pif", "vbs", "vbe", "js", "jse", "wsf", "wsh",
            "ps1", "lnk", "jar", "hta", "reg", "inf", "cpl", "msc", "gadget", "ws", "wsc",
            "app", "command", "action", "workflow", "sh", "bash", "zsh", "ksh", "csh", "dmg", "pkg", "run",
            "appimage", "deb", "rpm",
        )
    }
}
