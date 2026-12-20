package agentdock.ui

import agentdock.bridge.frontend.HTML_CSP
import agentdock.bridge.frontend.IMAGE_CSP
import agentdock.bridge.frontend.IMMUTABLE_IMAGE_CACHE
import agentdock.bridge.frontend.parseQueryParams
import agentdock.bridge.frontend.readHtmlResource
import agentdock.bridge.frontend.readImageResource
import agentdock.rpc.ProjectFileResponse
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.callback.CefCallback
import org.cef.handler.CefResourceHandler
import org.cef.handler.CefResourceHandlerAdapter
import org.cef.handler.CefResourceRequestHandlerAdapter
import org.cef.misc.IntRef
import org.cef.misc.StringRef
import org.cef.network.CefRequest
import org.cef.network.CefResponse
import java.net.URI

/** Serves the JCEF UI document and its `images/...` requests on `http://agentdock.localhost/` without a local server. */
internal class AgentDockJcefResources(
    private val project: Project,
    private val scope: CoroutineScope,
    private val htmlProvider: () -> ByteArray,
) : CefResourceRequestHandlerAdapter() {

    override fun getResourceHandler(browser: CefBrowser?, frame: CefFrame?, request: CefRequest?): CefResourceHandler? {
        val uri = runCatching { URI(request?.url ?: return null) }.getOrNull() ?: return null
        val path = uri.path.orEmpty()
        if (path == "/" || path.isEmpty()) {
            return JcefResourceHandler(ProjectFileResponse(htmlProvider(), "text/html; charset=utf-8"))
        }
        if (HTML_PATH.matches(path)) {
            val pathParam = parseQueryParams(uri.rawQuery)["path"]
            return JcefResourceHandler(
                scope = scope,
                cacheControl = "no-store",
                csp = HTML_CSP,
                loader = { readHtmlResource(project, pathParam) },
            )
        }
        val (kind, target) = IMAGE_PATH.matchEntire(path)?.destructured ?: return JcefResourceHandler()
        val pathParam = if (kind == "local") parseQueryParams(uri.rawQuery)["path"] else null
        return JcefResourceHandler(
            scope = scope,
            cacheControl = if (kind == "stored") IMMUTABLE_IMAGE_CACHE else "no-store",
            csp = IMAGE_CSP,
            loader = { readImageResource(project, kind, target, pathParam) },
        )
    }

    private companion object {
        private val IMAGE_PATH = Regex("/images/(stored|local)/(.+)")
        private val HTML_PATH = Regex("/html/local/.+")
    }
}

private class JcefResourceHandler(
    @Volatile private var resource: ProjectFileResponse? = null,
    private val scope: CoroutineScope? = null,
    private val cacheControl: String = "no-store",
    private val csp: String? = null,
    private val loader: (suspend () -> ProjectFileResponse?)? = null,
) : CefResourceHandlerAdapter() {

    private var offset = 0
    private var cancelled = false
    private var job: Job? = null

    override fun processRequest(request: CefRequest?, callback: CefCallback?): Boolean {
        if (callback == null) return false
        val load = loader ?: run { callback.Continue(); return true }
        job = scope!!.launch(Dispatchers.IO) {
            val loaded = runCatching { load() }.getOrNull()
            synchronized(this@JcefResourceHandler) {
                if (cancelled) return@launch
                resource = loaded
                runCatching { callback.Continue() }
            }
        }
        return true
    }

    override fun getResponseHeaders(response: CefResponse?, responseLength: IntRef?, redirectUrl: StringRef?) {
        if (response == null || responseLength == null) return
        val res = resource ?: run {
            response.status = 404
            response.statusText = "Not Found"
            response.mimeType = "text/plain"
            responseLength.set(0)
            return
        }
        response.status = 200
        response.statusText = "OK"
        response.mimeType = res.contentType.substringBefore(';').trim()
        response.setHeaderByName("Content-Type", res.contentType, true)
        response.setHeaderByName("X-Content-Type-Options", "nosniff", true)
        response.setHeaderByName("Cache-Control", cacheControl, true)
        csp?.let { response.setHeaderByName("Content-Security-Policy", it, true) }
        responseLength.set(res.bytes.size)
    }

    override fun readResponse(dataOut: ByteArray?, bytesToRead: Int, bytesRead: IntRef?, callback: CefCallback?): Boolean {
        val bytes = resource?.bytes
        if (dataOut == null || bytesRead == null || bytes == null || offset >= bytes.size) {
            bytesRead?.set(0)
            return false
        }
        val count = minOf(bytesToRead, bytes.size - offset)
        System.arraycopy(bytes, offset, dataOut, 0, count)
        offset += count
        bytesRead.set(count)
        return true
    }

    override fun cancel() {
        synchronized(this) {
            cancelled = true
            job?.cancel()
        }
    }
}
