package dev.gaboron.spwlyrics.localapi

import dev.gaboron.spwlyrics.diagnostics.PluginLog
import kotlinx.serialization.encodeToString
import org.eclipse.jetty.http.HttpHeader
import org.eclipse.jetty.server.NetworkConnectionLimit
import org.eclipse.jetty.server.Handler
import org.eclipse.jetty.server.HttpConfiguration
import org.eclipse.jetty.server.HttpConnectionFactory
import org.eclipse.jetty.server.Request
import org.eclipse.jetty.server.Response
import org.eclipse.jetty.server.Server
import org.eclipse.jetty.server.ServerConnector
import org.eclipse.jetty.util.Callback
import org.eclipse.jetty.util.thread.QueuedThreadPool
import java.io.IOException
import java.net.BindException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Embedded Jetty 12 Core HTTP/SSE server bound strictly to 127.0.0.1.
 * Avoids jdk.httpserver because SPW's bundled jlink runtime omits that module.
 */
internal class LocalApiServer(
    initialConfig: LocalApiConfig,
    private val stateProvider: LocalApiStateProvider,
    initialTokenVersion: Long = 1L,
) : AutoCloseable {
    val port: Int = initialConfig.port

    private val hub = LocalApiHub(
        stateProvider = stateProvider,
        initialToken = initialConfig.token,
        initialTokenVersion = initialTokenVersion,
    )
    private val pollPending = AtomicBoolean(false)
    @Volatile private var closed = false
    @Volatile private var server: Server? = null
    @Volatile private var scheduler: ScheduledExecutorService? = null

    fun isRunning(): Boolean = !closed && server?.isRunning == true

    fun start(): LocalApiStatus {
        if (closed) return LocalApiStatus.Stopped
        val threadPool = QueuedThreadPool(MAX_SERVER_THREADS, MIN_SERVER_THREADS).apply {
            name = "spw-lyrics-localapi"
            isDaemon = true
            idleTimeout = 30_000
        }
        val jetty = Server(threadPool).apply {
            stopTimeout = 1_000L
            stopAtShutdown = false
        }
        val httpConfig = HttpConfiguration().apply {
            requestHeaderSize = MAX_HEADER_BYTES
            responseHeaderSize = MAX_HEADER_BYTES
            sendServerVersion = false
            sendDateHeader = false
            sendXPoweredBy = false
        }
        val connector = ServerConnector(jetty, HttpConnectionFactory(httpConfig)).apply {
            host = LOCAL_API_HOST
            port = this@LocalApiServer.port
            // Keep exclusive bind semantics on Windows so occupied ports surface explicitly.
            reuseAddress = false
            idleTimeout = IDLE_TIMEOUT_MS
            acceptQueueSize = 16
        }
        jetty.addConnector(connector)
        jetty.addBean(NetworkConnectionLimit(MAX_TCP_CONNECTIONS, jetty))
        jetty.handler = ApiHandler()

        return try {
            jetty.start()
            val monitor = Executors.newSingleThreadScheduledExecutor { task ->
                Thread(task, "spw-lyrics-localapi-hub").apply { isDaemon = true }
            }
            monitor.scheduleWithFixedDelay(::pollSafely, POLL_INTERVAL_MS, POLL_INTERVAL_MS, TimeUnit.MILLISECONDS)
            server = jetty
            scheduler = monitor
            LocalApiStatus.Running(LOCAL_API_HOST, port)
        } catch (failure: Throwable) {
            runCatching { jetty.stop() }
            runCatching { jetty.destroy() }
            classifyStartFailure(failure)
        }
    }

    fun updateToken(token: String, version: Long, disconnectExisting: Boolean = true) {
        hub.rotateToken(token, version, disconnectExisting)
    }

    internal fun currentTokenVersion(): Long = hub.currentTokenVersion()

    fun notifyStateChanged() {
        val activeScheduler = scheduler ?: return
        if (closed || hub.clientCount() == 0) return
        if (pollPending.compareAndSet(false, true)) {
            runCatching {
                activeScheduler.execute {
                    pollPending.set(false)
                    pollSafely()
                }
            }.onFailure {
                pollPending.set(false)
            }
        }
    }

    private fun pollSafely() {
        if (closed) return
        runCatching { hub.pollOnce() }.onFailure {
            PluginLog.taskFailure("本地歌词 API 状态同步失败", it)
        }
    }

    private fun classifyStartFailure(failure: Throwable): LocalApiStatus.Failed {
        val bindError = generateSequence(failure) { it.cause }.firstOrNull { it is BindException }
        return if (bindError != null) {
            LocalApiStatus.Failed(
                port = port,
                kind = LocalApiStatus.FailureKind.PORT_IN_USE,
                message = "端口 $port 已被其他程序占用，请在「本地歌词 API 设置」中更换端口。",
            )
        } else if (failure is IOException) {
            LocalApiStatus.Failed(
                port = port,
                kind = LocalApiStatus.FailureKind.BIND_FAILED,
                message = "无法在 $LOCAL_API_HOST:$port 启动本地接口，请更换端口后重试。",
            )
        } else {
            LocalApiStatus.Failed(
                port = port,
                kind = LocalApiStatus.FailureKind.INTERNAL_ERROR,
                message = "本地接口启动失败，请导出日志查看详情。",
            )
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        val activeScheduler = scheduler
        scheduler = null
        activeScheduler?.shutdownNow()
        hub.close("Server stopped")
        val activeServer = server
        server = null
        if (activeServer != null) {
            runCatching { activeServer.stop() }
            runCatching { activeServer.destroy() }
        }
    }

    private inner class ApiHandler : Handler.Abstract() {
        override fun handle(request: Request, response: Response, callback: Callback): Boolean {
            if (closed) {
                writeError(response, callback, 503, "service_unavailable", "Local API is shutting down.")
                return true
            }
            val headers = request.headers
            val hostValues = headers.getValuesList(HttpHeader.HOST)
            if (!LocalApiAuth.isValidHost(hostValues, port)) {
                writeError(response, callback, 403, "forbidden_host", "Host header must be $LOCAL_API_HOST:$port.")
                return true
            }
            // Reject non-GET methods (including CORS preflight OPTIONS) without emitting CORS headers.
            if (request.method != "GET") {
                response.headers.put(HttpHeader.ALLOW, "GET")
                writeError(response, callback, 405, "method_not_allowed", "Only GET requests are supported.")
                return true
            }
            // Reject query parameters to prevent passing tokens in URLs or logs.
            val rawQuery = request.httpURI.query
            if (!rawQuery.isNullOrEmpty()) {
                writeError(response, callback, 400, "bad_request", "Query parameters are not allowed; use Authorization header.")
                return true
            }
            val length = request.length
            if (length > MAX_GET_BODY_BYTES) {
                writeError(response, callback, 413, "payload_too_large", "GET requests must not contain a body.")
                return true
            }
            if (length > 0L || headers.contains(HttpHeader.TRANSFER_ENCODING)) {
                writeError(response, callback, 400, "bad_request", "GET requests must not contain a body.")
                return true
            }
            val authValues = headers.getValuesList(HttpHeader.AUTHORIZATION)
            val path = request.httpURI.path
            return when (path) {
                "/v1/current" -> {
                    if (!hub.authorize(authValues)) {
                        writeUnauthorized(response, callback)
                        return true
                    }
                    val bytes = hub.currentSnapshotBytes()
                    response.status = 200
                    applyCommonHeaders(response, "application/json; charset=utf-8", "no-store")
                    response.headers.put(HttpHeader.CONTENT_LENGTH, bytes.size.toLong())
                    response.write(true, ByteBuffer.wrap(bytes), callback)
                    true
                }
                "/v1/events" -> {
                    openEventStream(request, response, callback, authValues)
                    true
                }
                else -> {
                    if (!hub.authorize(authValues)) {
                        writeUnauthorized(response, callback)
                    } else {
                        writeError(response, callback, 404, "not_found", "Unknown endpoint.")
                    }
                    true
                }
            }
        }
    }

    private fun writeUnauthorized(response: Response, callback: Callback) {
        response.headers.put(HttpHeader.WWW_AUTHENTICATE, "Bearer realm=\"SPW Lyrics Local API\"")
        writeError(response, callback, 401, "unauthorized", "Missing or invalid Bearer token.")
    }

    private fun openEventStream(
        request: Request,
        response: Response,
        callback: Callback,
        authValues: List<String>,
    ) {
        val client = SseClient(response, callback)
        when (hub.subscribeAuthorized(authValues, client)) {
            LocalApiHub.SubscribeResult.Subscribed -> {
                request.addFailureListener { cause ->
                    hub.unsubscribe(client)
                    client.failFromTransport(cause)
                }
            }
            LocalApiHub.SubscribeResult.Unauthorized -> writeUnauthorized(response, callback)
            LocalApiHub.SubscribeResult.CapacityReached ->
                writeError(response, callback, 429, "too_many_connections", "Maximum SSE client limit reached.")
            LocalApiHub.SubscribeResult.Closed ->
                writeError(response, callback, 503, "service_unavailable", "Local API is shutting down.")
            // Client was registered and closed concurrently (e.g. token rotation); its close owns mainCallback.
            LocalApiHub.SubscribeResult.Aborted -> Unit
        }
    }

    private fun applyCommonHeaders(response: Response, contentType: String, cacheControl: String) {
        response.headers.put(HttpHeader.CONTENT_TYPE, contentType)
        response.headers.put(HttpHeader.CACHE_CONTROL, cacheControl)
        response.headers.put("X-Content-Type-Options", "nosniff")
        response.headers.put(HttpHeader.VARY, "Authorization")
    }

    private fun writeError(response: Response, callback: Callback, status: Int, code: String, message: String) {
        val body = LocalApiJson.encodeToString(LocalApiError(code, message)).toByteArray(StandardCharsets.UTF_8)
        response.status = status
        applyCommonHeaders(response, "application/json; charset=utf-8", "no-store")
        response.headers.put(HttpHeader.CONTENT_LENGTH, body.size.toLong())
        response.write(true, ByteBuffer.wrap(body), callback)
    }

    private inner class SseClient(
        private val response: Response,
        private val mainCallback: Callback,
    ) : SseClientSink {
        private val lock = Any()
        private val queue = SseBackpressureQueue()
        private val completed = AtomicBoolean(false)
        @Volatile private var headersPrepared = false
        private var writing = false
        private var writeStartedAtNanos = 0L
        private var closedClient = false
        private var closeReason: String? = null

        override fun enqueue(frame: SseFrame): Boolean {
            var overflowCloseReason: String? = null
            val next: SseFrame? = synchronized(lock) {
                if (closedClient) return false
                if (!queue.offer(frame, writing)) {
                    closedClient = true
                    closeReason = "Slow SSE client"
                    queue.clear()
                    overflowCloseReason = closeReason
                    null
                } else if (writing) {
                    return true
                } else {
                    val first = queue.poll() ?: return true
                    writing = true
                    writeStartedAtNanos = System.nanoTime()
                    first
                }
            }
            if (overflowCloseReason != null) {
                completeOnce(IOException(overflowCloseReason))
                return false
            }
            if (next != null) writeFrame(next)
            return true
        }

        override fun checkTimeout(nowNanos: Long): Boolean = synchronized(lock) {
            if (closedClient) return true
            writing && (nowNanos - writeStartedAtNanos) >= LocalApiHub.WRITE_TIMEOUT_NANOS
        }

        override fun close(reason: String) {
            val effectiveReason = synchronized(lock) {
                if (!closedClient) {
                    closedClient = true
                    closeReason = reason
                    queue.clear()
                }
                closeReason ?: reason
            }
            completeOnce(IOException(effectiveReason))
        }

        fun failFromTransport(cause: Throwable) {
            synchronized(lock) {
                closedClient = true
                queue.clear()
            }
            completeOnce(cause)
        }

        private fun writeFrame(frame: SseFrame) {
            if (completed.get()) return
            if (!headersPrepared) {
                headersPrepared = true
                response.status = 200
                applyCommonHeaders(response, "text/event-stream; charset=utf-8", "no-cache, no-store")
                response.headers.put(HttpHeader.CONNECTION, "keep-alive")
                response.headers.put("X-Accel-Buffering", "no")
            }
            response.write(false, ByteBuffer.wrap(frame.bytes), object : Callback {
                override fun succeeded() {
                    val next: SseFrame?
                    val pendingCloseReason: String?
                    synchronized(lock) {
                        writing = false
                        if (closedClient) {
                            next = null
                            pendingCloseReason = closeReason ?: "SSE stream closed"
                        } else {
                            pendingCloseReason = null
                            next = queue.poll()
                            if (next != null) {
                                writing = true
                                writeStartedAtNanos = System.nanoTime()
                            }
                        }
                    }
                    if (pendingCloseReason != null) {
                        completeOnce(IOException(pendingCloseReason))
                    } else if (next != null) {
                        writeFrame(next)
                    }
                }

                override fun failed(cause: Throwable) {
                    hub.unsubscribe(this@SseClient)
                    synchronized(lock) {
                        writing = false
                        closedClient = true
                        queue.clear()
                    }
                    completeOnce(cause)
                }
            })
        }

        private fun completeOnce(cause: Throwable) {
            if (completed.compareAndSet(false, true)) {
                mainCallback.failed(cause)
            }
        }
    }

    companion object {
        const val MAX_TCP_CONNECTIONS = 32
        const val MAX_SERVER_THREADS = 8
        const val MIN_SERVER_THREADS = 1
        const val MAX_HEADER_BYTES = 8 * 1024
        const val MAX_GET_BODY_BYTES = 4 * 1024L
        const val IDLE_TIMEOUT_MS = 60_000L
        const val POLL_INTERVAL_MS = 250L
    }
}
