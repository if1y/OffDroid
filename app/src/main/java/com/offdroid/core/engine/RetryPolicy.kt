package com.offdroid.core.engine

import java.io.IOException
import javax.net.ssl.SSLException
import kotlin.math.min
import kotlin.random.Random

object RetryPolicy {
    private const val BASE_MS = 1_000L
    private const val MAX_MS = 300_000L

    fun delayMs(attempt: Int, random: Random = Random.Default): Long {
        val exponent = min(attempt.coerceAtLeast(0), 8)
        val base = (BASE_MS shl exponent).coerceAtMost(MAX_MS)
        val jitter = 0.8 + random.nextDouble() * 0.4
        return (base * jitter).toLong().coerceIn(500L, MAX_MS)
    }

    fun isRetryable(error: Throwable): Boolean = when (error) {
        is com.offdroid.core.protocol.RestartDownloadException -> true
        is com.offdroid.core.protocol.LocalWriteException -> false
        is com.offdroid.core.store.StorageException -> false
        is com.offdroid.core.protocol.HttpStatusException -> {
            error.statusCode == 408 || error.statusCode == 429 || error.statusCode in 500..599
        }
        is SSLException -> false
        is IOException -> true
        else -> false
    }

    fun message(error: Throwable): String {
        val raw = error.message?.trim().orEmpty()
        return when (error) {
            is java.net.UnknownHostException -> "无法解析域名"
            is java.net.SocketTimeoutException -> "网络超时"
            is java.net.ConnectException -> "无法连接到服务器"
            is SSLException -> "HTTPS 证书校验失败"
            is com.offdroid.core.protocol.HttpStatusException -> when (error.statusCode) {
                401 -> "服务器要求身份验证（401）"
                403 -> "服务器拒绝访问（403）"
                404 -> "资源不存在（404）"
                else -> raw.ifEmpty { "HTTP ${error.statusCode}" }
            }
            is com.offdroid.core.store.StorageException -> raw.ifEmpty { "写入下载目录失败" }
            is com.offdroid.core.protocol.LocalWriteException -> raw.ifEmpty { "写入本地文件失败，可能空间不足" }
            else -> raw.ifEmpty { error.javaClass.simpleName }
        }
    }
}
