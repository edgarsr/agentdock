package agentdock.bridge

import agentdock.history.AgentDockHistoryService
import agentdock.rpc.AgentDockRpcApi
import agentdock.rpc.BridgeCommand
import agentdock.rpc.NativeState
import agentdock.rpc.ProjectFileResponse
import agentdock.rpc.UiMessage
import agentdock.utils.LocalFilePathPolicy
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.platform.project.ProjectId
import com.intellij.platform.project.findProjectOrNull
import com.intellij.platform.rpc.backend.RemoteApiProvider
import fleet.rpc.remoteApiDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Split Mode entry point. It only forwards to [BridgeHost], which is also what the monolithic path
 * calls, so both environments run the same backend code.
 */
private class AgentDockRemoteApi : AgentDockRpcApi {

    override suspend fun invokeCommands(projectId: ProjectId, commands: List<BridgeCommand>) {
        val project = projectId.findProjectOrNull() ?: return
        val host = BridgeHost.getInstance(project)
        commands.forEach { host.invokeCommand(it.name, it.payload) }
    }

    override suspend fun uiMessages(projectId: ProjectId): Flow<List<UiMessage>> {
        val project = projectId.findProjectOrNull() ?: return emptyFlow()
        return BridgeHost.getInstance(project).attachRemote()
    }

    override suspend fun nativeState(projectId: ProjectId): Flow<NativeState> {
        val project = projectId.findProjectOrNull() ?: return emptyFlow()
        return BridgeHost.getInstance(project).nativeState()
    }

    override suspend fun resolveProjectRelativePath(projectId: ProjectId, path: String): String? = withContext(Dispatchers.IO) {
        val project = projectId.findProjectOrNull() ?: return@withContext null
        val basePath = project.basePath?.takeIf { it.isNotBlank() } ?: return@withContext null
        val resolved = LocalFilePathPolicy.resolve(project, path)
        if (!resolved.isInsideProject) return@withContext null
        val file = File(resolved.canonicalPath)
        if (!file.isFile) return@withContext null
        val baseCanonical = File(basePath).canonicalFile.toPath().normalize()
        val relative = baseCanonical.relativize(file.toPath().normalize()).toString().replace('\\', '/')
        relative.takeIf { it.isNotEmpty() }
    }

    override suspend fun readProjectFile(projectId: ProjectId, relativePath: String): ProjectFileResponse? = withContext(Dispatchers.IO) {
        val project = projectId.findProjectOrNull() ?: return@withContext null
        val resolved = LocalFilePathPolicy.resolve(project, relativePath)
        if (!resolved.isInsideProject) return@withContext null
        val file = File(resolved.canonicalPath)
        if (!file.isFile || file.length() > MAX_PREVIEW_FILE_BYTES) return@withContext null
        ProjectFileResponse(
            bytes = file.readBytes(),
            contentType = previewContentType(file.name),
        )
    }

    override suspend fun readStoredImage(projectId: ProjectId, ref: String): ProjectFileResponse? = withContext(Dispatchers.IO) {
        val project = projectId.findProjectOrNull() ?: return@withContext null
        val (bytes, contentType) = AgentDockHistoryService.readStoredImage(project.basePath, ref) ?: return@withContext null
        ProjectFileResponse(bytes = bytes, contentType = contentType)
    }

    private fun resolveLocalFile(projectId: ProjectId, path: String, maxBytes: Long): File? {
        val project = projectId.findProjectOrNull() ?: return null
        val resolved = LocalFilePathPolicy.resolve(project, path)
        return File(resolved.canonicalPath).takeIf { it.isFile && it.length() <= maxBytes }
    }

    override suspend fun readLocalImage(projectId: ProjectId, path: String): ProjectFileResponse? = withContext(Dispatchers.IO) {
        val file = resolveLocalFile(projectId, path, MAX_LOCAL_IMAGE_BYTES) ?: return@withContext null
        val contentType = previewContentType(file.name).takeIf { it.startsWith("image/") } ?: return@withContext null
        ProjectFileResponse(bytes = file.readBytes(), contentType = contentType)
    }

    override suspend fun readLocalHtml(projectId: ProjectId, path: String): ProjectFileResponse? = withContext(Dispatchers.IO) {
        val file = resolveLocalFile(projectId, path, MAX_LOCAL_HTML_BYTES) ?: return@withContext null
        val ext = file.name.substringAfterLast('.', "").lowercase()
        if (ext != "html" && ext != "htm") return@withContext null
        ProjectFileResponse(bytes = file.readBytes(), contentType = "text/html; charset=utf-8")
    }

    override suspend fun readLocalFile(projectId: ProjectId, path: String): ProjectFileResponse? = withContext(Dispatchers.IO) {
        val file = resolveLocalFile(projectId, path, MAX_LOCAL_FILE_BYTES) ?: return@withContext null
        val previewType = previewContentType(file.name)
        val contentType = when {
            previewType.startsWith("image/") || previewType == "application/pdf" -> previewType
            else -> {
                val isBinary = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(file)?.fileType?.isBinary == true
                if (!isBinary) return@withContext null
                "application/octet-stream"
            }
        }
        ProjectFileResponse(bytes = file.readBytes(), contentType = contentType, fileName = file.name)
    }

    private companion object {
        private const val MAX_PREVIEW_FILE_BYTES = 20L * 1024 * 1024
        private const val MAX_LOCAL_IMAGE_BYTES = 16L * 1024 * 1024
        private const val MAX_LOCAL_HTML_BYTES = 2L * 1024 * 1024
        private const val MAX_LOCAL_FILE_BYTES = 50L * 1024 * 1024

        private fun previewContentType(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
            "html", "htm" -> "text/html; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            "js", "mjs" -> "application/javascript; charset=utf-8"
            "json" -> "application/json; charset=utf-8"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "avif" -> "image/avif"
            "bmp" -> "image/bmp"
            "ico" -> "image/x-icon"
            "pdf" -> "application/pdf"
            "txt", "md", "log", "csv" -> "text/plain; charset=utf-8"
            "xml" -> "application/xml; charset=utf-8"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            else -> "application/octet-stream"
        }
    }
}

internal class AgentDockRemoteApiProvider : RemoteApiProvider {
    override fun RemoteApiProvider.Sink.remoteApis() {
        remoteApi(remoteApiDescriptor<AgentDockRpcApi>()) { AgentDockRemoteApi() }
    }
}
