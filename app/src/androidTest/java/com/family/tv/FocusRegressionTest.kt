package com.family.tv

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.KeyEvent
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.printToString
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

class FocusRegressionTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var server: LocalPlaylistServer
    private var scenario: ActivityScenario<MainActivity>? = null

    @Before
    fun setUp() {
        clearAppState()
        server = LocalPlaylistServer()
    }

    @After
    fun tearDown() {
        scenario?.close()
        scenario = null
        server.close()
        clearAppState()
    }

    private fun clearAppState() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        ctx.getSharedPreferences("sources", Context.MODE_PRIVATE).edit().clear().commit()
        File(ctx.filesDir, "playlist_cache.json").delete()
    }

    private fun launchMainActivity(): ActivityScenario<MainActivity> {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = Intent(ctx, MainActivity::class.java).apply {
            putExtra("playlist_url", server.playlistUrl)
        }
        return ActivityScenario.launch<MainActivity>(intent).also { scenario = it }
    }

    private fun sendKey(keyCode: Int) {
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(keyCode)
        composeRule.waitForIdle()
    }

    private fun pressBack(activeScenario: ActivityScenario<MainActivity>) {
        activeScenario.onActivity { activity ->
            activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitForIdle()
    }

    private fun boundedTreeDump(): String = runCatching {
        composeRule.onRoot(useUnmergedTree = false).printToString(maxDepth = 6).take(3500)
    }.getOrElse { e -> "<unable to dump semantics tree: ${e.message}>" }

    private fun waitUntilWithDiagnostics(
        stepDescription: String,
        timeoutMillis: Long = 5_000,
        condition: () -> Boolean,
    ) {
        try {
            composeRule.waitUntil(timeoutMillis = timeoutMillis, condition = condition)
        } catch (t: Throwable) {
            throw AssertionError(
                "Timed out after ${timeoutMillis}ms while waiting for: $stepDescription\n" +
                    "Current semantics tree:\n${boundedTreeDump()}",
                t,
            )
        }
    }

    private fun assertNodeFocused(matcher: SemanticsMatcher, label: String, timeoutMillis: Long = 5_000) {
        waitUntilWithDiagnostics("node '$label' to be displayed and focused", timeoutMillis) {
            runCatching {
                composeRule.onNode(matcher).assertIsDisplayed().assertIsFocused()
                true
            }.getOrDefault(false)
        }
    }

    private fun assertTextDisplayed(text: String, stepDescription: String) {
        try {
            composeRule.onNodeWithText(text).assertIsDisplayed()
        } catch (t: Throwable) {
            throw AssertionError(
                "Assertion failed at '$stepDescription': expected text '$text' to be displayed.\n" +
                    "Current semantics tree:\n${boundedTreeDump()}",
                t,
            )
        }
    }

    private fun exitPlayerToBrowse(activeScenario: ActivityScenario<MainActivity>) {
        waitUntilWithDiagnostics("PlayerScreen to open (BrowseScreen 'Home' disappears)", timeoutMillis = 10_000) {
            composeRule.onAllNodesWithText("Home").fetchSemanticsNodes().isEmpty()
        }
        composeRule.waitForIdle()

        // Observe player Back one transition at a time: HUD may consume the first Back.
        for (attempt in 0 until 3) {
            pressBack(activeScenario)
            val returned = runCatching {
                composeRule.waitUntil(timeoutMillis = 2_000) {
                    composeRule.onAllNodesWithText("Home").fetchSemanticsNodes().isNotEmpty()
                }
                true
            }.getOrDefault(false)
            if (returned) return
        }

        waitUntilWithDiagnostics("BrowseScreen 'Home' to reappear after exiting player", timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText("Home").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitForActivityState(
        activeScenario: ActivityScenario<MainActivity>,
        expected: Lifecycle.State,
        stepDescription: String,
        timeoutMillis: Long = 5_000,
    ) {
        val deadline = SystemClock.uptimeMillis() + timeoutMillis
        while (SystemClock.uptimeMillis() < deadline) {
            val current = activeScenario.state
            if (current == expected) return
            if (expected != Lifecycle.State.DESTROYED && current == Lifecycle.State.DESTROYED) {
                throw AssertionError(
                    "Activity transitioned to DESTROYED while waiting for $expected ($stepDescription).",
                )
            }
            SystemClock.sleep(50)
        }
        val finalState = activeScenario.state
        val treeInfo = if (finalState == Lifecycle.State.RESUMED) {
            "\nCurrent semantics tree:\n${boundedTreeDump()}"
        } else {
            ""
        }
        throw AssertionError(
            "Timed out after ${timeoutMillis}ms waiting for activity state $expected ($stepDescription); " +
                "actual state was $finalState.$treeInfo",
        )
    }

    @Test
    fun livePlaybackBackRestoresCategoryScrollAndCardFocus() {
        val activeScenario = launchMainActivity()

        // Wait for HomeScreen with Live TV focused
        assertNodeFocused(hasText("Live TV") and hasClickAction(), "Home -> Live TV", timeoutMillis = 10_000)

        // Open Live TV via remote OK (DPAD_CENTER)
        sendKey(KeyEvent.KEYCODE_DPAD_CENTER)
        waitUntilWithDiagnostics("Live BrowseScreen to load with Live Alpha (12)") {
            composeRule.onAllNodesWithText("Home").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("Live Alpha (12)").fetchSemanticsNodes().isNotEmpty()
        }
        assertNodeFocused(hasText("Live Alpha") and hasClickAction(), "Sidebar -> Live Alpha")

        // Move down to Live Beta in sidebar and select via DPAD_CENTER
        sendKey(KeyEvent.KEYCODE_DPAD_DOWN)
        assertNodeFocused(hasText("Live Beta") and hasClickAction(), "Sidebar -> Live Beta")
        sendKey(KeyEvent.KEYCODE_DPAD_CENTER)
        waitUntilWithDiagnostics("Live Beta (15) header after selecting Live Beta") {
            composeRule.onAllNodesWithText("Live Beta (15)").fetchSemanticsNodes().isNotEmpty()
        }
        assertNodeFocused(hasText("Live Beta") and hasClickAction(), "Sidebar -> Live Beta selected")

        // Move focus from sidebar into grid and down 3 rows (3-col grid: 1 -> 4 -> 7 -> 10)
        sendKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertNodeFocused(hasText("Live Beta 1") and hasClickAction(), "Grid -> Live Beta 1")
        repeat(3) {
            sendKey(KeyEvent.KEYCODE_DPAD_DOWN)
        }
        assertNodeFocused(hasText("Live Beta 10") and hasClickAction(), "Grid -> Live Beta 10")

        // Open Live Beta 10 in PlayerScreen
        sendKey(KeyEvent.KEYCODE_DPAD_CENTER)

        // Exit PlayerScreen step-by-step via Back
        exitPlayerToBrowse(activeScenario)

        // Post-playback behavioral assertion: must return to Live Beta with Live Beta 10 focused
        assertTextDisplayed("Live Beta (15)", "Post-playback Live category restoration")
        assertNodeFocused(hasText("Live Beta 10") and hasClickAction(), "Post-playback -> Live Beta 10")
    }

    @Test
    fun moviePlaybackBackRestoresCategoryAndCardFocus() {
        val activeScenario = launchMainActivity()

        // Wait for HomeScreen, navigate right to Movies, open via DPAD_CENTER
        assertNodeFocused(hasText("Live TV") and hasClickAction(), "Home -> Live TV", timeoutMillis = 10_000)
        sendKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertNodeFocused(hasText("Movies") and hasClickAction(), "Home -> Movies")
        sendKey(KeyEvent.KEYCODE_DPAD_CENTER)

        waitUntilWithDiagnostics("Movies BrowseScreen to load with All Movies (12)") {
            composeRule.onAllNodesWithText("Home").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("All Movies (12)").fetchSemanticsNodes().isNotEmpty()
        }
        assertNodeFocused(hasText("All (12)") and hasClickAction(), "Sidebar -> All (12)")

        // Navigate down in sidebar: All (12) -> Movies Drama -> Movies Comedy
        sendKey(KeyEvent.KEYCODE_DPAD_DOWN)
        assertNodeFocused(hasText("Movies Drama") and hasClickAction(), "Sidebar -> Movies Drama")
        sendKey(KeyEvent.KEYCODE_DPAD_DOWN)
        assertNodeFocused(hasText("Movies Comedy") and hasClickAction(), "Sidebar -> Movies Comedy")
        sendKey(KeyEvent.KEYCODE_DPAD_CENTER)
        waitUntilWithDiagnostics("Movies Comedy (6) header after selecting Movies Comedy") {
            composeRule.onAllNodesWithText("Movies Comedy (6)").fetchSemanticsNodes().isNotEmpty()
        }
        assertNodeFocused(hasText("Movies Comedy") and hasClickAction(), "Sidebar -> Movies Comedy selected")

        // Enter 4-col poster grid (Movie Comedy 1) and move down 1 row to Movie Comedy 5
        sendKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertNodeFocused(hasText("Movie Comedy 1") and hasClickAction(), "Grid -> Movie Comedy 1")
        sendKey(KeyEvent.KEYCODE_DPAD_DOWN)
        assertNodeFocused(hasText("Movie Comedy 5") and hasClickAction(), "Grid -> Movie Comedy 5")

        // Open Movie Comedy 5 info overlay -> Watch Movie
        sendKey(KeyEvent.KEYCODE_DPAD_CENTER)
        assertNodeFocused(hasText("▶  Watch Movie") and hasClickAction(), "MovieInfoOverlay -> Watch Movie")
        sendKey(KeyEvent.KEYCODE_DPAD_CENTER)

        // Exit PlayerScreen step-by-step via Back
        exitPlayerToBrowse(activeScenario)

        // Post-playback behavioral assertion: must return to Movies Comedy with Movie Comedy 5 focused
        assertTextDisplayed("Movies Comedy (6)", "Post-playback Movie category restoration")
        assertNodeFocused(hasText("Movie Comedy 5") and hasClickAction(), "Post-playback -> Movie Comedy 5")
    }

    @Test
    fun removingLastMovieFavoriteFromOverlayRestoresSidebarFocus() {
        val activeScenario = launchMainActivity()

        // Navigate Home -> Movies
        assertNodeFocused(hasText("Live TV") and hasClickAction(), "Home -> Live TV", timeoutMillis = 10_000)
        sendKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertNodeFocused(hasText("Movies") and hasClickAction(), "Home -> Movies")
        sendKey(KeyEvent.KEYCODE_DPAD_CENTER)

        waitUntilWithDiagnostics("Movies BrowseScreen to load with All Movies (12)") {
            composeRule.onAllNodesWithText("Home").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("All Movies (12)").fetchSemanticsNodes().isNotEmpty()
        }
        assertNodeFocused(hasText("All (12)") and hasClickAction(), "Sidebar -> All (12)")

        // Enter grid, open Movie Drama 1 overlay, add to Favorites, then close overlay
        sendKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertNodeFocused(hasText("Movie Drama 1") and hasClickAction(), "Grid -> Movie Drama 1")
        sendKey(KeyEvent.KEYCODE_DPAD_CENTER)
        assertNodeFocused(hasText("▶  Watch Movie") and hasClickAction(), "MovieInfoOverlay -> Watch Movie")
        sendKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertNodeFocused(hasText("☆  Add to Favorites") and hasClickAction(), "MovieInfoOverlay -> Add to Favorites")
        sendKey(KeyEvent.KEYCODE_DPAD_CENTER)
        assertNodeFocused(hasText("★  Remove Favorite") and hasClickAction(), "MovieInfoOverlay -> Added to Favorites")
        pressBack(activeScenario)

        // Return to sidebar and open Favorites (1)
        assertNodeFocused(hasText("Movie Drama 1") and hasClickAction(), "Grid -> Movie Drama 1 after overlay close")
        sendKey(KeyEvent.KEYCODE_DPAD_LEFT)
        assertNodeFocused(hasText("All (12)") and hasClickAction(), "Sidebar -> All (12) after left")
        sendKey(KeyEvent.KEYCODE_DPAD_UP)
        sendKey(KeyEvent.KEYCODE_DPAD_UP)
        assertNodeFocused(hasText("★  Favorites (1)") and hasClickAction(), "Sidebar -> Favorites (1)")
        sendKey(KeyEvent.KEYCODE_DPAD_CENTER)
        waitUntilWithDiagnostics("Favorites (1) header after selecting Favorites") {
            composeRule.onAllNodesWithText("Favorites (1)").fetchSemanticsNodes().isNotEmpty()
        }
        assertNodeFocused(hasText("★  Favorites (1)") and hasClickAction(), "Sidebar -> Favorites (1) selected")

        // Open the single favorite's overlay, remove it from Favorites, then close overlay
        sendKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertNodeFocused(hasText("Movie Drama 1") and hasClickAction(), "Favorites grid -> Movie Drama 1")
        sendKey(KeyEvent.KEYCODE_DPAD_CENTER)
        assertNodeFocused(hasText("▶  Watch Movie") and hasClickAction(), "Favorites overlay -> Watch Movie")
        sendKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertNodeFocused(hasText("★  Remove Favorite") and hasClickAction(), "Favorites overlay -> Remove Favorite")
        sendKey(KeyEvent.KEYCODE_DPAD_CENTER)
        assertNodeFocused(hasText("☆  Add to Favorites") and hasClickAction(), "Favorites overlay -> Removed Favorite")
        pressBack(activeScenario)

        // Verify Favorites is now empty and focus is restored to the selected Favorites sidebar item
        waitUntilWithDiagnostics("Favorites (0) header after closing overlay") {
            composeRule.onAllNodesWithText("Favorites (0)").fetchSemanticsNodes().isNotEmpty()
        }
        assertTextDisplayed(
            "No favorites yet — hold OK on any item to pin it here",
            "Empty Favorites state after removing sole favorite",
        )
        assertNodeFocused(
            hasText("★  Favorites (0)") and hasClickAction(),
            "Post-removal -> selected Favorites (0) sidebar item",
        )
    }

    @Test
    fun closingSearchWithBackStaysInLiveBrowseAndRestoresFocusedResult() {
        val activeScenario = launchMainActivity()

        // Navigate Home -> Live TV
        assertNodeFocused(hasText("Live TV") and hasClickAction(), "Home -> Live TV", timeoutMillis = 10_000)
        sendKey(KeyEvent.KEYCODE_DPAD_CENTER)
        waitUntilWithDiagnostics("Live BrowseScreen to load with Live Alpha (12)") {
            composeRule.onAllNodesWithText("Home").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("Live Alpha (12)").fetchSemanticsNodes().isNotEmpty()
        }
        assertNodeFocused(hasText("Live Alpha") and hasClickAction(), "Sidebar -> Live Alpha")

        // Enter grid and focus Live Alpha 2
        sendKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertNodeFocused(hasText("Live Alpha 1") and hasClickAction(), "Grid -> Live Alpha 1")
        sendKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertNodeFocused(hasText("Live Alpha 2") and hasClickAction(), "Grid -> Live Alpha 2")

        // Move up to the top bar Search button (if focus lands on Home, move left to Search)
        sendKey(KeyEvent.KEYCODE_DPAD_UP)
        val searchFocusedImmediately = runCatching {
            composeRule.onNode(hasText("Search") and hasClickAction()).assertIsFocused()
            true
        }.getOrDefault(false)
        if (!searchFocusedImmediately) {
            sendKey(KeyEvent.KEYCODE_DPAD_LEFT)
        }
        assertNodeFocused(hasText("Search") and hasClickAction(), "TopBar -> Search")

        // Open Search via DPAD_CENTER
        sendKey(KeyEvent.KEYCODE_DPAD_CENTER)
        waitUntilWithDiagnostics("Search mode to open with Close Search button and text field") {
            composeRule.onAllNodesWithText("Close Search").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty()
        }
        assertNodeFocused(hasSetTextAction(), "Search -> query text field")

        // Press Back: must close search without exiting Live Browse and restore focus to Live Alpha 2
        pressBack(activeScenario)

        waitUntilWithDiagnostics("Search to close while staying in Live Browse (Search button visible, field gone)") {
            composeRule.onAllNodesWithText("Search").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isEmpty()
        }
        assertTextDisplayed("Live Alpha (12)", "Post-search-close Live Browse still active")
        assertNodeFocused(hasText("Live Alpha 2") and hasClickAction(), "Post-search-close -> Live Alpha 2")
    }

    @Test
    fun closingZeroResultSearchWithBackRestoresPriorFocusedCard() {
        val activeScenario = launchMainActivity()

        // Navigate Home -> Live TV
        assertNodeFocused(hasText("Live TV") and hasClickAction(), "Home -> Live TV", timeoutMillis = 10_000)
        sendKey(KeyEvent.KEYCODE_DPAD_CENTER)
        waitUntilWithDiagnostics("Live BrowseScreen to load with Live Alpha (12)") {
            composeRule.onAllNodesWithText("Home").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("Live Alpha (12)").fetchSemanticsNodes().isNotEmpty()
        }
        assertNodeFocused(hasText("Live Alpha") and hasClickAction(), "Sidebar -> Live Alpha")

        // Enter grid and focus Live Alpha 2
        sendKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertNodeFocused(hasText("Live Alpha 1") and hasClickAction(), "Grid -> Live Alpha 1")
        sendKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertNodeFocused(hasText("Live Alpha 2") and hasClickAction(), "Grid -> Live Alpha 2")

        // Move up to top bar Search button and open Search
        sendKey(KeyEvent.KEYCODE_DPAD_UP)
        val searchFocusedImmediately = runCatching {
            composeRule.onNode(hasText("Search") and hasClickAction()).assertIsFocused()
            true
        }.getOrDefault(false)
        if (!searchFocusedImmediately) {
            sendKey(KeyEvent.KEYCODE_DPAD_LEFT)
        }
        assertNodeFocused(hasText("Search") and hasClickAction(), "TopBar -> Search")
        sendKey(KeyEvent.KEYCODE_DPAD_CENTER)
        waitUntilWithDiagnostics("Search mode to open with Close Search button and text field") {
            composeRule.onAllNodesWithText("Close Search").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty()
        }
        assertNodeFocused(hasSetTextAction(), "Search -> query text field")

        // Enter a zero-result query and confirm no-matches state and that Live Alpha 2 is removed from composition
        val zeroResultQuery = "zzzznoresult"
        composeRule.onNode(hasSetTextAction()).performTextInput(zeroResultQuery)
        waitUntilWithDiagnostics("Zero-result search state and removal of Live Alpha 2 from composition") {
            composeRule.onAllNodesWithText("""No matches for "$zeroResultQuery"""").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("Live Alpha 2").fetchSemanticsNodes().isEmpty()
        }
        assertTextDisplayed("""No matches for "$zeroResultQuery"""", "Zero-result search empty state")

        // Press TV Back: must close search, stay on Live Alpha (12), and restore focus to Live Alpha 2
        pressBack(activeScenario)

        waitUntilWithDiagnostics("Search to close while staying in Live Browse (Search button visible, field gone)") {
            composeRule.onAllNodesWithText("Search").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isEmpty()
        }
        assertTextDisplayed("Live Alpha (12)", "Post-zero-result-search-close Live Browse group")
        assertNodeFocused(hasText("Live Alpha 2") and hasClickAction(), "Post-zero-result-search-close -> Live Alpha 2")
    }

    @Test
    fun backFromHomeBackgroundsAppWithoutClearingSession() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val launcherTemplate = (
            ctx.packageManager.getLeanbackLaunchIntentForPackage(ctx.packageName)
                ?: ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
                ?: Intent(ctx, MainActivity::class.java).apply {
                    action = Intent.ACTION_MAIN
                    addCategory(Intent.CATEGORY_LAUNCHER)
                }
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }
        val initialIntent = Intent(launcherTemplate).apply {
            putExtra("playlist_url", server.playlistUrl)
        }
        val activeScenario = ActivityScenario.launch<MainActivity>(initialIntent).also { scenario = it }

        // Wait for HomeScreen with Live TV focused
        assertNodeFocused(hasText("Live TV") and hasClickAction(), "Home -> Live TV", timeoutMillis = 10_000)

        // Open Live Browse, then press Back once: must return to Home hub without exiting the app
        sendKey(KeyEvent.KEYCODE_DPAD_CENTER)
        waitUntilWithDiagnostics("Live BrowseScreen to load with Live Alpha (12)") {
            composeRule.onAllNodesWithText("Home").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("Live Alpha (12)").fetchSemanticsNodes().isNotEmpty()
        }
        pressBack(activeScenario)
        assertNodeFocused(hasText("Live TV") and hasClickAction(), "Home -> Live TV after Browse Back")
        assertEquals(Lifecycle.State.RESUMED, activeScenario.state)

        // Press Back from Home via real onBackPressedDispatcher: must move task to background without finishing
        activeScenario.onActivity { activity ->
            activity.onBackPressedDispatcher.onBackPressed()
        }
        waitForActivityState(
            activeScenario,
            Lifecycle.State.CREATED,
            "MainActivity to leave foreground after Back on Home",
        )

        var finishing = true
        var destroyed = true
        activeScenario.onActivity { activity ->
            finishing = activity.isFinishing
            destroyed = activity.isDestroyed
        }
        assertFalse("MainActivity should not be finishing after Back on Home", finishing)
        assertFalse("MainActivity should not be destroyed after Back on Home", destroyed)

        // Reopen via launcher-style intent without playlist_url and verify loaded hub + Live Alpha catalog
        val relaunchIntent = Intent(launcherTemplate)
        assertNull("Launcher reopen intent must not carry playlist_url", relaunchIntent.getStringExtra("playlist_url"))
        ctx.startActivity(relaunchIntent)

        waitForActivityState(
            activeScenario,
            Lifecycle.State.RESUMED,
            "MainActivity to resume after launcher reopen",
            timeoutMillis = 10_000,
        )

        assertNodeFocused(hasText("Live TV") and hasClickAction(), "Reopened Home -> Live TV", timeoutMillis = 5_000)
        assertTextDisplayed("Movies", "Reopened Home -> Movies card")
        assertTextDisplayed("Series", "Reopened Home -> Series card")
        assertTrue(
            "Reopened Home should not show Setup screen",
            composeRule.onAllNodesWithText("Saved Playlists").fetchSemanticsNodes().isEmpty(),
        )

        // Verify Live Alpha catalog is still usable from the reopened hub
        sendKey(KeyEvent.KEYCODE_DPAD_CENTER)
        waitUntilWithDiagnostics("Reopened Live BrowseScreen to load with Live Alpha (12)") {
            composeRule.onAllNodesWithText("Home").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("Live Alpha (12)").fetchSemanticsNodes().isNotEmpty()
        }
        assertNodeFocused(hasText("Live Alpha") and hasClickAction(), "Reopened Sidebar -> Live Alpha")
        sendKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertNodeFocused(hasText("Live Alpha 1") and hasClickAction(), "Reopened Grid -> Live Alpha 1")
    }

    @Test
    fun switchPlaylistButtonStillReachesSetup() {
        val activeScenario = launchMainActivity()

        // Wait for HomeScreen with Live TV focused
        assertNodeFocused(hasText("Live TV") and hasClickAction(), "Home -> Live TV", timeoutMillis = 10_000)

        // Explicitly navigate to Switch Playlist button via DPAD and activate with DPAD_CENTER
        sendKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertNodeFocused(hasText("Movies") and hasClickAction(), "Home -> Movies")
        sendKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertNodeFocused(hasText("Series") and hasClickAction(), "Home -> Series")
        sendKey(KeyEvent.KEYCODE_DPAD_UP)
        val switchFocusedImmediately = runCatching {
            composeRule.onNode(hasText("Switch Playlist") and hasClickAction()).assertIsFocused()
            true
        }.getOrDefault(false)
        if (!switchFocusedImmediately) {
            sendKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        }
        assertNodeFocused(hasText("Switch Playlist") and hasClickAction(), "Home -> Switch Playlist")
        sendKey(KeyEvent.KEYCODE_DPAD_CENTER)

        // Verify SetupScreen is reached while staying in foreground
        waitUntilWithDiagnostics("SetupScreen to appear after clicking Switch Playlist") {
            composeRule.onAllNodesWithText("Saved Playlists").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("Xtream Codes Login").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("Live TV").fetchSemanticsNodes().isEmpty()
        }
        assertEquals(Lifecycle.State.RESUMED, activeScenario.state)
        assertTextDisplayed("Saved Playlists", "SetupScreen after Switch Playlist")
        assertTextDisplayed("Xtream Codes Login", "SetupScreen login section after Switch Playlist")
    }
}
