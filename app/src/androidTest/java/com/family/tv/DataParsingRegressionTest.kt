package com.family.tv

import com.family.tv.data.M3uParser
import com.family.tv.data.Section
import com.family.tv.data.Source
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.StringReader
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class DataParsingRegressionTest {

    private fun testHttpClient(): OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .writeTimeout(3, TimeUnit.SECONDS)
            .build()

    @Test
    fun m3uParser_preservesQuotedAndCommaDisplayTitles_andKeepsTvgNameFallback() {
        val m3u = """
            #EXTM3U
            #EXTINF:-1 tvg-id="ch1" tvg-name="Fallback One" group-title="Movies, Drama",The "Best" Show
            http://127.0.0.1/live/1.ts
            #EXTINF:-1 tvg-id="ch2" tvg-name="Fallback Two" group-title="News, Live","Breaking" News, Live
            http://127.0.0.1/live/2.ts
            #EXTINF:-1 tvg-id="ch3" tvg-name="Fallback Three" group-title="Sports, HD","Final Match"
            http://127.0.0.1/live/3.ts
            #EXTINF:-1 tvg-id="ch4" group-title="Docs, Nature",Wild Planet
            http://127.0.0.1/live/4.ts
            #EXTINF:-1 tvg-name="Fallback Channel" group-title="News",
            http://127.0.0.1/live/5.ts
            #EXTINF:-1 group-title="News",   
            http://127.0.0.1/live/6.ts
        """.trimIndent()

        val channels = M3uParser.parse(StringReader(m3u).buffered())

        assertEquals(6, channels.size)
        assertEquals("""The "Best" Show""", channels[0].name)
        assertEquals("Movies, Drama", channels[0].group)

        assertEquals(""""Breaking" News, Live""", channels[1].name)
        assertEquals("News, Live", channels[1].group)

        assertEquals(""""Final Match"""", channels[2].name)
        assertEquals("Sports, HD", channels[2].group)

        assertEquals("Wild Planet", channels[3].name)
        assertEquals("Docs, Nature", channels[3].group)

        assertEquals("Fallback Channel", channels[4].name)
        assertEquals("Unnamed", channels[5].name)
    }

    @Test
    fun m3uParser_emptyExtGrpDefaultsToUncategorized_andGroupTitleTakesPrecedence() {
        val m3u = """
            #EXTM3U
            #EXTINF:-1,Empty ExtGrp Channel
            #EXTGRP:
            http://127.0.0.1/live/1.ts
            #EXTINF:-1,Blank ExtGrp Channel
            #EXTGRP:   
            http://127.0.0.1/live/2.ts
            #EXTINF:-1 group-title="Primary Group",Precedence Channel
            #EXTGRP:Secondary Group
            http://127.0.0.1/live/3.ts
            #EXTINF:-1 group-title="   ",ExtGrp Fallback Channel
            #EXTGRP:Fallback Group
            http://127.0.0.1/live/4.ts
        """.trimIndent()

        val channels = M3uParser.parse(StringReader(m3u).buffered())

        assertEquals(4, channels.size)
        assertEquals("Uncategorized", channels[0].group)
        assertEquals("Uncategorized", channels[1].group)
        assertEquals("Primary Group", channels[2].group)
        assertEquals("Fallback Group", channels[3].group)
    }

    @Test
    fun sourceM3uLabel_hidesUserinfoQueryAndPathCredentials_includingMalformedUrl() {
        val fullCredUrl =
            "https://synthUser:synthPass@iptv.example.test:8443/secret-path/tok_9981/list.m3u?username=qUser&password=qPass&token=qTok"
        val fullLabel = Source.M3u(fullCredUrl).label()
        assertTrue("Expected non-blank label", fullLabel.isNotBlank())
        assertTrue("Expected host in label", fullLabel.contains("iptv.example.test"))
        for (secret in listOf(
            "synthUser",
            "synthPass",
            "secret-path",
            "tok_9981",
            "qUser",
            "qPass",
            "qTok",
            "username=",
            "password=",
            "token=",
        )) {
            assertFalse("Label must not leak '$secret'", fullLabel.contains(secret))
        }

        val pathQueryUrl =
            "http://media.example.test/private/key42/get.php?user=aliceTest&pass=s3cr3t"
        val pathQueryLabel = Source.M3u(pathQueryUrl).label()
        assertTrue("Expected non-blank label", pathQueryLabel.isNotBlank())
        assertTrue("Expected host in label", pathQueryLabel.contains("media.example.test"))
        for (secret in listOf("private", "key42", "aliceTest", "s3cr3t")) {
            assertFalse("Label must not leak '$secret'", pathQueryLabel.contains(secret))
        }

        val malformedUrl =
            "http://badUser:badPass@host with spaces/secretToken?password=leakValue"
        val malformedLabel = Source.M3u(malformedUrl).label()
        assertTrue("Expected non-blank fallback label", malformedLabel.isNotBlank())
        for (secret in listOf("badUser", "badPass", "secretToken", "leakValue", "password=")) {
            assertFalse("Malformed fallback label must not leak '$secret'", malformedLabel.contains(secret))
        }

        assertTrue(Source.Demo.label().isNotBlank())
    }

    @Test
    fun xtreamClient_normalizesUpperAndMixedCaseHttpSchemes_againstLocalServer() {
        val server = LocalXtreamServer(expectedUser = "demoUser", expectedPass = "demoPass")
        try {
            val http = testHttpClient()
            val hostVariants = listOf(
                "HTTP://127.0.0.1:${server.port}",
                "HtTp://127.0.0.1:${server.port}/ignored/path",
                "127.0.0.1:${server.port}",
            )

            for (rawHost in hostVariants) {
                val client = XtreamClient(http, rawHost, "demoUser", "demoPass")
                client.authenticate()
                val channels = runBlocking { client.loadAll() }

                val live = channels.firstOrNull { it.section == Section.LIVE }
                assertNotNull("Expected live channel for host '$rawHost'", live)
                assertTrue(
                    "Expected normalized lowercase http:// URL for host '$rawHost'",
                    live!!.url.startsWith("http://127.0.0.1:${server.port}/"),
                )
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun xtreamClient_normalizesUpperAndMixedCaseHttpsSchemes_withoutExternalNetwork() {
        val capturedUrls = CopyOnWriteArrayList<String>()
        val offlineHttpsClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                capturedUrls += req.url.toString()
                val action = req.url.queryParameter("action")
                val body = when (action) {
                    null -> LocalXtreamServer.AUTH_OK_JSON
                    "get_live_categories" -> LocalXtreamServer.LIVE_CATEGORIES_JSON
                    "get_live_streams" -> LocalXtreamServer.LIVE_STREAMS_JSON
                    "get_vod_categories" -> LocalXtreamServer.VOD_CATEGORIES_JSON
                    "get_vod_streams" -> LocalXtreamServer.VOD_STREAMS_JSON
                    "get_series_categories" -> LocalXtreamServer.SERIES_CATEGORIES_JSON
                    "get_series" -> LocalXtreamServer.SERIES_JSON
                    else -> "[]"
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
                    .build()
            }
            .build()

        val variants = listOf(
            "HTTPS://xtream.example.test:8443/extra" to 8443,
            "HtTpS://xtream.example.test/extra" to 443,
        )

        for ((rawHost, expectedPort) in variants) {
            capturedUrls.clear()
            val client = XtreamClient(offlineHttpsClient, rawHost, "demoUser", "demoPass")
            client.authenticate()
            val channels = runBlocking { client.loadAll() }

            assertTrue("Expected intercepted requests for '$rawHost'", capturedUrls.isNotEmpty())
            val firstReqUrl = capturedUrls.first().toHttpUrl()
            assertEquals("https", firstReqUrl.scheme)
            assertEquals("xtream.example.test", firstReqUrl.host)
            assertEquals(expectedPort, firstReqUrl.port)
            assertEquals("/player_api.php", firstReqUrl.encodedPath)

            val live = channels.firstOrNull { it.section == Section.LIVE }
            assertNotNull("Expected live channel for '$rawHost'", live)
            val liveUrl = live!!.url.toHttpUrl()
            assertEquals("https", liveUrl.scheme)
            assertEquals("xtream.example.test", liveUrl.host)
            assertEquals(expectedPort, liveUrl.port)
        }
    }

    @Test
    fun xtreamClient_buildsPlaybackUrls_asciiControl() {
        assertPlaybackUrlPathSegments(user = "demoUser1", pass = "demoPass1")
    }

    @Test
    fun xtreamClient_encodesCredentialPathSegments_reservedCharacters() {
        assertPlaybackUrlPathSegments(
            user = "u/1?a=b#c%25+d e",
            pass = "p@ss:w/rd#2?x=y&z=%2F+ ",
        )
    }

    @Test
    fun xtreamClient_encodesCredentialPathSegments_unicodeCharacters() {
        assertPlaybackUrlPathSegments(
            user = "üser/日本",
            pass = "päss#тест?1",
        )
    }

    private fun assertPlaybackUrlPathSegments(user: String, pass: String) {
        val server = LocalXtreamServer(expectedUser = user, expectedPass = pass)
        try {
            val client = XtreamClient(testHttpClient(), server.baseUrl, user, pass)
            val channels = runBlocking { client.loadAll() }

            val live = channels.firstOrNull { it.section == Section.LIVE }
            val movie = channels.firstOrNull { it.section == Section.MOVIES }
            val series = channels.firstOrNull { it.section == Section.SERIES }
            assertNotNull("Expected live channel", live)
            assertNotNull("Expected movie channel", movie)
            assertNotNull("Expected series entry", series)

            val liveUrl = live!!.url.toHttpUrl()
            assertNull("Live playback URL must not leak query", liveUrl.query)
            assertNull("Live playback URL must not leak fragment", liveUrl.fragment)
            assertEquals(
                listOf(
                    "live",
                    user,
                    pass,
                    "${LocalXtreamServer.LIVE_STREAM_ID}.${XtreamClient.LIVE_EXT}",
                ),
                liveUrl.pathSegments,
            )

            val movieUrl = movie!!.url.toHttpUrl()
            assertNull("Movie playback URL must not leak query", movieUrl.query)
            assertNull("Movie playback URL must not leak fragment", movieUrl.fragment)
            assertEquals(
                listOf(
                    "movie",
                    user,
                    pass,
                    "${LocalXtreamServer.VOD_STREAM_ID}.${LocalXtreamServer.VOD_EXTENSION}",
                ),
                movieUrl.pathSegments,
            )

            val details = client.seriesDetails(series!!.seriesId!!)
            val episode = details.episodes.firstOrNull()
            assertNotNull("Expected series episode", episode)

            val episodeUrl = episode!!.url.toHttpUrl()
            assertNull("Episode playback URL must not leak query", episodeUrl.query)
            assertNull("Episode playback URL must not leak fragment", episodeUrl.fragment)
            assertEquals(
                listOf(
                    "series",
                    user,
                    pass,
                    "${LocalXtreamServer.EPISODE_ID}.${LocalXtreamServer.EPISODE_EXTENSION}",
                ),
                episodeUrl.pathSegments,
            )
        } finally {
            server.close()
        }
    }
}
