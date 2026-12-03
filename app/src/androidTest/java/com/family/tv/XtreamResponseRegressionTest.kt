package com.family.tv

import com.family.tv.data.Section
import com.family.tv.data.XtreamClient
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class XtreamResponseRegressionTest {

    private companion object {
        const val TEST_USER = "testUser"
        const val TEST_PASS = "testPass"

        val REQUIRED_ACTIONS = listOf(
            "get_live_categories",
            "get_live_streams",
            "get_vod_categories",
            "get_vod_streams",
            "get_series_categories",
            "get_series",
        )
    }

    private fun defaultFixtureBody(action: String?): String = when (action) {
        null -> LocalXtreamServer.AUTH_OK_JSON
        "get_live_categories" -> LocalXtreamServer.LIVE_CATEGORIES_JSON
        "get_live_streams" -> LocalXtreamServer.LIVE_STREAMS_JSON
        "get_vod_categories" -> LocalXtreamServer.VOD_CATEGORIES_JSON
        "get_vod_streams" -> LocalXtreamServer.VOD_STREAMS_JSON
        "get_series_categories" -> LocalXtreamServer.SERIES_CATEGORIES_JSON
        "get_series" -> LocalXtreamServer.SERIES_JSON
        else -> error("Unexpected Xtream action: $action")
    }

    private inline fun <T> withSyntheticHttpClient(
        crossinline responder: (action: String?) -> String,
        block: (OkHttpClient) -> T,
    ): T {
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val action = req.url.queryParameter("action")?.takeIf { it.isNotEmpty() }
                val body = responder(action)
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
                    .build()
            }
            .build()
        return try {
            block(http)
        } finally {
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }

    @Test
    fun xtreamClient_protocolRelativeImages_inheritNormalizedBaseSchemeForHttpAndHttps() {
        val liveStreamsJson =
            """[{"stream_id":101,"name":"Local News HD","category_id":"10","stream_icon":"//cdn.example.test/live/news.png","epg_channel_id":"news.hd"}]"""
        val vodStreamsJson =
            """[{"stream_id":202,"name":"Orbit Run","category_id":"20","container_extension":"mkv","stream_icon":"//cdn.example.test/vod/orbit.png"}]"""
        val seriesJson =
            """[{"series_id":303,"name":"Station Nine","category_id":"30","cover":"//cdn.example.test/series/station.png"}]"""

        val hostCases = listOf(
            "https://xtream.example.test:8443" to "https",
            "HTTPS://xtream.example.test/ignored" to "https",
            "http://xtream.example.test:8080" to "http",
            "HTTP://xtream.example.test/ignored" to "http",
            "xtream.example.test:8080" to "http",
        )

        for ((rawHost, expectedScheme) in hostCases) {
            withSyntheticHttpClient(
                responder = { action ->
                    when (action) {
                        "get_live_streams" -> liveStreamsJson
                        "get_vod_streams" -> vodStreamsJson
                        "get_series" -> seriesJson
                        else -> defaultFixtureBody(action)
                    }
                },
            ) { http ->
                val client = XtreamClient(http, rawHost, TEST_USER, TEST_PASS)
                val channels = runBlocking { client.loadAll() }

                val live = channels.firstOrNull { it.section == Section.LIVE }
                val movie = channels.firstOrNull { it.section == Section.MOVIES }
                val series = channels.firstOrNull { it.section == Section.SERIES }
                assertNotNull("Expected live channel for host '$rawHost'", live)
                assertNotNull("Expected movie channel for host '$rawHost'", movie)
                assertNotNull("Expected series entry for host '$rawHost'", series)

                assertEquals(
                    "Live protocol-relative logo must inherit '$expectedScheme' for host '$rawHost'",
                    "$expectedScheme://cdn.example.test/live/news.png",
                    live!!.logo,
                )
                assertEquals(
                    "Movie protocol-relative logo must inherit '$expectedScheme' for host '$rawHost'",
                    "$expectedScheme://cdn.example.test/vod/orbit.png",
                    movie!!.logo,
                )
                assertEquals(
                    "Series protocol-relative logo must inherit '$expectedScheme' for host '$rawHost'",
                    "$expectedScheme://cdn.example.test/series/station.png",
                    series!!.logo,
                )
            }
        }
    }

    @Test
    fun xtreamClient_mixedAndUppercaseAbsoluteImageUrls_preserveSchemeAuthorityAndPath() {
        val liveStreamsJson = """
            [
                {"stream_id":101,"name":"Live Upper Http","category_id":"10","stream_icon":"HTTP://img.example.test:8080/live/ch1.png"},
                {"stream_id":102,"name":"Live Mixed Https","category_id":"10","stream_icon":"HtTpS://media.example.test/live/ch2.png"}
            ]
        """.trimIndent()
        val vodStreamsJson = """
            [
                {"stream_id":201,"name":"Movie Upper Https","category_id":"20","container_extension":"mkv","stream_icon":"HTTPS://cdn.example.test:8443/vod/m1.png"},
                {"stream_id":202,"name":"Movie Mixed Http","category_id":"20","container_extension":"mp4","stream_icon":"HtTp://img.example.test/vod/m2.png"}
            ]
        """.trimIndent()
        val seriesJson = """
            [
                {"series_id":301,"name":"Series Mixed Https","category_id":"30","cover":"HtTpS://art.example.test:9443/series/s1.png"},
                {"series_id":302,"name":"Series Upper Http","category_id":"30","cover":"HTTP://art.example.test/series/s2.png"}
            ]
        """.trimIndent()

        data class ExpectedLogo(
            val section: Section,
            val name: String,
            val scheme: String,
            val host: String,
            val port: Int,
            val path: String,
        )

        val expectedLogos = listOf(
            ExpectedLogo(Section.LIVE, "Live Upper Http", "http", "img.example.test", 8080, "/live/ch1.png"),
            ExpectedLogo(Section.LIVE, "Live Mixed Https", "https", "media.example.test", 443, "/live/ch2.png"),
            ExpectedLogo(Section.MOVIES, "Movie Upper Https", "https", "cdn.example.test", 8443, "/vod/m1.png"),
            ExpectedLogo(Section.MOVIES, "Movie Mixed Http", "http", "img.example.test", 80, "/vod/m2.png"),
            ExpectedLogo(Section.SERIES, "Series Mixed Https", "https", "art.example.test", 9443, "/series/s1.png"),
            ExpectedLogo(Section.SERIES, "Series Upper Http", "http", "art.example.test", 80, "/series/s2.png"),
        )

        withSyntheticHttpClient(
            responder = { action ->
                when (action) {
                    "get_live_streams" -> liveStreamsJson
                    "get_vod_streams" -> vodStreamsJson
                    "get_series" -> seriesJson
                    else -> defaultFixtureBody(action)
                }
            },
        ) { http ->
            val client = XtreamClient(http, "https://xtream.example.test:7443", TEST_USER, TEST_PASS)
            val channels = runBlocking { client.loadAll() }

            for (expected in expectedLogos) {
                val item = channels.firstOrNull { it.section == expected.section && it.name == expected.name }
                assertNotNull("Expected channel '${expected.name}' in ${expected.section}", item)
                val logo = item!!.logo
                assertNotNull("Expected non-null logo for '${expected.name}'", logo)
                assertFalse(
                    "Logo for '${expected.name}' must not be prefixed with base host, got '$logo'",
                    logo!!.contains("xtream.example.test", ignoreCase = true),
                )

                val parsed = logo.toHttpUrl()
                assertEquals("Scheme mismatch for '${expected.name}'", expected.scheme, parsed.scheme)
                assertEquals("Host mismatch for '${expected.name}'", expected.host, parsed.host)
                assertEquals("Port mismatch for '${expected.name}'", expected.port, parsed.port)
                assertEquals("Path mismatch for '${expected.name}'", expected.path, parsed.encodedPath)
            }
        }
    }

    @Test
    fun xtreamClient_requiredEndpoints_rejectNonArray200BodiesInsteadOfReturningPartialCatalog() {
        val nonArrayPayloads = listOf(
            "empty object" to "{}",
            "error object" to """{"error":"upstream_failure","message":"catalog unavailable"}""",
            "json null" to "null",
            "json string" to "\"unexpected string\"",
            "invalid body" to "<html><body>Upstream Error</body></html>",
        )

        for (badAction in REQUIRED_ACTIONS) {
            for ((label, payload) in nonArrayPayloads) {
                val requestedActions = CopyOnWriteArrayList<String?>()
                withSyntheticHttpClient(
                    responder = { action ->
                        requestedActions.add(action)
                        if (action == badAction) payload else defaultFixtureBody(action)
                    },
                ) { http ->
                    val client = XtreamClient(http, "https://xtream.example.test", TEST_USER, TEST_PASS)
                    var thrown: Throwable? = null
                    try {
                        runBlocking { client.loadAll() }
                    } catch (t: Throwable) {
                        if (t is AssertionError) throw t
                        thrown = t
                    }

                    assertTrue(
                        "Expected authenticate request before '$badAction' ($label)",
                        requestedActions.contains(null),
                    )
                    assertTrue(
                        "Expected '$badAction' to be requested for $label payload",
                        requestedActions.contains(badAction),
                    )
                    assertNotNull(
                        "Expected loadAll() to fail for action='$badAction' with $label body '$payload'",
                        thrown,
                    )
                }
            }
        }
    }

    @Test
    fun xtreamClient_requiredEndpoints_allowValidEmptyArrays() {
        val requestedActions = CopyOnWriteArrayList<String?>()
        withSyntheticHttpClient(
            responder = { action ->
                requestedActions.add(action)
                if (action == null) LocalXtreamServer.AUTH_OK_JSON else "[]"
            },
        ) { http ->
            val client = XtreamClient(http, "https://xtream.example.test", TEST_USER, TEST_PASS)
            val channels = runBlocking { client.loadAll() }

            assertTrue("Expected empty catalog when all required endpoints return []", channels.isEmpty())
            assertTrue("Expected authenticate request", requestedActions.contains(null))
            for (action in REQUIRED_ACTIONS) {
                assertTrue("Expected required endpoint '$action' to be requested", requestedActions.contains(action))
            }
        }
    }

    @Test
    fun xtreamClient_requiredEndpoints_rejectMalformedArrayElementsWithoutLeakingPayload() {
        val sentinel = "SYNTHETIC_PRIVACY_SENTINEL_TOKEN_9F2A"

        fun validFirstObject(action: String): String = when (action) {
            "get_live_categories" -> """{"category_id":"10","category_name":"News"}"""
            "get_live_streams" -> """{"stream_id":101,"name":"Local News HD","category_id":"10","stream_icon":"/icons/news.png","epg_channel_id":"news.hd"}"""
            "get_vod_categories" -> """{"category_id":"20","category_name":"Sci-Fi"}"""
            "get_vod_streams" -> """{"stream_id":202,"name":"Orbit Run","category_id":"20","container_extension":"mkv","stream_icon":"/icons/orbit.png"}"""
            "get_series_categories" -> """{"category_id":"30","category_name":"Drama"}"""
            "get_series" -> """{"series_id":303,"name":"Station Nine","category_id":"30","cover":"/icons/station.png"}"""
            else -> error("Unexpected action: $action")
        }

        for (badAction in REQUIRED_ACTIONS) {
            val malformedPayloads = listOf(
                "string-only array" to """["$sentinel"]""",
                "valid-object-then-string array" to """[${validFirstObject(badAction)},"$sentinel"]""",
                "null element array" to "[null]",
                "number element array" to "[12345]",
                "boolean element array" to "[true]",
                "error object root with sentinel" to """{"error":"$sentinel"}""",
                "invalid root body with sentinel" to "<html><body>$sentinel</body></html>",
            )

            for ((label, payload) in malformedPayloads) {
                val requestedActions = CopyOnWriteArrayList<String?>()
                withSyntheticHttpClient(
                    responder = { action ->
                        requestedActions.add(action)
                        if (action == badAction) payload else defaultFixtureBody(action)
                    },
                ) { http ->
                    val client = XtreamClient(http, "https://xtream.example.test", TEST_USER, TEST_PASS)
                    var thrown: Throwable? = null
                    try {
                        runBlocking { client.loadAll() }
                    } catch (t: Throwable) {
                        if (t is AssertionError) throw t
                        thrown = t
                    }

                    assertTrue(
                        "Expected authenticate request before '$badAction' ($label)",
                        requestedActions.contains(null),
                    )
                    assertTrue(
                        "Expected '$badAction' to be requested for $label payload",
                        requestedActions.contains(badAction),
                    )
                    assertNotNull(
                        "Expected loadAll() to fail for action='$badAction' ($label)",
                        thrown,
                    )
                    assertFalse(
                        "Failure details for action='$badAction' ($label) must not leak synthetic sentinel",
                        thrown!!.stackTraceToString().contains(sentinel),
                    )
                }
            }
        }
    }
}
