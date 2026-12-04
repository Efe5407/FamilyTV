@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.family.tv

import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import androidx.test.platform.app.InstrumentationRegistry
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.darkColorScheme
import com.family.tv.data.AppLanguage
import com.family.tv.data.Channel
import com.family.tv.data.Episode
import com.family.tv.data.Section
import com.family.tv.data.SubtitleSize
import com.family.tv.data.WatchProgress
import com.family.tv.ui.AppStrings
import com.family.tv.ui.EpisodesScreen
import com.family.tv.ui.LivePlaybackSession
import com.family.tv.ui.LiveTvScreen
import com.family.tv.ui.PlayerScreen
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

@androidx.annotation.OptIn(UnstableApi::class)
class PlaybackRegressionTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val strings = AppStrings(AppLanguage.EN)
    private var mounted by mutableStateOf(true)
    private var mediaServer: LoopbackMp4Server? = null

    @Before
    fun setUp() {
        mounted = true
    }

    @After
    fun tearDown() {
        composeRule.mainClock.autoAdvance = true
        composeRule.runOnUiThread { mounted = false }
        runCatching { composeRule.waitForIdle() }.fold(onSuccess = {}, onFailure = {})
        mediaServer?.close()
        mediaServer = null
    }

    // ---- F13: Timeline scrub preview debounce & ownership ----

    @Test
    fun f13_scrubPreviewCancelledWithBack_doesNotGhostSeek() {
        val server = startMediaServer()
        mountVodPlayer(url = server.url("/f13-cancel.mp4"))

        preparePausedVodAt(targetMs = 5_000L)
        focusScrubberFromHud()

        val posBeforePreview = onPlayer { it.currentPosition }
        withManualComposeClock {
            val previewStartedVirtualMs = composeRule.mainClock.currentTime
            dispatchKey(KeyEvent.KEYCODE_DPAD_RIGHT)

            advanceComposeFramesUntil(
                maxVirtualMs = 300L,
                failureMessage = { "Expected +15s scrub preview badge after DPAD_RIGHT on scrubber" },
            ) { nodeExists(hasText("+15s")) }
            composeRule.mainClock.advanceTimeByFrame()

            val virtualElapsedBeforeCancel = composeRule.mainClock.currentTime - previewStartedVirtualMs
            assertTrue(
                "Test timing window missed: preview detection took ${virtualElapsedBeforeCancel}ms of Compose clock (>= 550ms)",
                virtualElapsedBeforeCancel < 550L,
            )

            triggerBack()

            advanceComposeFramesUntil(
                maxVirtualMs = 300L,
                failureMessage = { "Expected Back to cancel active +15s scrub preview" },
            ) { !nodeExists(hasText("+15s")) }

            val virtualElapsedAfterCancel = composeRule.mainClock.currentTime - previewStartedVirtualMs
            assertTrue(
                "Test timing window missed: cancel completed at ${virtualElapsedAfterCancel}ms of Compose clock (>= 650ms)",
                virtualElapsedAfterCancel < 650L,
            )

            // Advance Compose clock past the 650ms debounce window so any leaked pending seek fires.
            composeRule.mainClock.advanceTimeBy(950L)
            composeRule.waitForIdle()
        }

        // Allow any leaked real-player seek triggered by the debounce to settle.
        SystemClock.sleep(150L)
        composeRule.waitForIdle()

        val posAfterDebounce = onPlayer { it.currentPosition }
        assertTrue(
            "Cancelled scrub preview ghost-seeked from ${posBeforePreview}ms to ${posAfterDebounce}ms",
            abs(posAfterDebounce - posBeforePreview) <= 1_500L,
        )
    }

    @Test
    fun f13_scrubPreviewCommittedWithCenter_newerSeekNotOverriddenByOldDebounce() {
        val server = startMediaServer()
        mountVodPlayer(url = server.url("/f13-commit-override.mp4"))

        preparePausedVodAt(targetMs = 5_000L)
        focusScrubberFromHud()

        val newerTargetMs = 2_000L
        withManualComposeClock {
            val previewStartedVirtualMs = composeRule.mainClock.currentTime
            dispatchKey(KeyEvent.KEYCODE_DPAD_RIGHT)

            advanceComposeFramesUntil(
                maxVirtualMs = 300L,
                failureMessage = { "Expected +15s scrub preview badge after DPAD_RIGHT on scrubber" },
            ) { nodeExists(hasText("+15s")) }
            composeRule.mainClock.advanceTimeByFrame()

            dispatchKey(KeyEvent.KEYCODE_DPAD_CENTER)

            advanceComposeFramesUntil(
                maxVirtualMs = 300L,
                failureMessage = { "Expected DPAD_CENTER to commit scrub preview and clear +15s badge" },
            ) { !nodeExists(hasText("+15s")) }

            val virtualElapsedBeforeNewerSeek = composeRule.mainClock.currentTime - previewStartedVirtualMs
            assertTrue(
                "Test timing window missed: commit took ${virtualElapsedBeforeNewerSeek}ms of Compose clock (>= 550ms)",
                virtualElapsedBeforeNewerSeek < 550L,
            )

            onPlayer { it.seekTo(newerTargetMs) }

            waitUntilBounded(
                timeoutMs = 1_500L,
                pollIntervalMs = 20L,
                failureMessage = { "Expected newer player.seekTo(${newerTargetMs}ms) to take effect" },
            ) { onPlayer { it.currentPosition <= 4_000L } }

            // Advance Compose clock past the old 650ms debounce window; old preview (~20s) must not override newerTargetMs.
            composeRule.mainClock.advanceTimeBy(950L)
            composeRule.waitForIdle()
        }

        // Allow any leaked real-player seek triggered by the old debounce to settle.
        SystemClock.sleep(150L)
        composeRule.waitForIdle()

        val posAfterOldDebounce = onPlayer { it.currentPosition }
        assertTrue(
            "Old scrub debounce overrode newer seek (${newerTargetMs}ms): position became ${posAfterOldDebounce}ms",
            posAfterOldDebounce in 0L..4_500L,
        )
    }

    @Test
    fun f13_scrubPreviewDebounceCompletesNormally_seeksOnceAndRemainsUsable() {
        val server = startMediaServer()
        mountVodPlayer(url = server.url("/f13-normal.mp4"))

        preparePausedVodAt(targetMs = 5_000L)
        focusScrubberFromHud()

        val posBefore = onPlayer { it.currentPosition }
        val expectedTargetMs = posBefore + 15_000L
        withManualComposeClock {
            dispatchKey(KeyEvent.KEYCODE_DPAD_RIGHT)

            advanceComposeFramesUntil(
                maxVirtualMs = 300L,
                failureMessage = { "Expected +15s scrub preview badge after DPAD_RIGHT on scrubber" },
            ) { nodeExists(hasText("+15s")) }
            composeRule.mainClock.advanceTimeByFrame()

            // Advance Compose clock past the 650ms debounce so the LaunchedEffect commits the seek.
            composeRule.mainClock.advanceTimeBy(800L)
            composeRule.waitForIdle()
        }

        waitUntilBounded(
            timeoutMs = 2_500L,
            pollIntervalMs = 30L,
            failureMessage = {
                val actual = onPlayer { it.currentPosition }
                "Expected normal 650ms debounce to commit preview near ${expectedTargetMs}ms, actual=${actual}ms"
            },
        ) {
            !nodeExists(hasText("+15s")) && abs(onPlayer { it.currentPosition } - expectedTargetMs) <= 2_500L
        }

        // Verify controls remain usable after debounce commit.
        dispatchKey(KeyEvent.KEYCODE_DPAD_DOWN)
        waitUntilBounded(
            timeoutMs = 1_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected DPAD_DOWN from scrubber to return focus to Play button" },
        ) { isNodeFocused(strings.play) }

        composeRule.onNodeWithText(strings.play).assertIsFocused()
        dispatchKey(KeyEvent.KEYCODE_DPAD_CENTER)

        waitUntilBounded(
            timeoutMs = 2_000L,
            pollIntervalMs = 30L,
            failureMessage = { "Expected Play transport to resume playback after scrub debounce" },
        ) { onPlayer { it.playWhenReady } }
    }

    // ---- F14: Up Next countdown focus stability ----

    @Test
    fun f14_upNextCountdown_cancelKeepsFocusAcrossTicks_andPlayNowStaysUsable() {
        val server = startMediaServer()
        val nextEpisodeCalls = AtomicInteger(0)
        mountVodPlayer(
            url = server.url("/f14-upnext.mp4"),
            section = Section.SERIES,
            nextEpisodeTitle = "S1E2 • Next Episode",
            onPlayNextEpisode = { nextEpisodeCalls.incrementAndGet() },
        )

        waitForPlayerReadyWithDuration()
        onPlayer { player ->
            player.seekTo((player.duration - 400L).coerceAtLeast(0L))
            player.play()
        }

        waitUntilBounded(
            timeoutMs = 5_000L,
            pollIntervalMs = 30L,
            failureMessage = { "Expected real STATE_ENDED to show Up Next overlay with Play Now and Cancel" },
        ) {
            onPlayer { it.playbackState == Player.STATE_ENDED } &&
                nodeExists(hasText(strings.playNow)) &&
                nodeExists(hasText(strings.cancel))
        }

        waitUntilBounded(
            timeoutMs = 1_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected Play Now to receive initial focus when Up Next appears" },
        ) { isNodeFocused(strings.playNow) }
        composeRule.onNodeWithText(strings.playNow).assertIsFocused()

        withManualComposeClock {
            dispatchKey(KeyEvent.KEYCODE_DPAD_RIGHT)
            advanceComposeFramesUntil(
                maxVirtualMs = 300L,
                failureMessage = { "Expected DPAD_RIGHT to move focus from Play Now to Cancel" },
            ) { isNodeFocused(strings.cancel) }
            composeRule.onNodeWithText(strings.cancel).assertIsFocused()

            val initialCountdown = readCountdownText()
            assertNotNull("Expected countdown label to be visible", initialCountdown)

            advanceComposeFramesUntil(
                maxVirtualMs = 1_500L,
                stepMs = 100L,
                failureMessage = { "Expected Up Next countdown to tick at least once from '$initialCountdown'" },
            ) {
                val current = readCountdownText()
                current != null && current != initialCountdown
            }
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()

            composeRule.onNodeWithText(strings.cancel).assertIsFocused()

            // Move back to Play Now and verify one-shot next-episode activation remains usable.
            dispatchKey(KeyEvent.KEYCODE_DPAD_LEFT)
            advanceComposeFramesUntil(
                maxVirtualMs = 300L,
                failureMessage = { "Expected DPAD_LEFT to move focus back to Play Now" },
            ) { isNodeFocused(strings.playNow) }
            composeRule.onNodeWithText(strings.playNow).assertIsFocused()

            dispatchKey(KeyEvent.KEYCODE_DPAD_CENTER)
            advanceComposeFramesUntil(
                maxVirtualMs = 300L,
                failureMessage = { "Expected DPAD_CENTER on Play Now to invoke next-episode callback once" },
            ) { nextEpisodeCalls.get() == 1 && !nodeExists(hasText(strings.playNow)) }

            composeRule.mainClock.advanceTimeBy(5_000L)
            composeRule.waitForIdle()
            assertEquals("Next-episode callback must be one-shot", 1, nextEpisodeCalls.get())
        }
    }

    // ---- V05: Ended VOD replay & LIVE local EOF recovery ----

    @Test
    fun v05_endedVodWithoutNextEpisode_playTransportRestartsPlayback() {
        val server = startMediaServer()
        mountVodPlayer(
            url = server.url("/v05-vod-ended.mp4"),
            section = Section.MOVIES,
            onPlayNextEpisode = null,
        )

        waitForPlayerReadyWithDuration()
        onPlayer { player ->
            player.seekTo((player.duration - 400L).coerceAtLeast(0L))
            player.play()
        }

        waitUntilBounded(
            timeoutMs = 5_000L,
            pollIntervalMs = 30L,
            failureMessage = { "Expected VOD without next episode to reach STATE_ENDED" },
        ) { onPlayer { it.playbackState == Player.STATE_ENDED } }

        ensureHudPrimaryButtonFocused(expectedLabel = strings.play)
        composeRule.onNodeWithText(strings.play).assertIsFocused()
        dispatchKey(KeyEvent.KEYCODE_DPAD_CENTER)

        waitUntilBounded(
            timeoutMs = 4_000L,
            pollIntervalMs = 40L,
            failureMessage = {
                val snap = onPlayer { "state=${it.playbackState}, isPlaying=${it.isPlaying}, pos=${it.currentPosition}/${it.duration}" }
                "Expected Play transport on ended VOD to restart playback rather than stay at EOF ($snap)"
            },
        ) {
            onPlayer {
                it.playbackState == Player.STATE_READY &&
                    it.isPlaying &&
                    it.duration > 0L &&
                    it.currentPosition < it.duration - 5_000L
            }
        }
    }

    @Test
    fun v05_liveChannelReachingLocalEof_recoversOrShowsUsableRetry() {
        val server = startMediaServer()
        mountVodPlayer(
            url = server.url("/v05-live-eof.mp4"),
            section = Section.LIVE,
            onPlayNextEpisode = null,
        )

        waitForPlayerReadyWithDuration()

        val sawEnded = AtomicBoolean(false)
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    sawEnded.set(true)
                }
            }
        }
        onPlayer { it.addListener(listener) }
        try {
            onPlayer { player ->
                player.seekTo((player.duration - 400L).coerceAtLeast(0L))
                player.play()
            }

            waitUntilBounded(
                timeoutMs = 5_000L,
                pollIntervalMs = 30L,
                failureMessage = { "Expected LIVE channel backed by finite MP4 to reach local STATE_ENDED" },
            ) { sawEnded.get() }

            var recoveredAutomatically = false
            var retryButtonVisible = false
            waitUntilBounded(
                timeoutMs = 5_000L,
                pollIntervalMs = 50L,
                failureMessage = {
                    val snap = onPlayer { "state=${it.playbackState}, isPlaying=${it.isPlaying}, pos=${it.currentPosition}/${it.duration}" }
                    "LIVE channel remained silently frozen in STATE_ENDED with neither automatic reconnect nor Retry Now ($snap)"
                },
            ) {
                recoveredAutomatically = onPlayer {
                    it.playbackState == Player.STATE_READY &&
                        it.isPlaying &&
                        it.duration > 0L &&
                        it.currentPosition < it.duration - 5_000L
                }
                retryButtonVisible = nodeExists(hasText(strings.retryNow))
                recoveredAutomatically || retryButtonVisible
            }

            if (!recoveredAutomatically && retryButtonVisible) {
                composeRule.onNodeWithText(strings.retryNow)
                    .performSemanticsAction(SemanticsActions.RequestFocus)
                waitUntilBounded(
                    timeoutMs = 1_000L,
                    pollIntervalMs = 25L,
                    failureMessage = { "Expected Retry Now button to accept TV focus" },
                ) { isNodeFocused(strings.retryNow) }
                composeRule.onNodeWithText(strings.retryNow).assertIsFocused()

                dispatchKey(KeyEvent.KEYCODE_DPAD_CENTER)

                waitUntilBounded(
                    timeoutMs = 5_000L,
                    pollIntervalMs = 40L,
                    failureMessage = {
                        val snap = onPlayer { "state=${it.playbackState}, isPlaying=${it.isPlaying}, pos=${it.currentPosition}/${it.duration}" }
                        "Expected Retry Now on LIVE EOF to leave STATE_ENDED and resume playback ($snap)"
                    },
                ) {
                    onPlayer { it.playbackState == Player.STATE_READY && it.isPlaying }
                }
            }
        } finally {
            runCatching { onPlayer { it.removeListener(listener) } }.fold(onSuccess = {}, onFailure = {})
        }
    }

    // ---- V04: EpisodesScreen focus & transitions ----

    @Test
    fun v04_episodesScreen_offscreenResumeTarget_scrolledIntoViewAndFocused() {
        val episodes = (1..30).map { i ->
            Episode(
                season = 1,
                number = i,
                title = "Episode $i",
                url = "http://127.0.0.1/series/ep$i.mp4",
            )
        }
        val targetEpisode = episodes[24] // Episode 25 of 30 (well offscreen initially)
        val progress = mapOf(
            targetEpisode.url to WatchProgress(positionMs = 600_000L, durationMs = 1_800_000L)
        )
        val played = mutableListOf<Episode>()

        setTvContent {
            EpisodesScreen(
                series = sampleSeries(),
                episodes = episodes,
                watchProgress = progress,
                strings = strings,
                onPlay = { played += it },
                onBack = {},
            )
        }

        val targetMatcher = hasText("E25 — Episode 25", substring = true)
        waitUntilBounded(
            timeoutMs = 3_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected offscreen resume target Episode 25 to scroll into view and gain focus" },
        ) {
            nodeExists(targetMatcher) && isMatcherFocused(targetMatcher)
        }

        composeRule.onNode(targetMatcher).assertIsDisplayed().assertIsFocused()
        dispatchKey(KeyEvent.KEYCODE_DPAD_CENTER)

        waitUntilBounded(
            timeoutMs = 1_500L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected DPAD_CENTER on focused Episode 25 to invoke onPlay" },
        ) { played.size == 1 }
        assertEquals(25, played.first().number)
    }

    @Test
    fun v04_episodesScreen_loadingBackUsable_andPopulatedFocusesFirstEpisode() {
        var episodesState by mutableStateOf<List<Episode>?>(null)
        val backCalls = AtomicInteger(0)
        val played = mutableListOf<Episode>()

        setTvContent {
            EpisodesScreen(
                series = sampleSeries(),
                episodes = episodesState,
                watchProgress = emptyMap(),
                strings = strings,
                onPlay = { played += it },
                onBack = { backCalls.incrementAndGet() },
            )
        }

        composeRule.onNodeWithText(strings.loadingEpisodes).assertIsDisplayed()
        composeRule.onNodeWithText(strings.back)
            .performSemanticsAction(SemanticsActions.RequestFocus)
        waitUntilBounded(
            timeoutMs = 1_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected Back button to be focusable while episodes are loading" },
        ) { isNodeFocused(strings.back) }
        composeRule.onNodeWithText(strings.back).assertIsFocused()

        dispatchKey(KeyEvent.KEYCODE_DPAD_CENTER)
        waitUntilBounded(
            timeoutMs = 1_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected DPAD_CENTER on loading Back button to invoke onBack once" },
        ) { backCalls.get() == 1 }

        val populated = (1..5).map { i ->
            Episode(
                season = 1,
                number = i,
                title = "Loaded $i",
                url = "http://127.0.0.1/series/loaded$i.mp4",
            )
        }
        composeRule.runOnUiThread { episodesState = populated }

        val firstEpMatcher = hasText("E1 — Loaded 1", substring = true)
        waitUntilBounded(
            timeoutMs = 3_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected loading -> populated transition to focus first real episode" },
        ) { nodeExists(firstEpMatcher) && isMatcherFocused(firstEpMatcher) }

        composeRule.onNode(firstEpMatcher).assertIsDisplayed().assertIsFocused()
        dispatchKey(KeyEvent.KEYCODE_DPAD_CENTER)

        waitUntilBounded(
            timeoutMs = 1_500L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected DPAD_CENTER on focused first episode to invoke onPlay" },
        ) { played.size == 1 }
        assertEquals(1, played.first().number)
    }

    @Test
    fun v04_episodesScreen_emptyList_showsNoEpisodesAndBackStaysUsable() {
        val backCalls = AtomicInteger(0)
        val played = mutableListOf<Episode>()

        setTvContent {
            EpisodesScreen(
                series = sampleSeries(),
                episodes = emptyList(),
                watchProgress = emptyMap(),
                strings = strings,
                onPlay = { played += it },
                onBack = { backCalls.incrementAndGet() },
            )
        }

        composeRule.onNodeWithText(strings.noEpisodes).assertIsDisplayed()

        composeRule.onNodeWithText(strings.back)
            .performSemanticsAction(SemanticsActions.RequestFocus)
        waitUntilBounded(
            timeoutMs = 1_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected Back button to be focusable when episode list is empty" },
        ) { isNodeFocused(strings.back) }
        composeRule.onNodeWithText(strings.back).assertIsFocused()

        // Pressing Down from Back must not target a stale/detached episode FocusRequester.
        dispatchKey(KeyEvent.KEYCODE_DPAD_DOWN)
        composeRule.waitForIdle()

        composeRule.onNodeWithText(strings.back)
            .performSemanticsAction(SemanticsActions.RequestFocus)
        composeRule.onNodeWithText(strings.back).assertIsFocused()

        dispatchKey(KeyEvent.KEYCODE_DPAD_CENTER)
        waitUntilBounded(
            timeoutMs = 1_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected DPAD_CENTER on Back in empty EpisodesScreen to invoke onBack once" },
        ) { backCalls.get() == 1 }
        assertTrue("No episode should be played on empty list", played.isEmpty())
    }

    // ---- Live fullscreen Up/Down switching & HUD transport controls ----

    @Test
    fun liveFullscreen_dpadUpDown_switchesPrevNextWhenHudVisibleAndHidden_andRespectsPickers() {
        val server = startMediaServer()
        val switches = CopyOnWriteArrayList<Int>()
        mountPlayerWithSwitchCallback(
            url = server.url("/live-updown.mp4"),
            section = Section.LIVE,
            onSwitchChannel = { delta -> switches.add(delta) },
        )

        waitForPlayerReadyWithDuration()
        val aspectFitLabel = strings.aspectLabel("Fit")
        val aspectMatcher = hasText("Aspect:", substring = true)
        val audioMatcher = hasText("Audio:", substring = true)
        val subtitlesMatcher = hasText("Subtitles:", substring = true)
        ensureHudPrimaryButtonFocused(expectedLabel = aspectFitLabel)

        // HUD visible: Up -> -1 (previous), Down -> +1 (next).
        dispatchKey(KeyEvent.KEYCODE_DPAD_UP)
        dispatchKey(KeyEvent.KEYCODE_DPAD_DOWN)
        waitUntilBounded(
            timeoutMs = 1_500L,
            pollIntervalMs = 25L,
            failureMessage = {
                "Expected Live HUD-visible DPAD_UP then DPAD_DOWN to invoke onSwitchChannel(-1, +1), actual=${switches.toList()}"
            },
        ) { switches.size >= 2 }
        assertEquals(
            "Expected exact Live HUD-visible switch sequence [-1, +1]",
            listOf(-1, 1),
            switches.toList(),
        )

        // Auto-hide HUD and verify root-focused hidden HUD still switches Up -> -1, Down -> +1.
        switches.clear()
        withManualComposeClock {
            composeRule.mainClock.advanceTimeBy(5_000L)
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
        }
        waitUntilBounded(
            timeoutMs = 1_500L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected Live HUD to auto-hide before hidden-HUD channel switch check" },
        ) {
            !nodeExists(aspectMatcher) &&
                !nodeExists(audioMatcher) &&
                !nodeExists(subtitlesMatcher)
        }

        dispatchKey(KeyEvent.KEYCODE_DPAD_UP)
        dispatchKey(KeyEvent.KEYCODE_DPAD_DOWN)
        waitUntilBounded(
            timeoutMs = 1_500L,
            pollIntervalMs = 25L,
            failureMessage = {
                "Expected Live HUD-hidden DPAD_UP then DPAD_DOWN to invoke onSwitchChannel(-1, +1), actual=${switches.toList()}"
            },
        ) { switches.size >= 2 }
        assertEquals(
            "Expected exact Live HUD-hidden switch sequence [-1, +1]",
            listOf(-1, 1),
            switches.toList(),
        )

        // Wake HUD and verify active Audio picker consumes Up/Down without switching channels.
        ensureHudPrimaryButtonFocused(expectedLabel = aspectFitLabel)
        composeRule.onNode(audioMatcher).performSemanticsAction(SemanticsActions.RequestFocus)
        waitUntilBounded(
            timeoutMs = 1_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected Audio button to gain focus in Live HUD" },
        ) { isMatcherFocused(audioMatcher) }
        dispatchKey(KeyEvent.KEYCODE_DPAD_CENTER)
        waitUntilBounded(
            timeoutMs = 1_500L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected Audio picker drawer to open" },
        ) { nodeExists(hasText(strings.selectAudio)) }

        switches.clear()
        dispatchKey(KeyEvent.KEYCODE_DPAD_UP)
        composeRule.waitForIdle()
        dispatchKey(KeyEvent.KEYCODE_DPAD_DOWN)
        composeRule.waitForIdle()
        composeRule.onNodeWithText(strings.selectAudio).assertIsDisplayed()
        assertTrue(
            "DPAD Up/Down must not switch channels while Audio picker is active, actual=${switches.toList()}",
            switches.isEmpty(),
        )

        triggerBack()
        waitUntilBounded(
            timeoutMs = 1_500L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected Back to close Audio picker drawer" },
        ) { !nodeExists(hasText(strings.selectAudio)) }

        // Open Subtitles picker and verify Up/Down navigate drawer controls without switching channels.
        composeRule.onNode(subtitlesMatcher).performSemanticsAction(SemanticsActions.RequestFocus)
        waitUntilBounded(
            timeoutMs = 1_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected Subtitles button to gain focus in Live HUD" },
        ) { isMatcherFocused(subtitlesMatcher) }
        dispatchKey(KeyEvent.KEYCODE_DPAD_CENTER)
        waitUntilBounded(
            timeoutMs = 1_500L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected Subtitles picker drawer to open" },
        ) { nodeExists(hasText(strings.selectSubtitles)) }

        val offOptionMatcher = hasText("✓ ${strings.off}")
        composeRule.onNode(offOptionMatcher).performSemanticsAction(SemanticsActions.RequestFocus)
        waitUntilBounded(
            timeoutMs = 1_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected Off option in Subtitles picker to gain focus" },
        ) { isMatcherFocused(offOptionMatcher) }

        switches.clear()
        dispatchKey(KeyEvent.KEYCODE_DPAD_UP)
        waitUntilBounded(
            timeoutMs = 1_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected DPAD_UP inside Subtitles picker to navigate focus to Close" },
        ) { isNodeFocused(strings.close) }

        dispatchKey(KeyEvent.KEYCODE_DPAD_DOWN)
        waitUntilBounded(
            timeoutMs = 1_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected DPAD_DOWN inside Subtitles picker to navigate focus back to Off" },
        ) { isMatcherFocused(offOptionMatcher) }

        composeRule.onNodeWithText(strings.selectSubtitles).assertIsDisplayed()
        assertTrue(
            "DPAD Up/Down must not switch channels while Subtitles picker is active, actual=${switches.toList()}",
            switches.isEmpty(),
        )
    }

    @Test
    fun liveFullscreen_transportButtonsAbsent_aspectAudioSubtitlesUsable() {
        val server = startMediaServer()
        val switches = CopyOnWriteArrayList<Int>()
        mountPlayerWithSwitchCallback(
            url = server.url("/live-controls.mp4"),
            section = Section.LIVE,
            onSwitchChannel = { delta -> switches.add(delta) },
        )

        waitForPlayerReadyWithDuration()
        val aspectFitLabel = strings.aspectLabel("Fit")
        val aspectFillLabel = strings.aspectLabel("Fill")
        if (!nodeExists(hasText(aspectFitLabel))) {
            dispatchKey(KeyEvent.KEYCODE_DPAD_CENTER)
        }
        waitUntilBounded(
            timeoutMs = 2_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected Live HUD to be visible with '$aspectFitLabel'" },
        ) { nodeExists(hasText(aspectFitLabel)) }

        // Pause/Play and Prev Ch / Next Ch transport buttons must be absent in Live HUD.
        assertTrue(
            "Pause transport button '${strings.pause}' must be absent for Live",
            !nodeExists(hasText(strings.pause)),
        )
        assertTrue(
            "Play transport button '${strings.play}' must be absent for Live",
            !nodeExists(hasText(strings.play)),
        )
        assertTrue(
            "Previous channel transport button '${strings.prevCh}' must be absent for Live",
            !nodeExists(hasText(strings.prevCh)),
        )
        assertTrue(
            "Next channel transport button '${strings.nextCh}' must be absent for Live",
            !nodeExists(hasText(strings.nextCh)),
        )

        // Aspect: Fit receives initial focus automatically and toggles to Aspect: Fill while staying playing.
        waitUntilBounded(
            timeoutMs = 2_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected '$aspectFitLabel' to automatically receive focus in Live HUD" },
        ) { isNodeFocused(aspectFitLabel) }
        composeRule.onNodeWithText(aspectFitLabel).assertIsDisplayed().assertIsFocused()

        dispatchKey(KeyEvent.KEYCODE_DPAD_CENTER)
        waitUntilBounded(
            timeoutMs = 2_000L,
            pollIntervalMs = 30L,
            failureMessage = { "Expected activating '$aspectFitLabel' to switch to '$aspectFillLabel' while keeping Live playing" },
        ) { nodeExists(hasText(aspectFillLabel)) && onPlayer { it.playWhenReady } }
        composeRule.onNodeWithText(aspectFillLabel).assertIsDisplayed()
        assertTrue(
            "Expected Live playback to remain playing after toggling aspect ratio",
            onPlayer { it.playWhenReady },
        )

        // Audio picker remains usable and restores focus to Audio button on Back.
        val audioMatcher = hasText("Audio:", substring = true)
        composeRule.onNode(audioMatcher).assertIsDisplayed()
        composeRule.onNode(audioMatcher).performSemanticsAction(SemanticsActions.RequestFocus)
        waitUntilBounded(
            timeoutMs = 1_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected Audio button to accept focus in Live HUD" },
        ) { isMatcherFocused(audioMatcher) }
        dispatchKey(KeyEvent.KEYCODE_DPAD_CENTER)
        waitUntilBounded(
            timeoutMs = 1_500L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected Audio button to open Audio track picker" },
        ) { nodeExists(hasText(strings.selectAudio)) }
        triggerBack()
        waitUntilBounded(
            timeoutMs = 1_500L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected Back to close Audio track picker" },
        ) { !nodeExists(hasText(strings.selectAudio)) }
        waitUntilBounded(
            timeoutMs = 1_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected closing Audio picker to restore focus to Audio button" },
        ) { isMatcherFocused(audioMatcher) }
        composeRule.onNode(audioMatcher).assertIsFocused()

        // Subtitles picker remains usable and restores focus to Subtitles button on Back.
        val subtitlesMatcher = hasText("Subtitles:", substring = true)
        composeRule.onNode(subtitlesMatcher).assertIsDisplayed()
        composeRule.onNode(subtitlesMatcher).performSemanticsAction(SemanticsActions.RequestFocus)
        waitUntilBounded(
            timeoutMs = 1_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected Subtitles button to accept focus in Live HUD" },
        ) { isMatcherFocused(subtitlesMatcher) }
        dispatchKey(KeyEvent.KEYCODE_DPAD_CENTER)
        waitUntilBounded(
            timeoutMs = 1_500L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected Subtitles button to open Subtitles picker" },
        ) { nodeExists(hasText(strings.selectSubtitles)) }
        triggerBack()
        waitUntilBounded(
            timeoutMs = 1_500L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected Back to close Subtitles picker" },
        ) { !nodeExists(hasText(strings.selectSubtitles)) }
        waitUntilBounded(
            timeoutMs = 1_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected closing Subtitles picker to restore focus to Subtitles button" },
        ) { isMatcherFocused(subtitlesMatcher) }
        composeRule.onNode(subtitlesMatcher).assertIsFocused()
    }

    @Test
    fun liveFullscreen_hudHidesAfterThreeSeconds_andInteractionResetsTimeout() {
        val server = startMediaServer()
        val switches = CopyOnWriteArrayList<Int>()
        mountPlayerWithSwitchCallback(
            url = server.url("/live-hud-timer.mp4"),
            section = Section.LIVE,
            onSwitchChannel = { delta -> switches.add(delta) },
        )

        waitForPlayerReadyWithDuration()
        val aspectFitLabel = strings.aspectLabel("Fit")
        val aspectMatcher = hasText(aspectFitLabel)
        val audioMatcher = hasText("Audio:", substring = true)
        val subtitlesMatcher = hasText("Subtitles:", substring = true)

        withManualComposeClock {
            // Settle any initial startup HUD to hidden so the 3000ms timing window starts cleanly at t = 0.
            composeRule.mainClock.advanceTimeBy(5_000L)
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
            assertTrue(
                "Expected initial Live HUD to be hidden before starting 3000ms timing window",
                !nodeExists(aspectMatcher) && !nodeExists(audioMatcher) && !nodeExists(subtitlesMatcher),
            )

            // Establish HUD visible and Aspect automatically focused at t = 0.
            val firstWakeMs = composeRule.mainClock.currentTime
            dispatchKey(KeyEvent.KEYCODE_DPAD_CENTER)
            advanceComposeFramesUntil(
                maxVirtualMs = 300L,
                failureMessage = { "Expected DPAD_CENTER to show Live HUD and focus '$aspectFitLabel'" },
            ) { nodeExists(aspectMatcher) && isNodeFocused(aspectFitLabel) }
            composeRule.onNodeWithText(aspectFitLabel).assertIsDisplayed().assertIsFocused()

            // At ~2800ms virtual time, Live HUD must still be visible.
            val elapsedAfterFirstWake = composeRule.mainClock.currentTime - firstWakeMs
            assertTrue(
                "Test timing window missed: Live HUD wake took ${elapsedAfterFirstWake}ms (>= 300ms)",
                elapsedAfterFirstWake < 300L,
            )
            composeRule.mainClock.advanceTimeBy((2_800L - elapsedAfterFirstWake).coerceAtLeast(0L))
            composeRule.waitForIdle()
            composeRule.onNodeWithText(aspectFitLabel).assertIsDisplayed().assertIsFocused()
            composeRule.onNode(audioMatcher).assertIsDisplayed()

            // Past 3000ms (with small frame tolerance < 3500ms), Live HUD must be hidden.
            val elapsedBeforeFirstHide = composeRule.mainClock.currentTime - firstWakeMs
            composeRule.mainClock.advanceTimeBy((3_200L - elapsedBeforeFirstHide).coerceAtLeast(0L))
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
            val elapsedAtFirstHide = composeRule.mainClock.currentTime - firstWakeMs
            assertTrue(
                "Expected Live HUD hide check below 3500ms virtual time, actual=${elapsedAtFirstHide}ms",
                elapsedAtFirstHide < 3_500L,
            )
            assertTrue(
                "Expected Live HUD to auto-hide after 3000ms (checked at ${elapsedAtFirstHide}ms)",
                !nodeExists(aspectMatcher) && !nodeExists(audioMatcher) && !nodeExists(subtitlesMatcher),
            )

            // Wake with DPAD_CENTER and verify Aspect automatically receives focus.
            val secondWakeMs = composeRule.mainClock.currentTime
            dispatchKey(KeyEvent.KEYCODE_DPAD_CENTER)
            advanceComposeFramesUntil(
                maxVirtualMs = 300L,
                failureMessage = { "Expected DPAD_CENTER to wake hidden Live HUD and focus '$aspectFitLabel'" },
            ) { nodeExists(aspectMatcher) && isNodeFocused(aspectFitLabel) }
            composeRule.onNodeWithText(aspectFitLabel).assertIsDisplayed().assertIsFocused()

            // Advance 2000ms, then interact via DPAD_RIGHT to Audio (not Up/Down switching).
            val elapsedAfterSecondWake = composeRule.mainClock.currentTime - secondWakeMs
            composeRule.mainClock.advanceTimeBy((2_000L - elapsedAfterSecondWake).coerceAtLeast(0L))
            composeRule.waitForIdle()
            composeRule.onNodeWithText(aspectFitLabel).assertIsDisplayed().assertIsFocused()

            val interactionMs = composeRule.mainClock.currentTime
            dispatchKey(KeyEvent.KEYCODE_DPAD_RIGHT)
            advanceComposeFramesUntil(
                maxVirtualMs = 300L,
                failureMessage = { "Expected DPAD_RIGHT from Aspect to focus Audio button in Live HUD" },
            ) { isMatcherFocused(audioMatcher) }
            composeRule.onNode(audioMatcher).assertIsDisplayed().assertIsFocused()
            assertTrue(
                "Expected DPAD_RIGHT interaction not to switch Live channels, actual=${switches.toList()}",
                switches.isEmpty(),
            )

            // Advance another 2000ms (~4000ms since wake, ~2000ms since interaction): timer reset keeps HUD visible.
            val elapsedAfterInteraction = composeRule.mainClock.currentTime - interactionMs
            composeRule.mainClock.advanceTimeBy((2_000L - elapsedAfterInteraction).coerceAtLeast(0L))
            composeRule.waitForIdle()
            composeRule.onNode(audioMatcher).assertIsDisplayed().assertIsFocused()
            composeRule.onNodeWithText(aspectFitLabel).assertIsDisplayed()

            // Advance past 3000ms since last interaction (< 3500ms): Live HUD must now hide.
            val elapsedBeforeSecondHide = composeRule.mainClock.currentTime - interactionMs
            composeRule.mainClock.advanceTimeBy((3_200L - elapsedBeforeSecondHide).coerceAtLeast(0L))
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
            val elapsedAtSecondHide = composeRule.mainClock.currentTime - interactionMs
            assertTrue(
                "Expected post-interaction Live HUD hide check below 3500ms, actual=${elapsedAtSecondHide}ms",
                elapsedAtSecondHide < 3_500L,
            )
            assertTrue(
                "Expected Live HUD to auto-hide after 3000ms since last interaction (checked at ${elapsedAtSecondHide}ms)",
                !nodeExists(aspectMatcher) && !nodeExists(audioMatcher) && !nodeExists(subtitlesMatcher),
            )
        }
    }

    @Test
    fun vodMovies_pausePlayPauseTransport_remainsUsable() {
        assertVodPausePlayPauseUsable(
            section = Section.MOVIES,
            mediaPath = "/vod-movies-transport.mp4",
        )
    }

    @Test
    fun vodSeries_pausePlayPauseTransport_remainsUsable() {
        assertVodPausePlayPauseUsable(
            section = Section.SERIES,
            mediaPath = "/vod-series-transport.mp4",
        )
    }

    @Test
    fun vodMovies_hudAutoHideRemains4500Ms() {
        assertVodHudHidesAfter4500Ms(
            section = Section.MOVIES,
            mediaPath = "/vod-movies-hud-timer.mp4",
        )
    }

    @Test
    fun vodSeries_hudAutoHideRemains4500Ms() {
        assertVodHudHidesAfter4500Ms(
            section = Section.SERIES,
            mediaPath = "/vod-series-hud-timer.mp4",
        )
    }

    private fun assertVodHudHidesAfter4500Ms(
        section: Section,
        mediaPath: String,
    ) {
        val server = startMediaServer()
        mountVodPlayer(
            url = server.url(mediaPath),
            section = section,
        )

        waitForPlayerReadyWithDuration()
        waitUntilBounded(
            timeoutMs = 3_000L,
            pollIntervalMs = 30L,
            failureMessage = { "Expected $section playback to be actively playing before HUD timer check" },
        ) { onPlayer { it.playWhenReady && it.isPlaying } }

        val pauseMatcher = hasText(strings.pause)
        val aspectMatcher = hasText("Aspect:", substring = true)

        withManualComposeClock {
            // Settle any initial startup HUD to hidden so the 4500ms timing window starts cleanly at t = 0.
            composeRule.mainClock.advanceTimeBy(5_000L)
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
            assertTrue(
                "Expected initial $section HUD to be hidden before starting 4500ms timing window",
                !nodeExists(pauseMatcher) && !nodeExists(aspectMatcher),
            )

            val wakeMs = composeRule.mainClock.currentTime
            dispatchKey(KeyEvent.KEYCODE_DPAD_CENTER)
            advanceComposeFramesUntil(
                maxVirtualMs = 300L,
                failureMessage = { "Expected DPAD_CENTER to show $section HUD and focus '${strings.pause}'" },
            ) { nodeExists(pauseMatcher) && isNodeFocused(strings.pause) }
            composeRule.onNodeWithText(strings.pause).assertIsDisplayed().assertIsFocused()

            // Past Live's 3000ms threshold (at ~3500ms), VOD/Series HUD must remain visible.
            val elapsedAfterWake = composeRule.mainClock.currentTime - wakeMs
            composeRule.mainClock.advanceTimeBy((3_500L - elapsedAfterWake).coerceAtLeast(0L))
            composeRule.waitForIdle()
            composeRule.onNodeWithText(strings.pause).assertIsDisplayed().assertIsFocused()
            composeRule.onNode(aspectMatcher).assertIsDisplayed()

            // Just before 4500ms (at ~4300ms), VOD/Series HUD must still be visible.
            val elapsedBefore4300 = composeRule.mainClock.currentTime - wakeMs
            composeRule.mainClock.advanceTimeBy((4_300L - elapsedBefore4300).coerceAtLeast(0L))
            composeRule.waitForIdle()
            composeRule.onNodeWithText(strings.pause).assertIsDisplayed()
            composeRule.onNode(aspectMatcher).assertIsDisplayed()

            // Past 4500ms (with small frame tolerance < 5000ms), VOD/Series HUD must be hidden.
            val elapsedBeforeHide = composeRule.mainClock.currentTime - wakeMs
            composeRule.mainClock.advanceTimeBy((4_700L - elapsedBeforeHide).coerceAtLeast(0L))
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
            val elapsedAtHide = composeRule.mainClock.currentTime - wakeMs
            assertTrue(
                "Expected $section HUD hide check below 5000ms virtual time, actual=${elapsedAtHide}ms",
                elapsedAtHide < 5_000L,
            )
            assertTrue(
                "Expected $section HUD to auto-hide after 4500ms (checked at ${elapsedAtHide}ms)",
                !nodeExists(pauseMatcher) && !nodeExists(aspectMatcher),
            )
        }
    }

    private fun assertVodPausePlayPauseUsable(
        section: Section,
        mediaPath: String,
    ) {
        val server = startMediaServer()
        mountVodPlayer(
            url = server.url(mediaPath),
            section = section,
        )

        waitForPlayerReadyWithDuration()
        waitUntilBounded(
            timeoutMs = 3_000L,
            pollIntervalMs = 30L,
            failureMessage = { "Expected $section playback to be actively playing before Pause check" },
        ) { onPlayer { it.playWhenReady && it.isPlaying } }

        ensureHudPrimaryButtonFocused(expectedLabel = strings.pause)
        composeRule.onNodeWithText(strings.pause).assertIsDisplayed().assertIsFocused()

        // Pause
        dispatchKey(KeyEvent.KEYCODE_DPAD_CENTER)
        waitUntilBounded(
            timeoutMs = 2_000L,
            pollIntervalMs = 30L,
            failureMessage = { "Expected Pause transport button to pause $section playback" },
        ) { onPlayer { !it.playWhenReady && !it.isPlaying } && nodeExists(hasText(strings.play)) && isNodeFocused(strings.play) }
        composeRule.onNodeWithText(strings.play).assertIsDisplayed().assertIsFocused()

        // Play
        dispatchKey(KeyEvent.KEYCODE_DPAD_CENTER)
        waitUntilBounded(
            timeoutMs = 2_000L,
            pollIntervalMs = 30L,
            failureMessage = { "Expected Play transport button to resume $section playback" },
        ) { onPlayer { it.playWhenReady && it.isPlaying } && nodeExists(hasText(strings.pause)) && isNodeFocused(strings.pause) }
        composeRule.onNodeWithText(strings.pause).assertIsDisplayed().assertIsFocused()

        // Pause again
        dispatchKey(KeyEvent.KEYCODE_DPAD_CENTER)
        waitUntilBounded(
            timeoutMs = 2_000L,
            pollIntervalMs = 30L,
            failureMessage = { "Expected Pause transport button to pause $section playback again" },
        ) { onPlayer { !it.playWhenReady && !it.isPlaying } && nodeExists(hasText(strings.play)) && isNodeFocused(strings.play) }
        composeRule.onNodeWithText(strings.play).assertIsDisplayed().assertIsFocused()
    }

    @Test
    fun vodPlayer_dpadUpDown_doesNotSwitchChannelsWhenHudVisibleOrHidden() {
        val server = startMediaServer()
        val switches = CopyOnWriteArrayList<Int>()
        mountPlayerWithSwitchCallback(
            url = server.url("/vod-no-switch.mp4"),
            section = Section.MOVIES,
            onSwitchChannel = { delta -> switches.add(delta) },
        )

        preparePausedVodAt(targetMs = 5_000L)

        // HUD visible: Up moves to scrubber, Down returns to Play; never calls onSwitchChannel.
        focusScrubberFromHud()
        dispatchKey(KeyEvent.KEYCODE_DPAD_DOWN)
        waitUntilBounded(
            timeoutMs = 1_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected DPAD_DOWN from VOD scrubber to return focus to Play" },
        ) { isNodeFocused(strings.play) }
        assertTrue(
            "VOD HUD-visible DPAD Up/Down must not invoke onSwitchChannel, actual=${switches.toList()}",
            switches.isEmpty(),
        )

        // HUD hidden: Up wakes HUD rather than switching channels.
        withManualComposeClock {
            composeRule.mainClock.advanceTimeBy(5_000L)
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
        }
        waitUntilBounded(
            timeoutMs = 1_500L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected VOD HUD to auto-hide" },
        ) { !nodeExists(hasText(strings.play)) }

        dispatchKey(KeyEvent.KEYCODE_DPAD_UP)
        waitUntilBounded(
            timeoutMs = 1_500L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected DPAD_UP on hidden VOD HUD to reveal HUD" },
        ) { nodeExists(hasText(strings.play)) }

        // Hide again and verify Down also wakes HUD rather than switching channels.
        withManualComposeClock {
            composeRule.mainClock.advanceTimeBy(5_000L)
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
        }
        waitUntilBounded(
            timeoutMs = 1_500L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected VOD HUD to auto-hide before DPAD_DOWN check" },
        ) { !nodeExists(hasText(strings.play)) }

        dispatchKey(KeyEvent.KEYCODE_DPAD_DOWN)
        waitUntilBounded(
            timeoutMs = 1_500L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected DPAD_DOWN on hidden VOD HUD to reveal HUD" },
        ) { nodeExists(hasText(strings.play)) }

        assertTrue(
            "VOD DPAD Up/Down must never invoke onSwitchChannel, actual=${switches.toList()}",
            switches.isEmpty(),
        )
    }

    // ---- Live preview <-> fullscreen player continuity ----

    @Test
    fun liveTvScreen_previewToFullscreenAndBack_preservesSinglePlayerInstancePositionAndFocus() {
        val server = startMediaServer()
        val channel = Channel(
            name = "Live Continuity Channel",
            group = "News",
            url = server.url("/live-preview-fullscreen.mp4"),
            logo = null,
            tvgId = null,
            section = Section.LIVE,
        )
        var isFullscreen by mutableStateOf(false)
        val backInPreviewCalls = AtomicInteger(0)

        setTvContent {
            LiveTvScreen(
                session = LivePlaybackSession(
                    channels = listOf(channel),
                    listTitle = "News",
                    isFullscreen = isFullscreen,
                ),
                currentChannel = channel,
                epgMap = emptyMap(),
                strings = strings,
                subtitleSize = SubtitleSize.NORMAL,
                onSetSubtitleSize = {},
                onTuneChannel = {},
                onEnterFullscreen = { isFullscreen = true },
                onSwitchChannel = {},
                onBack = {
                    if (isFullscreen) {
                        isFullscreen = false
                    } else {
                        backInPreviewCalls.incrementAndGet()
                    }
                },
            )
        }

        val previewRowMatcher = hasText(channel.name) and hasClickAction()

        // Initial preview: real player STATE_READY with advancing position, single PlayerView, and focused row.
        waitForPlayerReadyWithDuration()
        waitUntilBounded(
            timeoutMs = 3_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected initial LiveTvScreen preview to show channel row and focus it" },
        ) {
            nodeExists(hasTestTag("live_preview")) &&
                nodeExists(previewRowMatcher) &&
                isMatcherFocused(previewRowMatcher)
        }
        composeRule.onNode(previewRowMatcher).assertIsDisplayed().assertIsFocused()

        assertEquals("Expected exactly one PlayerView in initial preview", 1, countPlayerViews())
        val initialPlayer = onPlayer { it }

        waitUntilBounded(
            timeoutMs = 3_000L,
            pollIntervalMs = 30L,
            failureMessage = { "Expected initial preview player to be playing with positive position" },
        ) {
            onPlayer { it.playbackState == Player.STATE_READY && it.isPlaying && it.currentPosition >= 300L }
        }
        val firstPreviewPos = onPlayer { it.currentPosition }
        waitUntilBounded(
            timeoutMs = 3_000L,
            pollIntervalMs = 30L,
            failureMessage = { "Expected initial preview playback position to advance beyond ${firstPreviewPos}ms" },
        ) {
            onPlayer { it.playbackState == Player.STATE_READY && it.isPlaying && it.currentPosition >= firstPreviewPos + 150L }
        }
        val posBeforeFullscreen = onPlayer { it.currentPosition }

        // Focused row DPAD_CENTER -> fullscreen: identical Player instance, single PlayerView, still playing, position not reset.
        dispatchKey(KeyEvent.KEYCODE_DPAD_CENTER)
        waitUntilBounded(
            timeoutMs = 2_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected DPAD_CENTER on focused preview row to enter fullscreen" },
        ) { isFullscreen && !nodeExists(hasTestTag("live_preview")) }

        assertEquals("Expected exactly one PlayerView in fullscreen", 1, countPlayerViews())
        val fullscreenPlayer = onPlayer { it }
        assertSame(
            "Expected identical Player instance across preview -> fullscreen",
            initialPlayer,
            fullscreenPlayer,
        )
        assertTrue(
            "Expected player to remain STATE_READY and playing in fullscreen",
            onPlayer { it.playbackState == Player.STATE_READY && it.playWhenReady },
        )
        val posInFullscreen = onPlayer { it.currentPosition }
        assertTrue(
            "Expected playback position not to reset on preview -> fullscreen (before=${posBeforeFullscreen}ms, after=${posInFullscreen}ms)",
            posInFullscreen >= posBeforeFullscreen,
        )
        waitUntilBounded(
            timeoutMs = 3_000L,
            pollIntervalMs = 30L,
            failureMessage = { "Expected fullscreen playback position to keep advancing beyond ${posInFullscreen}ms" },
        ) {
            onPlayer { it.playbackState == Player.STATE_READY && it.isPlaying && it.currentPosition >= posInFullscreen + 150L }
        }
        val posBeforeBack = onPlayer { it.currentPosition }

        // Back once -> preview: identical Player instance, single PlayerView, still playing, position not reset, focus returned.
        triggerBack()
        waitUntilBounded(
            timeoutMs = 2_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected single Back in fullscreen to return to Live preview" },
        ) { !isFullscreen && nodeExists(hasTestTag("live_preview")) }
        assertEquals("Single Back from fullscreen must not exit preview", 0, backInPreviewCalls.get())

        assertEquals("Expected exactly one PlayerView after fullscreen -> preview", 1, countPlayerViews())
        val returnedPreviewPlayer = onPlayer { it }
        assertSame(
            "Expected identical Player instance across fullscreen -> preview",
            initialPlayer,
            returnedPreviewPlayer,
        )
        assertTrue(
            "Expected player to remain STATE_READY and playing after returning to preview",
            onPlayer { it.playbackState == Player.STATE_READY && it.playWhenReady },
        )
        val posAfterBack = onPlayer { it.currentPosition }
        assertTrue(
            "Expected playback position not to reset on fullscreen -> preview (before=${posBeforeBack}ms, after=${posAfterBack}ms)",
            posAfterBack >= posBeforeBack,
        )
        waitUntilBounded(
            timeoutMs = 3_000L,
            pollIntervalMs = 30L,
            failureMessage = { "Expected returned preview playback position to keep advancing beyond ${posAfterBack}ms" },
        ) {
            onPlayer { it.playbackState == Player.STATE_READY && it.isPlaying && it.currentPosition >= posAfterBack + 150L }
        }

        waitUntilBounded(
            timeoutMs = 2_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected preview channel row to regain focus after returning from fullscreen" },
        ) { nodeExists(previewRowMatcher) && isMatcherFocused(previewRowMatcher) }
        composeRule.onNode(previewRowMatcher).assertIsDisplayed().assertIsFocused()

        // Unmount and verify no PlayerView remains in the view hierarchy.
        composeRule.runOnUiThread { mounted = false }
        composeRule.waitForIdle()
        waitUntilBounded(
            timeoutMs = 2_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected no PlayerView to remain after unmounting LiveTvScreen" },
        ) { countPlayerViews() == 0 }
        assertEquals("Expected 0 PlayerViews after unmount", 0, countPlayerViews())
    }

    @Test
    fun liveTvScreen_sameUrlAliasChannels_tunesAndRestoresAliasFocusAcrossFullscreen() {
        val server = startMediaServer()
        val sharedUrl = server.url("/live-same-url-alias.mp4")
        val firstChannel = Channel(
            name = "Live Alias Primary",
            group = "News",
            url = sharedUrl,
            logo = null,
            tvgId = null,
            section = Section.LIVE,
        )
        val secondAliasChannel = Channel(
            name = "Live Alias Secondary",
            group = "News",
            url = sharedUrl,
            logo = null,
            tvgId = null,
            section = Section.LIVE,
        )
        var currentChannel by mutableStateOf(firstChannel)
        var isFullscreen by mutableStateOf(false)
        val tunedChannels = CopyOnWriteArrayList<Channel>()
        val fullscreenCalls = AtomicInteger(0)
        val backInPreviewCalls = AtomicInteger(0)

        setTvContent {
            LiveTvScreen(
                session = LivePlaybackSession(
                    channels = listOf(firstChannel, secondAliasChannel),
                    listTitle = "News",
                    isFullscreen = isFullscreen,
                ),
                currentChannel = currentChannel,
                epgMap = emptyMap(),
                strings = strings,
                subtitleSize = SubtitleSize.NORMAL,
                onSetSubtitleSize = {},
                onTuneChannel = { ch ->
                    tunedChannels.add(ch)
                    currentChannel = ch
                },
                onEnterFullscreen = { ch ->
                    fullscreenCalls.incrementAndGet()
                    currentChannel = ch
                    isFullscreen = true
                },
                onSwitchChannel = {},
                onBack = {
                    if (isFullscreen) {
                        isFullscreen = false
                    } else {
                        backInPreviewCalls.incrementAndGet()
                    }
                },
            )
        }

        val firstRowMatcher = hasText(firstChannel.name) and hasClickAction()
        val secondRowMatcher = hasText(secondAliasChannel.name) and hasClickAction()

        // Initial preview: real player STATE_READY, single PlayerView, and first clickable row focused.
        waitForPlayerReadyWithDuration()
        waitUntilBounded(
            timeoutMs = 3_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected initial LiveTvScreen preview to display and focus first channel row" },
        ) {
            nodeExists(hasTestTag("live_preview")) &&
                nodeExists(firstRowMatcher) &&
                nodeExists(secondRowMatcher) &&
                isMatcherFocused(firstRowMatcher)
        }
        composeRule.onNode(firstRowMatcher).assertIsDisplayed().assertIsFocused()
        composeRule.onNode(secondRowMatcher).assertIsDisplayed().assertIsNotFocused()
        assertEquals("Expected exactly one PlayerView in initial preview", 1, countPlayerViews())
        val initialPlayer = onPlayer { it }

        // DPAD_DOWN -> focuses second same-URL alias row without tuning away from primary until OK.
        dispatchKey(KeyEvent.KEYCODE_DPAD_DOWN)
        waitUntilBounded(
            timeoutMs = 2_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected DPAD_DOWN to move focus to second same-URL alias row" },
        ) { isMatcherFocused(secondRowMatcher) }
        composeRule.onNode(secondRowMatcher).assertIsDisplayed().assertIsFocused()
        composeRule.onNode(firstRowMatcher).assertIsNotFocused()
        composeRule.waitForIdle()

        assertEquals(
            "Expected DPAD_DOWN highlight move to keep primary channel playing until OK",
            firstChannel,
            currentChannel,
        )
        assertTrue(
            "Expected DPAD_DOWN highlight move not to invoke onTuneChannel before OK, actual=${tunedChannels.map { it.name }}",
            tunedChannels.isEmpty(),
        )
        assertEquals("Expected single PlayerView after preview DPAD_DOWN", 1, countPlayerViews())
        assertSame(
            "Expected identical Player instance after preview DPAD_DOWN",
            initialPlayer,
            onPlayer { it },
        )

        // First DPAD_CENTER on secondary same-URL alias -> tunes it in preview without entering fullscreen.
        dispatchKey(KeyEvent.KEYCODE_DPAD_CENTER)
        waitUntilBounded(
            timeoutMs = 2_000L,
            pollIntervalMs = 25L,
            failureMessage = {
                "Expected first DPAD_CENTER on secondary alias to tune it in preview " +
                    "(currentChannel=${currentChannel.name}, tuned=${tunedChannels.map { it.name }}, " +
                    "isFullscreen=$isFullscreen, fullscreenCalls=${fullscreenCalls.get()})"
            },
        ) { currentChannel == secondAliasChannel && tunedChannels.size == 1 }
        composeRule.waitForIdle()
        assertEquals(
            "Expected first DPAD_CENTER on secondary alias to set currentChannel to secondary",
            secondAliasChannel,
            currentChannel,
        )
        assertEquals(
            "Expected first DPAD_CENTER on secondary alias to invoke onTuneChannel once with secondary",
            listOf(secondAliasChannel),
            tunedChannels.toList(),
        )
        assertTrue(
            "Expected first DPAD_CENTER on secondary alias to keep isFullscreen false",
            !isFullscreen,
        )
        assertEquals(
            "Expected first DPAD_CENTER on secondary alias not to invoke onEnterFullscreen",
            0,
            fullscreenCalls.get(),
        )
        assertTrue(
            "Expected live_preview to remain visible after first DPAD_CENTER on secondary alias",
            nodeExists(hasTestTag("live_preview")),
        )
        waitUntilBounded(
            timeoutMs = 2_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected secondary alias row to remain focused after first DPAD_CENTER" },
        ) { nodeExists(secondRowMatcher) && isMatcherFocused(secondRowMatcher) }
        composeRule.onNode(secondRowMatcher).assertIsDisplayed().assertIsFocused()
        composeRule.onNode(firstRowMatcher).assertIsNotFocused()
        assertEquals("Expected single PlayerView after first DPAD_CENTER in preview", 1, countPlayerViews())
        assertSame(
            "Expected identical Player instance after first DPAD_CENTER in preview",
            initialPlayer,
            onPlayer { it },
        )
        assertTrue(
            "Expected player to remain STATE_READY and playing in preview after first DPAD_CENTER",
            onPlayer { it.playbackState == Player.STATE_READY && it.playWhenReady },
        )

        // Second DPAD_CENTER on the now-current secondary alias row -> enters fullscreen without another tune.
        dispatchKey(KeyEvent.KEYCODE_DPAD_CENTER)
        waitUntilBounded(
            timeoutMs = 2_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected second DPAD_CENTER on now-current secondary alias row to enter fullscreen" },
        ) { isFullscreen && !nodeExists(hasTestTag("live_preview")) }
        assertEquals(
            "Expected second DPAD_CENTER to invoke onEnterFullscreen exactly once",
            1,
            fullscreenCalls.get(),
        )
        assertEquals(
            "Expected currentChannel to remain secondary alias in fullscreen",
            secondAliasChannel,
            currentChannel,
        )
        assertEquals(
            "Expected second DPAD_CENTER not to invoke onTuneChannel again",
            listOf(secondAliasChannel),
            tunedChannels.toList(),
        )
        assertEquals("Expected single PlayerView in fullscreen", 1, countPlayerViews())
        assertSame(
            "Expected identical Player instance across preview -> fullscreen",
            initialPlayer,
            onPlayer { it },
        )
        assertTrue(
            "Expected player to remain STATE_READY and playing in fullscreen",
            onPlayer { it.playbackState == Player.STATE_READY && it.playWhenReady },
        )

        // Back once -> preview must restore focus to second alias (not first) and keep currentChannel on alias.
        triggerBack()
        waitUntilBounded(
            timeoutMs = 2_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected single Back in fullscreen to return to Live preview" },
        ) { !isFullscreen && nodeExists(hasTestTag("live_preview")) }
        assertEquals("Single Back from fullscreen must not exit preview", 0, backInPreviewCalls.get())
        assertEquals("Expected single PlayerView after fullscreen -> preview", 1, countPlayerViews())
        assertSame(
            "Expected identical Player instance across fullscreen -> preview",
            initialPlayer,
            onPlayer { it },
        )
        assertTrue(
            "Expected player to remain STATE_READY and playing after returning to preview",
            onPlayer { it.playbackState == Player.STATE_READY && it.playWhenReady },
        )

        waitUntilBounded(
            timeoutMs = 2_000L,
            pollIntervalMs = 25L,
            failureMessage = {
                "Expected returning from fullscreen to restore focus to second alias '${secondAliasChannel.name}' (not first '${firstChannel.name}')"
            },
        ) { nodeExists(secondRowMatcher) && isMatcherFocused(secondRowMatcher) }
        composeRule.onNode(secondRowMatcher).assertIsDisplayed().assertIsFocused()
        composeRule.onNode(firstRowMatcher).assertIsNotFocused()
        assertEquals(
            "Expected currentChannel to remain second same-URL alias after returning to preview",
            secondAliasChannel,
            currentChannel,
        )
    }

    private fun mountPlayerWithSwitchCallback(
        url: String,
        section: Section,
        onSwitchChannel: (Int) -> Unit,
    ) {
        val channel = Channel(
            name = "Synthetic Regression Stream",
            group = "Regression",
            url = url,
            logo = null,
            tvgId = null,
            section = section,
        )
        setTvContent {
            PlayerScreen(
                channel = channel,
                strings = strings,
                onSwitchChannel = onSwitchChannel,
                onBack = {},
            )
        }
    }

    // ---- Shared compact test helpers ----

    private fun startMediaServer(): LoopbackMp4Server {
        val bytes = InstrumentationRegistry.getInstrumentation()
            .context
            .assets
            .open("regression-playback.mp4")
            .use { it.readBytes() }
        return LoopbackMp4Server(bytes).also { mediaServer = it }
    }

    private fun setTvContent(content: @Composable () -> Unit) {
        composeRule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize(), shape = RectangleShape) {
                    if (mounted) {
                        content()
                    }
                }
            }
        }
    }

    private fun mountVodPlayer(
        url: String,
        section: Section = Section.MOVIES,
        nextEpisodeTitle: String? = null,
        onPlayNextEpisode: (() -> Unit)? = null,
    ) {
        val channel = Channel(
            name = "Synthetic Regression Stream",
            group = "Regression",
            url = url,
            logo = null,
            tvgId = null,
            section = section,
        )
        setTvContent {
            PlayerScreen(
                channel = channel,
                strings = strings,
                nextEpisodeTitle = nextEpisodeTitle,
                onPlayNextEpisode = onPlayNextEpisode,
                onBack = {},
            )
        }
    }

    private fun sampleSeries(): Channel = Channel(
        name = "Regression Series",
        group = "Drama",
        url = "",
        logo = null,
        tvgId = null,
        section = Section.SERIES,
        seriesId = 42,
    )

    private fun waitForPlayerReadyWithDuration() {
        waitUntilBounded(
            timeoutMs = 10_000L,
            pollIntervalMs = 40L,
            failureMessage = { "Timed out waiting for real PlayerView/ExoPlayer to become STATE_READY with duration" },
        ) {
            runCatching {
                onPlayer { it.playbackState == Player.STATE_READY && it.duration >= 20_000L }
            }.getOrDefault(false)
        }
    }

    private fun preparePausedVodAt(targetMs: Long) {
        waitForPlayerReadyWithDuration()
        onPlayer { player ->
            player.pause()
            player.seekTo(targetMs)
        }
        waitUntilBounded(
            timeoutMs = 5_000L,
            pollIntervalMs = 30L,
            failureMessage = { "Timed out waiting for player to pause near ${targetMs}ms" },
        ) {
            onPlayer {
                it.playbackState == Player.STATE_READY &&
                    !it.isPlaying &&
                    abs(it.currentPosition - targetMs) <= 1_500L
            }
        }
        ensureHudPrimaryButtonFocused(expectedLabel = strings.play)
        val expectedDurationLabel = formatMmSs(onPlayer { it.duration })
        waitUntilBounded(
            timeoutMs = 2_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected VOD timeline duration '$expectedDurationLabel' to be populated in HUD" },
        ) { nodeExists(hasText(expectedDurationLabel)) }
    }

    private fun formatMmSs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        return String.format(Locale.US, "%02d:%02d", (totalSec % 3600L) / 60L, totalSec % 60L)
    }

    private fun ensureHudPrimaryButtonFocused(expectedLabel: String) {
        if (!nodeExists(hasText(expectedLabel))) {
            dispatchKey(KeyEvent.KEYCODE_DPAD_CENTER)
        }
        waitUntilBounded(
            timeoutMs = 2_000L,
            pollIntervalMs = 25L,
            failureMessage = { "Expected HUD primary control '$expectedLabel' to become visible and focused" },
        ) { nodeExists(hasText(expectedLabel)) && isNodeFocused(expectedLabel) }
    }

    private fun focusScrubberFromHud() {
        composeRule.onNodeWithText(strings.play).assertIsFocused()
        dispatchKey(KeyEvent.KEYCODE_DPAD_UP)
        waitUntilBounded(
            timeoutMs = 1_000L,
            pollIntervalMs = 20L,
            failureMessage = { "Expected DPAD_UP from Play button to move focus onto timeline scrubber" },
        ) { !isNodeFocused(strings.play) }
        composeRule.onNodeWithText(strings.play).assertIsNotFocused()
    }

    private fun <T> onPlayer(block: (Player) -> T): T {
        var result: T? = null
        var error: Throwable? = null
        composeRule.runOnUiThread {
            try {
                val root = composeRule.activity.window.decorView
                val playerView = findPlayerView(root)
                    ?: error("PlayerView not found in host activity view tree")
                val player = playerView.player
                    ?: error("PlayerView.player is null")
                result = block(player)
            } catch (t: Throwable) {
                error = t
            }
        }
        error?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private fun findPlayerView(view: View?): PlayerView? {
        if (view == null) return null
        if (view is PlayerView) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val found = findPlayerView(view.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    private fun countPlayerViews(): Int {
        var count = 0
        composeRule.runOnUiThread {
            count = countPlayerViewsInTree(composeRule.activity.window.decorView)
        }
        return count
    }

    private fun countPlayerViewsInTree(view: View?): Int {
        if (view == null) return 0
        var count = if (view is PlayerView) 1 else 0
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                count += countPlayerViewsInTree(view.getChildAt(i))
            }
        }
        return count
    }

    private fun dispatchKey(keyCode: Int) {
        composeRule.runOnUiThread {
            val now = SystemClock.uptimeMillis()
            val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0)
            val up = KeyEvent(now, now + 10L, KeyEvent.ACTION_UP, keyCode, 0)
            composeRule.activity.dispatchKeyEvent(down)
            composeRule.activity.dispatchKeyEvent(up)
        }
    }

    private fun triggerBack() {
        composeRule.runOnUiThread {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
    }

    private fun nodeExists(matcher: SemanticsMatcher): Boolean = runCatching {
        composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
    }.getOrDefault(false)

    private fun isNodeFocused(text: String): Boolean = isMatcherFocused(hasText(text))

    private fun isMatcherFocused(matcher: SemanticsMatcher): Boolean = runCatching {
        composeRule.onAllNodes(matcher).fetchSemanticsNodes().any { node ->
            node.config.getOrNull(SemanticsProperties.Focused) == true
        }
    }.getOrDefault(false)

    private fun readCountdownText(): String? = runCatching {
        composeRule.onAllNodes(hasText("Playing in ", substring = true))
            .fetchSemanticsNodes()
            .firstOrNull()
            ?.config
            ?.getOrNull(SemanticsProperties.Text)
            ?.joinToString("") { it.text }
    }.getOrNull()

    private inline fun withManualComposeClock(block: () -> Unit) {
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
        try {
            block()
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    private fun advanceComposeFramesUntil(
        maxVirtualMs: Long,
        stepMs: Long = 16L,
        failureMessage: () -> String,
        condition: () -> Boolean,
    ) {
        val startVirtualMs = composeRule.mainClock.currentTime
        val deadlineVirtualMs = startVirtualMs + maxVirtualMs
        while (true) {
            if (stepMs <= 16L) {
                composeRule.mainClock.advanceTimeByFrame()
            } else {
                composeRule.mainClock.advanceTimeBy(stepMs)
            }
            composeRule.waitForIdle()
            if (condition()) return
            if (composeRule.mainClock.currentTime >= deadlineVirtualMs) break
        }
        fail(failureMessage())
    }

    private fun waitUntilBounded(
        timeoutMs: Long,
        pollIntervalMs: Long = 25L,
        failureMessage: () -> String,
        condition: () -> Boolean,
    ) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            SystemClock.sleep(pollIntervalMs)
        }
        if (!condition()) {
            fail(failureMessage())
        }
    }
}

private class LoopbackMp4Server(
    private val payload: ByteArray,
) : AutoCloseable {

    private val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    private val executor: ExecutorService = Executors.newCachedThreadPool()
    private val activeSockets = CopyOnWriteArrayList<Socket>()
    private val closed = AtomicBoolean(false)

    init {
        executor.execute(::acceptLoop)
    }

    fun url(path: String = "/regression-playback.mp4"): String =
        "http://127.0.0.1:${serverSocket.localPort}$path"

    private fun acceptLoop() {
        while (!closed.get()) {
            val socket = try {
                serverSocket.accept()
            } catch (_: IOException) {
                break
            }
            if (closed.get()) {
                runCatching { socket.close() }.fold(onSuccess = {}, onFailure = {})
                break
            }
            activeSockets += socket
            executor.execute { handleClient(socket) }
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 5_000
            val reader = BufferedReader(
                InputStreamReader(BufferedInputStream(socket.getInputStream()), StandardCharsets.ISO_8859_1)
            )
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(' ')
            val method = parts.getOrNull(0)?.uppercase(Locale.US) ?: return

            var rangeHeader: String? = null
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val name = line.substring(0, colon).trim()
                    if (name.equals("Range", ignoreCase = true)) {
                        rangeHeader = line.substring(colon + 1).trim()
                    }
                }
            }

            val out = socket.getOutputStream()
            if (method != "GET" && method != "HEAD") {
                writeHeaders(
                    out = out,
                    status = "405 Method Not Allowed",
                    contentLength = 0L,
                    extraHeaders = listOf("Allow: GET, HEAD"),
                )
                return
            }

            val total = payload.size.toLong()
            if (rangeHeader == null) {
                writeHeaders(
                    out = out,
                    status = "200 OK",
                    contentLength = total,
                    extraHeaders = listOf("Content-Type: video/mp4", "Accept-Ranges: bytes"),
                )
                if (method == "GET") {
                    writeSlice(out, 0, payload.size)
                }
                return
            }

            val parsedRange = parseSingleByteRange(rangeHeader, total)
            if (parsedRange == null) {
                writeHeaders(
                    out = out,
                    status = "416 Range Not Satisfiable",
                    contentLength = 0L,
                    extraHeaders = listOf("Content-Range: bytes */$total"),
                )
                return
            }

            val (start, end) = parsedRange
            val length = end - start + 1L
            writeHeaders(
                out = out,
                status = "206 Partial Content",
                contentLength = length,
                extraHeaders = listOf(
                    "Content-Type: video/mp4",
                    "Accept-Ranges: bytes",
                    "Content-Range: bytes $start-$end/$total",
                ),
            )
            if (method == "GET") {
                writeSlice(out, start.toInt(), length.toInt())
            }
        } catch (_: IOException) {
            // Expected on client seek aborts or server shutdown.
        } finally {
            activeSockets.remove(socket)
            runCatching { socket.close() }.fold(onSuccess = {}, onFailure = {})
        }
    }

    private fun parseSingleByteRange(header: String, total: Long): Pair<Long, Long>? {
        if (total <= 0L) return null
        if (!header.startsWith("bytes=", ignoreCase = true)) return null
        val spec = header.substring(6).trim()
        if (spec.isEmpty() || ',' in spec) return null
        val dash = spec.indexOf('-')
        if (dash < 0) return null

        val startStr = spec.substring(0, dash).trim()
        val endStr = spec.substring(dash + 1).trim()

        if (startStr.isEmpty()) {
            val suffix = endStr.toLongOrNull() ?: return null
            if (suffix <= 0L) return null
            val start = (total - suffix).coerceAtLeast(0L)
            return start to (total - 1L)
        }

        val start = startStr.toLongOrNull() ?: return null
        if (start < 0L || start >= total) return null

        val end = if (endStr.isEmpty()) {
            total - 1L
        } else {
            val parsedEnd = endStr.toLongOrNull() ?: return null
            if (parsedEnd < start) return null
            parsedEnd.coerceAtMost(total - 1L)
        }
        return start to end
    }

    private fun writeHeaders(
        out: java.io.OutputStream,
        status: String,
        contentLength: Long,
        extraHeaders: List<String>,
    ) {
        val sb = StringBuilder()
            .append("HTTP/1.1 ").append(status).append("\r\n")
            .append("Content-Length: ").append(contentLength).append("\r\n")
        for (h in extraHeaders) {
            sb.append(h).append("\r\n")
        }
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(StandardCharsets.ISO_8859_1))
        out.flush()
    }

    private fun writeSlice(out: java.io.OutputStream, offset: Int, length: Int) {
        var remaining = length
        var pos = offset
        val chunkSize = 16 * 1024
        while (remaining > 0 && !closed.get()) {
            val toWrite = minOf(remaining, chunkSize)
            out.write(payload, pos, toWrite)
            pos += toWrite
            remaining -= toWrite
        }
        out.flush()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { serverSocket.close() }.fold(onSuccess = {}, onFailure = {})
        for (socket in activeSockets) {
            runCatching { socket.close() }.fold(onSuccess = {}, onFailure = {})
        }
        activeSockets.clear()
        executor.shutdownNow()
        runCatching { executor.awaitTermination(2, TimeUnit.SECONDS) }.fold(onSuccess = {}, onFailure = {})
    }
}
