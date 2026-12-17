package com.offdroid.core.protocol

import com.offdroid.core.util.FileNames
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.Closeable
import java.io.IOException
import java.net.URLDecoder
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

class HttpProtocol(
    private val client: OkHttpClient = defaultClient(),
) : ProtocolHandler {

    override suspend fun probe(url: String, validator: String?, control: CancelGroup): ResourceMeta {
        val first = probeOnce(url, validator, control)
        if (validator != null && first.ifRangeRejected) {
            return probeOnce(url, null, control).meta
        }
        return first.meta
    }

    private fun probeOnce(url: String, validator: String?, control: CancelGroup): ProbeResult {
        val builder = requestBuilder(url)
            .header("Range", "bytes=0-0")
            .get()
        if (validator != null) builder.header("If-Range", validator)

        val (response, registration) = execute(builder.build(), control)
        try {
            return when (response.code) {
                206 -> {
                    val range = parseContentRange(response.header("Content-Range"))
                    val total = range?.total
                    val meta = if (range != null && total != null && total >= 0L) {
                        ResourceMeta(
                            totalBytes = total,
                            acceptsRanges = true,
                            validator = validatorOf(response),
                            fileName = fileNameOf(response),
                        )
                    } else {
                        ResourceMeta(
                            totalBytes = -1L,
                            acceptsRanges = false,
                            validator = validatorOf(response),
                            fileName = fileNameOf(response),
                        )
                    }
                    ProbeResult(meta, ifRangeRejected = false)
                }

                200 -> {
                    val length = response.body?.contentLength()?.takeIf { it >= 0L } ?: -1L
                    ProbeResult(
                        ResourceMeta(
                            totalBytes = length,
                            acceptsRanges = false,
                            validator = validatorOf(response),
                            fileName = fileNameOf(response),
                        ),
                        ifRangeRejected = validator != null,
                    )
                }

                416 -> {
                    val plain = plainProbe(url, control)
                    ProbeResult(plain, ifRangeRejected = false)
                }

                else -> throw httpError(response)
            }
        } finally {
            runCatching { response.close() }
            runCatching { registration.close() }
        }
    }

    private fun plainProbe(url: String, control: CancelGroup): ResourceMeta {
        val request = requestBuilder(url)
            .get()
            .build()
        val (response, registration) = execute(request, control)
        try {
            return when (response.code) {
                200 -> ResourceMeta(
                    totalBytes = response.body?.contentLength()?.takeIf { it >= 0L } ?: -1L,
                    acceptsRanges = false,
                    validator = validatorOf(response),
                    fileName = fileNameOf(response),
                )

                206 -> {
                    val range = parseContentRange(response.header("Content-Range"))
                    ResourceMeta(
                        totalBytes = range?.total ?: -1L,
                        acceptsRanges = range?.total != null,
                        validator = validatorOf(response),
                        fileName = fileNameOf(response),
                    )
                }

                else -> throw httpError(response)
            }
        } finally {
            runCatching { response.close() }
            runCatching { registration.close() }
        }
    }

    override suspend fun openRange(
        url: String,
        start: Long,
        endInclusive: Long,
        validator: String?,
        control: CancelGroup,
    ): OpenedResource {
        val builder = requestBuilder(url)
            .header("Range", "bytes=$start-$endInclusive")
            .get()
        if (validator != null) builder.header("If-Range", validator)

        val (response, registration) = execute(builder.build(), control)
        try {
            when (response.code) {
                206 -> {
                    val range = parseContentRange(response.header("Content-Range"))
                        ?: throw RestartDownloadException("服务器返回了无法解析的 Content-Range")
                    if (range.start != start) {
                        throw RestartDownloadException("服务器返回了错误的分段起点")
                    }
                    val body = response.body ?: throw IOException("响应没有内容")
                    return OpenedResource(
                        input = body.byteStream(),
                        totalBytes = range.total ?: -1L,
                        rangeStart = range.start,
                        rangeEnd = range.end,
                        validator = validatorOf(response),
                        fileName = fileNameOf(response),
                        rangeAccepted = true,
                        onClose = {
                            runCatching { response.close() }
                            runCatching { registration.close() }
                        },
                    )
                }

                200 -> throw RestartDownloadException("服务器忽略了 Range 请求")
                416 -> throw RestartDownloadException("请求的范围无效")
                else -> throw httpError(response)
            }
        } catch (t: Throwable) {
            runCatching { response.close() }
            runCatching { registration.close() }
            throw t
        }
    }

    override suspend fun openStream(url: String, control: CancelGroup): OpenedResource {
        val request = requestBuilder(url)
            .get()
            .build()
        val (response, registration) = execute(request, control)
        try {
            if (response.code != 200) throw httpError(response)
            val body = response.body ?: throw IOException("响应没有内容")
            val length = body.contentLength()
            return OpenedResource(
                input = body.byteStream(),
                totalBytes = if (length >= 0L) length else -1L,
                rangeStart = 0L,
                rangeEnd = if (length > 0L) length - 1L else -1L,
                validator = validatorOf(response),
                fileName = fileNameOf(response),
                rangeAccepted = false,
                onClose = {
                    runCatching { response.close() }
                    runCatching { registration.close() }
                },
            )
        } catch (t: Throwable) {
            runCatching { response.close() }
            runCatching { registration.close() }
            throw t
        }
    }

    private fun requestBuilder(url: String): Request.Builder {
        val parsed = url.toHttpUrlOrNull()
        val hasCredentials = parsed != null && (parsed.username.isNotEmpty() || parsed.password.isNotEmpty())
        val cleanUrl = if (hasCredentials) {
            parsed!!.newBuilder().username("").password("").build()
        } else {
            parsed
        }

        val builder = Request.Builder()
        if (cleanUrl != null) {
            builder.url(cleanUrl)
        } else {
            builder.url(url)
        }
        builder.header("User-Agent", USER_AGENT)
        builder.header("Accept-Encoding", "identity")
        if (hasCredentials) {
            builder.header(
                "Authorization",
                Credentials.basic(parsed!!.username, parsed.password, StandardCharsets.UTF_8),
            )
        }
        return builder
    }

    private fun execute(request: Request, control: CancelGroup): Pair<Response, Closeable> {
        val call = client.newCall(request)
        val registration = control.register { call.cancel() }
        try {
            val response = call.execute()
            return response to registration
        } catch (t: Throwable) {
            runCatching { registration.close() }
            throw t
        }
    }

    private fun httpError(response: Response): HttpStatusException {
        val retryAfterSeconds = response.header("Retry-After")?.trim()?.toLongOrNull()
        return HttpStatusException(
            statusCode = response.code,
            message = "服务器返回 HTTP ${response.code}",
            retryAfterMs = retryAfterSeconds?.takeIf { it > 0L }?.times(1000L),
        )
    }

    private fun validatorOf(response: Response): String? =
        response.header("ETag") ?: response.header("Last-Modified")

    private fun fileNameOf(response: Response): String? {
        val disposition = response.header("Content-Disposition") ?: return null
        val raw = parseDisposition(disposition) ?: return null
        return FileNames.sanitize(raw)
    }

    private fun parseDisposition(header: String): String? {
        val extended = Regex("filename\\*\\s*=\\s*([^']*)'[^']*'([^;]+)", RegexOption.IGNORE_CASE)
            .find(header)
        if (extended != null) {
            val charsetName = extended.groupValues[1].trim().ifEmpty { "UTF-8" }
            val value = extended.groupValues[2].trim().trim('"')
            val decoded = decodePercent(value, charsetName)
            if (decoded.isNotBlank()) return decoded
        }
        val quoted = Regex("filename\\s*=\\s*\"([^\"]*)\"", RegexOption.IGNORE_CASE).find(header)
        if (quoted != null) {
            val decoded = decodePercent(quoted.groupValues[1], "UTF-8")
            if (decoded.isNotBlank()) return decoded
        }
        val plain = Regex("filename\\s*=\\s*([^;]+)", RegexOption.IGNORE_CASE).find(header)
        if (plain != null) {
            val value = plain.groupValues[1].trim().trim('"')
            val decoded = decodePercent(value, "UTF-8")
            if (decoded.isNotBlank()) return decoded
        }
        return null
    }

    private fun decodePercent(value: String, charsetName: String): String {
        val charset: Charset = runCatching { Charset.forName(charsetName) }.getOrDefault(StandardCharsets.UTF_8)
        return runCatching { URLDecoder.decode(value.replace("+", "%2B"), charset.name()) }
            .getOrDefault(value)
    }

    private data class ContentRange(val start: Long, val end: Long, val total: Long?)

    private fun parseContentRange(header: String?): ContentRange? {
        if (header == null) return null
        val match = Regex("bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)", RegexOption.IGNORE_CASE).find(header) ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        val total = match.groupValues[3].takeIf { it != "*" }?.toLongOrNull()
        return ContentRange(start, end, total)
    }

    private data class ProbeResult(
        val meta: ResourceMeta,
        val ifRangeRejected: Boolean,
    )

    companion object {
        private const val USER_AGENT = "OffDroid/1.0"

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }
}
