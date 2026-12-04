package com.family.tv

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.StrictMode
import android.os.SystemClock
import android.os.strictmode.Violation
import android.util.Base64
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.family.tv.data.AppLanguage
import com.family.tv.data.PlaylistRepository
import com.family.tv.data.Section
import com.family.tv.data.Source
import com.family.tv.ui.MainViewModel
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class SourceOwnershipRegressionTest {

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private lateinit var app: Application
    private lateinit var repo: PlaylistRepository

    private val activeLatches = CopyOnWriteArrayList<CountDownLatch>()
    private val activeStores = CopyOnWriteArrayList<ViewModelStore>()
    private val activeScenarios = CopyOnWriteArrayList<ActivityScenario<MainActivity>>()
    private val activeServers = CopyOnWriteArrayList<AutoCloseable>()

    @Before
    fun setUp() {
        app = instrumentation.targetContext.applicationContext as Application
        clearTestAppState()
        repo = PlaylistRepository(app)
    }

    @After
    fun tearDown() {
        for (latch in activeLatches) {
            while (latch.count > 0L) {
                latch.countDown()
            }
        }
        activeLatches.clear()

        for (scenario in activeScenarios) {
            runCatching { scenario.close() }.fold(onSuccess = {}, onFailure = {})
        }
        activeScenarios.clear()

        if (activeStores.isNotEmpty()) {
            val storesToClear = activeStores.toList()
            activeStores.clear()
            runOnMain {
                for (store in storesToClear) {
                    store.clear()
                }
            }
        }

        for (server in activeServers) {
            runCatching { server.close() }.fold(onSuccess = {}, onFailure = {})
        }
        activeServers.clear()

        clearTestAppState()
    }

    // -------------------------------------------------------------------------
    // 1. Stale load F04: delayed A must not overwrite accepted B or B's cache
    // -------------------------------------------------------------------------

    @Test
    fun staleLoad_lateOlderProviderDoesNotOverwriteNewerSelectionOrCache() {
        val aEntered = trackLatch(CountDownLatch(1))
        val aRelease = trackLatch(CountDownLatch(1))

        val serverA = startCatalogServer(
            prefix = "Alpha",
            seriesId = OVERLAPPING_SERIES_ID,
            onAction = { action ->
                if (action == "get_live_streams") {
                    aEntered.countDown()
                    aRelease.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                }
                null
            },
        )
        val serverB = startCatalogServer(
            prefix = "Beta",
            seriesId = OVERLAPPING_SERIES_ID,
        )

        val sourceA = Source.Xtream(serverA.host, "user_alpha", "pass_alpha")
        val sourceB = Source.Xtream(serverB.host, "user_beta", "pass_beta")

        val vm = createViewModel()
        runOnMain { vm.load(sourceA) }

        assertTrue("Expected Provider A live endpoint to enter before starting Provider B", aEntered.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))

        runOnMain { vm.load(sourceB) }
        awaitCondition("Provider B catalog accepted") {
            val s = vm.state.value
            !s.loading && s.channels.any { it.name == "Beta News" }
        }

        aRelease.countDown()
        assertTrue("Expected Provider A delayed request to finish writing response", serverA.awaitActionCompleted("get_live_streams", 1, TIMEOUT_MS))
        assertTrue("Expected Provider A server to become idle", serverA.awaitIdle(TIMEOUT_MS))
        settleLateCompletion()

        val finalState = vm.state.value
        val names = finalState.channels.map { it.name }.toSet()
        assertFalse("Loading should remain false after stale A completes", finalState.loading)
        assertTrue("Provider B live channel should remain current", "Beta News" in names)
        assertTrue("Provider B series should remain current", "Beta Show" in names)
        assertFalse("Stale Provider A channel must not overwrite Provider B", "Alpha News" in names)
        assertFalse("Stale Provider A series must not overwrite Provider B", "Alpha Show" in names)

        assertEquals("lastSource must remain accepted Provider B", sourceB, repo.lastSource())
        assertTrue("saved sources must include accepted Provider B", sourceB in repo.saved())
        assertFalse("saved sources must not include stale Provider A", sourceA in repo.saved())

        val cachedB = repo.loadCachedChannels(sourceB)
        assertTrue("Provider B cache must retain B's channels", cachedB.any { it.name == "Beta News" })
        assertTrue("Stale Provider A must not replace cache", repo.loadCachedChannels(sourceA).isEmpty())

        serverA.throwIfFixtureErrors()
        serverB.throwIfFixtureErrors()
    }

    // -------------------------------------------------------------------------
    // 2. Stale load F04: delayed A then closePlaylist keeps session closed
    // -------------------------------------------------------------------------

    @Test
    fun staleLoad_lateCompletionAfterClosePlaylistKeepsSessionClosedAndPreservesPriorSource() {
        val aEntered = trackLatch(CountDownLatch(1))
        val aRelease = trackLatch(CountDownLatch(1))

        val serverB = startCatalogServer(prefix = "Beta", seriesId = OVERLAPPING_SERIES_ID)
        val serverA = startCatalogServer(
            prefix = "Alpha",
            seriesId = OVERLAPPING_SERIES_ID,
            onAction = { action ->
                if (action == "get_live_streams") {
                    aEntered.countDown()
                    aRelease.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                }
                null
            },
        )

        val sourceB = Source.Xtream(serverB.host, "user_beta", "pass_beta")
        val sourceA = Source.Xtream(serverA.host, "user_alpha", "pass_alpha")

        val vm = createViewModel()
        runOnMain { vm.load(sourceB) }
        awaitCondition("Pre-existing Provider B catalog accepted") {
            val s = vm.state.value
            !s.loading && s.channels.any { it.name == "Beta News" }
        }
        assertEquals("Pre-existing lastSource should be Provider B", sourceB, repo.lastSource())

        runOnMain { vm.load(sourceA) }
        assertTrue("Expected Provider A live endpoint to enter before closePlaylist", aEntered.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))

        runOnMain { vm.closePlaylist() }
        aRelease.countDown()

        assertTrue("Expected Provider A delayed request to complete", serverA.awaitActionCompleted("get_live_streams", 1, TIMEOUT_MS))
        assertTrue("Expected Provider A server to become idle", serverA.awaitIdle(TIMEOUT_MS))
        settleLateCompletion()

        val s = vm.state.value
        assertTrue("Channels must remain empty after closePlaylist", s.channels.isEmpty())
        assertNull("Playback must remain closed after closePlaylist", s.nowPlaying)
        assertFalse("Loading must remain false after closePlaylist", s.loading)
        assertNull("Selected section must remain closed", s.selectedSection)
        assertNull("Series overlay must remain closed", s.series)
        assertNull("Movie overlay must remain closed", s.selectedMovie)
        assertFalse("Settings must remain closed", s.settingsOpen)

        assertEquals("Pre-existing accepted source B must be preserved as lastSource", sourceB, repo.lastSource())
        assertFalse("Cancelled/closed Provider A must not be saved as a new source", sourceA in repo.saved())
        assertTrue("Pre-existing Provider B cache must survive", repo.loadCachedChannels(sourceB).any { it.name == "Beta News" })
        assertTrue("Provider A must not overwrite cache", repo.loadCachedChannels(sourceA).isEmpty())

        serverA.throwIfFixtureErrors()
        serverB.throwIfFixtureErrors()
    }

    // -------------------------------------------------------------------------
    // 3. Auto-login + incoming Xtream extra overlap via ActivityScenario
    // -------------------------------------------------------------------------

    @Test
    fun autoLoginAndIncomingXtreamExtraOverlap_latestExplicitSelectionWins() {
        val delayA = AtomicBoolean(false)
        val aRelease = trackLatch(CountDownLatch(1))

        val serverA = startCatalogServer(
            prefix = "Alpha",
            seriesId = OVERLAPPING_SERIES_ID,
            onAction = { action ->
                if (delayA.get() && action == "get_live_streams") {
                    aRelease.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                }
                null
            },
        )
        val serverB = startCatalogServer(prefix = "Beta", seriesId = OVERLAPPING_SERIES_ID)

        val sourceA = Source.Xtream(serverA.host, "user_alpha", "pass_alpha")
        val sourceB = Source.Xtream(serverB.host, "user_beta", "pass_beta")

        // Seed Provider A as cached lastSource with auto-login enabled.
        runBlocking {
            val loadedA = repo.load(sourceA)
            assertTrue("Seeded Provider A should load channels", loadedA.isNotEmpty())
        }
        repo.save(sourceA)
        repo.setAutoLoginEnabled(true)
        assertTrue("Expected Provider A seed requests to become idle", serverA.awaitIdle(TIMEOUT_MS))

        delayA.set(true)

        val intent = Intent(app, MainActivity::class.java).apply {
            putExtra("xt_host", sourceB.host)
            putExtra("xt_user", sourceB.user)
            putExtra("xt_pass", sourceB.pass)
        }
        val scenario = ActivityScenario.launch<MainActivity>(intent)
        activeScenarios.add(scenario)

        lateinit var activityVm: MainViewModel
        scenario.onActivity { activity ->
            activityVm = ViewModelProvider(activity)[MainViewModel::class.java]
        }

        awaitCondition("Incoming Xtream extra Provider B accepted") {
            val s = activityVm.state.value
            !s.loading && s.channels.any { it.name == "Beta News" }
        }

        aRelease.countDown()
        assertTrue("Expected Provider A auto-login server to become idle", serverA.awaitIdle(TIMEOUT_MS))
        settleLateCompletion()

        val names = activityVm.state.value.channels.map { it.name }.toSet()
        assertTrue("Incoming explicit Provider B must remain active", "Beta News" in names)
        assertFalse("Delayed auto-login Provider A must not replace incoming Provider B", "Alpha News" in names)
        assertEquals("lastSource must reflect incoming Provider B", sourceB, repo.lastSource())
        assertTrue("Cache must retain Provider B", repo.loadCachedChannels(sourceB).any { it.name == "Beta News" })

        serverA.throwIfFixtureErrors()
        serverB.throwIfFixtureErrors()
    }

    // -------------------------------------------------------------------------
    // 4a. Source identity F06: isolation across providers with overlapping IDs
    // -------------------------------------------------------------------------

    @Test
    fun sourceIsolation_overlappingSeriesIdsIsolatedAcrossProvidersAndRestoredOnSwitchBack() {
        val serverA = startCatalogServer(prefix = "Alpha", seriesId = OVERLAPPING_SERIES_ID)
        val serverB = startCatalogServer(prefix = "Beta", seriesId = OVERLAPPING_SERIES_ID)

        val sourceA = Source.Xtream(serverA.host, "user_alpha", "pass_alpha")
        val sourceB = Source.Xtream(serverB.host, "user_beta", "pass_beta")

        val vm = createViewModel()
        runOnMain { vm.load(sourceA) }
        awaitCondition("Provider A loaded") {
            !vm.state.value.loading && vm.state.value.channels.any { it.name == "Alpha Show" }
        }

        val seriesA = vm.state.value.channels.first { it.section == Section.SERIES && it.seriesId == OVERLAPPING_SERIES_ID }
        val seriesKeyA = PlaylistRepository.channelKey(seriesA)

        runOnMain {
            vm.toggleFavorite(seriesA)
            vm.open(seriesA)
        }
        awaitCondition("Provider A episodes loaded") {
            !vm.state.value.episodes.isNullOrEmpty()
        }
        val epA = vm.state.value.episodes!!.first()
        runOnMain {
            vm.playEpisode(epA)
            vm.saveWatchProgress(epA.url, 120_000L, 600_000L)
            vm.stopPlaying()
            vm.closeSeries()
        }

        assertTrue("Provider A favorite should be recorded", seriesKeyA in vm.state.value.favorites)
        assertTrue("Provider A recent should be recorded", seriesKeyA in vm.state.value.recent)
        assertEquals("Provider A series-last-episode should be recorded", epA.url, vm.state.value.seriesLastEpisode[OVERLAPPING_SERIES_ID])
        assertEquals("Provider A resume progress should be recorded", 120_000L, vm.state.value.watchProgress[epA.url]?.positionMs)

        // Switch to Provider B with identical numeric series ID.
        runOnMain { vm.load(sourceB) }
        awaitCondition("Provider B loaded") {
            !vm.state.value.loading && vm.state.value.channels.any { it.name == "Beta Show" }
        }

        val seriesB = vm.state.value.channels.first { it.section == Section.SERIES && it.seriesId == OVERLAPPING_SERIES_ID }
        val seriesKeyB = PlaylistRepository.channelKey(seriesB)

        val stateB = vm.state.value
        assertFalse("Provider A favorite must not appear under Provider B", seriesKeyB in stateB.favorites)
        assertFalse("Provider A recent must not appear under Provider B", seriesKeyB in stateB.recent)
        assertNull("Provider A series-last-episode must not appear under Provider B", stateB.seriesLastEpisode[OVERLAPPING_SERIES_ID])
        assertNull("Provider A resume progress must not appear under Provider B", stateB.watchProgress[epA.url])

        val repoB = PlaylistRepository(app).apply { attachClient(sourceB) }
        assertFalse("Repository favorites for B must not include A's series", seriesKeyB in repoB.favorites())
        assertFalse("Repository recent for B must not include A's series", seriesKeyB in repoB.recent())
        assertNull("Repository seriesEpisodeMap for B must not include A's series", repoB.seriesEpisodeMap()[OVERLAPPING_SERIES_ID])
        assertNull("Repository allProgress for B must not include A's episode", repoB.allProgress()[epA.url])

        // Switch back to Provider A: A's state must be restored.
        runOnMain { vm.load(sourceA) }
        awaitCondition("Provider A reloaded") {
            !vm.state.value.loading && vm.state.value.channels.any { it.name == "Alpha Show" }
        }

        val restoredA = vm.state.value
        assertTrue("Provider A favorite must be restored on switch back", seriesKeyA in restoredA.favorites)
        assertTrue("Provider A recent must be restored on switch back", seriesKeyA in restoredA.recent)
        assertEquals("Provider A series-last-episode must be restored", epA.url, restoredA.seriesLastEpisode[OVERLAPPING_SERIES_ID])
        assertEquals("Provider A resume progress must be restored", 120_000L, restoredA.watchProgress[epA.url]?.positionMs)

        serverA.throwIfFixtureErrors()
        serverB.throwIfFixtureErrors()
    }

    // -------------------------------------------------------------------------
    // 4b. Source identity F06: same host, different synthetic usernames
    // -------------------------------------------------------------------------

    @Test
    fun sourceIsolation_sameHostDifferentUsernamesKeepStateSeparate() {
        val sharedHostServer = startCatalogServer(
            prefix = "SharedHost",
            seriesId = OVERLAPPING_SERIES_ID,
            expectedUser = null,
            expectedPass = null,
        )

        val accountAlpha = Source.Xtream(sharedHostServer.host, "acct_alpha", "pass_alpha")
        val accountBeta = Source.Xtream(sharedHostServer.host, "acct_beta", "pass_beta")

        val vm = createViewModel()
        runOnMain { vm.load(accountAlpha) }
        awaitCondition("Account Alpha loaded") {
            !vm.state.value.loading && vm.state.value.channels.any { it.seriesId == OVERLAPPING_SERIES_ID }
        }

        val seriesAlpha = vm.state.value.channels.first { it.section == Section.SERIES && it.seriesId == OVERLAPPING_SERIES_ID }
        val seriesKey = PlaylistRepository.channelKey(seriesAlpha)

        runOnMain {
            vm.toggleFavorite(seriesAlpha)
            vm.open(seriesAlpha)
        }
        awaitCondition("Account Alpha episodes loaded") {
            !vm.state.value.episodes.isNullOrEmpty()
        }
        val epAlpha = vm.state.value.episodes!!.first()
        runOnMain {
            vm.playEpisode(epAlpha)
            vm.saveWatchProgress(epAlpha.url, 150_000L, 600_000L)
            vm.stopPlaying()
            vm.closeSeries()
        }

        // Switch to Account Beta on the exact same host.
        runOnMain { vm.load(accountBeta) }
        awaitCondition("Account Beta loaded") {
            !vm.state.value.loading && repo.lastSource() == accountBeta
        }

        val betaState = vm.state.value
        assertFalse("Account Alpha favorite must not leak to Account Beta on same host", seriesKey in betaState.favorites)
        assertFalse("Account Alpha recent must not leak to Account Beta on same host", seriesKey in betaState.recent)
        assertNull("Account Alpha series-last-episode must not leak to Account Beta", betaState.seriesLastEpisode[OVERLAPPING_SERIES_ID])
        assertNull("Account Alpha resume progress must not leak to Account Beta", betaState.watchProgress[epAlpha.url])

        // Switch back to Account Alpha and verify restoration.
        runOnMain { vm.load(accountAlpha) }
        awaitCondition("Account Alpha reloaded") {
            !vm.state.value.loading && repo.lastSource() == accountAlpha
        }

        val alphaRestored = vm.state.value
        assertTrue("Account Alpha favorite must be restored", seriesKey in alphaRestored.favorites)
        assertTrue("Account Alpha recent must be restored", seriesKey in alphaRestored.recent)
        assertEquals("Account Alpha series-last-episode must be restored", epAlpha.url, alphaRestored.seriesLastEpisode[OVERLAPPING_SERIES_ID])
        assertEquals("Account Alpha resume progress must be restored", 150_000L, alphaRestored.watchProgress[epAlpha.url]?.positionMs)

        sharedHostServer.throwIfFixtureErrors()
    }

    // -------------------------------------------------------------------------
    // 5. Migration control: legacy global prefs migrate only to known last_source
    // -------------------------------------------------------------------------

    @Test
    fun legacyGlobalPreferencesMigration_migratesOnlyToKnownLastSourceNotNewProviders() {
        val serverA = startCatalogServer(prefix = "Alpha", seriesId = OVERLAPPING_SERIES_ID)
        val serverB = startCatalogServer(prefix = "Beta", seriesId = OVERLAPPING_SERIES_ID)

        val sourceA = Source.Xtream(serverA.host, "legacy_alpha", "pass_alpha")
        val sourceB = Source.Xtream(serverB.host, "fresh_beta", "pass_beta")

        val legacySeriesKey = "SERIES:$OVERLAPPING_SERIES_ID"
        val legacyEpisodeUrl = "${serverA.baseUrl}/series/legacy_alpha/pass_alpha/${LocalXtreamServer.EPISODE_ID}.${LocalXtreamServer.EPISODE_EXTENSION}"

        // Seed documented legacy global preference format associated with explicit last_source = sourceA.
        val encodedA = JSONObject()
            .put("t", "xt")
            .put("h", sourceA.host)
            .put("u", sourceA.user)
            .put("p", sourceA.pass)
            .toString()
        val legacyProgress = JSONObject()
            .put(legacyEpisodeUrl, JSONObject().put("p", 90_000L).put("d", 600_000L))
            .toString()
        val legacySeriesMap = JSONObject()
            .put(OVERLAPPING_SERIES_ID.toString(), legacyEpisodeUrl)
            .toString()
        val legacyRecent = JSONArray().put(legacySeriesKey).toString()

        app.getSharedPreferences("sources", Context.MODE_PRIVATE).edit()
            .putStringSet("items", setOf(encodedA))
            .putString("last_source", encodedA)
            .putBoolean("auto_login", true)
            .putStringSet("favorites", setOf(legacySeriesKey))
            .putString("recent", legacyRecent)
            .putString("series_last_ep", legacySeriesMap)
            .putString("watch_progress", legacyProgress)
            .commit()

        val vm = createViewModel()
        awaitCondition("Known legacy source A loaded") {
            !vm.state.value.loading && vm.state.value.channels.any { it.name == "Alpha Show" }
        }

        // Known last_source A should retain migrated legacy state.
        val stateA = vm.state.value
        assertTrue("Known legacy source A should receive migrated favorite", legacySeriesKey in stateA.favorites)
        assertTrue("Known legacy source A should receive migrated recent", legacySeriesKey in stateA.recent)
        assertEquals("Known legacy source A should receive migrated series-last-episode", legacyEpisodeUrl, stateA.seriesLastEpisode[OVERLAPPING_SERIES_ID])
        assertEquals("Known legacy source A should receive migrated watch progress", 90_000L, stateA.watchProgress[legacyEpisodeUrl]?.positionMs)

        // Newly selected Provider B must NOT inherit migrated legacy preferences.
        runOnMain { vm.load(sourceB) }
        awaitCondition("Newly selected Provider B loaded") {
            !vm.state.value.loading && vm.state.value.channels.any { it.name == "Beta Show" }
        }

        val stateB = vm.state.value
        assertFalse("New Provider B must not inherit migrated legacy favorite", legacySeriesKey in stateB.favorites)
        assertFalse("New Provider B must not inherit migrated legacy recent", legacySeriesKey in stateB.recent)
        assertNull("New Provider B must not inherit migrated legacy series-last-episode", stateB.seriesLastEpisode[OVERLAPPING_SERIES_ID])
        assertNull("New Provider B must not inherit migrated legacy watch progress", stateB.watchProgress[legacyEpisodeUrl])

        // Switching back to A should still preserve A's migrated state.
        runOnMain { vm.load(sourceA) }
        awaitCondition("Legacy source A reloaded") {
            !vm.state.value.loading && vm.state.value.channels.any { it.name == "Alpha Show" }
        }
        assertTrue("Source A must still retain its migrated favorite", legacySeriesKey in vm.state.value.favorites)

        serverA.throwIfFixtureErrors()
        serverB.throwIfFixtureErrors()
    }

    // -------------------------------------------------------------------------
    // 6a. Stale metadata client F12: attachClient(Demo / M3U) detaches Xtream A
    // -------------------------------------------------------------------------

    @Test
    fun attachClient_switchingFromXtreamToDemoOrM3uDetachesMetadataClient() {
        val serverA = startCatalogServer(prefix = "Alpha", seriesId = OVERLAPPING_SERIES_ID)
        val sourceA = Source.Xtream(serverA.host, "user_alpha", "pass_alpha")
        val m3uServer = startM3uServer(sampleNumericM3uBody())

        // Control: attached Xtream client returns fixture episodes.
        repo.attachClient(sourceA)
        val controlDetails = runBlocking { repo.seriesDetails(OVERLAPPING_SERIES_ID) }
        assertTrue("Xtream control must return fixture episodes", controlDetails.episodes.isNotEmpty())
        assertEquals("Xtream control should contact Provider A once", 1, serverA.completedCount("get_series_info"))

        // Switching to Demo must detach A's metadata client.
        repo.attachClient(Source.Demo)
        val demoDetails = runBlocking { repo.seriesDetails(OVERLAPPING_SERIES_ID) }
        assertTrue("Demo attachClient must detach Xtream client and return empty episodes", demoDetails.episodes.isEmpty())
        assertNull("Demo attachClient must return null series info", demoDetails.info)
        assertEquals("Demo seriesDetails must not contact Provider A", 1, serverA.completedCount("get_series_info"))

        // Re-attach A, then switch to M3U: must also detach A's metadata client.
        repo.attachClient(sourceA)
        repo.attachClient(Source.M3u(m3uServer.playlistUrl))
        val m3uDetails = runBlocking { repo.seriesDetails(OVERLAPPING_SERIES_ID) }
        assertTrue("M3U attachClient must detach Xtream client and return empty episodes", m3uDetails.episodes.isEmpty())
        assertNull("M3U attachClient must return null series info", m3uDetails.info)
        assertEquals("M3U seriesDetails must not contact Provider A", 1, serverA.completedCount("get_series_info"))

        serverA.throwIfFixtureErrors()
    }

    // -------------------------------------------------------------------------
    // 6b. Stale metadata client F12: real VM switch Xtream -> M3U
    // -------------------------------------------------------------------------

    @Test
    fun vmSwitchFromXtreamToM3u_doesNotQueryPreviousProviderForMovieOrEpgMetadata() {
        val encodedEpgTitle = Base64.encodeToString(
            "Alpha News Hour".toByteArray(StandardCharsets.UTF_8),
            Base64.NO_WRAP,
        )
        val serverA = startCatalogServer(
            prefix = "Alpha",
            seriesId = OVERLAPPING_SERIES_ID,
            onAction = { action ->
                when (action) {
                    "get_vod_info" -> LocalXtreamServer.HttpResponse(
                        body = """{"info":{"plot":"Provider A VOD Plot","releasedate":"2024-01-01","rating":"8.1","duration":"01:40:00","genre":"Sci-Fi"}}""",
                    )
                    "get_short_epg" -> LocalXtreamServer.HttpResponse(
                        body = """{"epg_listings":[{"title":"$encodedEpgTitle","start":"2026-12-03 20:00:00","end":"2026-12-03 21:00:00"}]}""",
                    )
                    else -> null
                }
            },
        )
        val m3uServer = startM3uServer(sampleNumericM3uBody())

        val sourceA = Source.Xtream(serverA.host, "user_alpha", "pass_alpha")
        val sourceM3u = Source.M3u(m3uServer.playlistUrl)

        val vm = createViewModel()
        runOnMain { vm.load(sourceA) }
        awaitCondition("Provider A loaded") {
            !vm.state.value.loading && vm.state.value.channels.any { it.name == "Alpha News" }
        }

        // Switch VM to M3U whose numeric URLs collide with Provider A's live/VOD stream IDs.
        runOnMain { vm.load(sourceM3u) }
        awaitCondition("M3U catalog loaded") {
            !vm.state.value.loading && vm.state.value.channels.any { it.name == "M3U Movie 202" }
        }

        val m3uMovie = vm.state.value.channels.first { it.name == "M3U Movie 202" && it.section == Section.MOVIES }
        val m3uLive = vm.state.value.channels.first { it.name == "M3U Live 101" && it.section == Section.LIVE }

        runOnMain {
            vm.open(m3uMovie)
            vm.fetchEpgIfNeeded(m3uLive)
        }
        awaitCondition("M3U movie info lookup finished") {
            !vm.state.value.loadingMovieInfo
        }
        settleLateCompletion()

        assertNull("Opening M3U movie must not show previous Xtream provider's VOD info", vm.state.value.selectedMovieInfo)
        assertTrue("Fetching M3U live EPG must not show previous Xtream provider's EPG", vm.state.value.epgMap[m3uLive.url].orEmpty().isEmpty())
        assertEquals("Switching to M3U must not query previous provider's get_vod_info", 0, serverA.completedCount("get_vod_info"))
        assertEquals("Switching to M3U must not query previous provider's get_short_epg", 0, serverA.completedCount("get_short_epg"))

        serverA.throwIfFixtureErrors()
    }

    // -------------------------------------------------------------------------
    // 7a. Partial refresh F08: movie endpoint HTTP 503 preserves complete catalog/cache
    // -------------------------------------------------------------------------

    @Test
    fun partialRefresh_moviesEndpoint503PreservesCompleteCatalogAndCache() {
        val failMovies = AtomicBoolean(false)
        val server = startCatalogServer(
            prefix = "Full",
            seriesId = OVERLAPPING_SERIES_ID,
            onAction = { action ->
                if (failMovies.get() && (action == "get_vod_categories" || action == "get_vod_streams")) {
                    LocalXtreamServer.HttpResponse(
                        statusCode = 503,
                        statusText = "Service Unavailable",
                        body = "movies unavailable",
                    )
                } else {
                    null
                }
            },
        )
        val source = Source.Xtream(server.host, "user_full", "pass_full")

        val vm = createViewModel()
        runOnMain { vm.load(source) }
        awaitCondition("Initial full catalog loaded") {
            val s = vm.state.value
            !s.loading &&
                s.channels.any { it.section == Section.LIVE } &&
                s.channels.any { it.section == Section.MOVIES } &&
                s.channels.any { it.section == Section.SERIES }
        }
        assertTrue("Initial cache should include Movies", repo.loadCachedChannels(source).any { it.section == Section.MOVIES })
        assertTrue("Initial server requests should be idle", server.awaitIdle(TIMEOUT_MS))

        val prevLive = server.completedCount("get_live_streams")
        val prevVodCat = server.completedCount("get_vod_categories")
        val prevSeries = server.completedCount("get_series")

        failMovies.set(true)
        runOnMain { vm.load(source, background = false) }

        // Ensure refresh endpoints actually ran before asserting preserved data.
        assertTrue("Refresh must execute live endpoint", server.awaitActionCompleted("get_live_streams", prevLive + 1, TIMEOUT_MS))
        assertTrue("Refresh must hit failing movies endpoint", server.awaitActionCompleted("get_vod_categories", prevVodCat + 1, TIMEOUT_MS))
        assertTrue("Refresh must execute series endpoint", server.awaitActionCompleted("get_series", prevSeries + 1, TIMEOUT_MS))
        assertTrue("Server must finish all refresh requests", server.awaitIdle(TIMEOUT_MS))

        awaitCondition("Refresh finishes loading") { !vm.state.value.loading }
        instrumentation.waitForIdleSync()

        val channelsAfter = vm.state.value.channels
        assertTrue("Live channels must survive partial refresh failure", channelsAfter.any { it.name == "Full News" && it.section == Section.LIVE })
        assertTrue("Movie channels must NOT be silently dropped on 503 partial refresh", channelsAfter.any { it.name == "Full Film" && it.section == Section.MOVIES })
        assertTrue("Series channels must survive partial refresh failure", channelsAfter.any { it.name == "Full Show" && it.section == Section.SERIES })

        val cachedAfter = repo.loadCachedChannels(source)
        assertTrue("Complete cached catalog must retain Movies after 503 partial refresh", cachedAfter.any { it.name == "Full Film" && it.section == Section.MOVIES })
        assertTrue("Complete cached catalog must retain Live", cachedAfter.any { it.name == "Full News" })
        assertTrue("Complete cached catalog must retain Series", cachedAfter.any { it.name == "Full Show" })

        server.throwIfFixtureErrors()
    }

    // -------------------------------------------------------------------------
    // 7b. Partial load F08: initial partial failure must not persist as successful source
    // -------------------------------------------------------------------------

    @Test
    fun initialPartialLoad_moviesEndpoint503DoesNotPersistIncompleteSource() {
        val server = startCatalogServer(
            prefix = "PartialInit",
            seriesId = OVERLAPPING_SERIES_ID,
            onAction = { action ->
                if (action == "get_vod_categories" || action == "get_vod_streams") {
                    LocalXtreamServer.HttpResponse(
                        statusCode = 503,
                        statusText = "Service Unavailable",
                        body = "movies unavailable",
                    )
                } else {
                    null
                }
            },
        )
        val source = Source.Xtream(server.host, "user_partial", "pass_partial")

        val vm = createViewModel()
        runOnMain { vm.load(source, background = false) }

        assertTrue("Initial load must hit live endpoint", server.awaitActionCompleted("get_live_streams", 1, TIMEOUT_MS))
        assertTrue("Initial load must hit failing movies endpoint", server.awaitActionCompleted("get_vod_categories", 1, TIMEOUT_MS))
        assertTrue("Initial load must hit series endpoint", server.awaitActionCompleted("get_series", 1, TIMEOUT_MS))
        assertTrue("Server must finish all initial load requests", server.awaitIdle(TIMEOUT_MS))

        awaitCondition("Initial partial load settles") { !vm.state.value.loading }
        instrumentation.waitForIdleSync()

        assertFalse("Initial partial failure must surface an error", vm.state.value.error.isNullOrBlank())
        assertTrue("Initial partial failure must not populate truncated channels", vm.state.value.channels.isEmpty())
        assertNull("Initial partial failure must not be saved as lastSource", repo.lastSource())
        assertFalse("Initial partial failure must not be added to saved sources", source in repo.saved())
        assertTrue("Initial partial failure must not write a truncated cache", repo.loadCachedChannels(source).isEmpty())

        server.throwIfFixtureErrors()
    }

    // -------------------------------------------------------------------------
    // 8a. Empty catalog F17: fresh empty provider fails with explanation and is not saved
    // -------------------------------------------------------------------------

    @Test
    fun emptyCatalog_freshProviderFailsWithExplanationAndIsNotSaved() {
        val emptyServer = startEmptyCatalogServer()
        val emptySource = Source.Xtream(emptyServer.host, "user_empty", "pass_empty")

        val vm = createViewModel()
        runOnMain { vm.load(emptySource, background = false) }

        assertTrue("Empty provider must complete live request", emptyServer.awaitActionCompleted("get_live_streams", 1, TIMEOUT_MS))
        assertTrue("Empty provider server must become idle", emptyServer.awaitIdle(TIMEOUT_MS))
        awaitCondition("Empty catalog load finishes") { !vm.state.value.loading }
        instrumentation.waitForIdleSync()

        val s = vm.state.value
        assertTrue("Empty provider must leave channels empty", s.channels.isEmpty())
        assertFalse("Empty provider must produce an explanatory error message", s.error.isNullOrBlank())
        assertNull("Empty provider must not be saved as lastSource", repo.lastSource())
        assertFalse("Empty provider must not appear in saved sources", emptySource in repo.saved())
        assertTrue("Empty provider must not write cache", repo.loadCachedChannels(emptySource).isEmpty())

        emptyServer.throwIfFixtureErrors()
    }

    // -------------------------------------------------------------------------
    // 8b. Empty catalog F17: existing usable catalog/cache/settings/Favorites survive
    // -------------------------------------------------------------------------

    @Test
    fun emptyCatalog_failedSelectionPreservesExistingCatalogCacheSettingsAndFavorites() {
        val goodServer = startCatalogServer(prefix = "Good", seriesId = OVERLAPPING_SERIES_ID)
        val emptyServer = startEmptyCatalogServer()

        val goodSource = Source.Xtream(goodServer.host, "user_good", "pass_good")
        val emptySource = Source.Xtream(emptyServer.host, "user_empty", "pass_empty")

        val vm = createViewModel()
        runOnMain { vm.load(goodSource) }
        awaitCondition("Good catalog loaded") {
            !vm.state.value.loading && vm.state.value.channels.any { it.name == "Good News" }
        }

        val goodLive = vm.state.value.channels.first { it.name == "Good News" }
        val goodLiveKey = PlaylistRepository.channelKey(goodLive)
        runOnMain {
            vm.setLanguage(AppLanguage.TR)
            vm.setParentalPin("2468")
            vm.toggleFavorite(goodLive)
        }

        runOnMain { vm.load(emptySource, background = false) }
        assertTrue("Empty provider must complete live request", emptyServer.awaitActionCompleted("get_live_streams", 1, TIMEOUT_MS))
        assertTrue("Empty provider server must become idle", emptyServer.awaitIdle(TIMEOUT_MS))
        awaitCondition("Empty selection finishes") { !vm.state.value.loading }
        instrumentation.waitForIdleSync()

        val s = vm.state.value
        assertFalse("Failed empty selection must surface an explanatory error", s.error.isNullOrBlank())
        assertTrue("Existing usable catalog must survive failed empty selection", s.channels.any { it.name == "Good News" })
        assertEquals("Existing lastSource must survive failed empty selection", goodSource, repo.lastSource())
        assertFalse("Empty source must not be added to saved sources", emptySource in repo.saved())
        assertTrue("Existing cached catalog must survive failed empty selection", repo.loadCachedChannels(goodSource).any { it.name == "Good News" })
        assertEquals("Language setting must be preserved", AppLanguage.TR, s.language)
        assertEquals("Parental PIN must be preserved", "2468", s.parentalPin)
        assertTrue("Favorites must be preserved", goodLiveKey in s.favorites)

        goodServer.throwIfFixtureErrors()
        emptyServer.throwIfFixtureErrors()
    }

    // -------------------------------------------------------------------------
    // 9a. Adult-lock seeding F11: Demo does not consume seeding; each provider seeds its own
    // -------------------------------------------------------------------------

    @Test
    fun adultLockSeeding_demoDoesNotConsumeSeedingAndEachProviderSeedsOwnAdultCategories() {
        val serverA = startCatalogServer(
            prefix = "Alpha",
            seriesId = OVERLAPPING_SERIES_ID,
            extraLiveCategories = listOf("11" to "Adult VIP"),
            extraLiveStreams = listOf(Triple(111, "Alpha Adult 1", "11")),
        )
        val serverB = startCatalogServer(
            prefix = "Beta",
            seriesId = OVERLAPPING_SERIES_ID,
            extraLiveCategories = listOf("12" to "XXX Late Night"),
            extraLiveStreams = listOf(Triple(112, "Beta Adult 1", "12")),
        )

        val sourceA = Source.Xtream(serverA.host, "user_alpha", "pass_alpha")
        val sourceB = Source.Xtream(serverB.host, "user_beta", "pass_beta")

        val vm = createViewModel()

        // First load Demo (no adult categories).
        runOnMain { vm.load(Source.Demo) }
        awaitCondition("Demo catalog loaded") {
            !vm.state.value.loading && vm.state.value.channels.isNotEmpty()
        }
        assertTrue("Demo has no adult categories so lockedCategories should start empty", vm.state.value.lockedCategories.isEmpty())

        // Now load Provider A containing an adult category.
        runOnMain { vm.load(sourceA) }
        awaitCondition("Provider A loaded") {
            !vm.state.value.loading && vm.state.value.channels.any { it.group == "Adult VIP" }
        }
        val adultKeyA = PlaylistRepository.categoryLockKey(Section.LIVE, "Adult VIP")
        val normalKeyA = PlaylistRepository.categoryLockKey(Section.LIVE, "News")
        assertTrue("Provider A's adult category must be auto-locked even after Demo", adultKeyA in vm.state.value.lockedCategories)
        assertFalse("Provider A's normal News category must not be auto-locked", normalKeyA in vm.state.value.lockedCategories)

        // Now load a different Provider B containing its own new adult category.
        runOnMain { vm.load(sourceB) }
        awaitCondition("Provider B loaded") {
            !vm.state.value.loading && vm.state.value.channels.any { it.group == "XXX Late Night" }
        }
        val adultKeyB = PlaylistRepository.categoryLockKey(Section.LIVE, "XXX Late Night")
        assertTrue("Provider B must seed its own new adult category lock", adultKeyB in vm.state.value.lockedCategories)

        serverA.throwIfFixtureErrors()
        serverB.throwIfFixtureErrors()
    }

    // -------------------------------------------------------------------------
    // 9b. Adult-lock seeding F11: explicit unlock survives refresh; PIN & locks stay safe
    // -------------------------------------------------------------------------

    @Test
    fun adultLockSeeding_explicitUnlockSurvivesSameSourceRefreshAndPreservesPinAndLocks() {
        val serverA = startCatalogServer(
            prefix = "Alpha",
            seriesId = OVERLAPPING_SERIES_ID,
            extraLiveCategories = listOf("11" to "Adult VIP"),
            extraLiveStreams = listOf(Triple(111, "Alpha Adult 1", "11")),
        )
        val sourceA = Source.Xtream(serverA.host, "user_alpha", "pass_alpha")

        val vm = createViewModel()
        runOnMain { vm.load(sourceA) }
        awaitCondition("Provider A loaded") {
            !vm.state.value.loading && vm.state.value.channels.any { it.group == "Adult VIP" }
        }

        val adultKey = PlaylistRepository.categoryLockKey(Section.LIVE, "Adult VIP")
        val newsKey = PlaylistRepository.categoryLockKey(Section.LIVE, "News")
        assertTrue("Adult VIP should be auto-locked initially", adultKey in vm.state.value.lockedCategories)

        runOnMain {
            vm.setParentalPin("1357")
            vm.toggleLockedCategory(Section.LIVE, "News")
            vm.toggleLockedCategory(Section.LIVE, "Adult VIP")
        }
        assertFalse("Explicitly unlocked Adult VIP should be removed from lockedCategories", adultKey in vm.state.value.lockedCategories)
        assertTrue("Explicitly locked News should be present in lockedCategories", newsKey in vm.state.value.lockedCategories)

        val prevLive = serverA.completedCount("get_live_streams")
        runOnMain { vm.load(sourceA) }
        assertTrue("Refresh of Provider A must complete live request", serverA.awaitActionCompleted("get_live_streams", prevLive + 1, TIMEOUT_MS))
        assertTrue("Provider A server must become idle", serverA.awaitIdle(TIMEOUT_MS))
        awaitCondition("Provider A refresh finishes") { !vm.state.value.loading }
        instrumentation.waitForIdleSync()

        assertFalse("Explicitly unlocked Adult VIP must survive refresh of same source", adultKey in vm.state.value.lockedCategories)
        assertTrue("Explicitly locked News must survive refresh", newsKey in vm.state.value.lockedCategories)
        assertEquals("Parental PIN must remain intact after refresh", "1357", vm.state.value.parentalPin)

        serverA.throwIfFixtureErrors()
    }

    // -------------------------------------------------------------------------
    // 10. V06: auto-login cache read/parse must not run synchronously on main thread
    // -------------------------------------------------------------------------

    @Test
    fun autoLoginCacheRestore_doesNotReadCacheSynchronouslyOnMainThread() {
        assumeTrue(
            "StrictMode penaltyListener requires Android API 28+",
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P,
        )

        val delayRefresh = AtomicBoolean(false)
        val refreshRelease = trackLatch(CountDownLatch(1))
        val server = startCatalogServer(
            prefix = "Cached",
            seriesId = OVERLAPPING_SERIES_ID,
            onAction = { action ->
                if (delayRefresh.get() && action == "get_live_streams") {
                    refreshRelease.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                }
                null
            },
        )
        val source = Source.Xtream(server.host, "user_cached", "pass_cached")

        // Seed valid synthetic cached source through public repo.load + repo.save.
        runBlocking {
            val loaded = repo.load(source)
            assertTrue("Seeded source should produce cached channels", loaded.isNotEmpty())
        }
        repo.save(source)
        repo.setAutoLoginEnabled(true)
        assertTrue("Seeded cache must be readable before VM creation", repo.loadCachedChannels(source).isNotEmpty())
        assertTrue("Server should be idle after seeding", server.awaitIdle(TIMEOUT_MS))

        // Hold network refresh so restored channels must come from the local cache.
        delayRefresh.set(true)

        val violations = CopyOnWriteArrayList<Violation>()
        val inlineExecutor = Executor { runnable -> runnable.run() }
        val store = ViewModelStore().also { activeStores.add(it) }
        var previousPolicy: StrictMode.ThreadPolicy? = null
        lateinit var vm: MainViewModel

        try {
            runOnMain {
                previousPolicy = StrictMode.getThreadPolicy()
                val detectingPolicy = StrictMode.ThreadPolicy.Builder()
                    .detectDiskReads()
                    .penaltyListener(inlineExecutor) { violation ->
                        violations.add(violation)
                    }
                    .build()
                StrictMode.setThreadPolicy(detectingPolicy)
                vm = ViewModelProvider(
                    store,
                    ViewModelProvider.AndroidViewModelFactory.getInstance(app),
                )[MainViewModel::class.java]
            }

            awaitCondition("Cached channels restored on auto-login") {
                vm.state.value.channels.any { it.name == "Cached News" }
            }
        } finally {
            previousPolicy?.let { savedPolicy ->
                runOnMain {
                    StrictMode.setThreadPolicy(savedPolicy)
                }
            }
            refreshRelease.countDown()
        }

        assertTrue("Expected background refresh server to become idle", server.awaitIdle(TIMEOUT_MS))

        val cacheReadViolations = violations.filter { violation ->
            violation.stackTrace.any { frame ->
                frame.className == PlaylistRepository::class.java.name &&
                    frame.methodName == "loadCachedChannels"
            }
        }
        assertTrue(
            "Expected auto-login cache restoration off main thread, but observed ${cacheReadViolations.size} StrictMode disk-read violation(s) in PlaylistRepository.loadCachedChannels",
            cacheReadViolations.isEmpty(),
        )

        server.throwIfFixtureErrors()
    }

    // -------------------------------------------------------------------------
    // Helpers & loopback fixtures
    // -------------------------------------------------------------------------

    private fun createViewModel(): MainViewModel {
        val store = ViewModelStore().also { activeStores.add(it) }
        lateinit var vm: MainViewModel
        runOnMain {
            val provider = ViewModelProvider(
                store,
                ViewModelProvider.AndroidViewModelFactory.getInstance(app),
            )
            vm = provider[MainViewModel::class.java]
        }
        return vm
    }

    private fun runOnMain(block: () -> Unit) {
        instrumentation.runOnMainSync(block)
    }

    private fun trackLatch(latch: CountDownLatch): CountDownLatch {
        activeLatches.add(latch)
        return latch
    }

    private fun awaitCondition(
        description: String,
        timeoutMs: Long = TIMEOUT_MS,
        predicate: () -> Boolean,
    ) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (predicate()) return
            SystemClock.sleep(POLL_INTERVAL_MS)
        }
        assertTrue("Timed out after ${timeoutMs}ms waiting for: $description", predicate())
    }

    private fun settleLateCompletion() {
        // Bounded settle window after server socket completion so IO->Main delivery is observed.
        SystemClock.sleep(250L)
        instrumentation.waitForIdleSync()
        runOnMain { /* flush main looper queue */ }
    }

    private fun clearTestAppState() {
        app.getSharedPreferences("sources", Context.MODE_PRIVATE).edit().clear().commit()
        runCatching { File(app.filesDir, "playlist_cache.json").delete() }.fold(onSuccess = {}, onFailure = {})
    }

    private fun startCatalogServer(
        prefix: String,
        seriesId: Int,
        expectedUser: String? = null,
        expectedPass: String? = null,
        extraLiveCategories: List<Pair<String, String>> = emptyList(),
        extraLiveStreams: List<Triple<Int, String, String>> = emptyList(),
        onAction: ((action: String?) -> LocalXtreamServer.HttpResponse?)? = null,
    ): LocalXtreamServer {
        val liveCats = JSONArray().apply {
            put(JSONObject().put("category_id", "10").put("category_name", "News"))
            extraLiveCategories.forEach { (id, name) ->
                put(JSONObject().put("category_id", id).put("category_name", name))
            }
        }.toString()

        val liveStreams = JSONArray().apply {
            put(
                JSONObject()
                    .put("stream_id", 101)
                    .put("name", "$prefix News")
                    .put("category_id", "10")
                    .put("stream_icon", "")
                    .put("epg_channel_id", "${prefix.lowercase()}.news"),
            )
            extraLiveStreams.forEach { (id, name, catId) ->
                put(
                    JSONObject()
                        .put("stream_id", id)
                        .put("name", name)
                        .put("category_id", catId)
                        .put("stream_icon", ""),
                )
            }
        }.toString()

        val vodCats = """[{"category_id":"20","category_name":"Sci-Fi"}]"""
        val vodStreams = """[{"stream_id":202,"name":"$prefix Film","category_id":"20","container_extension":"mkv","stream_icon":""}]"""
        val seriesCats = """[{"category_id":"30","category_name":"Drama"}]"""
        val seriesList = """[{"series_id":$seriesId,"name":"$prefix Show","category_id":"30","cover":""}]"""
        val seriesInfo = """{"info":{"plot":"$prefix plot","releaseDate":"2024-05-01","rating":"8.4","episode_run_time":"45","genre":"Drama"},"episodes":{"1":[{"id":"404","episode_num":1,"title":"$prefix Pilot","container_extension":"mp4"}]}}"""

        val server = LocalXtreamServer(
            expectedUser = expectedUser,
            expectedPass = expectedPass,
            responseOverride = { action, _ ->
                onAction?.invoke(action) ?: when (action) {
                    null -> LocalXtreamServer.HttpResponse(body = LocalXtreamServer.AUTH_OK_JSON)
                    "get_live_categories" -> LocalXtreamServer.HttpResponse(body = liveCats)
                    "get_live_streams" -> LocalXtreamServer.HttpResponse(body = liveStreams)
                    "get_vod_categories" -> LocalXtreamServer.HttpResponse(body = vodCats)
                    "get_vod_streams" -> LocalXtreamServer.HttpResponse(body = vodStreams)
                    "get_series_categories" -> LocalXtreamServer.HttpResponse(body = seriesCats)
                    "get_series" -> LocalXtreamServer.HttpResponse(body = seriesList)
                    "get_series_info" -> LocalXtreamServer.HttpResponse(body = seriesInfo)
                    else -> null
                }
            },
        )
        activeServers.add(server)
        return server
    }

    private fun startEmptyCatalogServer(): LocalXtreamServer {
        val server = LocalXtreamServer(
            responseOverride = { action, _ ->
                when (action) {
                    null -> LocalXtreamServer.HttpResponse(body = LocalXtreamServer.AUTH_OK_JSON)
                    "get_live_categories",
                    "get_live_streams",
                    "get_vod_categories",
                    "get_vod_streams",
                    "get_series_categories",
                    "get_series",
                    -> LocalXtreamServer.HttpResponse(body = "[]")
                    else -> null
                }
            },
        )
        activeServers.add(server)
        return server
    }

    private fun startM3uServer(m3uBody: String): LocalM3uServer {
        val server = LocalM3uServer(m3uBody)
        activeServers.add(server)
        return server
    }

    private fun sampleNumericM3uBody(): String = buildString {
        appendLine("#EXTM3U")
        appendLine("""#EXTINF:-1 group-title="M3U News",M3U Live 101""")
        appendLine("http://127.0.0.1:9/live/101.ts")
        appendLine("""#EXTINF:-1 group-title="Movies",M3U Movie 202""")
        appendLine("http://127.0.0.1:9/movie/202.mp4")
    }

    private class LocalM3uServer(private val body: String) : AutoCloseable {
        private val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val running = AtomicBoolean(true)
        private val workers = Executors.newCachedThreadPool { r ->
            Thread(r, "LocalM3uServer-Worker").apply { isDaemon = true }
        }

        val playlistUrl: String get() = "http://127.0.0.1:${serverSocket.localPort}/playlist.m3u"

        private val acceptThread = Thread(::serveLoop, "LocalM3uServer-Accept").apply {
            isDaemon = true
            start()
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
                runCatching { workers.execute { handle(socket) } }
                    .onFailure { runCatching { socket.close() }.fold(onSuccess = {}, onFailure = {}) }
            }
        }

        private fun handle(socket: Socket) {
            socket.use { client ->
                runCatching {
                    client.soTimeout = 3_000
                    val reader = BufferedReader(InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8))
                    while (true) {
                        val line = reader.readLine()
                        if (line.isNullOrEmpty()) break
                    }
                    val bytes = body.toByteArray(StandardCharsets.UTF_8)
                    val headers = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: audio/x-mpegurl; charset=utf-8\r\n")
                        append("Content-Length: ${bytes.size}\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    val out = client.getOutputStream()
                    out.write(headers.toByteArray(StandardCharsets.US_ASCII))
                    out.write(bytes)
                    out.flush()
                }.fold(onSuccess = {}, onFailure = {})
            }
        }

        override fun close() {
            running.set(false)
            runCatching { serverSocket.close() }.fold(onSuccess = {}, onFailure = {})
            workers.shutdownNow()
            runCatching { acceptThread.join(1_000) }.fold(onSuccess = {}, onFailure = {})
            runCatching { workers.awaitTermination(1_000, TimeUnit.MILLISECONDS) }.fold(onSuccess = {}, onFailure = {})
        }
    }

    companion object {
        private const val TIMEOUT_MS = 5_000L
        private const val POLL_INTERVAL_MS = 20L
        private const val OVERLAPPING_SERIES_ID = LocalXtreamServer.SERIES_ID
    }
}
