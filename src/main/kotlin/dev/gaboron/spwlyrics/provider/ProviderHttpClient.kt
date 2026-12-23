package dev.gaboron.spwlyrics.provider

import dev.gaboron.spwlyrics.diagnostics.PluginLog
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.zip.GZIPInputStream
import javax.net.ssl.SSLException

/** Carries HTTP status and parsed Retry-After delay so callers can apply polite backoff. */
internal class ProviderHttpStatusException(
    val statusCode: Int,
    val retryAfterMillis: Long? = null,
) : IllegalStateException("HTTP $statusCode")

internal fun parseRetryAfterMillis(
    headerValue: String?,
    nowEpochMillis: Long = System.currentTimeMillis(),
): Long? {
    val trimmed = headerValue?.trim()?.takeIf(String::isNotEmpty) ?: return null
    if (trimmed.all { it in '0'..'9' }) {
        val seconds = trimmed.toLongOrNull() ?: return Long.MAX_VALUE
        return if (seconds > Long.MAX_VALUE / 1_000L) Long.MAX_VALUE else seconds * 1_000L
    }
    if (trimmed.startsWith('-') && trimmed.length > 1 && trimmed.substring(1).all { it in '0'..'9' }) return null
    return runCatching {
        val targetEpochMillis = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME)
            .toInstant()
            .toEpochMilli()
        (targetEpochMillis - nowEpochMillis).coerceAtLeast(0L)
    }.getOrNull()
}

interface ProviderHttp {
    fun get(url: String, headers: Map<String, String> = emptyMap()): String
    fun getBytes(url: String, headers: Map<String, String> = emptyMap()): ByteArray =
        get(url, headers).toByteArray(StandardCharsets.ISO_8859_1)
    fun postJson(url: String, body: String, headers: Map<String, String> = emptyMap()): String
    fun postForm(url: String, values: Map<String, String>, headers: Map<String, String> = emptyMap()): String
}

class ProviderHttpClient(
    connectTimeout: Duration = Duration.ofSeconds(2),
    private val requestTimeout: Duration = Duration.ofSeconds(5),
) : ProviderHttp {
    private val connectTimeoutMs = connectTimeout.toTimeoutMillis()
    private val readTimeoutMs = requestTimeout.toTimeoutMillis()
    private val directHttpsFallback = DirectHttpsFallback(connectTimeoutMs, readTimeoutMs)

    override fun get(url: String, headers: Map<String, String>): String = try {
        send(url, "GET", null, null, headers)
    } catch (failure: Throwable) {
        if (!url.startsWith("https://") || !failure.hasTlsFailure()) throw failure
        runCatching { directHttpsFallback.get(url, headers) }.getOrElse { fallbackFailure ->
            failure.addSuppressed(fallbackFailure)
            throw failure
        }
    }

    override fun getBytes(url: String, headers: Map<String, String>): ByteArray {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("Provider request cancelled")
        val started = System.nanoTime()
        val connection = URI.create(url).toURL().openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.instanceFollowRedirects = true
            connection.useCaches = false
            connection.setRequestProperty("User-Agent", USER_AGENT)
            headers.forEach(connection::setRequestProperty)
            val status = connection.responseCode
            PluginLog.debug { "HTTP GET(bytes) 状态=$status 响应头耗时=${(System.nanoTime() - started) / 1_000_000}ms" }
            if (status !in 200..299) {
                throw ProviderHttpStatusException(
                    statusCode = status,
                    retryAfterMillis = parseRetryAfterMillis(connection.getHeaderField("Retry-After")),
                )
            }
            val rawStream = connection.inputStream
            val stream = if (connection.contentEncoding.equals("gzip", ignoreCase = true)) {
                GZIPInputStream(rawStream)
            } else {
                rawStream
            }
            return stream.use { it.readBytes() }
        } catch (failure: Exception) {
            PluginLog.taskFailure("HTTP GET(bytes) 请求失败", failure)
            throw failure
        } finally {
            connection.errorStream?.close()
            connection.disconnect()
        }
    }

    /** Credential-bearing requests must not forward their headers to a redirect destination. */
    @JvmName("getAuthenticated")
    internal fun getAuthenticated(url: String, headers: Map<String, String>): String = try {
        send(url, "GET", null, null, headers, followRedirects = false)
    } catch (failure: Throwable) {
        if (!url.startsWith("https://") || !failure.hasTlsFailure() || Thread.currentThread().isInterrupted) throw failure
        runCatching { directHttpsFallback.get(url, headers, followRedirects = false) }.getOrElse { fallbackFailure ->
            failure.addSuppressed(fallbackFailure)
            throw failure
        }
    }

    override fun postJson(url: String, body: String, headers: Map<String, String>): String {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        return try {
            send(url, "POST", "application/json; charset=utf-8", bytes, headers)
        } catch (failure: Throwable) {
            if (!url.startsWith("https://") || !failure.hasTlsFailure() || Thread.currentThread().isInterrupted) throw failure
            runCatching { directHttpsFallback.postJson(url, bytes, headers) }.getOrElse { fallbackFailure ->
                failure.addSuppressed(fallbackFailure)
                throw failure
            }
        }
    }

    override fun postForm(url: String, values: Map<String, String>, headers: Map<String, String>): String {
        val body = values.entries.joinToString("&") { (key, value) -> "${encode(key)}=${encode(value)}" }
        return send(
            url,
            "POST",
            "application/x-www-form-urlencoded; charset=utf-8",
            body.toByteArray(StandardCharsets.UTF_8),
            headers,
        )
    }

    private fun send(
        url: String,
        method: String,
        contentType: String?,
        body: ByteArray?,
        headers: Map<String, String>,
        followRedirects: Boolean = true,
    ): String {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("Provider request cancelled")
        val started = System.nanoTime()
        val connection = URI.create(url).toURL().openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.instanceFollowRedirects = followRedirects
            connection.useCaches = false
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.setRequestProperty("Accept-Encoding", "gzip")
            contentType?.let { connection.setRequestProperty("Content-Type", it) }
            headers.forEach(connection::setRequestProperty)
            if (body != null) {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }

            val status = connection.responseCode
            PluginLog.debug { "HTTP $method 状态=$status 响应头耗时=${(System.nanoTime() - started) / 1_000_000}ms" }
            if (status !in 200..299) {
                throw ProviderHttpStatusException(
                    statusCode = status,
                    retryAfterMillis = parseRetryAfterMillis(connection.getHeaderField("Retry-After")),
                )
            }
            val rawStream = connection.inputStream
            val stream = if (connection.contentEncoding.equals("gzip", ignoreCase = true)) {
                GZIPInputStream(rawStream)
            } else {
                rawStream
            }
            return stream.bufferedReader(responseCharset(connection.contentType)).use { it.readText() }
        } catch (failure: Exception) {
            PluginLog.taskFailure("HTTP $method 请求失败", failure)
            throw failure
        } finally {
            connection.errorStream?.close()
            connection.disconnect()
        }
    }

    companion object {
        const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 SPW-Lyrics/3.0.0"
        fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)

        private fun Duration.toTimeoutMillis(): Int = toMillis().coerceIn(1, Int.MAX_VALUE.toLong()).toInt()

        private fun responseCharset(contentType: String?) = contentType
            ?.let { Regex("charset=([^;\\s]+)", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1) }
            ?.let { runCatching { java.nio.charset.Charset.forName(it.trim('"')) }.getOrNull() }
            ?: StandardCharsets.UTF_8
    }
}

private fun Throwable.hasTlsFailure(): Boolean =
    generateSequence(this) { it.cause }.any { it is SSLException }
