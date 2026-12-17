package com.offdroid.core.server

import com.offdroid.core.engine.DownloadEngine
import com.offdroid.core.engine.EngineException
import com.offdroid.core.model.EngineSettings
import com.offdroid.core.model.ScheduleWindow
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Response
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.security.MessageDigest

@Serializable
data class AddTaskRequest(
    val url: String,
    val fileName: String? = null,
)

@Serializable
data class UpdateSettingsRequest(
    val maxBps: Long? = null,
    val connectionsPerTask: Int? = null,
    val windows: List<ScheduleWindow>? = null,
)

@Serializable
data class ApiErrorBody(
    val code: String,
    val message: String,
)

@Serializable
data class ApiErrorEnvelope(
    val error: ApiErrorBody,
)

class WebServer(
    port: Int,
    private val engine: DownloadEngine,
    private val tokenProvider: () -> String,
    private val staticLoader: (String) -> ByteArray?,
    private val clock: () -> Long = System::currentTimeMillis,
) : NanoHTTPD(port) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val authLock = Any()
    private var authFailures = 0
    private var authWindowStart = 0L

    @Throws(IOException::class)
    fun startServer() {
        start(5_000, false)
    }

    fun stopServer() {
        runCatching { stop() }
    }

    override fun serve(session: IHTTPSession): Response {
        val method = session.method?.toString()?.uppercase() ?: ""
        val path = session.uri ?: "/"
        return try {
            val response = route(session, method, path)
            addSecurityHeaders(response)
        } catch (failure: HttpFailure) {
            jsonError(failure.status, failure.code, failure.detail)
        } catch (failure: EngineException) {
            jsonError(failure.httpStatus, failure.code, failure.message ?: "请求失败")
        } catch (error: Throwable) {
            jsonError(500, "internal_error", "服务器内部错误")
        }
    }

    private fun route(session: IHTTPSession, method: String, path: String): Response {
        if (method == "GET" && isStaticPath(path)) {
            return serveStatic(path)
        }
        if (!path.startsWith("/api/")) {
            throw HttpFailure(404, "not_found", "页面不存在")
        }
        if (!isAuthorized(session)) {
            throw HttpFailure(401, "unauthorized", "令牌无效")
        }

        if (method == "GET" && path == "/api/v1/state") {
            val snapshot = engine.snapshot.value.copy(nowEpochMs = clock())
            return jsonResponse(200, json.encodeToString(com.offdroid.core.model.EngineSnapshot.serializer(), snapshot))
        }

        if (method == "POST" && path == "/api/v1/tasks") {
            val body = readBody(session)
            val request = decode(AddTaskRequest.serializer(), body)
            val task = runBlocking { engine.addTask(request.url, request.fileName) }
            return jsonResponse(200, json.encodeToString(com.offdroid.core.model.TaskView.serializer(), task))
        }

        if ((method == "PATCH" || method == "POST") && path == "/api/v1/settings") {
            val body = readBody(session)
            val request = decode(UpdateSettingsRequest.serializer(), body)
            val current = engine.snapshot.value.settings
            val merged = current.copy(
                maxBps = request.maxBps ?: current.maxBps,
                connectionsPerTask = request.connectionsPerTask ?: current.connectionsPerTask,
                windows = request.windows ?: current.windows,
            )
            val snapshot = runBlocking { engine.updateSettings(merged) }
            return jsonResponse(200, json.encodeToString(com.offdroid.core.model.EngineSnapshot.serializer(), snapshot))
        }

        val action = taskActionPattern.matchEntire(path)
        if (action != null) {
            if (method != "POST") throw HttpFailure(405, "method_not_allowed", "请求方法不支持")
            val id = action.groupValues[1]
            val view = runBlocking {
                when (action.groupValues[2]) {
                    "pause" -> engine.pauseTask(id)
                    "resume" -> engine.resumeTask(id)
                    else -> engine.retryTask(id)
                }
            }
            return jsonResponse(200, json.encodeToString(com.offdroid.core.model.TaskView.serializer(), view))
        }

        val taskPath = taskPattern.matchEntire(path)
        if (taskPath != null) {
            if (method != "DELETE") throw HttpFailure(405, "method_not_allowed", "请求方法不支持")
            val id = taskPath.groupValues[1]
            val deleteFile = queryValue(session, "deleteFile")?.lowercase() in setOf("1", "true", "yes")
            runBlocking { engine.deleteTask(id, deleteFile) }
            return jsonResponse(200, "{\"ok\":true}")
        }

        throw HttpFailure(404, "not_found", "接口不存在")
    }

    private fun serveStatic(path: String): Response {
        val name = when (path) {
            "/", "/index.html" -> "index.html"
            "/app.css" -> "app.css"
            "/app.js" -> "app.js"
            "/favicon.ico" -> return textResponse(204, "No Content", "text/plain", "")
            else -> throw HttpFailure(404, "not_found", "页面不存在")
        }
        val bytes = staticLoader(name) ?: throw HttpFailure(404, "not_found", "页面不存在")
        val mime = when {
            name.endsWith(".html") -> "text/html; charset=utf-8"
            name.endsWith(".css") -> "text/css; charset=utf-8"
            else -> "application/javascript; charset=utf-8"
        }
        val response = textResponse(200, "OK", mime, String(bytes, Charsets.UTF_8), noStore = false)
        response.addHeader("Cache-Control", "no-cache")
        return response
    }

    private fun isStaticPath(path: String): Boolean =
        path == "/" || path == "/index.html" || path == "/app.css" || path == "/app.js" || path == "/favicon.ico"

    private fun isAuthorized(session: IHTTPSession): Boolean {
        val expected = tokenProvider().trim()
        if (expected.isEmpty()) return true

        val now = clock()
        synchronized(authLock) {
            if (now - authWindowStart > 60_000L) {
                authWindowStart = now
                authFailures = 0
            }
            if (authFailures >= 40) {
                throw HttpFailure(429, "too_many_attempts", "尝试次数过多，请稍后再试")
            }
        }
        val supplied = headerValue(session, "x-offdroid-token").orEmpty()
        val ok = supplied.isNotEmpty() && MessageDigest.isEqual(
            supplied.toByteArray(Charsets.UTF_8),
            expected.toByteArray(Charsets.UTF_8),
        )
        if (!ok) {
            synchronized(authLock) { authFailures += 1 }
        }
        return ok
    }

    private fun headerValue(session: IHTTPSession, name: String): String? {
        session.headers[name.lowercase()]?.let { return it }
        for ((key, value) in session.headers) {
            if (key.equals(name, ignoreCase = true)) return value
        }
        return null
    }

    private fun readBody(session: IHTTPSession): String {
        val length = headerValue(session, "content-length")?.trim()?.toLongOrNull() ?: 0L
        if (length > MAX_BODY_BYTES) {
            throw HttpFailure(413, "payload_too_large", "请求内容过大")
        }
        if (length <= 0L) return ""
        val bytes = ByteArray(length.toInt())
        var offset = 0
        val input = session.inputStream
        while (offset < bytes.size) {
            val read = input.read(bytes, offset, bytes.size - offset)
            if (read < 0) break
            offset += read
        }
        return String(bytes, 0, offset, Charsets.UTF_8)
    }

    private fun queryValue(session: IHTTPSession, key: String): String? {
        for ((name, values) in session.parameters) {
            if (name.equals(key, ignoreCase = true)) return values.firstOrNull()
        }
        return null
    }

    private fun <T> decode(serializer: kotlinx.serialization.KSerializer<T>, body: String): T {
        if (body.isBlank()) throw HttpFailure(400, "invalid_request", "请求内容为空")
        return try {
            json.decodeFromString(serializer, body)
        } catch (error: Throwable) {
            throw HttpFailure(400, "invalid_request", "请求内容格式不正确")
        }
    }

    private fun jsonResponse(status: Int, body: String): Response =
        textResponse(status, reasonOf(status), "application/json; charset=utf-8", body)

    private fun jsonError(status: Int, code: String, message: String): Response =
        jsonResponse(status, json.encodeToString(ApiErrorEnvelope.serializer(), ApiErrorEnvelope(ApiErrorBody(code, message))))

    private fun textResponse(
        status: Int,
        reason: String,
        mime: String,
        body: String,
        noStore: Boolean = true,
    ): Response {
        val response = NanoHTTPD.newFixedLengthResponse(SimpleStatus(status, reason), mime, body)
        if (noStore) response.addHeader("Cache-Control", "no-store")
        return response
    }

    private fun addSecurityHeaders(response: Response): Response {
        response.addHeader("X-Content-Type-Options", "nosniff")
        response.addHeader("X-Frame-Options", "DENY")
        response.addHeader("Referrer-Policy", "no-referrer")
        response.addHeader(
            "Content-Security-Policy",
            "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; " +
                "connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
        )
        return response
    }

    private fun reasonOf(status: Int): String = when (status) {
        200 -> "OK"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        409 -> "Conflict"
        413 -> "Payload Too Large"
        429 -> "Too Many Requests"
        500 -> "Internal Server Error"
        else -> "Error"
    }

    private class SimpleStatus(
        private val code: Int,
        private val text: String,
    ) : Response.IStatus {
        override fun getDescription(): String = "$code $text"
        override fun getRequestStatus(): Int = code
    }

    private class HttpFailure(
        val status: Int,
        val code: String,
        val detail: String,
    ) : Exception(detail)

    companion object {
        private const val MAX_BODY_BYTES = 16L * 1024L
        private val taskActionPattern = Regex("^/api/v1/tasks/([A-Za-z0-9-]+)/(pause|resume|retry)$")
        private val taskPattern = Regex("^/api/v1/tasks/([A-Za-z0-9-]+)$")
    }
}
