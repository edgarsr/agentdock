package agentdock.history

import agentdock.acp.dropUnusedToolCallData
import agentdock.utils.atomicWriteBytes
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.security.MessageDigest
import java.util.Base64

/**
 * The images of the conversations' prompts and tool calls, kept out of the data files so that these
 * stay small enough to read, rewrite after every prompt and send to the UI, which loads an image
 * only when it shows it.
 *
 * Each image is an image file in its conversation's images directory, named by the SHA-256 of its
 * bytes. In the blocks of the prompt or of a message added to its turn, or in the tool call's
 * content, the image keeps its other fields, and [STORED_IMAGE_KEY], `<conversation id>/<file name>`,
 * replaces its `data`. An image of another type, or whose data is not base64, stays in the data.
 */
internal object HistoryImageStore {
    const val STORED_IMAGE_KEY = "storedImage"
    private val imageExtensions = mapOf("image/png" to "png", "image/jpeg" to "jpg", "image/gif" to "gif", "image/webp" to "webp")
    private val imageMimeTypes = imageExtensions.entries.associate { (mime, ext) -> ext to mime }
    private val fileNamePattern = Regex("[0-9a-f]{64}\\.(${imageExtensions.values.joinToString("|")})")

    /**
     * Moves the images of [data]'s prompts and tool calls into the conversation's images directory, also those
     * of another conversation, which a fork's or a merged conversation's data refers to. Returns the
     * data referring to them and the names of the image files it uses.
     */
    fun storeImages(
        projectPath: String,
        conversationId: String,
        data: ConversationReplayData
    ): Pair<ConversationReplayData, Set<String>> {
        val dir = HistoryStorage.conversationImagesDir(projectPath, conversationId)
        val used = hashSetOf<String>()

        fun storeImage(image: JsonObject): JsonObject {
            val inline = (image["data"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
            val name = if (inline != null) {
                storeInlineImage(dir, (image["mimeType"] as? JsonPrimitive)?.contentOrNull, inline) ?: return image
            } else {
                val (sourceConversationId, storedName) = parseRef(image[STORED_IMAGE_KEY]) ?: return image
                if (sourceConversationId != conversationId) writeIfMissing(File(dir, storedName)) {
                    File(HistoryStorage.conversationImagesDir(projectPath, sourceConversationId), storedName)
                        .takeIf { it.isFile }?.readBytes()
                }
                storedName
            }
            used += name
            return JsonObject(image - "data" + (STORED_IMAGE_KEY to JsonPrimitive("$conversationId/$name")))
        }

        fun storeBlockImages(blocks: List<JsonObject>) = blocks.map { block -> if (type(block) == "image") storeImage(block) else block }

        val stored = data.copy(sessions = data.sessions.map { session ->
            session.copy(prompts = session.prompts.map { prompt ->
                prompt.copy(
                    blocks = storeBlockImages(prompt.blocks),
                    events = prompt.events.map { event ->
                        when (type(event)) {
                            // A message the user added to the running turn keeps the blocks the composer sent.
                            "steering_prompt" -> (event["blocks"] as? JsonArray)?.let { blocks ->
                                JsonObject(event + ("blocks" to JsonArray(storeBlockImages(blocks.filterIsInstance<JsonObject>()))))
                            } ?: event
                            "image" -> storeImage(event)
                            "session_message" -> storeSessionMessageImages(event, ::storeImage)
                            else -> storeToolCallImages(event, ::storeImage)
                        }
                    }
                )
            })
        })
        return stored to used
    }

    /** Moves inline `data:` image bookmarks into [conversationId]'s images dir; returns updated bookmarks and `id -> ref`. */
    fun storeBookmarkImages(projectPath: String, conversationId: String, bookmarks: List<JsonObject>): Pair<List<JsonObject>, Map<String, String>> {
        val dir = HistoryStorage.conversationImagesDir(projectPath, conversationId)
        val storedTargets = linkedMapOf<String, String>()
        val updated = bookmarks.map { bookmark ->
            val target = (bookmark["target"] as? JsonPrimitive)?.contentOrNull
            if ((bookmark["kind"] as? JsonPrimitive)?.contentOrNull != "image" || target == null || !target.startsWith("data:")) return@map bookmark
            val mimeType = target.removePrefix("data:").substringBefore(';').substringBefore(',').lowercase()
            val name = storeInlineImage(dir, mimeType, target) ?: return@map bookmark
            val ref = "$conversationId/$name"
            (bookmark["id"] as? JsonPrimitive)?.contentOrNull?.let { storedTargets[it] = ref }
            JsonObject(bookmark + ("target" to JsonPrimitive(ref)))
        }
        return updated to storedTargets
    }

    /** Stores raw image [bytes] in [conversationId]'s images dir and returns its `<conversationId>/<name>` ref. */
    fun storeBookmarkImageBytes(
        projectPath: String?,
        conversationId: String,
        bytes: ByteArray,
        extension: String
    ): String? {
        if (extension !in imageExtensions.values) return null
        val cleanProject = canonicalHistoryProjectPath(projectPath)
        val cleanId = runCatching { HistoryStorage.requireSafeConversationId(conversationId) }.getOrNull()
        if (cleanProject.isBlank() || cleanId == null) return null
        return runCatching {
            val name = storeBytes(HistoryStorage.conversationImagesDir(cleanProject, cleanId), extension, bytes)
            "$cleanId/$name"
        }.getOrNull()
    }

    /** Detects a supported image format extension from [bytes] magic bytes, or `null` if unsupported. */
    fun detectImageExtension(bytes: ByteArray): String? = when {
        bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte() &&
            bytes[4] == 0x0D.toByte() && bytes[5] == 0x0A.toByte() &&
            bytes[6] == 0x1A.toByte() && bytes[7] == 0x0A.toByte() -> "png"
        bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte() -> "jpg"
        bytes.size >= 6 &&
            bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte() &&
            bytes[3] == '8'.code.toByte() && (bytes[4] == '7'.code.toByte() || bytes[4] == '9'.code.toByte()) &&
            bytes[5] == 'a'.code.toByte() -> "gif"
        bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte() -> "webp"
        else -> null
    }

    /** File names of stored images referenced anywhere in [dataFile]. */
    fun referencedImageNames(dataFile: File): Set<String> =
        if (dataFile.isFile) fileNamePattern.findAll(dataFile.readText()).mapTo(hashSetOf()) { it.value } else emptySet()

    /** File names in [conversationId]'s images directory referenced by [bookmarks]. */
    fun bookmarkImageNames(conversationId: String, bookmarks: List<JsonObject>): List<String> {
        return bookmarks.mapNotNull { bookmark ->
            if ((bookmark["kind"] as? JsonPrimitive)?.contentOrNull != "image") return@mapNotNull null
            val (refConversationId, name) = parseRef(bookmark["target"]) ?: return@mapNotNull null
            if (refConversationId == conversationId) name else null
        }
    }

    /** Deletes the conversation's image files that its data does not use, and the directory once none is left. */
    fun deleteUnusedImages(projectPath: String, conversationId: String, used: Set<String>) {
        val dir = HistoryStorage.conversationImagesDir(projectPath, conversationId)
        dir.listFiles()?.forEach { file -> if (file.name !in used) file.delete() }
        if (used.isEmpty()) dir.delete()
    }

    /** The raw bytes and MIME type of the image [ref] names, or `null` when it is gone. */
    fun readImageBytes(projectPath: String, ref: String): Pair<ByteArray, String>? {
        val (conversationId, name) = parseRef(JsonPrimitive(ref)) ?: return null
        val mimeType = imageMimeTypes[name.substringAfterLast('.', "").lowercase()] ?: return null
        val file = File(HistoryStorage.conversationImagesDir(projectPath, conversationId), name)
        return if (file.isFile) file.readBytes() to mimeType else null
    }

    private fun storeSessionMessageImages(event: JsonObject, storeImage: (JsonObject) -> JsonObject): JsonObject {
        val message = event["sessionMessage"] as? JsonObject ?: return event
        val storedContent = when (val content = message["content"]) {
            is JsonArray -> JsonArray(content.map { item ->
                val block = item as? JsonObject
                if (block != null && type(block) == "image") storeImage(block) else item
            })
            is JsonObject -> if (type(content) == "image") storeImage(content) else content
            else -> return event
        }
        if (storedContent == message["content"]) return event
        return JsonObject(event + ("sessionMessage" to JsonObject(message + ("content" to storedContent))))
    }

    private fun storeToolCallImages(event: JsonObject, storeImage: (JsonObject) -> JsonObject): JsonObject {
        val rawJson = (event["toolRawJson"] as? JsonPrimitive)?.contentOrNull ?: return event
        // Text in the JSON has its quotes escaped, so only a key matches "_meta":.
        if (!rawJson.contains("\"image\"") && !rawJson.contains("\"_meta\":")) return event
        val raw = runCatching { Json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull() ?: return event
        val content = (raw["content"] as? JsonArray)?.map { item ->
            val block = item as? JsonObject ?: return@map item
            val inner = block["content"] as? JsonObject
            when {
                type(block) == "content" && inner != null && type(inner) == "image" ->
                    JsonObject(block + ("content" to storeImage(inner)))
                type(block) == "image" -> storeImage(block)
                else -> item
            }
        }
        // A tool call stored with data nothing uses, such as copies of its images, loses it here.
        val stored = dropUnusedToolCallData(if (content == null) raw else JsonObject(raw + ("content" to JsonArray(content))))
        if (stored == raw) return event
        return JsonObject(event + ("toolRawJson" to JsonPrimitive(stored.toString())))
    }

    private fun type(block: JsonObject): String? = (block["type"] as? JsonPrimitive)?.contentOrNull

    private fun parseRef(value: JsonElement?): Pair<String, String>? {
        val ref = (value as? JsonPrimitive)?.contentOrNull ?: return null
        val name = ref.substringAfter('/', "").takeIf(fileNamePattern::matches) ?: return null
        val conversationId = runCatching {
            HistoryStorage.requireSafeConversationId(ref.substringBefore('/'))
        }.getOrNull() ?: return null
        return conversationId to name
    }

    private fun storeInlineImage(dir: File, mimeType: String?, inline: String): String? {
        val extension = imageExtensions[mimeType] ?: return null
        // The data may also be a data URL.
        val bytes = runCatching { Base64.getDecoder().decode(inline.substringAfter("base64,")) }.getOrNull()
            ?: return null
        return storeBytes(dir, extension, bytes)
    }

    private fun storeBytes(dir: File, extension: String, bytes: ByteArray): String =
        "${sha256(bytes)}.$extension".also { name -> writeIfMissing(File(dir, name)) { bytes } }

    private fun writeIfMissing(file: File, bytes: () -> ByteArray?) {
        if (file.isFile) return
        file.atomicWriteBytes(bytes() ?: return)
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
