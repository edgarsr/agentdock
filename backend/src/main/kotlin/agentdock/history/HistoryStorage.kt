package agentdock.history

import agentdock.acp.AcpAdapterPaths
import agentdock.utils.atomicWriteText
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

internal object HistoryStorage {
    private val conversationIdPattern = Regex("[A-Za-z0-9_-]{1,256}")

    /** Sync deletes ephemeral sessions in parallel; without this each read-modify-write overwrote the others' removals. */
    private val ephemeralSessionsLock = Any()
    private val migrationLock = Any()
    private val migratedProjects = ConcurrentHashMap.newKeySet<String>()

    private data class StoredProjectIndex(
        val text: String,
        val conversations: MutableList<HistoryConversationIndexEntry>
    )

    val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = false
        explicitNulls = false
    }

    fun projectIndexFile(projectPath: String): File {
        val baseDir = File(AcpAdapterPaths.getBaseRuntimeDir(), "projects")
        val slug = agentDockProjectSlug(projectPath)
        return File(File(baseDir, slug), "index.json")
    }

    internal fun agentDockProjectSlug(projectPath: String): String {
        return historyProjectPathSlug(projectPath)
            .trim('-')
            .ifBlank { "project" }
    }

    fun projectChatsDir(projectPath: String): File {
        val projectDir = projectIndexFile(projectPath).parentFile
        val chatsDir = File(projectDir, CHATS_DIR_NAME)
        migrateLegacyConversationsIfNeeded(projectDir, chatsDir)
        return chatsDir
    }

    fun ephemeralSessionsFile(projectPath: String): File {
        return File(projectIndexFile(projectPath).parentFile, "ephemeral-sessions.json")
    }

    fun projectBookmarksFile(projectPath: String): File {
        return File(projectIndexFile(projectPath).parentFile, "bookmarks.json")
    }

    fun chatDir(projectPath: String, conversationId: String): File {
        val safeConversationId = requireSafeConversationId(conversationId)
        return File(projectChatsDir(projectPath), safeConversationId)
    }

    fun conversationDataFile(projectPath: String, conversationId: String): File {
        return File(chatDir(projectPath, conversationId), CHAT_DATA_FILE_NAME)
    }

    fun conversationTranscriptFile(projectPath: String, conversationId: String): File {
        return File(chatDir(projectPath, conversationId), CHAT_TRANSCRIPT_FILE_NAME)
    }

    /** The conversation's user and assistant text, one message per line, which the history search reads. */
    fun conversationSearchTextFile(projectPath: String, conversationId: String): File {
        return File(chatDir(projectPath, conversationId), CHAT_SEARCH_FILE_NAME)
    }

    /** The images of the conversation's tool calls, which its data file refers to; see [HistoryImageStore]. */
    fun conversationImagesDir(projectPath: String, conversationId: String): File {
        return File(chatDir(projectPath, conversationId), CHAT_IMAGES_DIR_NAME)
    }

    /** HTML previews stored for the chat by the built-in MCP server. */
    fun conversationPreviewsDir(projectPath: String, conversationId: String): File {
        return File(chatDir(projectPath, conversationId), CHAT_PREVIEWS_DIR_NAME)
    }

    /** Per-conversation user notes and bookmarks. */
    fun conversationNotesFile(projectPath: String, conversationId: String): File {
        return File(chatDir(projectPath, conversationId), CHAT_NOTES_FILE_NAME)
    }

    private const val CHATS_DIR_NAME = "chats"
    private const val CHATS_STAGING_DIR_NAME = "chats.migrating"
    private const val LEGACY_CONVERSATIONS_DIR_NAME = "conversations"
    const val CHAT_DATA_FILE_NAME = "chat.json"
    const val CHAT_NOTES_FILE_NAME = "notes.json"
    const val CHAT_SEARCH_FILE_NAME = "search.txt"
    const val CHAT_TRANSCRIPT_FILE_NAME = "transcript.txt"
    const val CHAT_IMAGES_DIR_NAME = "images"
    const val CHAT_PREVIEWS_DIR_NAME = "previews"

    private fun migrateLegacyConversationsIfNeeded(projectDir: File, chatsDir: File) {
        val key = projectDir.absolutePath
        if (key in migratedProjects) return
        synchronized(migrationLock) {
            if (key in migratedProjects) return
            if (chatsDir.exists()) {
                migratedProjects.add(key)
                return
            }
            val legacyDir = File(projectDir, LEGACY_CONVERSATIONS_DIR_NAME)
            val stagingDir = File(projectDir, CHATS_STAGING_DIR_NAME)
            if (!legacyDir.isDirectory && !stagingDir.isDirectory) {
                return
            }
            if (legacyDir.isDirectory) {
                legacyDir.listFiles()?.forEach { entry ->
                    val (chatId, targetName) = parseLegacyEntry(entry) ?: return@forEach
                    val target = File(File(stagingDir, chatId), targetName)
                    if (!target.exists()) {
                        moveLegacyEntry(entry, target)
                    }
                }
                if (legacyDir.list()?.isEmpty() == true) {
                    runCatching { legacyDir.delete() }
                }
            }
            if (stagingDir.isDirectory) {
                moveLegacyEntry(stagingDir, chatsDir)
            }
            if (chatsDir.exists()) {
                migratedProjects.add(key)
            }
        }
    }

    private fun parseLegacyEntry(entry: File): Pair<String, String>? {
        val name = entry.name
        val pair = when {
            entry.isDirectory && name.endsWith(".images") ->
                name.removeSuffix(".images") to CHAT_IMAGES_DIR_NAME
            !entry.isFile -> return null
            name.endsWith(".notes.json") ->
                name.removeSuffix(".notes.json") to CHAT_NOTES_FILE_NAME
            name.endsWith(".transcript.txt") ->
                name.removeSuffix(".transcript.txt") to CHAT_TRANSCRIPT_FILE_NAME
            name.endsWith(".search.txt") ->
                name.removeSuffix(".search.txt") to CHAT_SEARCH_FILE_NAME
            name.endsWith(".json") ->
                name.removeSuffix(".json") to CHAT_DATA_FILE_NAME
            else -> return null
        }
        return pair.takeIf { conversationIdPattern.matches(it.first) }
    }

    private fun moveLegacyEntry(source: File, target: File) {
        runCatching {
            target.parentFile?.mkdirs()
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }.onFailure {
            runCatching {
                target.parentFile?.mkdirs()
                if (source.copyRecursively(target, overwrite = false)) {
                    source.deleteRecursively()
                }
            }
        }
    }

    internal fun requireSafeConversationId(conversationId: String): String {
        val clean = conversationId.trim()
        require(conversationIdPattern.matches(clean)) {
            "Invalid history conversation id"
        }
        return clean
    }

    fun ensureProjectIndexFile(projectPath: String): File {
        val indexFile = projectIndexFile(projectPath)
        if (!indexFile.parentFile.exists()) {
            indexFile.parentFile.mkdirs()
        }
        if (!indexFile.exists()) {
            if (recoverProjectIndexFromBackup(indexFile) == null) {
                indexFile.atomicWriteText("[]", forceToDisk = true)
            }
        }
        return indexFile
    }

    fun readProjectIndex(indexFile: File): MutableList<HistoryConversationIndexEntry> {
        return readValidProjectIndex(indexFile)?.conversations
            ?: recoverProjectIndexFromBackup(indexFile)
            ?: mutableListOf()
    }

    fun readExistingProjectIndex(projectPath: String): List<HistoryConversationIndexEntry> {
        if (projectPath.isBlank()) return emptyList()
        val indexFile = projectIndexFile(projectPath)
        if ((!indexFile.exists() || !indexFile.isFile) && !projectIndexBackupFile(indexFile).isFile) {
            return emptyList()
        }
        return readProjectIndex(indexFile)
    }

    fun writeProjectIndex(indexFile: File, conversations: List<HistoryConversationIndexEntry>) {
        readValidProjectIndex(indexFile)?.let { current ->
            runCatching {
                projectIndexBackupFile(indexFile).atomicWriteText(current.text, forceToDisk = true)
            }
        }
        indexFile.atomicWriteText(json.encodeToString(conversations), forceToDisk = true)
    }

    private fun projectIndexBackupFile(indexFile: File): File {
        return File(indexFile.parentFile, "${indexFile.name}.bak")
    }

    private fun readValidProjectIndex(file: File): StoredProjectIndex? {
        if (!file.isFile) return null
        return runCatching {
            val text = file.readText()
            StoredProjectIndex(
                text = text,
                conversations = json.decodeFromString<List<HistoryConversationIndexEntry>>(text).toMutableList()
            )
        }.getOrNull()
    }

    private fun recoverProjectIndexFromBackup(indexFile: File): MutableList<HistoryConversationIndexEntry>? {
        val backup = readValidProjectIndex(projectIndexBackupFile(indexFile)) ?: return null
        runCatching {
            indexFile.atomicWriteText(backup.text, forceToDisk = true)
        }
        return backup.conversations
    }

    fun readEphemeralSessions(projectPath: String): MutableList<EphemeralSessionEntry> {
        if (projectPath.isBlank()) return mutableListOf()
        val file = ephemeralSessionsFile(projectPath)
        if (!file.exists() || !file.isFile) return mutableListOf()
        return runCatching {
            json.decodeFromString<List<EphemeralSessionEntry>>(file.readText()).toMutableList()
        }.getOrElse { mutableListOf() }
    }

    fun addEphemeralSession(projectPath: String, adapterName: String, sessionId: String) {
        synchronized(ephemeralSessionsLock) {
            val existing = readEphemeralSessions(projectPath)
            if (existing.any { it.adapterName == adapterName && it.sessionId == sessionId }) return
            writeEphemeralSessions(projectPath, existing + EphemeralSessionEntry(sessionId = sessionId, adapterName = adapterName))
        }
    }

    private fun writeEphemeralSessions(projectPath: String, entries: List<EphemeralSessionEntry>) {
        if (projectPath.isBlank()) return
        val file = ephemeralSessionsFile(projectPath)
        if (entries.isEmpty()) {
            deleteHistoryFileIfExists(file)
            return
        }
        val parent = file.parentFile
        if (!parent.exists()) parent.mkdirs()
        file.atomicWriteText(json.encodeToString(entries))
    }

    fun removeEphemeralSession(projectPath: String, adapterName: String, sessionId: String) {
        val cleanProjectPath = canonicalHistoryProjectPath(projectPath)
        if (cleanProjectPath.isBlank() || adapterName.isBlank() || sessionId.isBlank()) return
        synchronized(ephemeralSessionsLock) {
            val remaining = readEphemeralSessions(cleanProjectPath)
                .filterNot { it.adapterName == adapterName && it.sessionId == sessionId }
            writeEphemeralSessions(cleanProjectPath, remaining)
        }
    }
}
