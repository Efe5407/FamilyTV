package com.family.tv

import android.app.Application
import android.content.Context
import android.util.Base64
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import com.family.tv.data.Section
import com.family.tv.data.Source
import com.family.tv.data.VodInfo
import com.family.tv.ui.MainViewModel
import com.family.tv.ui.UiState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MetadataRegressionTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app: Application
        get() = instrumentation.targetContext.applicationContext as Application

    private var viewModelStore: ViewModelStore? = null
    private var server: LocalXtreamServer? = null
    private val trackedLatches = mutableListOf<CountDownLatch>()

    @Before
    fun setUp() {
        clearPersistedState()
    }

    @After
    fun tearDown() {
        releaseTrackedLatches()
        runCatching {
            val activeStore = viewModelStore
            viewModelStore = null
            if (activeStore != null) {
                runOnMain { activeStore.clear() }
            }
        }.fold(onSuccess = {}, onFailure = {})
        val activeServer = server
        server = null
        if (activeServer != null) {
            runCatching { activeServer.awaitIdle(TIMEOUT_MS) }.fold(onSuccess = {}, onFailure = {})
            runCatching { activeServer.close() }.fold(onSuccess = {}, onFailure = {})
        }
        clearPersistedState()
    }

    @Test
    fun lateSeriesResponseForPreviousSeriesDoesNotOverwriteCurrentSeries() {
        val seriesARequested = trackLatch(CountDownLatch(1))
        val releaseSeriesA = trackLatch(CountDownLatch(1))

        val srv = startServer { action, queryParams ->
            when (action) {
                "get_series" -> LocalXtreamServer.HttpResponse(body = TWO_SERIES_CATALOG_JSON)
                "get_series_info" -> when (queryParams["series_id"]) {
                    SERIES_A_ID.toString() -> {
                        seriesARequested.countDown()
                        releaseSeriesA.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                        LocalXtreamServer.HttpResponse(
                            body = seriesInfoJson(
                                plot = "Alpha series plot A",
                                releaseDate = "2021-01-10",
                                rating = "7.1",
                                runTimeMinutes = "42",
                                genre = "Mystery",
                                episodeId = "4041",
                                episodeTitle = "Alpha Pilot",
                                extension = "mp4",
                            )
                        )
                    }
                    SERIES_B_ID.toString() -> LocalXtreamServer.HttpResponse(
                        body = seriesInfoJson(
                            plot = "Bravo series plot B",
                            releaseDate = "2024-08-20",
                            rating = "9.2",
                            runTimeMinutes = "55",
                            genre = "Thriller",
                            episodeId = "4042",
                            episodeTitle = "Bravo Premiere",
                            extension = "mkv",
                        )
                    )
                    else -> null
                }
                else -> null
            }
        }

        val vm = createViewModel()
        loadXtreamCatalog(vm, srv) { state ->
            state.channels.any { it.seriesId == SERIES_A_ID } &&
                state.channels.any { it.seriesId == SERIES_B_ID }
        }

        val seriesA = vm.state.value.channels.first { it.seriesId == SERIES_A_ID }
        val seriesB = vm.state.value.channels.first { it.seriesId == SERIES_B_ID }

        try {
            runOnMain { vm.open(seriesA) }
            assertTrue("Expected get_series_info request for Series A", seriesARequested.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))

            runOnMain { vm.open(seriesB) }
            awaitState(vm) { state ->
                state.series?.seriesId == SERIES_B_ID &&
                    state.seriesInfo?.plot == "Bravo series plot B" &&
                    state.episodes?.singleOrNull()?.title == "Bravo Premiere"
            }
        } finally {
            releaseSeriesA.countDown()
        }

        assertTrue("Expected both series info requests to complete", srv.awaitActionCompleted("get_series_info", minCount = 2, timeoutMs = TIMEOUT_MS))
        assertTrue("Expected fixture server to become idle", srv.awaitIdle(TIMEOUT_MS))
        awaitNoStateViolation(vm) { state ->
            state.series?.seriesId != SERIES_B_ID ||
                state.seriesInfo?.plot != "Bravo series plot B" ||
                state.episodes?.singleOrNull()?.title != "Bravo Premiere"
        }

        val finalState = vm.state.value
        assertEquals(SERIES_B_ID, finalState.series?.seriesId)
        assertEquals("Harbor Watch", finalState.series?.name)
        assertEquals(
            VodInfo(
                plot = "Bravo series plot B",
                year = "2024",
                rating = "9.2",
                duration = "55m",
                genre = "Thriller",
            ),
            finalState.seriesInfo,
        )
        assertEquals(1, finalState.episodes?.size)
        val episode = finalState.episodes!!.single()
        assertEquals("Bravo Premiere", episode.title)
        assertTrue("Expected Series B episode URL, got ${episode.url}", episode.url.endsWith("/4042.mkv"))
        srv.throwIfFixtureErrors()
    }

    @Test
    fun closingPendingSeriesViewLeavesSeriesInfoAndEpisodesClearedAfterLateResponse() {
        val seriesRequested = trackLatch(CountDownLatch(1))
        val releaseSeries = trackLatch(CountDownLatch(1))

        val srv = startServer { action, queryParams ->
            if (action == "get_series_info" && queryParams["series_id"] == LocalXtreamServer.SERIES_ID.toString()) {
                seriesRequested.countDown()
                releaseSeries.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                LocalXtreamServer.HttpResponse(
                    body = seriesInfoJson(
                        plot = "Late closed series plot",
                        releaseDate = "2023-03-14",
                        rating = "8.0",
                        runTimeMinutes = "48",
                        genre = "Drama",
                        episodeId = "4049",
                        episodeTitle = "Late Episode",
                        extension = "mp4",
                    )
                )
            } else {
                null
            }
        }

        val vm = createViewModel()
        loadXtreamCatalog(vm, srv)
        val series = vm.state.value.channels.first { it.seriesId == LocalXtreamServer.SERIES_ID }

        try {
            runOnMain { vm.open(series) }
            assertTrue("Expected get_series_info request", seriesRequested.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))

            runOnMain { vm.closeSeries() }
            val closedState = vm.state.value
            assertNull(closedState.series)
            assertNull(closedState.seriesInfo)
            assertNull(closedState.episodes)
        } finally {
            releaseSeries.countDown()
        }

        assertTrue("Expected held series info request to complete", srv.awaitActionCompleted("get_series_info", minCount = 1, timeoutMs = TIMEOUT_MS))
        assertTrue("Expected fixture server to become idle", srv.awaitIdle(TIMEOUT_MS))
        awaitNoStateViolation(vm) { state ->
            state.series != null || state.seriesInfo != null || state.episodes != null
        }

        val finalState = vm.state.value
        assertNull("Series should remain closed after late response", finalState.series)
        assertNull("Series info should remain cleared after late response", finalState.seriesInfo)
        assertNull("Episodes should remain cleared after late response", finalState.episodes)
        srv.throwIfFixtureErrors()
    }

    @Test
    fun reopenedSameMoviePrefersFreshSecondResponseOverLateFirstResponse() {
        val firstVodRequested = trackLatch(CountDownLatch(1))
        val releaseFirstVod = trackLatch(CountDownLatch(1))
        val requestNumber = AtomicInteger(0)

        val srv = startServer { action, queryParams ->
            if (action == "get_vod_info" && queryParams["vod_id"] == LocalXtreamServer.VOD_STREAM_ID) {
                when (requestNumber.incrementAndGet()) {
                    1 -> {
                        firstVodRequested.countDown()
                        releaseFirstVod.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                        LocalXtreamServer.HttpResponse(
                            body = vodInfoJson(
                                plot = "Stale first movie plot",
                                releaseDate = "2020-01-01",
                                rating = "5.1",
                                duration = "01:30:00",
                                genre = "Archive",
                            )
                        )
                    }
                    else -> LocalXtreamServer.HttpResponse(
                        body = vodInfoJson(
                            plot = "Fresh second movie plot",
                            releaseDate = "2025-06-15",
                            rating = "8.9",
                            duration = "02:05:00",
                            genre = "Sci-Fi",
                        )
                    )
                }
            } else {
                null
            }
        }

        val vm = createViewModel()
        loadXtreamCatalog(vm, srv)
        val movie = vm.state.value.channels.first { it.section == Section.MOVIES }

        try {
            runOnMain { vm.open(movie) }
            assertTrue("Expected first get_vod_info request", firstVodRequested.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))

            runOnMain {
                vm.closeMovieInfo()
                vm.open(movie)
            }

            awaitState(vm) { state ->
                state.selectedMovie?.url == movie.url &&
                    !state.loadingMovieInfo &&
                    state.selectedMovieInfo?.plot == "Fresh second movie plot"
            }
        } finally {
            releaseFirstVod.countDown()
        }

        assertTrue("Expected both VOD info requests to complete", srv.awaitActionCompleted("get_vod_info", minCount = 2, timeoutMs = TIMEOUT_MS))
        assertTrue("Expected fixture server to become idle", srv.awaitIdle(TIMEOUT_MS))
        awaitNoStateViolation(vm) { state ->
            state.selectedMovie?.url != movie.url ||
                state.loadingMovieInfo ||
                state.selectedMovieInfo?.plot != "Fresh second movie plot"
        }

        val finalState = vm.state.value
        assertEquals(movie.url, finalState.selectedMovie?.url)
        assertFalse(finalState.loadingMovieInfo)
        assertEquals(
            VodInfo(
                plot = "Fresh second movie plot",
                year = "2025",
                rating = "8.9",
                duration = "02:05:00",
                genre = "Sci-Fi",
            ),
            finalState.selectedMovieInfo,
        )
        srv.throwIfFixtureErrors()
    }

    @Test
    fun emptyEpgResponseIsNotCachedForeverAndSubsequentFetchLoadsUsableProgram() {
        val requestNumber = AtomicInteger(0)
        val nowSec = System.currentTimeMillis() / 1000L

        val srv = startServer { action, queryParams ->
            if (action == "get_short_epg" && queryParams["stream_id"] == LocalXtreamServer.LIVE_STREAM_ID) {
                when (requestNumber.incrementAndGet()) {
                    1 -> LocalXtreamServer.HttpResponse(body = """{"epg_listings":[]}""")
                    else -> LocalXtreamServer.HttpResponse(
                        body = epgJson(
                            title = "Evening Bulletin",
                            startEpochSec = nowSec - 300L,
                            stopEpochSec = nowSec + 3600L,
                        )
                    )
                }
            } else {
                null
            }
        }

        val vm = createViewModel()
        loadXtreamCatalog(vm, srv)
        val liveChannel = vm.state.value.channels.first { it.section == Section.LIVE }

        runOnMain { vm.fetchEpgIfNeeded(liveChannel) }
        assertTrue("Expected initial EPG request", srv.awaitActionCompleted("get_short_epg", minCount = 1, timeoutMs = TIMEOUT_MS))
        assertTrue("Expected server idle after empty EPG", srv.awaitIdle(TIMEOUT_MS))
        settleEpgUpdate(vm, liveChannel.url)

        runOnMain { vm.fetchEpgIfNeeded(liveChannel) }
        assertTrue("Expected retry after empty EPG response", srv.awaitActionCompleted("get_short_epg", minCount = 2, timeoutMs = TIMEOUT_MS))
        awaitState(vm) { state ->
            state.epgMap[liveChannel.url]?.firstOrNull()?.title == "Evening Bulletin"
        }
        assertTrue("Expected server idle after retry EPG", srv.awaitIdle(TIMEOUT_MS))

        assertEquals(2, srv.completedCount("get_short_epg"))
        assertEquals("Evening Bulletin", vm.state.value.epgMap[liveChannel.url]?.firstOrNull()?.title)
        srv.throwIfFixtureErrors()
    }

    @Test
    fun failedEpgResponseIsNotCachedForeverAndSubsequentFetchRecovers() {
        val requestNumber = AtomicInteger(0)
        val nowSec = System.currentTimeMillis() / 1000L

        val srv = startServer { action, queryParams ->
            if (action == "get_short_epg" && queryParams["stream_id"] == LocalXtreamServer.LIVE_STREAM_ID) {
                when (requestNumber.incrementAndGet()) {
                    1 -> LocalXtreamServer.HttpResponse(
                        statusCode = 503,
                        statusText = "Service Unavailable",
                        body = """{"error":"temporary outage"}""",
                    )
                    else -> LocalXtreamServer.HttpResponse(
                        body = epgJson(
                            title = "Recovered News",
                            startEpochSec = nowSec - 300L,
                            stopEpochSec = nowSec + 3600L,
                        )
                    )
                }
            } else {
                null
            }
        }

        val vm = createViewModel()
        loadXtreamCatalog(vm, srv)
        val liveChannel = vm.state.value.channels.first { it.section == Section.LIVE }

        runOnMain { vm.fetchEpgIfNeeded(liveChannel) }
        assertTrue("Expected initial EPG request", srv.awaitActionCompleted("get_short_epg", minCount = 1, timeoutMs = TIMEOUT_MS))
        assertTrue("Expected server idle after HTTP 503 EPG", srv.awaitIdle(TIMEOUT_MS))
        settleEpgUpdate(vm, liveChannel.url)

        runOnMain { vm.fetchEpgIfNeeded(liveChannel) }
        assertTrue("Expected retry after HTTP 503 EPG failure", srv.awaitActionCompleted("get_short_epg", minCount = 2, timeoutMs = TIMEOUT_MS))
        awaitState(vm) { state ->
            state.epgMap[liveChannel.url]?.firstOrNull()?.title == "Recovered News"
        }
        assertTrue("Expected server idle after recovered EPG", srv.awaitIdle(TIMEOUT_MS))

        assertEquals(2, srv.completedCount("get_short_epg"))
        assertEquals("Recovered News", vm.state.value.epgMap[liveChannel.url]?.firstOrNull()?.title)
        srv.throwIfFixtureErrors()
    }

    @Test
    fun expiredEpgResponseRefreshesOnSubsequentFetch() {
        val requestNumber = AtomicInteger(0)
        val nowSec = System.currentTimeMillis() / 1000L

        val srv = startServer { action, queryParams ->
            if (action == "get_short_epg" && queryParams["stream_id"] == LocalXtreamServer.LIVE_STREAM_ID) {
                when (requestNumber.incrementAndGet()) {
                    1 -> LocalXtreamServer.HttpResponse(
                        body = epgJson(
                            title = "Expired Morning Show",
                            startEpochSec = nowSec - 7200L,
                            stopEpochSec = nowSec - 3600L,
                        )
                    )
                    else -> LocalXtreamServer.HttpResponse(
                        body = epgJson(
                            title = "Fresh Prime News",
                            startEpochSec = nowSec - 300L,
                            stopEpochSec = nowSec + 3600L,
                        )
                    )
                }
            } else {
                null
            }
        }

        val vm = createViewModel()
        loadXtreamCatalog(vm, srv)
        val liveChannel = vm.state.value.channels.first { it.section == Section.LIVE }

        runOnMain { vm.fetchEpgIfNeeded(liveChannel) }
        assertTrue("Expected initial EPG request", srv.awaitActionCompleted("get_short_epg", minCount = 1, timeoutMs = TIMEOUT_MS))
        assertTrue("Expected server idle after expired EPG", srv.awaitIdle(TIMEOUT_MS))
        settleEpgUpdate(vm, liveChannel.url)

        runOnMain { vm.fetchEpgIfNeeded(liveChannel) }
        assertTrue("Expected refresh request for expired EPG", srv.awaitActionCompleted("get_short_epg", minCount = 2, timeoutMs = TIMEOUT_MS))
        awaitState(vm) { state ->
            state.epgMap[liveChannel.url]?.firstOrNull()?.title == "Fresh Prime News"
        }
        assertTrue("Expected server idle after fresh EPG", srv.awaitIdle(TIMEOUT_MS))

        assertEquals(2, srv.completedCount("get_short_epg"))
        assertEquals("Fresh Prime News", vm.state.value.epgMap[liveChannel.url]?.firstOrNull()?.title)
        srv.throwIfFixtureErrors()
    }

    @Test
    fun unexpiredEpgRemainsCachedWithoutDuplicateFetch() {
        val nowSec = System.currentTimeMillis() / 1000L

        val srv = startServer { action, queryParams ->
            if (action == "get_short_epg" && queryParams["stream_id"] == LocalXtreamServer.LIVE_STREAM_ID) {
                LocalXtreamServer.HttpResponse(
                    body = epgJson(
                        title = "Live Sports Tonight",
                        startEpochSec = nowSec - 300L,
                        stopEpochSec = nowSec + 3600L,
                    )
                )
            } else {
                null
            }
        }

        val vm = createViewModel()
        loadXtreamCatalog(vm, srv)
        val liveChannel = vm.state.value.channels.first { it.section == Section.LIVE }

        runOnMain { vm.fetchEpgIfNeeded(liveChannel) }
        awaitState(vm) { state ->
            state.epgMap[liveChannel.url]?.firstOrNull()?.title == "Live Sports Tonight"
        }
        assertTrue("Expected initial EPG request to complete", srv.awaitActionCompleted("get_short_epg", minCount = 1, timeoutMs = TIMEOUT_MS))
        assertTrue("Expected server idle after initial EPG", srv.awaitIdle(TIMEOUT_MS))

        runOnMain { vm.fetchEpgIfNeeded(liveChannel) }
        drainMain()
        assertFalse(
            "Usable unexpired EPG should stay cached without spawning a second fetch",
            srv.awaitActionCompleted("get_short_epg", minCount = 2, timeoutMs = SETTLE_MS),
        )
        assertTrue("Expected server idle", srv.awaitIdle(TIMEOUT_MS))
        assertEquals(1, srv.completedCount("get_short_epg"))
        assertEquals("Live Sports Tonight", vm.state.value.epgMap[liveChannel.url]?.firstOrNull()?.title)
        srv.throwIfFixtureErrors()
    }

    @Test
    fun rapidEpgCallsWhileInFlightDoNotSpawnDuplicateRequests() {
        val firstEpgRequested = trackLatch(CountDownLatch(1))
        val releaseEpg = trackLatch(CountDownLatch(1))
        val requestCount = AtomicInteger(0)
        val nowSec = System.currentTimeMillis() / 1000L

        val srv = startServer { action, queryParams ->
            if (action == "get_short_epg" && queryParams["stream_id"] == LocalXtreamServer.LIVE_STREAM_ID) {
                if (requestCount.incrementAndGet() == 1) {
                    firstEpgRequested.countDown()
                    releaseEpg.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                }
                LocalXtreamServer.HttpResponse(
                    body = epgJson(
                        title = "Breaking News Live",
                        startEpochSec = nowSec - 300L,
                        stopEpochSec = nowSec + 3600L,
                    )
                )
            } else {
                null
            }
        }

        val vm = createViewModel()
        loadXtreamCatalog(vm, srv)
        val liveChannel = vm.state.value.channels.first { it.section == Section.LIVE }

        try {
            runOnMain { vm.fetchEpgIfNeeded(liveChannel) }
            assertTrue("Expected first in-flight EPG request", firstEpgRequested.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))

            runOnMain {
                vm.fetchEpgIfNeeded(liveChannel)
                vm.fetchEpgIfNeeded(liveChannel)
            }
        } finally {
            releaseEpg.countDown()
        }

        awaitState(vm) { state ->
            state.epgMap[liveChannel.url]?.firstOrNull()?.title == "Breaking News Live"
        }
        assertTrue("Expected server idle after in-flight EPG", srv.awaitIdle(TIMEOUT_MS))
        drainMain()

        assertEquals("Rapid in-flight EPG calls should not spawn duplicate requests", 1, requestCount.get())
        assertEquals(1, srv.completedCount("get_short_epg"))
        assertEquals("Breaking News Live", vm.state.value.epgMap[liveChannel.url]?.firstOrNull()?.title)
        srv.throwIfFixtureErrors()
    }

    // ---- Test helpers ----

    private fun startServer(
        override: (action: String?, queryParams: Map<String, String>) -> LocalXtreamServer.HttpResponse?,
    ): LocalXtreamServer {
        val srv = LocalXtreamServer(
            expectedUser = TEST_USER,
            expectedPass = TEST_PASS,
            responseOverride = override,
        )
        server = srv
        return srv
    }

    private fun createViewModel(): MainViewModel {
        app.getSharedPreferences("sources", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("auto_login", false)
            .commit()
        lateinit var vm: MainViewModel
        runOnMain {
            val store = ViewModelStore()
            viewModelStore = store
            vm = ViewModelProvider(
                store,
                ViewModelProvider.AndroidViewModelFactory.getInstance(app),
            )[MainViewModel::class.java]
        }
        return vm
    }

    private fun loadXtreamCatalog(
        vm: MainViewModel,
        srv: LocalXtreamServer,
        extraReady: (UiState) -> Boolean = { it.channels.isNotEmpty() },
    ) {
        val source = Source.Xtream(host = srv.host, user = TEST_USER, pass = TEST_PASS)
        runOnMain { vm.load(source) }
        val loaded = awaitState(vm) { state ->
            !state.loading && state.error == null && extraReady(state)
        }
        assertNotNull("Expected catalog to load without error", loaded)
        assertTrue("Expected fixture server idle after catalog load", srv.awaitIdle(TIMEOUT_MS))
    }

    private fun awaitState(
        vm: MainViewModel,
        timeoutMs: Long = TIMEOUT_MS,
        predicate: (UiState) -> Boolean,
    ): UiState = runBlocking {
        withTimeout(timeoutMs) {
            vm.state.first(predicate)
        }
    }

    private fun awaitNoStateViolation(
        vm: MainViewModel,
        settleMs: Long = SETTLE_MS,
        isViolated: (UiState) -> Boolean,
    ) {
        drainMain()
        runBlocking {
            withTimeoutOrNull(settleMs) {
                vm.state.first(isViolated)
            }
        }
        drainMain()
    }

    private fun settleEpgUpdate(vm: MainViewModel, channelUrl: String) {
        runBlocking {
            withTimeoutOrNull(SETTLE_MS) {
                vm.state.first { it.epgMap.containsKey(channelUrl) }
            }
        }
        drainMain()
    }

    private fun runOnMain(block: () -> Unit) {
        instrumentation.runOnMainSync(block)
    }

    private fun drainMain() {
        instrumentation.waitForIdleSync()
        instrumentation.runOnMainSync {}
    }

    private fun trackLatch(latch: CountDownLatch): CountDownLatch {
        trackedLatches.add(latch)
        return latch
    }

    private fun releaseTrackedLatches() {
        trackedLatches.forEach { latch ->
            while (latch.count > 0L) {
                latch.countDown()
            }
        }
        trackedLatches.clear()
    }

    private fun clearPersistedState() {
        app.getSharedPreferences("sources", Context.MODE_PRIVATE).edit().clear().commit()
        File(app.filesDir, "playlist_cache.json").delete()
        app.filesDir.listFiles { file ->
            file.name.startsWith("playlist_cache_") && file.name.endsWith(".tmp")
        }?.forEach { it.delete() }
    }

    private fun seriesInfoJson(
        plot: String,
        releaseDate: String,
        rating: String,
        runTimeMinutes: String,
        genre: String,
        episodeId: String,
        episodeTitle: String,
        extension: String,
    ): String {
        val info = JSONObject()
            .put("plot", plot)
            .put("releaseDate", releaseDate)
            .put("rating", rating)
            .put("episode_run_time", runTimeMinutes)
            .put("genre", genre)
        val episode = JSONObject()
            .put("id", episodeId)
            .put("episode_num", 1)
            .put("title", episodeTitle)
            .put("container_extension", extension)
        val episodes = JSONObject().put("1", JSONArray().put(episode))
        return JSONObject()
            .put("info", info)
            .put("episodes", episodes)
            .toString()
    }

    private fun vodInfoJson(
        plot: String,
        releaseDate: String,
        rating: String,
        duration: String,
        genre: String,
    ): String {
        val info = JSONObject()
            .put("plot", plot)
            .put("releasedate", releaseDate)
            .put("rating", rating)
            .put("duration", duration)
            .put("genre", genre)
        return JSONObject().put("info", info).toString()
    }

    private fun epgJson(
        title: String,
        startEpochSec: Long,
        stopEpochSec: Long,
    ): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val encodedTitle = Base64.encodeToString(title.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val entry = JSONObject()
            .put("id", "1")
            .put("epg_id", "1")
            .put("title", encodedTitle)
            .put("lang", "en")
            .put("start", fmt.format(Date(startEpochSec * 1000L)))
            .put("end", fmt.format(Date(stopEpochSec * 1000L)))
            .put("description", "")
            .put("channel_id", "news.hd")
            .put("start_timestamp", startEpochSec.toString())
            .put("stop_timestamp", stopEpochSec.toString())
        return JSONObject()
            .put("epg_listings", JSONArray().put(entry))
            .toString()
    }

    companion object {
        private const val TEST_USER = "meta_user"
        private const val TEST_PASS = "meta_pass"
        private const val TIMEOUT_MS = 5_000L
        private const val SETTLE_MS = 250L
        private const val SERIES_A_ID = LocalXtreamServer.SERIES_ID
        private const val SERIES_B_ID = 304

        private const val TWO_SERIES_CATALOG_JSON =
            """[{"series_id":303,"name":"Station Nine","category_id":"30","cover":"/icons/station.png"},{"series_id":304,"name":"Harbor Watch","category_id":"30","cover":"/icons/harbor.png"}]"""
    }
}
