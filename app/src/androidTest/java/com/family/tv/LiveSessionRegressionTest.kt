package com.family.tv

import android.app.Application
import android.content.Context
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.family.tv.data.Channel
import com.family.tv.data.PlaylistRepository
import com.family.tv.data.Section
import com.family.tv.data.Source
import com.family.tv.ui.MainViewModel
import com.family.tv.ui.UiState
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(AndroidJUnit4::class)
class LiveSessionRegressionTest {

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
    fun singletonPoolRemainsBoundedForUpDown_andReversedPoolPreservesPassedOrder() {
        val fixture = startCatalogServer()
        val vm = createViewModel()
        val catalog = loadCatalog(vm, fixture.source())

        // 1) Explicit singleton pool remains only itself for Up/Down even when same-group and other LIVE channels exist.
        onMain {
            vm.openLivePreview(
                channel = catalog.newsOne,
                displayedChannels = listOf(catalog.newsOne),
                listTitle = "Singleton",
            )
        }
        assertTrue("Expected server idle after singleton open", fixture.server.awaitIdle())
        assertEquals(catalog.newsOne, vm.state.value.nowPlaying)
        assertEquals(listOf(catalog.newsOne), vm.state.value.liveSession?.channels)
        assertEquals("Singleton", vm.state.value.liveSession?.listTitle)
        assertEquals(false, vm.state.value.liveSession?.isFullscreen)

        onMain { vm.showLiveFullscreen() }
        assertEquals(true, vm.state.value.liveSession?.isFullscreen)
        assertEquals(catalog.newsOne, vm.state.value.nowPlaying)

        onMain { vm.switchChannel(+1) }
        assertEquals(
            "Up/Down (+1) on explicit singleton pool must not escape to same-group or catalog channels",
            catalog.newsOne,
            vm.state.value.nowPlaying,
        )
        assertEquals(listOf(catalog.newsOne), vm.state.value.liveSession?.channels)

        onMain { vm.switchChannel(-1) }
        assertEquals(
            "Up/Down (-1) on explicit singleton pool must not escape to same-group or catalog channels",
            catalog.newsOne,
            vm.state.value.nowPlaying,
        )
        assertEquals(listOf(catalog.newsOne), vm.state.value.liveSession?.channels)

        onMain { vm.backFromLive() }
        assertEquals(false, vm.state.value.liveSession?.isFullscreen)
        assertEquals(catalog.newsOne, vm.state.value.nowPlaying)

        onMain { vm.backFromLive() }
        assertNull("Second backFromLive() from preview should close live session", vm.state.value.liveSession)
        assertNull("Second backFromLive() from preview should clear nowPlaying", vm.state.value.nowPlaying)

        // 2) Reversed displayed pool preserves exact passed order (not catalog or group order).
        val reversedPool = listOf(catalog.sportsOne, catalog.newsTwo, catalog.newsOne)
        onMain {
            vm.openLivePreview(
                channel = catalog.sportsOne,
                displayedChannels = reversedPool,
                listTitle = "Reversed",
            )
        }
        assertTrue("Expected server idle after reversed pool open", fixture.server.awaitIdle())
        assertEquals(catalog.sportsOne, vm.state.value.nowPlaying)
        assertEquals(reversedPool, vm.state.value.liveSession?.channels)

        onMain { vm.switchChannel(+1) }
        assertEquals(catalog.newsTwo, vm.state.value.nowPlaying)
        assertEquals(reversedPool, vm.state.value.liveSession?.channels)

        onMain { vm.switchChannel(+1) }
        assertEquals(catalog.newsOne, vm.state.value.nowPlaying)

        onMain { vm.switchChannel(+1) }
        assertEquals("Forward wrap must return to first item of passed reversed pool", catalog.sportsOne, vm.state.value.nowPlaying)

        onMain { vm.switchChannel(-1) }
        assertEquals("Backward wrap must reach last item of passed reversed pool", catalog.newsOne, vm.state.value.nowPlaying)

        onMain { vm.tuneLivePreview(catalog.newsTwo) }
        assertEquals(catalog.newsTwo, vm.state.value.nowPlaying)
        assertEquals(reversedPool, vm.state.value.liveSession?.channels)

        assertTrue("Expected server idle at end of pool order test", fixture.server.awaitIdle())
        fixture.server.throwIfFixtureErrors()
    }

    @Test
    fun emptyForeignAndNonLiveCandidatesDenied_andOutsidePoolRequestsCannotEscapeCapturedPool() {
        val fixture = startCatalogServer()
        val vm = createViewModel()
        val catalog = loadCatalog(vm, fixture.source())

        val foreignLive = Channel(
            name = "Foreign Live",
            group = NEWS_LIVE_GROUP,
            url = "http://127.0.0.1:9/live/foreign/foreign/999.ts",
            logo = null,
            tvgId = null,
            section = Section.LIVE,
        )

        // Empty displayed pool denied
        onMain { vm.openLivePreview(catalog.newsOne, emptyList(), "Empty") }
        assertNull("Empty displayed pool must not create liveSession", vm.state.value.liveSession)
        assertNull("Empty displayed pool must not start playback", vm.state.value.nowPlaying)

        // Foreign LIVE channel denied
        onMain { vm.openLivePreview(foreignLive, listOf(foreignLive), "Foreign") }
        assertNull("Foreign channel must not create liveSession", vm.state.value.liveSession)
        assertNull("Foreign channel must not start playback", vm.state.value.nowPlaying)

        // Non-LIVE candidates denied
        onMain { vm.openLivePreview(catalog.movie, listOf(catalog.movie, catalog.newsOne), "Movie") }
        assertNull("Movie candidate must not create liveSession", vm.state.value.liveSession)
        assertNull("Movie candidate must not start playback", vm.state.value.nowPlaying)

        onMain { vm.openLivePreview(catalog.series, listOf(catalog.series, catalog.newsOne), "Series") }
        assertNull("Series candidate must not create liveSession", vm.state.value.liveSession)
        assertNull("Series candidate must not start playback", vm.state.value.nowPlaying)

        // Valid catalog LIVE channel absent from displayed pool denied
        onMain { vm.openLivePreview(catalog.sportsOne, listOf(catalog.newsOne), "MissingTarget") }
        assertNull("Target absent from displayed pool must not create liveSession", vm.state.value.liveSession)
        assertNull("Target absent from displayed pool must not start playback", vm.state.value.nowPlaying)
        assertTrue("Denied preview opens must not record recent", vm.state.value.recent.isEmpty())

        // Mixed list strips foreign and non-LIVE candidates, capturing only allowed catalog LIVE channels.
        onMain {
            vm.openLivePreview(
                channel = catalog.newsOne,
                displayedChannels = listOf(foreignLive, catalog.movie, catalog.series, catalog.newsOne, catalog.newsTwo),
                listTitle = "News Only",
            )
        }
        assertTrue("Expected server idle after valid preview open", fixture.server.awaitIdle())
        val capturedPool = listOf(catalog.newsOne, catalog.newsTwo)
        assertEquals(catalog.newsOne, vm.state.value.nowPlaying)
        assertEquals(capturedPool, vm.state.value.liveSession?.channels)
        assertEquals(false, vm.state.value.liveSession?.isFullscreen)

        val sportsKey = PlaylistRepository.channelKey(catalog.sportsOne)

        // Outside-pool / foreign / non-LIVE tuning and fullscreen requests must not escape captured pool.
        onMain { vm.tuneLivePreview(catalog.sportsOne) }
        onMain { vm.tuneLivePreview(foreignLive) }
        onMain { vm.tuneLivePreview(catalog.movie) }
        onMain { vm.showLiveFullscreen(catalog.sportsOne) }
        onMain { vm.showLiveFullscreen(foreignLive) }
        onMain { vm.showLiveFullscreen(catalog.movie) }
        awaitViewModelJobsCompleted(vm, "denied outside-pool requests")
        assertTrue("Expected server idle after denied outside-pool requests", fixture.server.awaitIdle())

        val afterDenied = vm.state.value
        assertEquals("Outside-pool requests must keep current channel unchanged", catalog.newsOne, afterDenied.nowPlaying)
        assertEquals("Outside-pool requests must preserve captured pool", capturedPool, afterDenied.liveSession?.channels)
        assertEquals("Denied showLiveFullscreen(outsidePool) must remain in preview", false, afterDenied.liveSession?.isFullscreen)
        assertFalse("Outside-pool channel must not enter recent", afterDenied.recent.contains(sportsKey))
        assertFalse(
            "Outside-pool channel must not trigger short EPG fetch",
            fixture.epgRequestedStreamIds.contains(SPORTS_ONE_STREAM_ID),
        )

        // Control: in-pool fullscreen request succeeds within the captured pool.
        onMain { vm.showLiveFullscreen(catalog.newsTwo) }
        assertTrue("Expected server idle after in-pool fullscreen", fixture.server.awaitIdle())
        assertEquals(catalog.newsTwo, vm.state.value.nowPlaying)
        assertEquals(capturedPool, vm.state.value.liveSession?.channels)
        assertEquals(true, vm.state.value.liveSession?.isFullscreen)
        fixture.server.throwIfFixtureErrors()
    }

    @Test
    fun parentalCategoryLockPrunesCapturedPoolAndClosesSessionIfCurrentLocked_withoutDeniedRecentOrEpg() {
        val fixture = startCatalogServer()
        val vm = createViewModel()
        val catalog = loadCatalog(vm, fixture.source())

        onMain { vm.setParentalPin(PIN_PRIMARY) }
        ensureCategoryLocked(vm, Section.LIVE, ADULT_LIVE_GROUP)

        val adultKey = PlaylistRepository.channelKey(catalog.adultLive)
        val sportsKey = PlaylistRepository.channelKey(catalog.sportsOne)

        // Open preview with a pool containing an already-locked adult channel: it must be excluded immediately.
        onMain {
            vm.openLivePreview(
                channel = catalog.newsOne,
                displayedChannels = listOf(catalog.newsOne, catalog.adultLive, catalog.sportsOne),
                listTitle = "Mixed Live",
            )
        }
        assertTrue("Expected server idle after initial preview open", fixture.server.awaitIdle())
        assertEquals(catalog.newsOne, vm.state.value.nowPlaying)
        assertEquals(
            "Locked Adult Live must be pruned from captured liveSession pool",
            listOf(catalog.newsOne, catalog.sportsOne),
            vm.state.value.liveSession?.channels,
        )

        // Direct tuning/fullscreen attempts on locked adult channel are denied with no recent or EPG.
        onMain { vm.tuneLivePreview(catalog.adultLive) }
        onMain { vm.showLiveFullscreen(catalog.adultLive) }
        awaitViewModelJobsCompleted(vm, "locked adult channel requests")
        assertTrue("Expected server idle after locked channel requests", fixture.server.awaitIdle())
        assertEquals(catalog.newsOne, vm.state.value.nowPlaying)
        assertEquals(false, vm.state.value.liveSession?.isFullscreen)

        // Locking a non-current category in the captured pool prunes it while keeping the current session alive.
        onMain { vm.toggleLockedCategory(Section.LIVE, SPORTS_LIVE_GROUP) }
        assertTrue("Expected Sports category to be locked", vm.state.value.lockedCategories.contains(PlaylistRepository.categoryLockKey(Section.LIVE, SPORTS_LIVE_GROUP)))
        assertEquals(catalog.newsOne, vm.state.value.nowPlaying)
        assertEquals(
            "Locking Sports category must prune Sports from captured liveSession pool",
            listOf(catalog.newsOne),
            vm.state.value.liveSession?.channels,
        )

        onMain { vm.switchChannel(+1) }
        awaitViewModelJobsCompleted(vm, "switchChannel on pruned singleton pool")
        assertTrue("Expected server idle after switchChannel on pruned singleton pool", fixture.server.awaitIdle())
        assertEquals(catalog.newsOne, vm.state.value.nowPlaying)

        assertFalse("Denied Adult Live must not enter VM recent", vm.state.value.recent.contains(adultKey))
        assertFalse("Denied Sports Live must not enter VM recent", vm.state.value.recent.contains(sportsKey))
        assertFalse("Denied Adult Live must not persist in recent", PlaylistRepository(app).recent().contains(adultKey))
        assertFalse("Denied Sports Live must not persist in recent", PlaylistRepository(app).recent().contains(sportsKey))
        assertFalse("Denied Adult Live must not populate epgMap", vm.state.value.epgMap.containsKey(catalog.adultLive.url))
        assertFalse("Denied Sports Live must not populate epgMap", vm.state.value.epgMap.containsKey(catalog.sportsOne.url))
        assertFalse(
            "Denied Adult Live must not trigger short EPG fetch",
            fixture.epgRequestedStreamIds.contains(ADULT_LIVE_STREAM_ID),
        )
        assertFalse(
            "Denied Sports Live must not trigger short EPG fetch",
            fixture.epgRequestedStreamIds.contains(SPORTS_ONE_STREAM_ID),
        )

        // Re-open with [newsOne, sportsOne] (Sports unlocked) and lock the CURRENT channel's category (News):
        // session must close even though Sports remains allowed.
        onMain { vm.toggleLockedCategory(Section.LIVE, SPORTS_LIVE_GROUP) }
        onMain {
            vm.openLivePreview(
                channel = catalog.newsOne,
                displayedChannels = listOf(catalog.newsOne, catalog.sportsOne),
                listTitle = "News + Sports",
            )
        }
        assertTrue("Expected server idle before locking current category", fixture.server.awaitIdle())
        assertNotNull(vm.state.value.liveSession)

        onMain { vm.toggleLockedCategory(Section.LIVE, NEWS_LIVE_GROUP) }
        awaitViewModelJobsCompleted(vm, "locking current category")
        assertTrue("Expected server idle after locking current category", fixture.server.awaitIdle())

        val afterCurrentLocked = vm.state.value
        assertNull("Locking current channel's category must close liveSession", afterCurrentLocked.liveSession)
        assertNull("Locking current channel's category must clear nowPlaying", afterCurrentLocked.nowPlaying)
        assertNull("Locking current channel's category must clear nextEpisode", afterCurrentLocked.nextEpisode)
        assertFalse("Locking current category must not fall through to Sports recent", afterCurrentLocked.recent.contains(sportsKey))
        assertFalse(
            "Locking current category must not trigger Sports short EPG fetch",
            fixture.epgRequestedStreamIds.contains(SPORTS_ONE_STREAM_ID),
        )
        fixture.server.throwIfFixtureErrors()
    }

    @Test
    fun closePlaylistAndDifferentSourceReplacementClearSession_andStaleCallbacksCannotRestartOldChannels() {
        val fixtureA = startCatalogServer()
        val fixtureB = startCatalogServer()
        val vm = createViewModel()
        val sourceA = fixtureA.source(user = "usera", pass = "passa")
        val sourceB = fixtureB.source(user = "userb", pass = "passb")

        // 1) closePlaylist() clears active liveSession and stale callbacks cannot restart old channels.
        val catalogA = loadCatalog(vm, sourceA, expectedBaseUrl = fixtureA.server.baseUrl)
        val poolA = listOf(catalogA.newsOne, catalogA.sportsOne)
        val expectedEpgCompletedBeforeClose = fixtureA.server.completedCount("get_short_epg") + 1
        onMain {
            vm.openLivePreview(catalogA.newsOne, poolA, "Source A")
            vm.showLiveFullscreen()
        }
        assertTrue(
            "Expected authorized Source A get_short_epg to complete before closePlaylist()",
            fixtureA.server.awaitActionCompleted("get_short_epg", minCount = expectedEpgCompletedBeforeClose),
        )
        awaitState(vm, description = "Source A epgMap to include ${catalogA.newsOne.url}") { s ->
            s.epgMap.containsKey(catalogA.newsOne.url)
        }
        assertTrue("Expected server A idle after opening fullscreen session", fixtureA.server.awaitIdle())
        assertNotNull(vm.state.value.liveSession)
        assertEquals(true, vm.state.value.liveSession?.isFullscreen)

        onMain { vm.closePlaylist() }
        assertNull("closePlaylist() must clear liveSession", vm.state.value.liveSession)
        assertNull("closePlaylist() must clear nowPlaying", vm.state.value.nowPlaying)
        assertTrue("closePlaylist() must clear catalog channels", vm.state.value.channels.isEmpty())
        assertTrue("Expected server A idle after closePlaylist()", fixtureA.server.awaitIdle())

        val recentAfterClose = vm.state.value.recent
        val epgCountAfterClose = fixtureA.epgRequestedStreamIds.size

        onMain {
            vm.openLivePreview(catalogA.newsOne, poolA, "Stale After Close")
            vm.tuneLivePreview(catalogA.sportsOne)
            vm.showLiveFullscreen(catalogA.sportsOne)
            vm.switchChannel(+1)
            vm.backFromLive()
        }
        awaitViewModelJobsCompleted(vm, "stale post-close callbacks")
        assertTrue("Expected server A idle after stale post-close callbacks", fixtureA.server.awaitIdle())
        assertNull("Stale callbacks after closePlaylist() must not recreate liveSession", vm.state.value.liveSession)
        assertNull("Stale callbacks after closePlaylist() must not restart old channel", vm.state.value.nowPlaying)
        assertEquals("Stale callbacks after closePlaylist() must not mutate recent", recentAfterClose, vm.state.value.recent)
        assertEquals(
            "Stale callbacks after closePlaylist() must not trigger EPG requests",
            epgCountAfterClose,
            fixtureA.epgRequestedStreamIds.size,
        )

        // 2) Accepted different-source replacement clears liveSession and stale Source A callbacks cannot restart old channels.
        val reloadedCatalogA = loadCatalog(vm, sourceA, expectedBaseUrl = fixtureA.server.baseUrl)
        val reloadedPoolA = listOf(reloadedCatalogA.newsOne, reloadedCatalogA.sportsOne)
        val expectedEpgCompletedBeforeSwitch = fixtureA.server.completedCount("get_short_epg") + 1
        onMain { vm.openLivePreview(reloadedCatalogA.newsOne, reloadedPoolA, "Source A Reloaded") }
        assertTrue(
            "Expected authorized Source A get_short_epg to complete before Source B replacement",
            fixtureA.server.awaitActionCompleted("get_short_epg", minCount = expectedEpgCompletedBeforeSwitch),
        )
        awaitState(vm, description = "reloaded Source A epgMap to include ${reloadedCatalogA.newsOne.url}") { s ->
            s.epgMap.containsKey(reloadedCatalogA.newsOne.url)
        }
        assertTrue("Expected server A idle after reload preview open", fixtureA.server.awaitIdle())
        assertEquals(reloadedCatalogA.newsOne, vm.state.value.nowPlaying)
        assertNotNull(vm.state.value.liveSession)

        val catalogB = loadCatalog(vm, sourceB, expectedBaseUrl = fixtureB.server.baseUrl)
        assertNull("Accepted different-source replacement must clear liveSession", vm.state.value.liveSession)
        assertNull("Accepted different-source replacement must clear nowPlaying", vm.state.value.nowPlaying)
        assertTrue("Expected server A idle after Source B replacement", fixtureA.server.awaitIdle())
        assertTrue("Expected server B idle after Source B replacement", fixtureB.server.awaitIdle())

        val recentAfterSwitch = vm.state.value.recent
        val epgCountABeforeStale = fixtureA.epgRequestedStreamIds.size
        val epgCountBBeforeStale = fixtureB.epgRequestedStreamIds.size

        onMain {
            vm.openLivePreview(reloadedCatalogA.newsOne, reloadedPoolA, "Stale Source A")
            vm.tuneLivePreview(reloadedCatalogA.sportsOne)
            vm.showLiveFullscreen(reloadedCatalogA.sportsOne)
            vm.switchChannel(+1)
        }
        awaitViewModelJobsCompleted(vm, "stale post-switch callbacks")
        assertTrue("Expected server A idle after stale post-switch callbacks", fixtureA.server.awaitIdle())
        assertTrue("Expected server B idle after stale post-switch callbacks", fixtureB.server.awaitIdle())
        assertNull("Stale Source A callbacks must not recreate liveSession on Source B", vm.state.value.liveSession)
        assertNull("Stale Source A callbacks must not restart old channel on Source B", vm.state.value.nowPlaying)
        assertEquals("Stale Source A callbacks must not mutate recent", recentAfterSwitch, vm.state.value.recent)
        assertEquals(
            "Stale Source A callbacks must not request EPG on Source A",
            epgCountABeforeStale,
            fixtureA.epgRequestedStreamIds.size,
        )
        assertEquals(
            "Stale Source A callbacks must not request EPG on Source B",
            epgCountBBeforeStale,
            fixtureB.epgRequestedStreamIds.size,
        )

        // Control: new source's own channels can open a live session normally.
        val poolB = listOf(catalogB.newsOne, catalogB.sportsOne)
        val expectedSourceBEpgCompleted = fixtureB.server.completedCount("get_short_epg") + 1
        onMain { vm.openLivePreview(catalogB.newsOne, poolB, "Source B") }
        assertTrue(
            "Expected authorized Source B get_short_epg to complete",
            fixtureB.server.awaitActionCompleted("get_short_epg", minCount = expectedSourceBEpgCompleted),
        )
        awaitState(vm, description = "Source B epgMap to include ${catalogB.newsOne.url}") { s ->
            s.epgMap.containsKey(catalogB.newsOne.url)
        }
        awaitViewModelJobsCompleted(vm, "valid Source B preview open")
        assertTrue("Expected server B idle after valid Source B preview open", fixtureB.server.awaitIdle())
        assertEquals(catalogB.newsOne, vm.state.value.nowPlaying)
        assertEquals(poolB, vm.state.value.liveSession?.channels)

        fixtureA.server.throwIfFixtureErrors()
        fixtureB.server.throwIfFixtureErrors()
    }

    @Test
    fun sameUrlDifferentNameLiveAliasRetainedInPool_andNavigationAndTuningPreserveDistinctRow() {
        val fixture = startCatalogServer(liveStreamsJson = LIVE_STREAMS_WITH_ALIAS_JSON)
        val vm = createViewModel()
        val catalog = loadCatalog(vm, fixture.source())

        val loadedLiveNews = vm.state.value.channels.filter {
            it.section == Section.LIVE && it.group == NEWS_LIVE_GROUP
        }
        val alias = loadedLiveNews.firstOrNull { it.name == NEWS_ONE_ALIAS_NAME }
        assertNotNull("Expected canonical same-URL LIVE alias row to load into catalog", alias)
        val newsOneAlias = alias!!
        assertEquals("Alias must share exact stream URL with newsOne", catalog.newsOne.url, newsOneAlias.url)
        assertEquals(
            "Alias must share channelKey with newsOne",
            PlaylistRepository.channelKey(catalog.newsOne),
            PlaylistRepository.channelKey(newsOneAlias),
        )
        assertEquals(
            "Catalog must load both actual canonical same-URL rows plus newsTwo",
            listOf(catalog.newsOne, newsOneAlias, catalog.newsTwo),
            loadedLiveNews,
        )

        val aliasPool = listOf(catalog.newsOne, newsOneAlias, catalog.newsTwo)
        onMain {
            vm.openLivePreview(
                channel = newsOneAlias,
                displayedChannels = aliasPool,
                listTitle = "News With Alias",
            )
        }
        assertTrue("Expected server idle after alias pool open", fixture.server.awaitIdle())
        assertEquals(
            "Opening on same-URL alias must preserve alias row instead of falling back to newsOne",
            newsOneAlias,
            vm.state.value.nowPlaying,
        )
        assertEquals(NEWS_ONE_ALIAS_NAME, vm.state.value.nowPlaying?.name)
        assertEquals(
            "Captured liveSession pool must retain all 3 rows in exact order without dropping same-URL alias",
            aliasPool,
            vm.state.value.liveSession?.channels,
        )

        // +1 / forward wrap / +1 across [newsOne, newsOneAlias, newsTwo]
        onMain { vm.switchChannel(+1) }
        assertEquals(catalog.newsTwo, vm.state.value.nowPlaying)
        assertEquals(aliasPool, vm.state.value.liveSession?.channels)

        onMain { vm.switchChannel(+1) }
        assertEquals("Forward wrap must return to newsOne", catalog.newsOne, vm.state.value.nowPlaying)
        assertEquals(aliasPool, vm.state.value.liveSession?.channels)

        onMain { vm.switchChannel(+1) }
        assertEquals(
            "Stepping +1 from newsOne must reach distinct alias row instead of skipping it",
            newsOneAlias,
            vm.state.value.nowPlaying,
        )
        assertEquals(NEWS_ONE_ALIAS_NAME, vm.state.value.nowPlaying?.name)
        assertEquals(aliasPool, vm.state.value.liveSession?.channels)

        // -1 / backward wrap / -1 across [newsOne, newsOneAlias, newsTwo]
        onMain { vm.switchChannel(-1) }
        assertEquals(catalog.newsOne, vm.state.value.nowPlaying)
        assertEquals(aliasPool, vm.state.value.liveSession?.channels)

        onMain { vm.switchChannel(-1) }
        assertEquals("Backward wrap must reach newsTwo", catalog.newsTwo, vm.state.value.nowPlaying)
        assertEquals(aliasPool, vm.state.value.liveSession?.channels)

        onMain { vm.switchChannel(-1) }
        assertEquals(
            "Stepping -1 from newsTwo must reach distinct alias row instead of falling back to newsOne",
            newsOneAlias,
            vm.state.value.nowPlaying,
        )
        assertEquals(NEWS_ONE_ALIAS_NAME, vm.state.value.nowPlaying?.name)
        assertEquals(aliasPool, vm.state.value.liveSession?.channels)

        // tuneLivePreview(alias) from same-URL sibling (newsOne) preserves distinct alias row and 3-row pool.
        onMain { vm.tuneLivePreview(catalog.newsOne) }
        assertEquals(catalog.newsOne, vm.state.value.nowPlaying)
        assertEquals(aliasPool, vm.state.value.liveSession?.channels)

        onMain { vm.tuneLivePreview(newsOneAlias) }
        assertEquals(
            "tuneLivePreview(alias) from same-URL sibling must select alias row, never fall back to newsOne",
            newsOneAlias,
            vm.state.value.nowPlaying,
        )
        assertEquals(NEWS_ONE_ALIAS_NAME, vm.state.value.nowPlaying?.name)
        assertEquals(aliasPool, vm.state.value.liveSession?.channels)

        // tuneLivePreview(alias) from different-URL row (newsTwo) preserves distinct alias row and 3-row pool.
        onMain { vm.tuneLivePreview(catalog.newsTwo) }
        assertEquals(catalog.newsTwo, vm.state.value.nowPlaying)
        assertEquals(aliasPool, vm.state.value.liveSession?.channels)

        onMain { vm.tuneLivePreview(newsOneAlias) }
        assertEquals(
            "tuneLivePreview(alias) from different-URL row must select alias row, never fall back to newsOne",
            newsOneAlias,
            vm.state.value.nowPlaying,
        )
        assertEquals(NEWS_ONE_ALIAS_NAME, vm.state.value.nowPlaying?.name)
        assertEquals(aliasPool, vm.state.value.liveSession?.channels)

        assertTrue("Expected server idle at end of live alias test", fixture.server.awaitIdle())
        fixture.server.throwIfFixtureErrors()
    }

    @Test
    fun lockingNonCurrentCategoryUpdatesLiveSessionListTitleCount() {
        val fixture = startCatalogServer()
        val vm = createViewModel()
        val catalog = loadCatalog(vm, fixture.source())

        onMain { vm.setParentalPin(PIN_PRIMARY) }

        onMain {
            vm.openLivePreview(
                channel = catalog.newsOne,
                displayedChannels = listOf(catalog.newsOne, catalog.sportsOne),
                listTitle = "News + Sports (2)",
            )
        }
        assertEquals(catalog.newsOne, vm.state.value.nowPlaying)
        assertNotNull(vm.state.value.liveSession)
        assertEquals(
            listOf(catalog.newsOne, catalog.sportsOne),
            vm.state.value.liveSession?.channels,
        )
        assertEquals("News + Sports (2)", vm.state.value.liveSession?.listTitle)

        onMain { vm.toggleLockedCategory(Section.LIVE, SPORTS_LIVE_GROUP) }

        val afterLock = vm.state.value
        assertEquals(catalog.newsOne, afterLock.nowPlaying)
        assertNotNull("Locking non-current category must keep active liveSession", afterLock.liveSession)
        assertEquals(
            "Locking Sports category must prune Sports from captured liveSession pool",
            listOf(catalog.newsOne),
            afterLock.liveSession?.channels,
        )
        assertEquals(
            "Locking non-current category must update liveSession listTitle count to remaining pool size",
            "News + Sports (1)",
            afterLock.liveSession?.listTitle,
        )

        assertTrue("Expected server idle at end of non-current lock title count test", fixture.server.awaitIdle())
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
        val newsOne: Channel,
        val newsTwo: Channel,
        val adultLive: Channel,
        val sportsOne: Channel,
        val movie: Channel,
        val series: Channel,
    )

    private fun startCatalogServer(
        liveStreamsJson: String = LIVE_STREAMS_JSON,
    ): CatalogFixture {
        val epgRequestedStreamIds = CopyOnWriteArrayList<String>()
        val server = LocalXtreamServer(
            responseOverride = { action, queryParams ->
                when (action) {
                    "get_live_categories" -> LocalXtreamServer.HttpResponse(body = LIVE_CATEGORIES_JSON)
                    "get_live_streams" -> LocalXtreamServer.HttpResponse(body = liveStreamsJson)
                    "get_vod_categories" -> LocalXtreamServer.HttpResponse(body = VOD_CATEGORIES_JSON)
                    "get_vod_streams" -> LocalXtreamServer.HttpResponse(body = VOD_STREAMS_JSON)
                    "get_series_categories" -> LocalXtreamServer.HttpResponse(body = SERIES_CATEGORIES_JSON)
                    "get_series" -> LocalXtreamServer.HttpResponse(body = SERIES_JSON)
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

        val newsOne = state.channels.first { it.section == Section.LIVE && it.name == NEWS_ONE_NAME }
        val newsTwo = state.channels.first { it.section == Section.LIVE && it.name == NEWS_TWO_NAME }
        val adultLive = state.channels.first { it.section == Section.LIVE && it.group == ADULT_LIVE_GROUP }
        val sportsOne = state.channels.first { it.section == Section.LIVE && it.group == SPORTS_LIVE_GROUP }
        val movie = state.channels.first { it.section == Section.MOVIES }
        val series = state.channels.first { it.section == Section.SERIES }
        return LoadedCatalog(
            newsOne = newsOne,
            newsTwo = newsTwo,
            adultLive = adultLive,
            sportsOne = sportsOne,
            movie = movie,
            series = series,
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

    private fun awaitViewModelJobsCompleted(
        vm: MainViewModel,
        description: String,
        timeoutMs: Long = 5_000L,
    ) {
        lateinit var childJobs: List<Job>
        onMain {
            val scopeJob = checkNotNull(vm.viewModelScope.coroutineContext[Job]) {
                "Expected viewModelScope to have a parent Job ($description)"
            }
            childJobs = scopeJob.children.toList()
        }
        if (childJobs.isEmpty()) return
        runBlocking {
            try {
                withTimeout(timeoutMs) {
                    childJobs.joinAll()
                }
            } catch (e: TimeoutCancellationException) {
                throw AssertionError(
                    "Timed out after ${timeoutMs}ms waiting for ${childJobs.size} ViewModel job(s) to complete ($description)",
                    e,
                )
            }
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

        const val NEWS_LIVE_GROUP = "News"
        const val ADULT_LIVE_GROUP = "Adult Live"
        const val SPORTS_LIVE_GROUP = "Sports"
        const val MOVIE_GROUP = "Sci-Fi"
        const val SERIES_GROUP = "Drama"

        const val NEWS_ONE_NAME = "Local News HD"
        const val NEWS_ONE_ALIAS_NAME = "Local News HD Alias"
        const val NEWS_TWO_NAME = "Evening News"

        const val ADULT_LIVE_STREAM_ID = "102"
        const val SPORTS_ONE_STREAM_ID = "103"

        const val LIVE_CATEGORIES_JSON =
            """[{"category_id":"10","category_name":"$NEWS_LIVE_GROUP"},{"category_id":"11","category_name":"$ADULT_LIVE_GROUP"},{"category_id":"12","category_name":"$SPORTS_LIVE_GROUP"}]"""

        const val LIVE_STREAMS_JSON =
            """[{"stream_id":101,"name":"$NEWS_ONE_NAME","category_id":"10","stream_icon":"/icons/news1.png","epg_channel_id":"news.1"},{"stream_id":104,"name":"$NEWS_TWO_NAME","category_id":"10","stream_icon":"/icons/news2.png","epg_channel_id":"news.2"},{"stream_id":102,"name":"Late Night Adult","category_id":"11","stream_icon":"/icons/adult.png","epg_channel_id":"adult.live"},{"stream_id":103,"name":"Sports One","category_id":"12","stream_icon":"/icons/sports.png","epg_channel_id":"sports.one"}]"""

        const val LIVE_STREAMS_WITH_ALIAS_JSON =
            """[{"stream_id":101,"name":"$NEWS_ONE_NAME","category_id":"10","stream_icon":"/icons/news1.png","epg_channel_id":"news.1"},{"stream_id":101,"name":"$NEWS_ONE_ALIAS_NAME","category_id":"10","stream_icon":"/icons/news1.png","epg_channel_id":"news.1"},{"stream_id":104,"name":"$NEWS_TWO_NAME","category_id":"10","stream_icon":"/icons/news2.png","epg_channel_id":"news.2"},{"stream_id":102,"name":"Late Night Adult","category_id":"11","stream_icon":"/icons/adult.png","epg_channel_id":"adult.live"},{"stream_id":103,"name":"Sports One","category_id":"12","stream_icon":"/icons/sports.png","epg_channel_id":"sports.one"}]"""

        const val VOD_CATEGORIES_JSON =
            """[{"category_id":"20","category_name":"$MOVIE_GROUP"}]"""

        const val VOD_STREAMS_JSON =
            """[{"stream_id":202,"name":"Orbit Run","category_id":"20","container_extension":"mkv","stream_icon":"/icons/orbit.png"}]"""

        const val SERIES_CATEGORIES_JSON =
            """[{"category_id":"30","category_name":"$SERIES_GROUP"}]"""

        const val SERIES_JSON =
            """[{"series_id":303,"name":"Station Nine","category_id":"30","cover":"/icons/station.png"}]"""

        const val SHORT_EPG_JSON =
            """{"epg_listings":[{"title":"Synthetic Program","start":"2026-01-01 10:00:00","end":"2026-01-01 11:00:00"}]}"""
    }
}
