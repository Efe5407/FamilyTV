package com.family.tv

import android.app.Application
import android.content.Context
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.family.tv.data.Channel
import com.family.tv.data.PlaylistRepository
import com.family.tv.data.Section
import com.family.tv.data.Source
import com.family.tv.ui.MainViewModel
import com.family.tv.ui.UiState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(AndroidJUnit4::class)
class ParentalPlaybackRegressionTest {

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as Application

    private val stores = mutableListOf<ViewModelStore>()
    private val servers = mutableListOf<LocalXtreamServer>()

    @Before
    fun setUp() {
        resetTestState()
        app.getSharedPreferences(SOURCES_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean("auto_login", false)
            .commit()
    }

    @After
    fun tearDown() {
        val storesToClear = stores.toList()
        stores.clear()
        if (storesToClear.isNotEmpty()) {
            onMain {
                storesToClear.forEach(ViewModelStore::clear)
            }
        }
        servers.forEach { runCatching { it.close() }.fold(onSuccess = {}, onFailure = {}) }
        servers.clear()
        resetTestState()
    }

    @Test
    fun switchChannelSkipsLockedAdultLiveChannelWithoutPlaybackHistoryOrGuideFetch() {
        val fixture = startCatalogServer()
        val vm = createViewModel()
        val catalog = loadCatalog(vm, fixture.source())

        onMain { vm.setParentalPin(PIN_PRIMARY) }
        ensureCategoryLocked(vm, Section.LIVE, ADULT_LIVE_GROUP)

        onMain { vm.open(catalog.newsLive) }
        assertEquals(catalog.newsLive, vm.state.value.nowPlaying)
        assertTrue("Expected news EPG request to settle", fixture.server.awaitIdle())

        onMain { vm.switchChannel(+1) }
        assertTrue("Expected switchChannel(+1) server activity to settle", fixture.server.awaitIdle())

        val afterForward = vm.state.value
        val adultKey = PlaylistRepository.channelKey(catalog.adultLive)
        assertEquals(
            "Cycling forward from single-channel News category must skip locked Adult Live",
            catalog.sportsLive,
            afterForward.nowPlaying,
        )
        assertFalse("Denied channel must not enter VM recent", afterForward.recent.contains(adultKey))
        assertFalse("Denied channel must not persist in recent", PlaylistRepository(app).recent().contains(adultKey))
        assertFalse("Denied channel must not populate epgMap", afterForward.epgMap.containsKey(catalog.adultLive.url))
        assertFalse(
            "Denied channel must not trigger short EPG fetch",
            fixture.epgRequestedStreamIds.contains(ADULT_LIVE_STREAM_ID),
        )

        onMain { vm.switchChannel(-1) }
        assertTrue("Expected switchChannel(-1) server activity to settle", fixture.server.awaitIdle())

        val afterBackward = vm.state.value
        assertEquals(
            "Cycling backward from Sports must skip locked Adult Live back to News",
            catalog.newsLive,
            afterBackward.nowPlaying,
        )
        assertFalse("Denied channel must remain absent from recent", afterBackward.recent.contains(adultKey))
        assertFalse(
            "Denied channel must still not trigger short EPG fetch",
            fixture.epgRequestedStreamIds.contains(ADULT_LIVE_STREAM_ID),
        )
        fixture.server.throwIfFixtureErrors()
    }

    @Test
    fun switchChannelEntersAdultLiveChannelWhenSessionUnlockedOrNoPinConfigured() {
        val fixture = startCatalogServer()
        val vm = createViewModel()
        val catalog = loadCatalog(vm, fixture.source())

        ensureCategoryLocked(vm, Section.LIVE, ADULT_LIVE_GROUP)
        assertNull("Precondition: no PIN configured", vm.state.value.parentalPin)

        // Control 1: with no PIN configured, ordinary channel cycling remains usable.
        onMain { vm.open(catalog.newsLive) }
        onMain { vm.switchChannel(+1) }
        assertTrue("Expected server idle after no-PIN switch", fixture.server.awaitIdle())
        assertEquals(
            "Without a PIN, channel cycling should enter the adult channel normally",
            catalog.adultLive,
            vm.state.value.nowPlaying,
        )

        // Control 2: with PIN set and session unlock granted, channel cycling can enter it.
        onMain {
            vm.stopPlaying()
            vm.clearWatchProgress()
            vm.setParentalPin(PIN_PRIMARY)
            vm.unlockCategoryForSession(Section.LIVE, ADULT_LIVE_GROUP)
        }
        onMain { vm.open(catalog.newsLive) }
        onMain { vm.switchChannel(+1) }
        assertTrue("Expected server idle after unlocked switch", fixture.server.awaitIdle())

        val adultKey = PlaylistRepository.channelKey(catalog.adultLive)
        assertEquals(
            "After unlockCategoryForSession, channel cycling should enter the unlocked category",
            catalog.adultLive,
            vm.state.value.nowPlaying,
        )
        assertTrue("Unlocked live channel should record recent", vm.state.value.recent.contains(adultKey))
        fixture.server.throwIfFixtureErrors()
    }

    @Test
    fun directOpenDeniesLockedLiveMovieAndSeriesWithoutRecordingRecent() {
        val fixture = startCatalogServer()
        val vm = createViewModel()
        val catalog = loadCatalog(vm, fixture.source())

        onMain { vm.setParentalPin(PIN_PRIMARY) }
        ensureCategoryLocked(vm, Section.LIVE, ADULT_LIVE_GROUP)
        ensureCategoryLocked(vm, Section.MOVIES, ADULT_MOVIE_GROUP)
        ensureCategoryLocked(vm, Section.SERIES, ADULT_SERIES_GROUP)

        // Locked Live playback
        onMain { vm.open(catalog.adultLive) }
        assertTrue("Expected server idle after denied live open", fixture.server.awaitIdle())
        assertNull("Direct open() must deny locked live playback", vm.state.value.nowPlaying)
        assertTrue("Denied live open must not record recent", vm.state.value.recent.isEmpty())
        assertTrue("Denied live open must not persist recent", PlaylistRepository(app).recent().isEmpty())
        assertFalse(
            "Denied live open must not fetch short EPG",
            fixture.epgRequestedStreamIds.contains(ADULT_LIVE_STREAM_ID),
        )

        // Locked Movie detail entry
        onMain { vm.open(catalog.adultMovie) }
        assertTrue("Expected server idle after denied movie open", fixture.server.awaitIdle())
        assertNull("Direct open() must deny locked movie detail entry", vm.state.value.selectedMovie)
        assertNull("Denied movie open must not load movie info", vm.state.value.selectedMovieInfo)
        assertFalse("Denied movie open must not remain loading movie info", vm.state.value.loadingMovieInfo)
        assertNull("Denied movie open must not start playback", vm.state.value.nowPlaying)
        assertEquals("Denied movie open must not request get_vod_info", 0, fixture.server.completedCount("get_vod_info"))
        assertTrue("Denied movie open must not record recent", vm.state.value.recent.isEmpty())

        // Locked Series detail entry
        onMain { vm.open(catalog.adultSeries) }
        assertTrue("Expected server idle after denied series open", fixture.server.awaitIdle())
        assertNull("Direct open() must deny locked series detail entry", vm.state.value.series)
        assertNull("Denied series open must not load series info", vm.state.value.seriesInfo)
        assertNull("Denied series open must not load episodes", vm.state.value.episodes)
        assertNull("Denied series open must not start playback", vm.state.value.nowPlaying)
        assertEquals(
            "Denied series open must not request get_series_info",
            0,
            fixture.server.completedCount("get_series_info"),
        )
        assertTrue("Denied series open must not record recent", vm.state.value.recent.isEmpty())
        assertTrue("Denied opens must not persist recent", PlaylistRepository(app).recent().isEmpty())
        fixture.server.throwIfFixtureErrors()
    }

    @Test
    fun playSelectedMovieRechecksParentalPolicyAfterPinEnabled() {
        val fixture = startCatalogServer()
        val vm = createViewModel()
        val catalog = loadCatalog(vm, fixture.source())

        ensureCategoryLocked(vm, Section.MOVIES, ADULT_MOVIE_GROUP)
        assertNull("Precondition: no PIN configured before opening movie info", vm.state.value.parentalPin)

        onMain { vm.open(catalog.adultMovie) }
        val opened = awaitState(vm, description = "movie info to settle") {
            it.selectedMovie == catalog.adultMovie && !it.loadingMovieInfo
        }
        assertEquals(catalog.adultMovie, opened.selectedMovie)
        assertTrue("Opening movie info must not record recent", opened.recent.isEmpty())

        // Enable PIN before tapping Play on the already-open movie detail view.
        onMain { vm.setParentalPin(PIN_PRIMARY) }
        ensureCategoryLocked(vm, Section.MOVIES, ADULT_MOVIE_GROUP)

        onMain { vm.playSelectedMovie() }

        val afterPlay = vm.state.value
        assertNull("Stale movie info must be rechecked and denied at playSelectedMovie()", afterPlay.nowPlaying)
        assertTrue("Denied playSelectedMovie() must not record recent", afterPlay.recent.isEmpty())
        assertTrue("Denied playSelectedMovie() must not persist recent", PlaylistRepository(app).recent().isEmpty())
        fixture.server.throwIfFixtureErrors()
    }

    @Test
    fun playEpisodeAndPlayNextEpisodeRecheckParentalPolicyAfterPolicyChange() {
        val fixture = startCatalogServer()
        val vm = createViewModel()
        val catalog = loadCatalog(vm, fixture.source())

        ensureCategoryLocked(vm, Section.SERIES, ADULT_SERIES_GROUP)
        assertNull("Precondition: no PIN configured before opening series info", vm.state.value.parentalPin)

        onMain { vm.open(catalog.adultSeries) }
        val loadedSeries = awaitState(vm, description = "series episodes to load") {
            it.series == catalog.adultSeries && (it.episodes?.size ?: 0) >= 2
        }
        val ep1 = loadedSeries.episodes!![0]
        val ep2 = loadedSeries.episodes[1]

        // 1) Enabling PIN before playEpisode() must deny playback and history recording.
        onMain { vm.setParentalPin(PIN_PRIMARY) }
        ensureCategoryLocked(vm, Section.SERIES, ADULT_SERIES_GROUP)

        onMain { vm.playEpisode(ep1) }

        val afterDeniedEp1 = vm.state.value
        assertNull("Stale series view must be rechecked and denied at playEpisode()", afterDeniedEp1.nowPlaying)
        assertTrue("Denied playEpisode() must not record recent", afterDeniedEp1.recent.isEmpty())
        assertTrue("Denied playEpisode() must not record seriesLastEpisode", afterDeniedEp1.seriesLastEpisode.isEmpty())
        assertTrue("Denied playEpisode() must not persist recent", PlaylistRepository(app).recent().isEmpty())
        assertTrue(
            "Denied playEpisode() must not persist seriesLastEpisode",
            PlaylistRepository(app).seriesEpisodeMap().isEmpty(),
        )

        // 2) Unlock to start ep1 legitimately, then change PIN so grant is revoked before playNextEpisode().
        onMain { vm.unlockCategoryForSession(Section.SERIES, ADULT_SERIES_GROUP) }
        onMain { vm.playEpisode(ep1) }
        assertEquals(ep1.url, vm.state.value.nowPlaying?.url)
        assertEquals(ep2, vm.state.value.nextEpisode)
        assertEquals(ep1.url, vm.state.value.seriesLastEpisode[ADULT_SERIES_ID])

        onMain { vm.setParentalPin(PIN_SECONDARY) }
        onMain { vm.playNextEpisode() }

        val afterDeniedNext = vm.state.value
        assertNotEquals(
            "playNextEpisode() must be rechecked and denied after policy change",
            ep2.url,
            afterDeniedNext.nowPlaying?.url,
        )
        assertEquals(
            "Denied playNextEpisode() must not advance seriesLastEpisode to ep2",
            ep1.url,
            afterDeniedNext.seriesLastEpisode[ADULT_SERIES_ID],
        )
        assertEquals(
            "Denied playNextEpisode() must not persist ep2 in seriesEpisodeMap",
            ep1.url,
            PlaylistRepository(app).seriesEpisodeMap()[ADULT_SERIES_ID],
        )
        fixture.server.throwIfFixtureErrors()
    }

    @Test
    fun authorizedSeriesPlayEpisodeAndPlayNextEpisodeStillAdvanceToRealNextEpisode() {
        val fixture = startCatalogServer()
        val vm = createViewModel()
        val catalog = loadCatalog(vm, fixture.source())

        onMain { vm.setParentalPin(PIN_PRIMARY) }
        ensureCategoryLocked(vm, Section.SERIES, ADULT_SERIES_GROUP)
        onMain { vm.unlockCategoryForSession(Section.SERIES, ADULT_SERIES_GROUP) }

        onMain { vm.open(catalog.adultSeries) }
        val loadedSeries = awaitState(vm, description = "authorized series episodes to load") {
            it.series == catalog.adultSeries && (it.episodes?.size ?: 0) >= 2
        }
        val ep1 = loadedSeries.episodes!![0]
        val ep2 = loadedSeries.episodes[1]
        val seriesKey = PlaylistRepository.channelKey(catalog.adultSeries)

        onMain { vm.playEpisode(ep1) }
        val playingEp1 = vm.state.value
        assertNotNull("Expected authorized ep1 playback to start", playingEp1.nowPlaying)
        assertEquals(ep1.url, playingEp1.nowPlaying!!.url)
        assertEquals(ep2, playingEp1.nextEpisode)
        assertEquals(listOf(seriesKey), playingEp1.recent)
        assertEquals(ep1.url, playingEp1.seriesLastEpisode[ADULT_SERIES_ID])

        onMain { vm.playNextEpisode() }
        val playingEp2 = vm.state.value
        assertNotNull("Expected authorized playNextEpisode() to start ep2", playingEp2.nowPlaying)
        assertEquals(ep2.url, playingEp2.nowPlaying!!.url)
        assertNull("Expected no further nextEpisode after final fixture episode", playingEp2.nextEpisode)
        assertEquals(ep2.url, playingEp2.seriesLastEpisode[ADULT_SERIES_ID])
        assertEquals(ep2.url, PlaylistRepository(app).seriesEpisodeMap()[ADULT_SERIES_ID])
        fixture.server.throwIfFixtureErrors()
    }

    @Test
    fun settingChangingOrRemovingPinRevokesPriorSessionUnlockGrants() {
        val fixture = startCatalogServer()
        val vm = createViewModel()
        val catalog = loadCatalog(vm, fixture.source())

        val adultLiveKey = PlaylistRepository.categoryLockKey(Section.LIVE, ADULT_LIVE_GROUP)
        onMain { vm.setParentalPin(PIN_PRIMARY) }
        ensureCategoryLocked(vm, Section.LIVE, ADULT_LIVE_GROUP)
        onMain { vm.unlockCategoryForSession(Section.LIVE, ADULT_LIVE_GROUP) }
        assertTrue(vm.state.value.unlockedCategoriesSession.contains(adultLiveKey))

        // 1) Changing PIN revokes prior session unlock grants.
        onMain { vm.setParentalPin(PIN_SECONDARY) }
        assertEquals(PIN_SECONDARY, vm.state.value.parentalPin)
        assertTrue(
            "Changing PIN must revoke all prior session unlock grants",
            vm.state.value.unlockedCategoriesSession.isEmpty(),
        )
        onMain { vm.open(catalog.adultLive) }
        assertTrue("Expected server idle after PIN-change denial", fixture.server.awaitIdle())
        assertNull("Previously unlocked channel must be denied after PIN change", vm.state.value.nowPlaying)
        assertTrue("Denied playback after PIN change must not record recent", vm.state.value.recent.isEmpty())

        // 2) Removing PIN leaves no stale session unlock grants.
        onMain { vm.unlockCategoryForSession(Section.LIVE, ADULT_LIVE_GROUP) }
        assertTrue(vm.state.value.unlockedCategoriesSession.contains(adultLiveKey))
        onMain { vm.setParentalPin(null) }
        assertNull(vm.state.value.parentalPin)
        assertTrue(
            "Removing PIN must clear session unlock grants",
            vm.state.value.unlockedCategoriesSession.isEmpty(),
        )

        // 3) Setting a new PIN from null also revokes any prior session unlock grants.
        onMain { vm.unlockCategoryForSession(Section.LIVE, ADULT_LIVE_GROUP) }
        assertTrue(vm.state.value.unlockedCategoriesSession.contains(adultLiveKey))
        onMain { vm.setParentalPin(PIN_TERTIARY) }
        assertEquals(PIN_TERTIARY, vm.state.value.parentalPin)
        assertTrue(
            "Setting a PIN must revoke any prior session unlock grants",
            vm.state.value.unlockedCategoriesSession.isEmpty(),
        )
        onMain { vm.open(catalog.adultLive) }
        assertTrue("Expected server idle after new-PIN denial", fixture.server.awaitIdle())
        assertNull("Channel must be denied after setting a new PIN", vm.state.value.nowPlaying)
        assertTrue("Denied playback after setting PIN must not record recent", vm.state.value.recent.isEmpty())
        fixture.server.throwIfFixtureErrors()
    }

    @Test
    fun removingAndReaddingCategoryLockRevokesThatGrantWithoutBroadeningOtherGrants() {
        val fixture = startCatalogServer()
        val vm = createViewModel()
        val catalog = loadCatalog(vm, fixture.source())

        val adultLiveKey = PlaylistRepository.categoryLockKey(Section.LIVE, ADULT_LIVE_GROUP)
        val adultMovieKey = PlaylistRepository.categoryLockKey(Section.MOVIES, ADULT_MOVIE_GROUP)
        val adultSeriesKey = PlaylistRepository.categoryLockKey(Section.SERIES, ADULT_SERIES_GROUP)

        onMain { vm.setParentalPin(PIN_PRIMARY) }
        ensureCategoryLocked(vm, Section.LIVE, ADULT_LIVE_GROUP)
        ensureCategoryLocked(vm, Section.MOVIES, ADULT_MOVIE_GROUP)
        ensureCategoryLocked(vm, Section.SERIES, ADULT_SERIES_GROUP)

        onMain {
            vm.unlockCategoryForSession(Section.LIVE, ADULT_LIVE_GROUP)
            vm.unlockCategoryForSession(Section.MOVIES, ADULT_MOVIE_GROUP)
        }
        assertTrue(vm.state.value.unlockedCategoriesSession.contains(adultLiveKey))
        assertTrue(vm.state.value.unlockedCategoriesSession.contains(adultMovieKey))
        assertFalse(vm.state.value.unlockedCategoriesSession.contains(adultSeriesKey))

        // Remove then re-add the lock on Adult Live.
        onMain { vm.toggleLockedCategory(Section.LIVE, ADULT_LIVE_GROUP) }
        assertFalse("Expected Adult Live lock to be removed", vm.state.value.lockedCategories.contains(adultLiveKey))
        onMain { vm.toggleLockedCategory(Section.LIVE, ADULT_LIVE_GROUP) }
        assertTrue("Expected Adult Live lock to be re-added", vm.state.value.lockedCategories.contains(adultLiveKey))

        assertFalse(
            "Re-locking a category must revoke its earlier session grant",
            vm.state.value.unlockedCategoriesSession.contains(adultLiveKey),
        )
        assertFalse(
            "Unrelated locked series category must not gain a session grant",
            vm.state.value.unlockedCategoriesSession.contains(adultSeriesKey),
        )

        onMain { vm.open(catalog.adultLive) }
        assertTrue("Expected server idle after re-locked live open", fixture.server.awaitIdle())
        assertNull("Re-locked Adult Live must be denied", vm.state.value.nowPlaying)
        assertTrue("Denied re-locked Adult Live must not record recent", vm.state.value.recent.isEmpty())

        onMain { vm.open(catalog.adultSeries) }
        assertTrue("Expected server idle after locked series open", fixture.server.awaitIdle())
        assertNull("Unrelated locked Adult Series must remain denied", vm.state.value.series)
        assertTrue("Denied Adult Series must not record recent", vm.state.value.recent.isEmpty())
        fixture.server.throwIfFixtureErrors()
    }

    @Test
    fun closePlaylistAndSourceSwitchRevokeSessionUnlockGrants() {
        val fixtureA = startCatalogServer()
        val fixtureB = startCatalogServer()
        val vm = createViewModel()
        val sourceA = fixtureA.source(user = "usera", pass = "passa")
        val sourceB = fixtureB.source(user = "userb", pass = "passb")

        loadCatalog(vm, sourceA)
        val adultLiveKey = PlaylistRepository.categoryLockKey(Section.LIVE, ADULT_LIVE_GROUP)
        onMain { vm.setParentalPin(PIN_PRIMARY) }
        ensureCategoryLocked(vm, Section.LIVE, ADULT_LIVE_GROUP)

        // 1) closePlaylist() must revoke session unlock grants.
        onMain { vm.unlockCategoryForSession(Section.LIVE, ADULT_LIVE_GROUP) }
        assertTrue(vm.state.value.unlockedCategoriesSession.contains(adultLiveKey))
        onMain { vm.closePlaylist() }
        assertTrue(
            "closePlaylist() must revoke session unlock grants",
            vm.state.value.unlockedCategoriesSession.isEmpty(),
        )

        // 2) Switching to a different source must revoke session unlock grants.
        loadCatalog(vm, sourceA)
        onMain { vm.unlockCategoryForSession(Section.LIVE, ADULT_LIVE_GROUP) }
        assertTrue(vm.state.value.unlockedCategoriesSession.contains(adultLiveKey))

        val catalogB = loadCatalog(vm, sourceB, expectedBaseUrl = fixtureB.server.baseUrl)
        assertTrue(
            "Switching to another source must revoke session unlock grants",
            vm.state.value.unlockedCategoriesSession.isEmpty(),
        )

        onMain { vm.open(catalogB.adultLive) }
        assertTrue("Expected server B idle after denied open", fixtureB.server.awaitIdle())
        assertNull("Locked channel on new source must be denied after source switch", vm.state.value.nowPlaying)
        assertTrue("Denied channel on new source must not record recent", vm.state.value.recent.isEmpty())
        fixtureA.server.throwIfFixtureErrors()
        fixtureB.server.throwIfFixtureErrors()
    }

    @Test
    fun sameSourceRefreshPreservesValidSessionUnlockGrants() {
        val fixture = startCatalogServer()
        val vm = createViewModel()
        val source = fixture.source()
        val catalog = loadCatalog(vm, source)

        val adultLiveKey = PlaylistRepository.categoryLockKey(Section.LIVE, ADULT_LIVE_GROUP)
        onMain { vm.setParentalPin(PIN_PRIMARY) }
        ensureCategoryLocked(vm, Section.LIVE, ADULT_LIVE_GROUP)
        onMain { vm.unlockCategoryForSession(Section.LIVE, ADULT_LIVE_GROUP) }
        assertTrue(vm.state.value.unlockedCategoriesSession.contains(adultLiveKey))

        val authBeforeRefresh = fixture.server.completedCount(null)
        onMain { vm.load(source, background = false) }
        assertTrue(
            "Expected same-source refresh auth call to complete",
            fixture.server.awaitActionCompleted(null, minCount = authBeforeRefresh + 1),
        )
        val refreshed = awaitState(vm, description = "same-source refresh to settle") {
            !it.loading && it.channels.isNotEmpty()
        }
        assertNull("Expected same-source refresh without error", refreshed.error)
        assertTrue(
            "Same-source refresh must preserve still-valid session unlock grants",
            refreshed.unlockedCategoriesSession.contains(adultLiveKey),
        )

        onMain { vm.open(catalog.adultLive) }
        assertTrue("Expected server idle after authorized open", fixture.server.awaitIdle())
        assertEquals(
            "Unlocked category should remain playable after same-source refresh",
            catalog.adultLive,
            vm.state.value.nowPlaying,
        )
        fixture.server.throwIfFixtureErrors()
    }

    private data class CatalogFixture(
        val server: LocalXtreamServer,
        val epgRequestedStreamIds: CopyOnWriteArrayList<String>,
    ) {
        fun source(user: String = "testuser", pass: String = "testpass"): Source.Xtream =
            Source.Xtream(server.host, user, pass)
    }

    private data class LoadedCatalog(
        val newsLive: Channel,
        val adultLive: Channel,
        val sportsLive: Channel,
        val adultMovie: Channel,
        val adultSeries: Channel,
    )

    private fun startCatalogServer(): CatalogFixture {
        val epgRequestedStreamIds = CopyOnWriteArrayList<String>()
        val server = LocalXtreamServer(
            responseOverride = { action, queryParams ->
                when (action) {
                    "get_live_categories" -> LocalXtreamServer.HttpResponse(body = LIVE_CATEGORIES_JSON)
                    "get_live_streams" -> LocalXtreamServer.HttpResponse(body = LIVE_STREAMS_JSON)
                    "get_vod_categories" -> LocalXtreamServer.HttpResponse(body = VOD_CATEGORIES_JSON)
                    "get_vod_streams" -> LocalXtreamServer.HttpResponse(body = VOD_STREAMS_JSON)
                    "get_vod_info" -> LocalXtreamServer.HttpResponse(body = VOD_INFO_JSON)
                    "get_series_categories" -> LocalXtreamServer.HttpResponse(body = SERIES_CATEGORIES_JSON)
                    "get_series" -> LocalXtreamServer.HttpResponse(body = SERIES_JSON)
                    "get_series_info" -> LocalXtreamServer.HttpResponse(body = SERIES_INFO_JSON)
                    "get_short_epg" -> {
                        queryParams["stream_id"]?.let { epgRequestedStreamIds.add(it) }
                        LocalXtreamServer.HttpResponse(body = SHORT_EPG_JSON)
                    }
                    else -> null
                }
            }
        ).also { servers += it }
        return CatalogFixture(server = server, epgRequestedStreamIds = epgRequestedStreamIds)
    }

    private fun loadCatalog(
        vm: MainViewModel,
        source: Source.Xtream,
        expectedBaseUrl: String? = null,
    ): LoadedCatalog {
        onMain { vm.load(source) }
        val state = awaitState(vm, description = "catalog to load from ${source.host}") { s ->
            !s.loading && (s.error != null || (s.channels.isNotEmpty() && (expectedBaseUrl == null ||
                s.channels.any { it.section == Section.LIVE && it.url.startsWith(expectedBaseUrl) })))
        }
        assertNull("Expected catalog load to succeed, got error: ${state.error}", state.error)

        val newsLive = state.channels.first { it.section == Section.LIVE && it.group == NEWS_LIVE_GROUP }
        val adultLive = state.channels.first { it.section == Section.LIVE && it.group == ADULT_LIVE_GROUP }
        val sportsLive = state.channels.first { it.section == Section.LIVE && it.group == SPORTS_LIVE_GROUP }
        val adultMovie = state.channels.first { it.section == Section.MOVIES && it.group == ADULT_MOVIE_GROUP }
        val adultSeries = state.channels.first {
            it.section == Section.SERIES && it.group == ADULT_SERIES_GROUP && it.seriesId == ADULT_SERIES_ID
        }
        return LoadedCatalog(
            newsLive = newsLive,
            adultLive = adultLive,
            sportsLive = sportsLive,
            adultMovie = adultMovie,
            adultSeries = adultSeries,
        )
    }

    private fun ensureCategoryLocked(vm: MainViewModel, section: Section, group: String) {
        val key = PlaylistRepository.categoryLockKey(section, group)
        if (!vm.state.value.lockedCategories.contains(key)) {
            onMain { vm.toggleLockedCategory(section, group) }
        }
        assertTrue("Expected category $key to be locked", vm.state.value.lockedCategories.contains(key))
    }

    private fun createViewModel(): MainViewModel {
        val store = ViewModelStore()
        stores += store
        lateinit var vm: MainViewModel
        onMain {
            val factory = ViewModelProvider.AndroidViewModelFactory.getInstance(app)
            vm = ViewModelProvider(store, factory)[MainViewModel::class.java]
        }
        return vm
    }

    private fun awaitState(
        vm: MainViewModel,
        timeoutMs: Long = 5_000L,
        description: String,
        predicate: (UiState) -> Boolean,
    ): UiState {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            val current = vm.state.value
            if (predicate(current)) return current
            if (SystemClock.elapsedRealtime() >= deadline) {
                throw AssertionError("Timed out after ${timeoutMs}ms waiting for $description; last state=$current")
            }
            SystemClock.sleep(15L)
        }
    }

    private fun onMain(block: () -> Unit) {
        instrumentation.runOnMainSync(block)
    }

    private fun resetTestState() {
        app.getSharedPreferences(SOURCES_PREFS, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        runCatching { File(app.filesDir, "playlist_cache.json").delete() }.fold(onSuccess = {}, onFailure = {})
    }

    private companion object {
        const val SOURCES_PREFS = "sources"
        const val PIN_PRIMARY = "1234"
        const val PIN_SECONDARY = "5678"
        const val PIN_TERTIARY = "9012"

        const val NEWS_LIVE_GROUP = "News"
        const val ADULT_LIVE_GROUP = "Adult Live"
        const val SPORTS_LIVE_GROUP = "Sports"
        const val ADULT_MOVIE_GROUP = "Adult Movies"
        const val ADULT_SERIES_GROUP = "Adult Series"

        const val ADULT_LIVE_STREAM_ID = "102"
        const val ADULT_SERIES_ID = 303

        const val LIVE_CATEGORIES_JSON =
            """[{"category_id":"10","category_name":"$NEWS_LIVE_GROUP"},{"category_id":"11","category_name":"$ADULT_LIVE_GROUP"},{"category_id":"12","category_name":"$SPORTS_LIVE_GROUP"}]"""

        const val LIVE_STREAMS_JSON =
            """[{"stream_id":101,"name":"Local News HD","category_id":"10","stream_icon":"/icons/news.png","epg_channel_id":"news.hd"},{"stream_id":102,"name":"Late Night Adult","category_id":"11","stream_icon":"/icons/adult.png","epg_channel_id":"adult.live"},{"stream_id":103,"name":"Sports One","category_id":"12","stream_icon":"/icons/sports.png","epg_channel_id":"sports.one"}]"""

        const val VOD_CATEGORIES_JSON =
            """[{"category_id":"20","category_name":"$ADULT_MOVIE_GROUP"}]"""

        const val VOD_STREAMS_JSON =
            """[{"stream_id":202,"name":"Midnight Feature","category_id":"20","container_extension":"mkv","stream_icon":"/icons/midnight.png"}]"""

        const val VOD_INFO_JSON =
            """{"info":{"plot":"Synthetic adult movie plot","releasedate":"2024-05-01","rating":"7.5","duration":"01:30:00","genre":"Adult"}}"""

        const val SERIES_CATEGORIES_JSON =
            """[{"category_id":"30","category_name":"$ADULT_SERIES_GROUP"}]"""

        const val SERIES_JSON =
            """[{"series_id":303,"name":"After Hours","category_id":"30","cover":"/icons/afterhours.png"}]"""

        const val SERIES_INFO_JSON =
            """{"info":{"plot":"Synthetic adult series plot","releaseDate":"2024-05-01","rating":"8.1","episode_run_time":"45","genre":"Adult"},"episodes":{"1":[{"id":"404","episode_num":1,"title":"Episode One","container_extension":"mp4"},{"id":"405","episode_num":2,"title":"Episode Two","container_extension":"mp4"}]}}"""

        const val SHORT_EPG_JSON =
            """{"epg_listings":[{"title":"Synthetic Program","start":"2026-01-01 10:00:00","end":"2026-01-01 11:00:00"}]}"""
    }
}
