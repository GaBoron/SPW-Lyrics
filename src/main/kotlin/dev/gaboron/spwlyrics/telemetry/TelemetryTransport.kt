package dev.gaboron.spwlyrics.telemetry

import java.net.URI
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.thread

/** SPW's trimmed JVM ships HTTPS in java.base, without java.net.http. */
internal open class TelemetryTransport(
    private val baseUrl: String = DEFAULT_BASE_URL,
) {
    private val request = AtomicReference<HttpsURLConnection?>()

    fun busy(): Boolean = request.get() != null

    fun cancel() {
        val active = request.getAndSet(null) ?: return
        // disconnect may wait on a socket lock; revocation must never block EDT.
        runCatching {
            thread(isDaemon = true, name = "spw-lyrics-telemetry-cancel") { runCatching { active.disconnect() } }
        }
    }

    open fun post(path: String, json: String, permitted: () -> Boolean, done: (Int, Long) -> Unit) {
        runCatching {
            val target = URI.create("$baseUrl/v1/$path")
            val connection = target.toURL().openConnection() as HttpsURLConnection
            if (!request.compareAndSet(null, connection)) return done(0, 0)
            try {
                thread(isDaemon = true, name = "spw-lyrics-telemetry-https") {
                    val result = try {
                        runCatching { send(connection, json, permitted) }.getOrNull()
                    } finally {
                        request.compareAndSet(connection, null)
                        runCatching { connection.disconnect() }
                    }
                    done(result?.first ?: 0, result?.second ?: 3600)
                }
            } catch (failure: Throwable) {
                request.compareAndSet(connection, null)
                throw failure
            }
        }.onFailure { done(0, 0) }
    }

    private fun send(connection: HttpsURLConnection, json: String, permitted: () -> Boolean): Pair<Int, Long>? {
        val bytes = json.toByteArray()
        with(connection) {
            connectTimeout = 4000
            readTimeout = 8000
            instanceFollowRedirects = false
            useCaches = false
            doOutput = true
            requestMethod = "POST"
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setFixedLengthStreamingMode(bytes.size)
            if (request.get() !== this || !permitted()) return null
            outputStream.use {
                if (request.get() !== connection || !permitted()) return null
                it.write(bytes)
            }
            return responseCode to getHeaderFieldLong("Retry-After", 3600)
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://spw-telemetry-ingest.spw-telemetry.workers.dev"
    }
}
