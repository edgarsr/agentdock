package agentdock.acp

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Configuration for ACP adapters.
 * Reads adapter configuration from per-adapter JSON files.
 */
@OptIn(ExperimentalSerializationApi::class)
object AcpAdapterConfig {

    @Serializable
    data class ModeInfo(
        val id: String,
        val name: String,
        val description: String? = null
    )

    @Serializable
    data class ModelInfo(
        val modelId: String,
        val name: String,
        val description: String? = null
    )

    @Serializable
    data class AgentVersionConfig(
        val args: List<String>,
        val pattern: String? = null,
        val command: String = "adapter"
    )

    @Serializable
    data class PlatformBinary(
        val win: String? = null,
        val unix: String? = null,
        val macos: String? = null,
        val linux: String? = null
    )

    @Serializable
    data class CliConfig(
        val executable: PlatformBinary,
        val entryPath: String? = null,
        val args: List<String> = emptyList(),
        val resumeArgs: List<String> = emptyList(),
        /** Option giving the CLI's log file, so commands the plugin runs log to a file it deletes afterwards. */
        val logFileArg: String? = null,
        val environment: Map<String, String> = emptyMap()
    )

    @Serializable
    enum class DistributionType {
        @SerialName("npm") NPM,
        @SerialName("archive") ARCHIVE
    }

    @Serializable
    enum class UpdateSourceType {
        @SerialName("github_release") GITHUB_RELEASE,
        @SerialName("version_file") VERSION_FILE
    }

    @Serializable
    data class UpdateSource(
        val type: UpdateSourceType,
        val owner: String? = null,
        val repo: String? = null,
        val tagPrefix: String = "v",
        /** Per-platform URL of a text file holding only the latest version. */
        val versionUrl: PlatformBinary? = null
    )

    @Serializable
    data class Distribution(
        val type: DistributionType,
        val version: String,
        val minimumVersion: String? = null,
        val packageName: String? = null,
        val downloadUrl: String? = null,
        /** Release manifest giving the latest `version` and its download `url`, used instead of [downloadUrl]. */
        val manifestUrl: String? = null,
        val binaryName: PlatformBinary? = null,
        val updateSource: UpdateSource? = null
    )

    @Serializable
    data class SessionRequest(
        val method: String,
        val params: Map<String, String> = emptyMap()
    )

    @Serializable
    data class AdapterInfo(
        val id: String = "", // Filled after parsing
        val name: String,
        val iconPath: String? = null,
        val iconPathLight: String? = null,
        val iconPathDark: String? = null,
        val sessionListPosixCwd: Boolean = false,
        val sessionDeleteMethod: String = "acp",
        /** ACP extension method deleting a session, for agents without the standard `session/delete`. */
        val sessionDeleteRequest: String? = null,
        /** The agent accepts a `mode` config option, but lists its modes only in the older `modes` field. */
        val legacyModes: Boolean = false,
        /** Restarts the agent after the config probe, for agents giving later sessions of a process the probe session's directory. */
        val restartAfterProbe: Boolean = false,
        /** ACP extension request trusting a session's folder, for agents that ignore the `AGENTS.md` of untrusted ones. */
        val folderTrustRequest: SessionRequest? = null,
        /** ACP extension method telling the account's usage quotas, sent with a session's id. */
        val usageRequest: String? = null,
        val distribution: Distribution,
        val launchPath: String = "",
        val launchBinary: PlatformBinary? = null,
        val args: List<String> = emptyList(),
        val platformArgs: Map<String, List<String>> = emptyMap(),
        val patches: List<String> = emptyList(),
        val loginMethod: String = "acp",
        val logoutMethod: String = "acp",
        val loginStatusMethod: String = "acp",
        /** ACP extension method telling the login status, for agents without the draft `auth/status`. */
        val loginStatusRequest: String? = null,
        val loginArgs: List<String> = listOf("login"),
        val logoutArgs: List<String> = listOf("logout"),
        val agentVersionConfig: AgentVersionConfig? = null,
        val cli: CliConfig? = null,
        val customCommand: String? = null,
        val environment: Map<String, String> = emptyMap()
    ) {
        val isCustom: Boolean get() = customCommand != null

        fun getConfiguredVersion(): String = distribution.version

        fun withDistributionVersion(version: String): AdapterInfo {
            return copy(distribution = distribution.copy(version = version))
        }
    }

    @Serializable
    private data class ConfigIndex(
        val files: List<String>,
        val retiredAdapters: List<String> = emptyList()
    )

    private const val CONFIG_INDEX_FILE = "/acp-adapters/index.json"

    private val json = Json { 
        ignoreUnknownKeys = true 
        allowComments = true
        isLenient = true
    }

    private val index: ConfigIndex by lazy { json.decodeFromString<ConfigIndex>(readResource(CONFIG_INDEX_FILE)) }

    private val loadedConfig: Map<String, AdapterInfo> by lazy { parseConfig() }

    /** Ids of agents earlier plugin versions offered, whose installed files and chats are deleted. */
    internal val retiredAdapters: List<String> get() = index.retiredAdapters

    internal fun isBuiltIn(id: String): Boolean = loadedConfig.containsKey(id)

    /**
     * False for retired agents and custom ones removed from the configuration. An unknown agent counts as supported,
     * as a newer plugin version in another IDE may offer it.
     */
    internal fun isSupported(id: String): Boolean =
        if (id.startsWith("custom-acp-")) CustomAcpConfigStore.isConfigured(id) else id !in retiredAdapters

    fun getAdapterInfo(name: String): AdapterInfo {
        loadedConfig[name]?.let { return it }
        return CustomAcpConfigStore.getAdapter(name) ?: throw IllegalStateException(
            "Adapter '$name' not found. Available: ${(loadedConfig.keys + CustomAcpConfigStore.loadAdapters().keys).joinToString(", ")}"
        )
    }

    fun getAllAdapters(): Map<String, AdapterInfo> = buildMap {
        putAll(loadedConfig)
        CustomAcpConfigStore.loadAdapters().forEach { (id, adapter) ->
            if (!containsKey(id)) put(id, adapter)
        }
    }

    private fun parseConfig(): Map<String, AdapterInfo> {
        return index.files.associate { file ->
            val resourcePath = if (file.startsWith("/")) file else "/$file"
            val info = json.decodeFromString<AdapterInfo>(readResource(resourcePath))
            val adapterId = info.id.ifBlank {
                throw IllegalStateException("Adapter config '$resourcePath' is missing a non-blank id")
            }

            val strings = info.patches.map { p -> resolveContent(p) }
            adapterId to info.copy(id = adapterId, patches = strings)
        }
    }

    private fun resolveContent(text: String): String {
        if (text.startsWith("@")) {
            val path = text.substring(1)
            // Ensure path starts with / for resource loading from root
            val resourcePath = if (path.startsWith("/")) path else "/$path"
            return readResource(resourcePath)
        }
        return text
    }

    private fun readResource(path: String): String {
        val stream = AcpAdapterConfig::class.java.getResourceAsStream(path)
            ?: throw IllegalStateException("Resource not found: $path")
        return stream.reader().use { it.readText() }
    }
}
