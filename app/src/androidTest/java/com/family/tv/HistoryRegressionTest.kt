package com.family.tv

import android.app.Application
import android.content.Context
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.family.tv.data.PlaylistRepository
import com.family.tv.data.Section
import com.family.tv.data.Source
import com.family.tv.ui.MainViewModel
import com.family.tv.ui.UiState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class HistoryRegressionTest {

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
    fun clearWatchProgressEmptiesRecentProgressAndSeriesPointersWhilePreservingFavorites() {
        val seed = seedHistoryAndFavorites()
        val vm = createViewModel()

        val initial = vm.state.value
        assertEquals(listOf(seed.movieKey, seed.liveKey), initial.recent)
        assertTrue(initial.watchProgress.containsKey(seed.movieUrl))
        assertEquals(seed.episodeUrl, initial.seriesLastEpisode[seed.seriesId])
        assertEquals(setOf(seed.favoriteKey), initial.favorites)

        onMain { vm.clearWatchProgress() }

        val cleared = vm.state.value
        assertTrue("Expected recent to be empty immediately after clearWatchProgress", cleared.recent.isEmpty())
        assertTrue("Expected watchProgress to be empty after clearWatchProgress", cleared.watchProgress.isEmpty())
        assertTrue("Expected seriesLastEpisode to be empty after clearWatchProgress", cleared.seriesLastEpisode.isEmpty())
        assertEquals("Expected favorites to remain unchanged", setOf(seed.favoriteKey), cleared.favorites)
    }

    @Test
    fun freshRepositoryAndNewViewModelObserveClearedHistoryAfterClearWatchProgress() {
        val seed = seedHistoryAndFavorites()
        val firstVm = createViewModel()

        onMain { firstVm.clearWatchProgress() }

        val freshRepo = PlaylistRepository(app)
        assertTrue("Expected fresh repository recent to be empty", freshRepo.recent().isEmpty())
        assertTrue("Expected fresh repository watch progress to be empty", freshRepo.allProgress().isEmpty())
        assertTrue("Expected fresh repository series pointers to be empty", freshRepo.seriesEpisodeMap().isEmpty())
        assertEquals("Expected fresh repository favorites to remain unchanged", setOf(seed.favoriteKey), freshRepo.favorites())

        val secondVm = createViewModel()
        val restored = secondVm.state.value
        assertTrue("Expected new ViewModel recent to be empty", restored.recent.isEmpty())
        assertTrue("Expected new ViewModel watchProgress to be empty", restored.watchProgress.isEmpty())
        assertTrue("Expected new ViewModel seriesLastEpisode to be empty", restored.seriesLastEpisode.isEmpty())
        assertEquals("Expected new ViewModel favorites to remain unchanged", setOf(seed.favoriteKey), restored.favorites)
    }

    @Test
    fun openingMovieInfoDoesNotRecordRecentUntilMoviePlaybackStarts() {
        val server = startServer()
        val vm = createViewModel()
        val loaded = loadFixtureChannels(vm, server)

        val movie = loaded.channels.first { it.section == Section.MOVIES }
        val movieKey = PlaylistRepository.channelKey(movie)
        assertTrue("Expected empty recent before opening movie info", vm.state.value.recent.isEmpty())

        onMain { vm.open(movie) }
        val afterOpen = awaitState(vm, description = "movie info to settle") {
            it.selectedMovie == movie && !it.loadingMovieInfo
        }

        assertEquals(movie, afterOpen.selectedMovie)
        assertNull("Opening movie info must not start playback", afterOpen.nowPlaying)
        assertTrue("Opening movie info must not add to recent", afterOpen.recent.isEmpty())
        assertTrue("Opening movie info must not persist recent", PlaylistRepository(app).recent().isEmpty())

        onMain { vm.playSelectedMovie() }

        val afterPlay = vm.state.value
        assertEquals(movie, afterPlay.nowPlaying)
        assertNull(afterPlay.selectedMovie)
        assertEquals(listOf(movieKey), afterPlay.recent)
        assertEquals(listOf(movieKey), PlaylistRepository(app).recent())
    }

    @Test
    fun openingSeriesInfoDoesNotRecordRecentUntilEpisodePlaybackRecordsParentSeriesKey() {
        val server = startServer()
        val vm = createViewModel()
        val loaded = loadFixtureChannels(vm, server)

        val series = loaded.channels.first {
            it.section == Section.SERIES && it.seriesId == LocalXtreamServer.SERIES_ID
        }
        val seriesKey = PlaylistRepository.channelKey(series)
        assertTrue("Expected empty recent before opening series info", vm.state.value.recent.isEmpty())

        onMain { vm.open(series) }
        val afterOpen = awaitState(vm, description = "series episodes to load") {
            it.series == series && it.episodes != null
        }

        assertEquals(series, afterOpen.series)
        assertNull("Opening series info must not start playback", afterOpen.nowPlaying)
        assertTrue("Expected fixture series to have episodes", !afterOpen.episodes.isNullOrEmpty())
        assertTrue("Opening series info must not add to recent", afterOpen.recent.isEmpty())
        assertTrue("Opening series info must not persist recent", PlaylistRepository(app).recent().isEmpty())

        val episode = afterOpen.episodes!!.first()
        onMain { vm.playEpisode(episode) }

        val afterPlay = vm.state.value
        val playing = afterPlay.nowPlaying
        assertNotNull("Expected episode playback to start", playing)
        assertEquals(episode.url, playing!!.url)
        assertNotEquals(
            "Playback recent key must be parent series key rather than episode playback key",
            PlaylistRepository.channelKey(playing),
            seriesKey,
        )
        assertEquals(listOf(seriesKey), afterPlay.recent)
        assertEquals(listOf(seriesKey), PlaylistRepository(app).recent())
        assertEquals(episode.url, afterPlay.seriesLastEpisode[LocalXtreamServer.SERIES_ID])
    }

    @Test
    fun livePlaybackRecordsRecentAndDeduplicatesRepeatedPlayback() {
        val server = startServer(
            responseOverride = { action, _ ->
                if (action == "get_live_streams") {
                    LocalXtreamServer.HttpResponse(
                        body = """[{"stream_id":101,"name":"Local News HD","category_id":"10","stream_icon":"/icons/news.png","epg_channel_id":"news.hd"},{"stream_id":102,"name":"Sports One","category_id":"10","stream_icon":"/icons/sports.png","epg_channel_id":"sports.one"}]"""
                    )
                } else {
                    null
                }
            }
        )
        val vm = createViewModel()
        val loaded = loadFixtureChannels(vm, server)

        val liveChannels = loaded.channels.filter { it.section == Section.LIVE }
        assertTrue("Expected at least two live fixture channels", liveChannels.size >= 2)
        val firstLive = liveChannels[0]
        val secondLive = liveChannels[1]
        val firstKey = PlaylistRepository.channelKey(firstLive)
        val secondKey = PlaylistRepository.channelKey(secondLive)

        onMain { vm.open(firstLive) }
        assertEquals(firstLive, vm.state.value.nowPlaying)
        assertEquals(listOf(firstKey), vm.state.value.recent)

        onMain { vm.open(secondLive) }
        assertEquals(secondLive, vm.state.value.nowPlaying)
        assertEquals(listOf(secondKey, firstKey), vm.state.value.recent)

        onMain { vm.open(firstLive) }
        assertEquals(firstLive, vm.state.value.nowPlaying)
        assertEquals(listOf(firstKey, secondKey), vm.state.value.recent)
        assertEquals(listOf(firstKey, secondKey), PlaylistRepository(app).recent())
    }

    private data class SeededHistory(
        val liveKey: String,
        val movieUrl: String,
        val movieKey: String,
        val seriesId: Int,
        val episodeUrl: String,
        val favoriteKey: String,
    )

    private fun seedHistoryAndFavorites(): SeededHistory {
        val repo = PlaylistRepository(app)
        val liveKey = "LIVE:http://127.0.0.1/live/101.m3u8"
        val movieUrl = "http://127.0.0.1/movie/202.mkv"
        val movieKey = "MOVIES:$movieUrl"
        val seriesId = LocalXtreamServer.SERIES_ID
        val episodeUrl = "http://127.0.0.1/series/404.mp4"
        val favoriteKey = "LIVE:http://127.0.0.1/live/999.m3u8"

        repo.recordRecent(liveKey)
        repo.recordRecent(movieKey)
        repo.saveProgress(movieUrl, 60_000L, 120_000L)
        repo.recordSeriesEpisode(seriesId, episodeUrl)
        repo.toggleFavorite(favoriteKey)

        return SeededHistory(
            liveKey = liveKey,
            movieUrl = movieUrl,
            movieKey = movieKey,
            seriesId = seriesId,
            episodeUrl = episodeUrl,
            favoriteKey = favoriteKey,
        )
    }

    private fun startServer(
        responseOverride: ((action: String?, queryParams: Map<String, String>) -> LocalXtreamServer.HttpResponse?)? = null,
    ): LocalXtreamServer = LocalXtreamServer(responseOverride = responseOverride).also { servers += it }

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

    private fun loadFixtureChannels(vm: MainViewModel, server: LocalXtreamServer): UiState {
        val source = Source.Xtream(server.host, "testuser", "testpass")
        onMain { vm.load(source) }
        val state = awaitState(vm, description = "fixture channels to load") {
            !it.loading && (it.channels.isNotEmpty() || it.error != null)
        }
        assertNull("Expected fixture load to succeed, got error: ${state.error}", state.error)
        assertTrue("Expected non-empty fixture channels", state.channels.isNotEmpty())
        return state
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
    }
}
