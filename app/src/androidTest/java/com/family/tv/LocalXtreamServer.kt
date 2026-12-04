package com.family.tv

import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal class LocalXtreamServer(
    private val expectedUser: String? = null,
    private val expectedPass: String? = null,
    private val responseOverride: ((action: String?, queryParams: Map<String, String>) -> HttpResponse?)? = null,
) : AutoCloseable {

    data class HttpResponse(
        val statusCode: Int = 200,
        val statusText: String = "OK",
        val body: String,
        val contentType: String = "application/json; charset=utf-8",
        val delayMs: Long = 0L,
    )

    private val serverSocket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
    private val running = AtomicBoolean(true)
    private val stateLock = ReentrantLock()
    private val stateChanged = stateLock.newCondition()
    private var inFlightCount = 0
    private var totalCompleted = 0
    private val completedActions = ArrayList<String?>()
    private val recordedErrors = CopyOnWriteArrayList<Throwable>()
    private val workers = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "LocalXtreamServer-Worker").apply { isDaemon = true }
    }

    val port: Int get() = serverSocket.localPort
    val host: String get() = "127.0.0.1:$port"
    val baseUrl: String get() = "http://127.0.0.1:$port"

    private val acceptThread = Thread(::serveLoop, "LocalXtreamServer-Accept").apply {
        isDaemon = true
        start()
    }

    fun completedCount(action: String?): Int = stateLock.withLock {
        completedActions.count { it == action }
    }

    fun totalCompletedCount(): Int = stateLock.withLock {
        totalCompleted
    }

    fun recordedActions(): List<String?> = stateLock.withLock {
        completedActions.toList()
    }

    fun fixtureErrors(): List<Throwable> = recordedErrors.toList()

    fun throwIfFixtureErrors() {
        val first = recordedErrors.firstOrNull() ?: return
        throw AssertionError("LocalXtreamServer recorded ${recordedErrors.size} fixture error(s): ${first.message}", first)
    }

    fun awaitIdle(timeoutMs: Long = 5_000L): Boolean = awaitState(timeoutMs) {
        inFlightCount == 0
    }

    fun awaitActionCompleted(action: String?, minCount: Int = 1, timeoutMs: Long = 5_000L): Boolean =
        awaitState(timeoutMs) {
            completedActions.count { it == action } >= minCount
        }

    fun awaitTotalCompleted(minCount: Int, timeoutMs: Long = 5_000L): Boolean =
        awaitState(timeoutMs) {
            totalCompleted >= minCount
        }

    private fun awaitState(timeoutMs: Long, predicate: () -> Boolean): Boolean {
        var remainingNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        stateLock.withLock {
            while (!predicate()) {
                if (remainingNanos <= 0L) return false
                remainingNanos = stateChanged.awaitNanos(remainingNanos)
            }
            return true
        }
    }

    private fun serveLoop() {
        while (running.get()) {
            val socket = try {
                serverSocket.accept()
            } catch (_: SocketException) {
                break
            } catch (_: Throwable) {
                break
            }
            if (!running.get()) {
                runCatching { socket.close() }.fold(onSuccess = {}, onFailure = {})
                break
            }
            stateLock.withLock {
                inFlightCount++
            }
            runCatching {
                workers.execute { handleClient(socket) }
            }.onFailure {
                stateLock.withLock {
                    inFlightCount = (inFlightCount - 1).coerceAtLeast(0)
                    stateChanged.signalAll()
                }
                runCatching { socket.close() }.fold(onSuccess = {}, onFailure = {})
            }
        }
    }

    private fun handleClient(socket: Socket) {
        var requestParsed = false
        var completedAction: String? = null
        try {
            socket.use { client ->
                client.soTimeout = 3_000
                val reader = BufferedReader(InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8))
                val requestLine = reader.readLine().orEmpty()
                val target = requestLine.split(" ").getOrNull(1).orEmpty()
                while (true) {
                    val line = reader.readLine()
                    if (line.isNullOrEmpty()) break
                }

                val path = target.substringBefore('?')
                val rawQuery = target.substringAfter('?', "")
                val queryParams = parseQuery(rawQuery)
                if (path == "/player_api.php") {
                    completedAction = queryParams["action"]?.takeIf { it.isNotEmpty() }
                    requestParsed = true
                }
                val response = buildResponse(path, queryParams)

                if (response.delayMs > 0L) {
                    Thread.sleep(response.delayMs)
                }

                val bodyBytes = response.body.toByteArray(StandardCharsets.UTF_8)
                val headers = buildString {
                    append("HTTP/1.1 ${response.statusCode} ${response.statusText}\r\n")
                    append("Content-Type: ${response.contentType}\r\n")
                    append("Content-Length: ${bodyBytes.size}\r\n")
                    append("Connection: close\r\n\r\n")
                }
                val out = client.getOutputStream()
                out.write(headers.toByteArray(StandardCharsets.US_ASCII))
                out.write(bodyBytes)
                out.flush()
            }
        } catch (t: Throwable) {
            if (running.get() && t !is IOException && t !is InterruptedException) {
                recordedErrors.add(t)
            }
        } finally {
            stateLock.withLock {
                if (requestParsed) {
                    completedActions.add(completedAction)
                    totalCompleted++
                }
                inFlightCount = (inFlightCount - 1).coerceAtLeast(0)
                stateChanged.signalAll()
            }
        }
    }

    private fun buildResponse(path: String, queryParams: Map<String, String>): HttpResponse {
        if (path != "/player_api.php") {
            return HttpResponse(statusCode = 404, statusText = "Not Found", body = "")
        }

        val action = queryParams["action"]?.takeIf { it.isNotEmpty() }
        responseOverride?.invoke(action, queryParams)?.let { return it }

        val user = queryParams["username"]
        val pass = queryParams["password"]
        if ((expectedUser != null && user != expectedUser) ||
            (expectedPass != null && pass != expectedPass)
        ) {
            return HttpResponse(body = """{"user_info":{"auth":0,"status":"Invalid"}}""")
        }

        val body = when (action) {
            null -> AUTH_OK_JSON
            "get_live_categories" -> LIVE_CATEGORIES_JSON
            "get_live_streams" -> LIVE_STREAMS_JSON
            "get_vod_categories" -> VOD_CATEGORIES_JSON
            "get_vod_streams" -> VOD_STREAMS_JSON
            "get_series_categories" -> SERIES_CATEGORIES_JSON
            "get_series" -> SERIES_JSON
            "get_series_info" -> SERIES_INFO_JSON
            else -> return HttpResponse(statusCode = 404, statusText = "Not Found", body = "")
        }
        return HttpResponse(body = body)
    }

    private fun parseQuery(rawQuery: String): Map<String, String> {
        if (rawQuery.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val key = if (eq >= 0) pair.substring(0, eq) else pair
            val value = if (eq >= 0) pair.substring(eq + 1) else ""
            out[decodeComponent(key)] = decodeComponent(value)
        }
        return out
    }

    private fun decodeComponent(raw: String): String =
        runCatching { URLDecoder.decode(raw, StandardCharsets.UTF_8.name()) }.getOrDefault(raw)

    override fun close() {
        running.set(false)
        runCatching { serverSocket.close() }.fold(onSuccess = {}, onFailure = {})
        workers.shutdownNow()
        runCatching { acceptThread.join(1_000) }.fold(onSuccess = {}, onFailure = {})
        runCatching { workers.awaitTermination(1_000, TimeUnit.MILLISECONDS) }.fold(onSuccess = {}, onFailure = {})
    }

    companion object {
        const val LIVE_STREAM_ID = "101"
        const val VOD_STREAM_ID = "202"
        const val VOD_EXTENSION = "mkv"
        const val SERIES_ID = 303
        const val EPISODE_ID = "404"
        const val EPISODE_EXTENSION = "mp4"

        const val AUTH_OK_JSON = """{"user_info":{"auth":1,"status":"Active"}}"""

        const val LIVE_CATEGORIES_JSON =
            """[{"category_id":"10","category_name":"News"}]"""

        const val LIVE_STREAMS_JSON =
            """[{"stream_id":101,"name":"Local News HD","category_id":"10","stream_icon":"/icons/news.png","epg_channel_id":"news.hd"}]"""

        const val VOD_CATEGORIES_JSON =
            """[{"category_id":"20","category_name":"Sci-Fi"}]"""

        const val VOD_STREAMS_JSON =
            """[{"stream_id":202,"name":"Orbit Run","category_id":"20","container_extension":"mkv","stream_icon":"/icons/orbit.png"}]"""

        const val SERIES_CATEGORIES_JSON =
            """[{"category_id":"30","category_name":"Drama"}]"""

        const val SERIES_JSON =
            """[{"series_id":303,"name":"Station Nine","category_id":"30","cover":"/icons/station.png"}]"""

        const val SERIES_INFO_JSON =
            """{"info":{"plot":"Synthetic series plot","releaseDate":"2024-05-01","rating":"8.4","episode_run_time":"45","genre":"Drama"},"episodes":{"1":[{"id":"404","episode_num":1,"title":"Pilot","container_extension":"mp4"}]}}"""
    }
}
