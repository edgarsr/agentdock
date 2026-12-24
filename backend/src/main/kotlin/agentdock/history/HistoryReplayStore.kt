package agentdock.history

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import agentdock.utils.atomicWriteText
import java.io.File

internal object HistoryReplayStore {
    fun readConversationData(file: File): ConversationReplayData? {
        if (!file.exists() || !file.isFile) return null
        return runCatching {
            HistoryStorage.json.decodeFromString<ConversationReplayData>(file.readText())
        }.getOrNull()
    }

    fun readConversationNotes(file: File): ConversationNotesData? {
        if (!file.exists() || !file.isFile) return null
        return runCatching {
            HistoryStorage.json.decodeFromString<ConversationNotesData>(file.readText())
        }.getOrNull()
    }

    private fun resolveConversationKey(projectPath: String?, conversationId: String): Pair<String, String>? {
        val cleanProject = canonicalHistoryProjectPath(projectPath)
        val cleanId = runCatching { HistoryStorage.requireSafeConversationId(conversationId) }.getOrNull()
        if (cleanProject.isBlank() || cleanId == null) return null
        return cleanProject to cleanId
    }

    fun loadConversationNotes(projectPath: String?, conversationId: String): ConversationNotesData {
        synchronized(HistoryConversationIndexService) {
            val (cleanProject, cleanId) = resolveConversationKey(projectPath, conversationId) ?: return ConversationNotesData()
            val notes = readConversationNotes(HistoryStorage.conversationNotesFile(cleanProject, cleanId))
                ?: return ConversationNotesData()
            return normalizeConversationNotes(notes, cleanId)
        }
    }

    private val legacyPromptTarget = Regex("^#[1-9]\\d*$")

    private fun normalizeConversationNotes(notes: ConversationNotesData, conversationId: String): ConversationNotesData {
        if (notes.bookmarks.none { (it["kind"] as? JsonPrimitive)?.contentOrNull == "prompt" }) return notes
        return notes.copy(bookmarks = notes.bookmarks.map { item ->
            val kind = (item["kind"] as? JsonPrimitive)?.contentOrNull
            val target = (item["target"] as? JsonPrimitive)?.contentOrNull?.trim()
            if (kind == "prompt" && target != null && legacyPromptTarget.matches(target)) {
                JsonObject(item + mapOf("kind" to JsonPrimitive("chat"), "target" to JsonPrimitive("chat:$conversationId$target")))
            } else {
                item
            }
        })
    }

    fun loadProjectBookmarks(projectPath: String?): List<JsonObject> {
        synchronized(HistoryConversationIndexService) {
            val cleanProject = canonicalHistoryProjectPath(projectPath)
            if (cleanProject.isBlank()) return emptyList()
            val file = HistoryStorage.projectBookmarksFile(cleanProject)
            if (!file.isFile) return emptyList()
            val parsed = runCatching {
                HistoryStorage.json.decodeFromString<List<JsonObject>>(file.readText())
            }.getOrNull() ?: return emptyList()
            return filterProjectBookmarks(parsed)
        }
    }

    fun saveProjectBookmarks(projectPath: String?, bookmarks: List<JsonObject>): List<JsonObject> {
        synchronized(HistoryConversationIndexService) {
            val cleanProject = canonicalHistoryProjectPath(projectPath)
            if (cleanProject.isBlank()) return emptyList()
            val filtered = filterProjectBookmarks(bookmarks)
            val file = HistoryStorage.projectBookmarksFile(cleanProject)
            if (filtered.isEmpty()) {
                deleteHistoryFileIfExists(file)
            } else {
                file.parentFile?.let { if (!it.exists()) it.mkdirs() }
                file.atomicWriteText(HistoryStorage.json.encodeToString(filtered))
            }
            return filtered
        }
    }

    private fun filterProjectBookmarks(bookmarks: List<JsonObject>): List<JsonObject> =
        bookmarks.filter { (it["kind"] as? JsonPrimitive)?.contentOrNull.let { kind -> kind == "url" || kind == "file" || kind == "chat" } }

    data class SaveConversationNotesResult(
        val storedTargets: Map<String, String> = emptyMap(),
        val indexChanged: Boolean = false
    )

    fun saveConversationNotes(
        projectPath: String?,
        conversationId: String,
        text: String,
        attachments: List<JsonObject>,
        bookmarks: List<JsonObject>? = null,
        adapterName: String? = null,
        formatting: JsonArray? = null
    ): SaveConversationNotesResult {
        synchronized(HistoryConversationIndexService) {
            val (cleanProject, cleanId) = resolveConversationKey(projectPath, conversationId) ?: return SaveConversationNotesResult()
            val file = HistoryStorage.conversationNotesFile(cleanProject, cleanId)
            val hadNotesFile = file.isFile
            val previousBookmarks = readConversationNotes(file)?.bookmarks.orEmpty()
            // Leading spaces count towards formatting offsets.
            val ranges = formatting?.takeIf { it.isNotEmpty() }
            val notes = ConversationNotesData(if (ranges == null) text.trim() else text, attachments, bookmarks ?: previousBookmarks, ranges)
            val (_, storedTargets) = writeConversationNotesLocked(
                cleanProject, cleanId, file, previousBookmarks, notes
            )
            var indexWritten = false
            if (notes.hasContent()) {
                val indexFile = HistoryStorage.ensureProjectIndexFile(cleanProject)
                val conversations = HistoryStorage.readProjectIndex(indexFile)
                val targetIndex = conversations.indexOfFirst { it.id == cleanId }
                val cleanAdapter = adapterName?.trim()?.takeIf { it.isNotEmpty() }
                val now = System.currentTimeMillis()
                if (targetIndex < 0) {
                    conversations.add(
                        HistoryConversationIndexEntry(
                            id = cleanId,
                            usedAdapterNames = listOfNotNull(cleanAdapter),
                            createdAt = now,
                            updatedAt = now
                        )
                    )
                    indexWritten = true
                } else if (conversations[targetIndex].sessions.isEmpty()) {
                    val existing = conversations[targetIndex]
                    conversations[targetIndex] = existing.copy(
                        usedAdapterNames = listOfNotNull(cleanAdapter).ifEmpty { existing.usedAdapterNames },
                        createdAt = existing.createdAt ?: now,
                        updatedAt = now
                    )
                    indexWritten = true
                }
                if (indexWritten) {
                    HistoryStorage.writeProjectIndex(indexFile, conversations)
                }
            }
            return SaveConversationNotesResult(
                storedTargets = storedTargets,
                indexChanged = indexWritten || (hadNotesFile != file.isFile)
            )
        }
    }

    fun <T> updateConversationBookmarks(
        projectPath: String?,
        conversationId: String,
        transform: (List<JsonObject>) -> Pair<List<JsonObject>?, T>
    ): Pair<List<JsonObject>?, T>? {
        synchronized(HistoryConversationIndexService) {
            val (cleanProject, cleanId) = resolveConversationKey(projectPath, conversationId) ?: return null
            val file = HistoryStorage.conversationNotesFile(cleanProject, cleanId)
            val current = readConversationNotes(file)?.let { normalizeConversationNotes(it, cleanId) }
                ?: ConversationNotesData()
            val (nextBookmarks, result) = transform(current.bookmarks)
            if (nextBookmarks == null) return null to result
            val (storedBookmarks, _) = writeConversationNotesLocked(
                cleanProject, cleanId, file, current.bookmarks, current.copy(bookmarks = nextBookmarks)
            )
            return storedBookmarks to result
        }
    }

    private fun ConversationNotesData.hasContent() = text.isNotBlank() || attachments.isNotEmpty() || bookmarks.isNotEmpty()

    private fun writeConversationNotesLocked(
        cleanProject: String,
        cleanId: String,
        file: File,
        previousBookmarks: List<JsonObject>,
        notes: ConversationNotesData
    ): Pair<List<JsonObject>, Map<String, String>> {
        val previousBookmarkImages = HistoryImageStore.bookmarkImageNames(cleanId, previousBookmarks).toSet()
        val (storedBookmarks, storedTargets) = if (!notes.hasContent()) {
            if (deleteHistoryFileIfExists(file)) {
                deleteHistoryFileIfExists(HistoryStorage.conversationSearchTextFile(cleanProject, cleanId))
            }
            emptyList<JsonObject>() to emptyMap()
        } else {
            HistoryImageStore.storeBookmarkImages(cleanProject, cleanId, notes.bookmarks).also { (stored, _) ->
                file.atomicWriteText(HistoryStorage.json.encodeToString(notes.copy(bookmarks = stored)))
            }
        }
        val currentBookmarkImages = HistoryImageStore.bookmarkImageNames(cleanId, storedBookmarks).toSet()
        if (previousBookmarkImages.any { it !in currentBookmarkImages }) {
            val dataImages = HistoryImageStore.referencedImageNames(HistoryStorage.conversationDataFile(cleanProject, cleanId))
            HistoryImageStore.deleteUnusedImages(cleanProject, cleanId, dataImages + currentBookmarkImages)
        }
        return storedBookmarks to storedTargets
    }

    fun deleteConversationNotes(projectPath: String, conversationId: String): Boolean {
        val deleted = deleteHistoryFileIfExists(HistoryStorage.conversationNotesFile(projectPath, conversationId))
        runCatching { HistoryStorage.chatDir(projectPath, conversationId).delete() }
        return deleted
    }

    fun writeConversationData(projectPath: String, conversationId: String, data: ConversationReplayData) {
        val file = HistoryStorage.conversationDataFile(projectPath, conversationId)
        val (stored, usedImages) = HistoryImageStore.storeImages(projectPath, conversationId, data)
        file.atomicWriteText(HistoryStorage.json.encodeToString(stored))
        val notes = readConversationNotes(HistoryStorage.conversationNotesFile(projectPath, conversationId))
        val bookmarkedImages = HistoryImageStore.bookmarkImageNames(conversationId, notes?.bookmarks.orEmpty())
        // After the data, so a failed write leaves the images it still uses.
        HistoryImageStore.deleteUnusedImages(projectPath, conversationId, usedImages + bookmarkedImages)
        // Otherwise the search rebuilds it, as it is older than the data.
        runCatching { writeSearchText(HistoryStorage.conversationSearchTextFile(projectPath, conversationId), data, notes) }
    }

    /**
     * The first of each conversation's messages or notes where a word starts with the query, as a snippet keyed by the
     * conversation id. Rebuilds missing or outdated search text from the conversation data and notes.
     */
    fun searchConversations(projectPath: String, conversationIds: List<String>, query: String): Map<String, String> {
        val chatsDir = HistoryStorage.projectChatsDir(projectPath)
        val pattern = Regex("(?<![\\p{L}\\p{N}])${Regex.escape(query)}", RegexOption.IGNORE_CASE)
        return conversationIds.mapNotNull { conversationId ->
            runCatching {
                val chatDir = File(chatsDir, HistoryStorage.requireSafeConversationId(conversationId))
                val searchFile = File(chatDir, HistoryStorage.CHAT_SEARCH_FILE_NAME)
                val dataFile = File(chatDir, HistoryStorage.CHAT_DATA_FILE_NAME)
                val notesFile = File(chatDir, HistoryStorage.CHAT_NOTES_FILE_NAME)
                val latestModified = maxOf(dataFile.lastModified(), notesFile.lastModified())
                if (latestModified > 0L && searchFile.lastModified() < latestModified) {
                    val data = readConversationData(dataFile)
                    val notes = readConversationNotes(notesFile)
                    if (data == null && notes == null) return@runCatching null
                    writeSearchText(searchFile, data, notes)
                    // Data written meanwhile stays newer, so the next search rebuilds again.
                    searchFile.setLastModified(latestModified)
                }
                if (!searchFile.isFile) return@runCatching null
                searchFile.useLines { lines ->
                    lines.firstNotNullOfOrNull { line -> pattern.find(line)?.let { snippet(line, it.range.first) } }
                }?.let { conversationId to it }
            }.getOrNull()
        }.toMap()
    }

    private fun writeSearchText(file: File, data: ConversationReplayData?, notes: ConversationNotesData? = null) {
        val messages = data?.sessions.orEmpty().flatMap { session ->
            session.prompts.flatMap { prompt -> prompt.blocks + prompt.events }
        }.flatMap { block ->
            // A message the user added to the running turn holds the blocks of a prompt.
            if ((block["type"] as? JsonPrimitive)?.content == "steering_prompt") {
                (block["blocks"] as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
            } else {
                listOf(block)
            }
        }.mapNotNull { block ->
            val type = (block["type"] as? JsonPrimitive)?.content
            if (type != "text" && type != "elicitation_answer") return@mapNotNull null
            (block["text"] as? JsonPrimitive)?.content?.replace(whitespace, " ")?.trim()?.ifEmpty { null }
        }
        val noteLine = notes?.takeIf { it.text.isNotBlank() }?.let { note ->
            val byId = note.attachments.associateBy { (it["id"] as? JsonPrimitive)?.content }
            notePlaceholder.replace(note.text) { match ->
                val att = byId[match.groupValues[2]]
                when (match.groupValues[1]) {
                    "code-ref" -> (att?.get("path") as? JsonPrimitive)?.content.orEmpty()
                    "quote" -> (att?.get("quote") as? JsonPrimitive)?.content.orEmpty()
                    else -> ""
                }
            }.replace(whitespace, " ").trim().ifEmpty { null }
        }
        file.atomicWriteText((if (noteLine != null) messages + noteLine else messages).joinToString("\n"))
    }

    private val whitespace = Regex("\\s+")
    private val notePlaceholder = Regex("\\[(image|code-ref|quote)-([a-z0-9-]+)]")

    /** Up to 200 characters of the line, starting a little before the match. */
    private fun snippet(line: String, matchStart: Int): String {
        var start = (matchStart - 40).coerceAtLeast(0)
        var end = (start + 200).coerceAtMost(line.length)
        if (start > 0 && line[start].isLowSurrogate()) start++
        if (end < line.length && line[end - 1].isHighSurrogate()) end--
        return (if (start > 0) "…" else "") + line.substring(start, end) + (if (end < line.length) "…" else "")
    }

    fun copyPromptPrefix(data: ConversationReplayData, promptCount: Int): ConversationReplayData {
        if (promptCount <= 0) return ConversationReplayData()
        var remaining = promptCount
        val sessions = data.sessions.mapNotNull { session ->
            if (remaining <= 0) return@mapNotNull null
            val prompts = session.prompts.take(remaining)
            remaining -= prompts.size
            if (prompts.isEmpty()) {
                null
            } else {
                session.copy(prompts = prompts)
            }
        }
        return ConversationReplayData(sessions = sessions)
    }

    fun dropPromptPrefix(data: ConversationReplayData, promptCount: Int): ConversationReplayData {
        var remaining = promptCount
        val sessions = data.sessions.mapNotNull { session ->
            val dropped = minOf(remaining, session.prompts.size)
            remaining -= dropped
            session.copy(prompts = session.prompts.drop(dropped)).takeIf { it.prompts.isNotEmpty() }
        }
        return data.copy(sessions = sessions)
    }

    fun normalizeReplayBlocks(blocks: List<JsonObject>): List<JsonObject> {
        if (blocks.size < 2) return blocks
        val normalized = ArrayList<JsonObject>(blocks.size)
        // The text merged into the last block so far, written into it once its run of chunks ends.
        var mergedText: StringBuilder? = null
        fun writeMergedText() {
            val text = mergedText ?: return
            normalized[normalized.lastIndex] = JsonObject(normalized.last() + ("text" to JsonPrimitive(text.toString())))
            mergedText = null
        }
        blocks.forEach { block ->
            val currentRole = (block["role"] as? JsonPrimitive)?.content
            val currentType = (block["type"] as? JsonPrimitive)?.content
            val currentText = (block["text"] as? JsonPrimitive)?.content
            val last = normalized.lastOrNull()
            val lastRole = last?.get("role")?.let { it as? JsonPrimitive }?.content
            val lastType = last?.get("type")?.let { it as? JsonPrimitive }?.content
            val lastText = last?.get("text")?.let { it as? JsonPrimitive }?.content
            val mergeable = last != null &&
                currentRole == "assistant" &&
                lastRole == "assistant" &&
                currentText != null &&
                lastText != null &&
                currentType == lastType &&
                block["subagentPath"] == last["subagentPath"] &&
                (currentType == "thinking" || currentType == "text")
            if (!mergeable) {
                writeMergedText()
                normalized.add(block)
                return@forEach
            }
            (mergedText ?: StringBuilder(lastText).also { mergedText = it }).append(currentText)
        }
        writeMergedText()
        return normalized
    }

    fun normalizeReplayData(data: ConversationReplayData): ConversationReplayData {
        val normalizedSessions = data.sessions.map { session ->
            session.copy(prompts = session.prompts.map(::normalizeReplayPrompt))
        }
        return data.copy(sessions = normalizedSessions)
    }

    fun titleCandidateFromReplayData(data: ConversationReplayData): String? {
        val firstPromptBlocks = data.sessions.asSequence()
            .flatMap { session -> session.prompts.asSequence() }
            .firstOrNull()
            ?.blocks
            ?: return null
        return titleCandidateFromPromptBlocks(firstPromptBlocks)
    }

    fun replayPromptCount(data: ConversationReplayData): Int {
        return data.sessions.sumOf { session -> session.prompts.size }
    }

    fun deleteConversationReplay(projectPath: String, conversationId: String): Boolean {
        deleteHistoryFileIfExists(HistoryStorage.conversationSearchTextFile(projectPath, conversationId))
        deleteHistoryDirectoryIfExists(HistoryStorage.conversationImagesDir(projectPath, conversationId))
        deleteHistoryDirectoryIfExists(HistoryStorage.conversationPreviewsDir(projectPath, conversationId))
        val deleted = deleteHistoryFileIfExists(HistoryStorage.conversationDataFile(projectPath, conversationId))
        runCatching { HistoryStorage.chatDir(projectPath, conversationId).delete() }
        return deleted
    }

    fun mergeConversationReplayFiles(
        projectPath: String,
        sourceConversationId: String?,
        targetConversationId: String
    ) {
        val cleanSourceConversationId = sourceConversationId?.trim().orEmpty()
        val cleanTargetConversationId = targetConversationId.trim()
        if (cleanSourceConversationId.isBlank() || cleanTargetConversationId.isBlank()) return
        if (cleanSourceConversationId == cleanTargetConversationId) return

        val sourceFile = HistoryStorage.conversationDataFile(projectPath, cleanSourceConversationId)
        val targetFile = HistoryStorage.conversationDataFile(projectPath, cleanTargetConversationId)
        val source = readConversationData(sourceFile) ?: return
        val target = readConversationData(targetFile) ?: ConversationReplayData()

        val mergedSessions = target.sessions.toMutableList()
        source.sessions.forEach { sourceSession ->
            val existingIndex = mergedSessions.indexOfFirst {
                it.sessionId == sourceSession.sessionId && it.adapterName == sourceSession.adapterName
            }
            if (existingIndex >= 0) {
                val existingSession = mergedSessions[existingIndex]
                mergedSessions[existingIndex] = existingSession.copy(
                    prompts = existingSession.prompts + sourceSession.prompts
                )
            } else {
                mergedSessions.add(sourceSession)
            }
        }

        writeConversationData(projectPath, cleanTargetConversationId, ConversationReplayData(sessions = mergedSessions))
        deleteConversationNotes(projectPath, cleanSourceConversationId)
        deleteConversationReplay(projectPath, cleanSourceConversationId)
    }

    private fun normalizeReplayPrompt(prompt: ConversationPromptReplayEntry): ConversationPromptReplayEntry {
        val normalizedBlocks = normalizeReplayBlocks(prompt.blocks)
        val normalizedEvents = normalizeReplayBlocks(prompt.events)
        return if (normalizedBlocks === prompt.blocks && normalizedEvents === prompt.events) {
            prompt
        } else {
            prompt.copy(
                blocks = normalizedBlocks,
                events = normalizedEvents
            )
        }
    }

    private fun titleCandidateFromPromptBlocks(blocks: List<JsonObject>): String? {
        val text = blocks.asSequence()
            .mapNotNull { block ->
                val type = (block["type"] as? JsonPrimitive)?.content
                if (type != "text") return@mapNotNull null
                (block["text"] as? JsonPrimitive)?.content
            }
            .joinToString("")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (text.isBlank()) return null
        return if (text.length <= 64) text else "${text.take(64)}..."
    }
}
