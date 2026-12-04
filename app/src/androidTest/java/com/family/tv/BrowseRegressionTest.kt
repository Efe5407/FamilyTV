package com.family.tv

import android.content.Context
import android.content.Intent
import android.view.KeyEvent
import android.view.Window
import android.widget.FrameLayout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.printToString
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.darkColorScheme
import com.family.tv.data.AppLanguage
import com.family.tv.data.Channel
import com.family.tv.data.PlaylistRepository
import com.family.tv.data.Section
import com.family.tv.ui.AppStrings
import com.family.tv.ui.BrowseScreen
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalTvMaterial3Api::class, ExperimentalTestApi::class)
class BrowseRegressionTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val strings = AppStrings(AppLanguage.EN)

    @Test
    fun restoredLockedCategory_afterSessionGrantRevoked_hidesProtectedCardsAndMetadata() {
        val restorationTester = StateRestorationTester(composeRule)
        val safeGroup = "News"
        val adultGroup = "Adult +18"
        val adultLockKey = PlaylistRepository.categoryLockKey(Section.LIVE, adultGroup)

        val safeChannel = liveChannel(name = "Safe News 1", group = safeGroup, streamId = 101)
        val adultChannel = liveChannel(name = "Restricted Stream 1", group = adultGroup, streamId = 102)
        val channels = listOf(safeChannel, adultChannel)

        var unlockedSession by mutableStateOf(setOf(adultLockKey))
        val playedChannels = mutableListOf<Channel>()
        val metadataChannels = mutableListOf<Channel>()

        restorationTester.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                BrowseScreen(
                    section = Section.LIVE,
                    channels = channels,
                    favorites = emptySet(),
                    recent = emptyList(),
                    watchProgress = emptyMap(),
                    seriesLastEpisode = emptyMap(),
                    epgMap = emptyMap(),
                    parentalPin = "2468",
                    lockedCategories = setOf(adultLockKey),
                    unlockedCategoriesSession = unlockedSession,
                    selectedMovie = null,
                    selectedMovieInfo = null,
                    loadingMovieInfo = false,
                    strings = strings,
                    onFocusLiveChannel = { metadataChannels.add(it) },
                    onPlay = { playedChannels.add(it) },
                    onPlaySelectedMovie = {},
                    onCloseMovieInfo = {},
                    onToggleFavorite = {},
                    onUnlockCategory = { sec, grp ->
                        unlockedSession = unlockedSession + PlaylistRepository.categoryLockKey(sec, grp)
                    },
                    onBack = {},
                )
            }
        }

        composeRule.onNodeWithText(safeChannel.name).assertIsDisplayed()

        // Select the adult category while the session grant is active.
        activateTvControl(hasText(adultGroup) and hasClickAction())
        composeRule.onNodeWithText("$adultGroup (1)").assertIsDisplayed()
        composeRule.onNodeWithText(adultChannel.name).assertIsDisplayed()

        // Revoke session grant and emulate saved-state restoration with the same PIN/locks.
        composeRule.runOnIdle {
            playedChannels.clear()
            metadataChannels.clear()
            unlockedSession = emptySet()
        }
        restorationTester.emulateSavedInstanceStateRestore()
        composeRule.waitForIdle()

        composeRule.onNodeWithText(adultChannel.name).assertDoesNotExist()
        composeRule.onNodeWithText("$adultGroup (1)").assertDoesNotExist()
        assertTrue(
            "Protected adult channel must not be played after session grant revocation",
            playedChannels.none { it.group == adultGroup },
        )
        assertTrue(
            "Protected adult channel metadata callback must not run after session grant revocation",
            metadataChannels.none { it.group == adultGroup },
        )
    }

    @Test
    fun duplicateChannelsInCategory_rendersEachIdentityOnceWithValidActions() {
        val dupChannel = liveChannel(name = "Sports One", group = "Sports", streamId = 201)
        val controlChannel = liveChannel(name = "Sports Two", group = "Sports", streamId = 202)
        val channels = listOf(dupChannel, dupChannel, controlChannel)

        val played = mutableListOf<Channel>()
        val toggledFavorites = mutableListOf<Channel>()

        composeRule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                BrowseScreen(
                    section = Section.LIVE,
                    channels = channels,
                    favorites = emptySet(),
                    recent = emptyList(),
                    watchProgress = emptyMap(),
                    seriesLastEpisode = emptyMap(),
                    epgMap = emptyMap(),
                    parentalPin = null,
                    lockedCategories = emptySet(),
                    unlockedCategoriesSession = emptySet(),
                    selectedMovie = null,
                    selectedMovieInfo = null,
                    loadingMovieInfo = false,
                    strings = strings,
                    onFocusLiveChannel = {},
                    onPlay = { played.add(it) },
                    onPlaySelectedMovie = {},
                    onCloseMovieInfo = {},
                    onToggleFavorite = { toggledFavorites.add(it) },
                    onUnlockCategory = { _, _ -> },
                    onBack = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("Sports (2)").assertIsDisplayed()
        composeRule.onAllNodes(hasText(dupChannel.name) and hasClickAction()).assertCountEquals(1)
        composeRule.onAllNodes(hasText(controlChannel.name) and hasClickAction()).assertCountEquals(1)

        activateTvControl(hasText(dupChannel.name) and hasClickAction())
        activateTvControl(hasText(controlChannel.name) and hasClickAction())
        assertEquals(listOf(dupChannel, controlChannel), played)

        composeRule.onNode(hasText(dupChannel.name) and hasClickAction())
            .performSemanticsAction(SemanticsActions.OnLongClick)
        composeRule.onNode(hasText(controlChannel.name) and hasClickAction())
            .performSemanticsAction(SemanticsActions.OnLongClick)
        composeRule.waitForIdle()
        assertEquals(listOf(dupChannel, controlChannel), toggledFavorites)
    }

    @Test
    fun duplicateChannelsInFavorites_rendersEachIdentityOnceWithValidActions() {
        val dupChannel = liveChannel(name = "Fav Channel One", group = "Sports", streamId = 301)
        val controlChannel = liveChannel(name = "Fav Channel Two", group = "News", streamId = 302)
        val channels = listOf(dupChannel, dupChannel, controlChannel)

        var favorites by mutableStateOf(
            setOf(
                PlaylistRepository.channelKey(dupChannel),
                PlaylistRepository.channelKey(controlChannel),
            )
        )
        val played = mutableListOf<Channel>()
        val toggledFavorites = mutableListOf<Channel>()

        composeRule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                BrowseScreen(
                    section = Section.LIVE,
                    channels = channels,
                    favorites = favorites,
                    recent = emptyList(),
                    watchProgress = emptyMap(),
                    seriesLastEpisode = emptyMap(),
                    epgMap = emptyMap(),
                    parentalPin = null,
                    lockedCategories = emptySet(),
                    unlockedCategoriesSession = emptySet(),
                    selectedMovie = null,
                    selectedMovieInfo = null,
                    loadingMovieInfo = false,
                    strings = strings,
                    onFocusLiveChannel = {},
                    onPlay = { played.add(it) },
                    onPlaySelectedMovie = {},
                    onCloseMovieInfo = {},
                    onToggleFavorite = { ch ->
                        toggledFavorites.add(ch)
                        val key = PlaylistRepository.channelKey(ch)
                        favorites = if (key in favorites) favorites - key else favorites + key
                    },
                    onUnlockCategory = { _, _ -> },
                    onBack = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText(strings.favoritesHeader(2)).assertIsDisplayed()
        composeRule.onAllNodes(hasText(dupChannel.name) and hasClickAction()).assertCountEquals(1)
        composeRule.onAllNodes(hasText(controlChannel.name) and hasClickAction()).assertCountEquals(1)

        activateTvControl(hasText(dupChannel.name) and hasClickAction())
        activateTvControl(hasText(controlChannel.name) and hasClickAction())
        assertEquals(listOf(dupChannel, controlChannel), played)

        composeRule.onNode(hasText(dupChannel.name) and hasClickAction())
            .performSemanticsAction(SemanticsActions.OnLongClick)
        composeRule.waitForIdle()
        assertEquals(listOf(dupChannel), toggledFavorites)
        composeRule.onNodeWithText(strings.favoritesHeader(1)).assertIsDisplayed()
        composeRule.onNodeWithText(dupChannel.name).assertDoesNotExist()
        composeRule.onNodeWithText(controlChannel.name).assertIsDisplayed()
    }

    @Test
    fun selectingCategoryWhileSearchOpen_closesAndClearsSearchQuery() {
        val newsChannel = liveChannel(name = "Alpha News", group = "News", streamId = 401)
        val sportsChannel = liveChannel(name = "Beta Sports", group = "Sports", streamId = 402)
        val channels = listOf(newsChannel, sportsChannel)

        composeRule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                BrowseScreen(
                    section = Section.LIVE,
                    channels = channels,
                    favorites = emptySet(),
                    recent = emptyList(),
                    watchProgress = emptyMap(),
                    seriesLastEpisode = emptyMap(),
                    epgMap = emptyMap(),
                    parentalPin = null,
                    lockedCategories = emptySet(),
                    unlockedCategoriesSession = emptySet(),
                    selectedMovie = null,
                    selectedMovieInfo = null,
                    loadingMovieInfo = false,
                    strings = strings,
                    onFocusLiveChannel = {},
                    onPlay = {},
                    onPlaySelectedMovie = {},
                    onCloseMovieInfo = {},
                    onToggleFavorite = {},
                    onUnlockCategory = { _, _ -> },
                    onBack = {},
                )
            }
        }

        composeRule.onNodeWithText("News (1)").assertIsDisplayed()

        // Open Search and enter a query matching only Beta Sports.
        activateTvControl(hasText(strings.search) and hasClickAction())
        composeRule.onNodeWithText(strings.closeSearch).assertIsDisplayed()
        composeRule.onNode(hasSetTextAction()).assertIsDisplayed().performTextInput("Beta")
        composeRule.waitForIdle()
        composeRule.onNodeWithText(strings.searchHeader("Beta", 1)).assertIsDisplayed()
        composeRule.onNodeWithText(sportsChannel.name).assertIsDisplayed()

        // Select a category from the sidebar; Search must close and show that category.
        activateTvControl(hasText("News") and hasClickAction())
        composeRule.onNodeWithText(strings.search).assertIsDisplayed()
        composeRule.onAllNodes(hasSetTextAction()).assertCountEquals(0)
        composeRule.onNodeWithText("News (1)").assertIsDisplayed()
        composeRule.onNodeWithText(newsChannel.name).assertIsDisplayed()

        // Reopen Search; the editable query must be cleared.
        activateTvControl(hasText(strings.search) and hasClickAction())
        composeRule.onNode(hasSetTextAction()).assertIsDisplayed()
        val reopenedQuery = composeRule.onNode(hasSetTextAction())
            .fetchSemanticsNode()
            .config
            .getOrNull(SemanticsProperties.EditableText)
            ?.text
            .orEmpty()
        assertEquals("Reopened Search query should be empty after selecting a category", "", reopenedQuery)
        composeRule.onNodeWithText(strings.searchHeader("Beta", 1)).assertDoesNotExist()
    }

    @Test
    fun cancelingPinDialogForLockedCategory_restoresLockedCategoryFocusWithoutPlayback() {
        val safeGroup = "News"
        val lockedGroup = "Adult +18"
        val lockKey = PlaylistRepository.categoryLockKey(Section.LIVE, lockedGroup)
        val safeChannel = liveChannel(name = "Safe News 1", group = safeGroup, streamId = 501)
        val lockedChannel = liveChannel(name = "Locked Channel 1", group = lockedGroup, streamId = 502)

        val played = mutableListOf<Channel>()
        val unlockedCalls = mutableListOf<Pair<Section, String>>()

        composeRule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                BrowseScreen(
                    section = Section.LIVE,
                    channels = listOf(safeChannel, lockedChannel),
                    favorites = emptySet(),
                    recent = emptyList(),
                    watchProgress = emptyMap(),
                    seriesLastEpisode = emptyMap(),
                    epgMap = emptyMap(),
                    parentalPin = "2468",
                    lockedCategories = setOf(lockKey),
                    unlockedCategoriesSession = emptySet(),
                    selectedMovie = null,
                    selectedMovieInfo = null,
                    loadingMovieInfo = false,
                    strings = strings,
                    onFocusLiveChannel = {},
                    onPlay = { played.add(it) },
                    onPlaySelectedMovie = {},
                    onCloseMovieInfo = {},
                    onToggleFavorite = {},
                    onUnlockCategory = { sec, grp -> unlockedCalls.add(sec to grp) },
                    onBack = {},
                )
            }
        }

        val lockedCategoryMatcher = hasText("🔒 $lockedGroup") and hasClickAction()
        composeRule.onNode(lockedCategoryMatcher).assertIsDisplayed()

        // Open PinDialog from the locked category.
        activateTvControl(lockedCategoryMatcher)
        composeRule.onNodeWithText(strings.enterPinTitle, substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("1").assertIsDisplayed().assertIsFocused()

        // Cancel via the keypad Cancel control.
        activateTvControl(hasText("✕") and hasClickAction())
        composeRule.waitUntil(timeoutMillis = 3_000L) {
            composeRule.onAllNodesWithText(strings.enterPinTitle, substring = true)
                .fetchSemanticsNodes()
                .isEmpty()
        }

        composeRule.onNodeWithText(lockedChannel.name).assertDoesNotExist()
        assertTrue("Canceled PIN prompt must not trigger playback", played.isEmpty())
        assertTrue("Canceled PIN prompt must not unlock category", unlockedCalls.isEmpty())

        waitUntilFocused(lockedCategoryMatcher, "Locked category after PIN cancel")
    }

    private fun activateTvControl(matcher: SemanticsMatcher) {
        val node = composeRule.onNode(matcher)
        node.assertIsDisplayed()
        node.performSemanticsAction(SemanticsActions.RequestFocus)
        composeRule.waitForIdle()
        node.assertIsFocused()
        node.performKeyInput { pressKey(Key.DirectionCenter) }
        composeRule.waitForIdle()
    }

    private fun waitUntilFocused(matcher: SemanticsMatcher, label: String, timeoutMillis: Long = 3_000L) {
        try {
            composeRule.waitUntil(timeoutMillis = timeoutMillis) {
                runCatching {
                    composeRule.onNode(matcher).assertIsDisplayed().assertIsFocused()
                    true
                }.getOrDefault(false)
            }
        } catch (t: Throwable) {
            val tree = runCatching {
                composeRule.onRoot(useUnmergedTree = false).printToString(maxDepth = 6).take(3500)
            }.getOrElse { "<unavailable: ${it.message}>" }
            throw AssertionError("Timed out waiting for '$label' to regain focus.\nSemantics tree:\n$tree", t)
        }
    }

    private fun liveChannel(name: String, group: String, streamId: Int): Channel = Channel(
        name = name,
        group = group,
        url = "http://127.0.0.1:1/live/testuser/testpass/$streamId.ts",
        logo = null,
        tvgId = null,
        section = Section.LIVE,
    )
}

@OptIn(ExperimentalTestApi::class)
class BrowsePlaybackReturnRegressionTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private val strings = AppStrings(AppLanguage.EN)
    private lateinit var targetContext: Context
    private lateinit var server: LocalXtreamServer
    private var scenario: ActivityScenario<MainActivity>? = null

    @Before
    fun setUp() {
        targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        clearAppState()
        val repo = PlaylistRepository(targetContext)
        repo.setAutoLoginEnabled(false)
        repo.setLanguage(AppLanguage.EN)

        server = LocalXtreamServer(
            expectedUser = "testuser",
            expectedPass = "testpass",
            responseOverride = { action, _ ->
                when (action) {
                    "get_live_categories" -> LocalXtreamServer.HttpResponse(
                        body = """[{"category_id":"10","category_name":"News"},{"category_id":"11","category_name":"Music"}]""",
                    )
                    "get_live_streams" -> LocalXtreamServer.HttpResponse(
                        body = """[{"stream_id":101,"name":"Alpha News HD","category_id":"10","stream_icon":""},{"stream_id":102,"name":"Delta Jazz Live","category_id":"11","stream_icon":""},{"stream_id":103,"name":"Omega Sports","category_id":"10","stream_icon":""}]""",
                    )
                    else -> null
                }
            },
        )
    }

    @After
    fun tearDown() {
        scenario?.close()
        scenario = null
        if (::server.isInitialized) {
            server.close()
        }
        clearAppState()
    }

    @Test
    fun liveSearchPlaybackBack_keepsSearchQueryOpenAndRestoresPlayedCardFocus() {
        val activeScenario = launchMainActivityWithXtream()

        assertNodeFocused(hasText(strings.sectionTitle(Section.LIVE)) and hasClickAction(), "Home -> Live TV", timeoutMillis = 10_000L)
        sendKey(KeyEvent.KEYCODE_DPAD_CENTER)

        waitUntilWithDiagnostics("Live BrowseScreen to load with News (2)") {
            composeRule.onAllNodesWithText(strings.home).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("News (2)").fetchSemanticsNodes().isNotEmpty()
        }

        // Open Search and enter a nonempty query matching Delta Jazz Live.
        activateTvControl(hasText(strings.search) and hasClickAction())
        waitUntilWithDiagnostics("Search mode to open with Close Search and editable query") {
            composeRule.onAllNodesWithText(strings.closeSearch).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty()
        }
        assertNodeFocused(hasSetTextAction(), "Search -> query text field")

        composeRule.onNode(hasSetTextAction()).performTextInput("Jazz")
        waitUntilWithDiagnostics("Search results to filter to Delta Jazz Live") {
            composeRule.onAllNodesWithText(strings.searchHeader("Jazz", 1)).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("Delta Jazz Live").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("Alpha News HD").fetchSemanticsNodes().isEmpty()
        }

        // Wait for the soft keyboard opened by text input to appear, then dismiss it via hardware BACK
        // so DPAD_DOWN reaches the app with the IME proven hidden.
        waitUntilWithDiagnostics("IME to become visible after Search text input") {
            isImeVisible(activeScenario)
        }
        dismissImeIfVisible(activeScenario)

        composeRule.onNodeWithText(strings.closeSearch).assertIsDisplayed()
        composeRule.onNode(hasSetTextAction()).assertIsDisplayed()
        val activeQuery = composeRule.onNode(hasSetTextAction())
            .fetchSemanticsNode()
            .config
            .getOrNull(SemanticsProperties.EditableText)
            ?.text
            .orEmpty()
        assertEquals("Jazz", activeQuery)
        composeRule.onNodeWithText(strings.searchHeader("Jazz", 1)).assertIsDisplayed()
        composeRule.onNodeWithText("Delta Jazz Live").assertIsDisplayed()

        // Move from Search field into the filtered card and open PlayerScreen.
        val downDeliveredToActivity = AtomicBoolean(false)
        var originalCallback: Window.Callback? = null
        activeScenario.onActivity { activity ->
            val currentCallback = checkNotNull(activity.window.callback) {
                "Activity window.callback was null before initial Search DPAD_DOWN"
            }
            originalCallback = currentCallback
            activity.window.callback = object : Window.Callback by currentCallback {
                override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
                    if (event?.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                        downDeliveredToActivity.set(true)
                    }
                    return currentCallback.dispatchKeyEvent(event)
                }
            }
        }
        try {
            sendKey(KeyEvent.KEYCODE_DPAD_DOWN)
            try {
                waitUntilWithDiagnostics(
                    "Fixture diagnostic: KEYCODE_DPAD_DOWN (ACTION_DOWN) to be delivered to Activity.dispatchKeyEvent",
                ) {
                    downDeliveredToActivity.get()
                }
            } catch (t: AssertionError) {
                throw AssertionError(
                    "Fixture diagnostic: KEYCODE_DPAD_DOWN (ACTION_DOWN) was not delivered to Activity.dispatchKeyEvent " +
                        "(delivered=${downDeliveredToActivity.get()}, imeVisible=${isImeVisible(activeScenario)}, " +
                        "hasAppWindowFocus=${hasAppWindowFocus(activeScenario)}).\n${t.message}",
                    t,
                )
            }
        } finally {
            originalCallback?.let { savedCallback ->
                activeScenario.onActivity { activity ->
                    activity.window.callback = savedCallback
                }
            }
        }
        assertTrue(
            "Fixture diagnostic: KEYCODE_DPAD_DOWN (ACTION_DOWN) was not delivered to Activity.dispatchKeyEvent " +
                "(imeVisible=${isImeVisible(activeScenario)}, hasAppWindowFocus=${hasAppWindowFocus(activeScenario)}).",
            downDeliveredToActivity.get(),
        )
        val playedCardMatcher = hasText("Delta Jazz Live") and hasClickAction()
        assertNodeFocused(playedCardMatcher, "Search grid -> Delta Jazz Live")
        sendKey(KeyEvent.KEYCODE_DPAD_CENTER)

        // Exit PlayerScreen via bounded Back navigation (accounting for HUD Back consumption).
        exitPlayerToBrowse(activeScenario)

        // Search and its query must remain open, and the played card must regain focus.
        composeRule.onNodeWithText(strings.closeSearch).assertIsDisplayed()
        composeRule.onNode(hasSetTextAction()).assertIsDisplayed()
        composeRule.onNodeWithText(strings.searchHeader("Jazz", 1)).assertIsDisplayed()
        val restoredQuery = composeRule.onNode(hasSetTextAction())
            .fetchSemanticsNode()
            .config
            .getOrNull(SemanticsProperties.EditableText)
            ?.text
            .orEmpty()
        assertEquals("Jazz", restoredQuery)

        assertNodeFocused(playedCardMatcher, "Post-playback search -> Delta Jazz Live")
        composeRule.onNode(hasSetTextAction()).assertIsNotFocused()
        server.throwIfFixtureErrors()
    }

    private fun launchMainActivityWithXtream(): ActivityScenario<MainActivity> {
        val intent = Intent(targetContext, MainActivity::class.java).apply {
            putExtra("xt_host", server.baseUrl)
            putExtra("xt_user", "testuser")
            putExtra("xt_pass", "testpass")
        }
        return ActivityScenario.launch<MainActivity>(intent).also { scenario = it }
    }

    private fun clearAppState() {
        targetContext.getSharedPreferences("sources", Context.MODE_PRIVATE).edit().clear().commit()
        File(targetContext.filesDir, "playlist_cache.json").delete()
    }

    private fun activateTvControl(matcher: SemanticsMatcher) {
        val node = composeRule.onNode(matcher)
        node.assertIsDisplayed()
        node.performSemanticsAction(SemanticsActions.RequestFocus)
        composeRule.waitForIdle()
        node.assertIsFocused()
        node.performKeyInput { pressKey(Key.DirectionCenter) }
        composeRule.waitForIdle()
    }

    private fun sendKey(keyCode: Int) {
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(keyCode)
        composeRule.waitForIdle()
    }

    private fun isImeVisible(activeScenario: ActivityScenario<MainActivity>): Boolean {
        var visible = false
        activeScenario.onActivity { activity ->
            val rootInsets = ViewCompat.getRootWindowInsets(activity.window.decorView)
            visible = rootInsets?.isVisible(WindowInsetsCompat.Type.ime()) == true
        }
        return visible
    }

    private fun hasAppWindowFocus(activeScenario: ActivityScenario<MainActivity>): Boolean {
        var hasFocus = false
        activeScenario.onActivity { activity ->
            hasFocus = activity.window.decorView.hasWindowFocus()
        }
        return hasFocus
    }

    private fun dismissImeIfVisible(activeScenario: ActivityScenario<MainActivity>) {
        if (!isImeVisible(activeScenario)) return

        val activeImeAnimations = Collections.newSetFromMap(
            IdentityHashMap<WindowInsetsAnimationCompat, Boolean>(),
        )
        val activeImeAnimationCount = AtomicInteger(0)
        val animationCallback = object : WindowInsetsAnimationCompat.Callback(
            DISPATCH_MODE_CONTINUE_ON_SUBTREE,
        ) {
            override fun onPrepare(animation: WindowInsetsAnimationCompat) {
                if (animation.typeMask and WindowInsetsCompat.Type.ime() != 0) {
                    activeImeAnimations.add(animation)
                    activeImeAnimationCount.set(activeImeAnimations.size)
                }
            }

            override fun onProgress(
                insets: WindowInsetsCompat,
                runningAnimations: List<WindowInsetsAnimationCompat>,
            ): WindowInsetsCompat = insets

            override fun onEnd(animation: WindowInsetsAnimationCompat) {
                if (activeImeAnimations.remove(animation)) {
                    activeImeAnimationCount.set(activeImeAnimations.size)
                }
            }
        }

        var callbackAttached = false
        try {
            activeScenario.onActivity { activity ->
                val contentView = checkNotNull(activity.findViewById<FrameLayout>(android.R.id.content)) {
                    "Activity android.R.id.content FrameLayout was null before dismissing IME"
                }
                ViewCompat.setWindowInsetsAnimationCallback(contentView, animationCallback)
                callbackAttached = true
            }
            sendKey(KeyEvent.KEYCODE_BACK)
            waitUntilWithDiagnostics(
                "IME to hide, IME hide animation to finish, and app window to regain focus after hardware BACK",
            ) {
                !isImeVisible(activeScenario) &&
                    hasAppWindowFocus(activeScenario) &&
                    activeImeAnimationCount.get() == 0
            }
        } finally {
            if (callbackAttached) {
                activeScenario.onActivity { activity ->
                    activity.findViewById<FrameLayout>(android.R.id.content)?.let { contentView ->
                        ViewCompat.setWindowInsetsAnimationCallback(contentView, null)
                    }
                }
            }
        }
    }

    private fun pressBack(activeScenario: ActivityScenario<MainActivity>) {
        activeScenario.onActivity { activity ->
            activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitForIdle()
    }

    private fun exitPlayerToBrowse(activeScenario: ActivityScenario<MainActivity>) {
        waitUntilWithDiagnostics("PlayerScreen to open (BrowseScreen 'Home' disappears)", timeoutMillis = 10_000L) {
            composeRule.onAllNodesWithText(strings.home).fetchSemanticsNodes().isEmpty()
        }
        composeRule.waitForIdle()

        for (attempt in 0 until 3) {
            pressBack(activeScenario)
            val returned = runCatching {
                composeRule.waitUntil(timeoutMillis = 2_000L) {
                    composeRule.onAllNodesWithText(strings.home).fetchSemanticsNodes().isNotEmpty()
                }
                true
            }.getOrDefault(false)
            if (returned) return
        }

        waitUntilWithDiagnostics("BrowseScreen 'Home' to reappear after exiting player", timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText(strings.home).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun summarizeNode(node: SemanticsNode): String {
        val text = node.config.getOrNull(SemanticsProperties.Text)
            ?.joinToString("|") { it.text }
            .orEmpty()
        val editable = node.config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()
        val contentDesc = node.config.getOrNull(SemanticsProperties.ContentDescription)
            ?.joinToString("|")
            .orEmpty()
        val focused = node.config.getOrNull(SemanticsProperties.Focused) == true
        val bounds = node.boundsInRoot
        val boundsStr = "(${bounds.left.toInt()},${bounds.top.toInt()}-${bounds.right.toInt()},${bounds.bottom.toInt()})"
        return buildString {
            append("id=${node.id}")
            if (focused) append(" focused=true")
            if (text.isNotEmpty()) append(" text=\"$text\"")
            if (editable.isNotEmpty()) append(" editable=\"$editable\"")
            if (contentDesc.isNotEmpty()) append(" desc=\"$contentDesc\"")
            append(" bounds=$boundsStr")
        }
    }

    private fun boundedTreeDump(): String = runCatching {
        val focusedMatcher = SemanticsMatcher.expectValue(SemanticsProperties.Focused, true)
        val mergedFocused = runCatching {
            composeRule.onAllNodes(focusedMatcher, useUnmergedTree = false).fetchSemanticsNodes()
        }.getOrDefault(emptyList())
        val unmergedFocused = if (mergedFocused.isEmpty()) {
            runCatching {
                composeRule.onAllNodes(focusedMatcher, useUnmergedTree = true).fetchSemanticsNodes()
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val editableNodes = runCatching {
            composeRule.onAllNodes(hasSetTextAction(), useUnmergedTree = false).fetchSemanticsNodes()
        }.getOrDefault(emptyList())
        val targetResultNodes = runCatching {
            composeRule.onAllNodes(hasText("Delta Jazz Live", substring = true), useUnmergedTree = false)
                .fetchSemanticsNodes()
        }.getOrDefault(emptyList())
        val rootTree = composeRule.onRoot(useUnmergedTree = false).printToString(maxDepth = 6).take(3500)

        buildString {
            appendLine("Focused nodes (merged=${mergedFocused.size}):")
            if (mergedFocused.isEmpty()) {
                appendLine("  <none>")
            } else {
                mergedFocused.take(5).forEach { appendLine("  - ${summarizeNode(it)}") }
            }
            if (unmergedFocused.isNotEmpty()) {
                appendLine("Focused nodes (unmerged=${unmergedFocused.size}):")
                unmergedFocused.take(5).forEach { appendLine("  - ${summarizeNode(it)}") }
            }
            if (editableNodes.isNotEmpty()) {
                appendLine("Editable nodes (${editableNodes.size}):")
                editableNodes.take(3).forEach { appendLine("  - ${summarizeNode(it)}") }
            }
            if (targetResultNodes.isNotEmpty()) {
                appendLine("Matching result nodes (${targetResultNodes.size}):")
                targetResultNodes.take(5).forEach { appendLine("  - ${summarizeNode(it)}") }
            }
            appendLine("Root tree (bounded):")
            append(rootTree)
        }
    }.getOrElse { e -> "<unable to dump semantics tree: ${e.message}>" }

    private fun waitUntilWithDiagnostics(
        stepDescription: String,
        timeoutMillis: Long = 5_000L,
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

    private fun assertNodeFocused(matcher: SemanticsMatcher, label: String, timeoutMillis: Long = 5_000L) {
        waitUntilWithDiagnostics("node '$label' to be displayed and focused", timeoutMillis) {
            runCatching {
                composeRule.onNode(matcher).assertIsDisplayed().assertIsFocused()
                true
            }.getOrDefault(false)
        }
    }
}
