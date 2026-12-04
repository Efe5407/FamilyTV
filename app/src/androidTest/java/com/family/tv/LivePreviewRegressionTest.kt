package com.family.tv

import android.content.Context
import android.content.Intent
import android.util.Base64
import android.view.KeyEvent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.printToString
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.family.tv.data.AppLanguage
import com.family.tv.data.Channel
import com.family.tv.data.PlaylistRepository
import com.family.tv.data.Section
import com.family.tv.ui.AppStrings
import com.family.tv.ui.MainViewModel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets

@OptIn(ExperimentalTestApi::class)
class LivePreviewRegressionTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private val strings = AppStrings(AppLanguage.EN)
    private lateinit var targetContext: Context
    private lateinit var server: LocalXtreamServer
    private var scenario: ActivityScenario<MainActivity>? = null
    private var currentVm: MainViewModel? = null

    @Before
    fun setUp() {
        targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        clearAppState()
        val repo = PlaylistRepository(targetContext)
        repo.setAutoLoginEnabled(false)
        repo.setLanguage(AppLanguage.EN)

        server = LocalXtreamServer(
            expectedUser = TEST_USER,
            expectedPass = TEST_PASS,
            responseOverride = { action, queryParams ->
                when (action) {
                    "get_live_categories" -> LocalXtreamServer.HttpResponse(
                        body = """[{"category_id":"10","category_name":"News"},{"category_id":"11","category_name":"Music"}]""",
                    )
                    "get_live_streams" -> LocalXtreamServer.HttpResponse(
                        body = """[{"stream_id":101,"name":"$ALPHA_NAME","category_id":"10","stream_icon":""},{"stream_id":102,"name":"$BETA_NAME","category_id":"11","stream_icon":""},{"stream_id":103,"name":"$GAMMA_NAME","category_id":"10","stream_icon":""}]""",
                    )
                    "get_vod_categories",
                    "get_vod_streams",
                    "get_series_categories",
                    "get_series",
                    -> LocalXtreamServer.HttpResponse(body = "[]")
                    "get_short_epg" -> when (queryParams["stream_id"]) {
                        "101" -> epgResponse(ALPHA_EPG_TITLE, "09:00", "10:00")
                        "102" -> epgResponse(BETA_EPG_TITLE, "10:00", "11:00")
                        "103" -> LocalXtreamServer.HttpResponse(body = """{"epg_listings":[]}""")
                        else -> LocalXtreamServer.HttpResponse(body = """{"epg_listings":[]}""")
                    }
                    else -> null
                }
            },
        )
    }

    @After
    fun tearDown() {
        currentVm = null
        scenario?.close()
        scenario = null
        if (::server.isInitialized) {
            server.close()
        }
        clearAppState()
    }

    @Test
    fun favoritesCrossCategory_previewFullscreenSwitchingAndBack_preservesOrderAndOriginalFocus() {
        val activeScenario = launchMainActivityWithXtream()
        val vm = obtainViewModel(activeScenario)

        waitForHomeLiveReady(vm)

        val alpha = requireChannel(vm, ALPHA_NAME)
        val beta = requireChannel(vm, BETA_NAME)
        val gammaKey = PlaylistRepository.channelKey(requireChannel(vm, GAMMA_NAME))

        activeScenario.onActivity {
            vm.toggleFavorite(alpha)
            vm.toggleFavorite(beta)
        }
        waitUntilWithDiagnostics("Alpha and Beta to be seeded as favorites") {
            val favs = vm.state.value.favorites
            PlaylistRepository.channelKey(alpha) in favs && PlaylistRepository.channelKey(beta) in favs
        }

        // Open Live section and ensure Favorites (2) is selected via focused node + DPAD_CENTER.
        focusAndPressCenter(hasText(strings.sectionTitle(Section.LIVE)) and hasClickAction(), "Home -> Live TV")
        waitUntilWithDiagnostics("Live BrowseScreen to appear") {
            composeRule.onAllNodesWithText(strings.home).fetchSemanticsNodes().isNotEmpty()
        }
        focusAndPressCenter(hasText(strings.favoritesLabel(2)) and hasClickAction(), "Sidebar -> Favorites (2)")
        waitUntilWithDiagnostics("Favorites (2) category to show Alpha News and Beta Music only") {
            composeRule.onAllNodesWithText(strings.favoritesHeader(2)).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText(ALPHA_NAME).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText(BETA_NAME).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText(GAMMA_NAME).fetchSemanticsNodes().isEmpty()
        }

        // Select Alpha -> await Live preview root and channel list.
        focusAndPressCenter(hasText(ALPHA_NAME) and hasClickAction(), "Favorites -> Alpha News")
        awaitPreviewVisible("opening Alpha News from Favorites")

        composeRule.onNode(previewRowMatcher(ALPHA_NAME)).assertIsDisplayed()
        composeRule.onNode(previewRowMatcher(BETA_NAME)).assertIsDisplayed()
        assertTrue(
            "Favorites preview must exclude $GAMMA_NAME",
            composeRule.onAllNodes(hasText(GAMMA_NAME, substring = true)).fetchSemanticsNodes().isEmpty(),
        )
        waitUntilWithDiagnostics("Alpha EPG title '$ALPHA_EPG_TITLE' to appear in preview") {
            composeRule.onAllNodes(previewTextMatcher(ALPHA_EPG_TITLE)).fetchSemanticsNodes().isNotEmpty()
        }

        // Initial selected row (Alpha) -> actual DPAD_CENTER enters fullscreen and hides preview.
        assertNodeFocused(previewRowMatcher(ALPHA_NAME), "Preview list -> Alpha News")
        sendKey(KeyEvent.KEYCODE_DPAD_CENTER)
        awaitFullscreenPlaying(vm, ALPHA_NAME, "entering fullscreen from Favorites preview")

        // Fullscreen Down -> Beta (not Gamma), Down wraps -> Alpha, Up -> Beta.
        sendKey(KeyEvent.KEYCODE_DPAD_DOWN)
        awaitNowPlaying(vm, BETA_NAME, forbiddenName = GAMMA_NAME, reason = "fullscreen DPAD_DOWN from Alpha in Favorites")

        sendKey(KeyEvent.KEYCODE_DPAD_DOWN)
        awaitNowPlaying(vm, ALPHA_NAME, forbiddenName = GAMMA_NAME, reason = "fullscreen DPAD_DOWN wrap from Beta to Alpha")

        sendKey(KeyEvent.KEYCODE_DPAD_UP)
        awaitNowPlaying(vm, BETA_NAME, forbiddenName = GAMMA_NAME, reason = "fullscreen DPAD_UP wrap from Alpha to Beta")

        assertFalse(
            "$GAMMA_NAME must never be tuned in Favorites session",
            gammaKey in vm.state.value.recent,
        )

        // Back ONCE from fullscreen (while HUD is visible right after channel switch) -> preview.
        sendKey(KeyEvent.KEYCODE_BACK)
        awaitPreviewVisible("single Back from fullscreen with HUD visible")

        // Back ONCE from preview -> BrowseScreen Favorites (2) with original Alpha focused (not Beta).
        sendKey(KeyEvent.KEYCODE_BACK)
        waitUntilWithDiagnostics("BrowseScreen Favorites (2) to reappear after single Back from preview") {
            composeRule.onAllNodesWithTag(TAG_LIVE_PREVIEW).fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithText(strings.home).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText(strings.favoritesHeader(2)).fetchSemanticsNodes().isNotEmpty()
        }
        assertNodeFocused(hasText(ALPHA_NAME) and hasClickAction(), "Browser Favorites -> Alpha News")
        composeRule.onNode(hasText(BETA_NAME) and hasClickAction()).assertIsNotFocused()
        server.throwIfFixtureErrors()
    }

    @Test
    fun newsCategory_previewDownFullscreenWrapAndTwoBack_excludesBetaAndRestoresAlphaFocus() {
        val activeScenario = launchMainActivityWithXtream()
        val vm = obtainViewModel(activeScenario)

        waitForHomeLiveReady(vm)

        val betaKey = PlaylistRepository.channelKey(requireChannel(vm, BETA_NAME))
        val gamma = requireChannel(vm, GAMMA_NAME)
        val gammaKey = PlaylistRepository.channelKey(gamma)

        // Open Live section -> ordinary News category with Alpha and Gamma only.
        focusAndPressCenter(hasText(strings.sectionTitle(Section.LIVE)) and hasClickAction(), "Home -> Live TV")
        waitUntilWithDiagnostics("Live BrowseScreen to load News (2) with Alpha and Gamma only") {
            composeRule.onAllNodesWithText(strings.home).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("News (2)").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText(ALPHA_NAME).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText(GAMMA_NAME).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText(BETA_NAME).fetchSemanticsNodes().isEmpty()
        }

        // Select Alpha -> await preview containing Alpha and Gamma only.
        focusAndPressCenter(hasText(ALPHA_NAME) and hasClickAction(), "News -> Alpha News")
        awaitPreviewVisible("opening Alpha News from News category")

        composeRule.onNode(previewRowMatcher(ALPHA_NAME)).assertIsDisplayed()
        composeRule.onNode(previewRowMatcher(GAMMA_NAME)).assertIsDisplayed()
        assertTrue(
            "News preview must exclude $BETA_NAME",
            composeRule.onAllNodes(hasText(BETA_NAME, substring = true)).fetchSemanticsNodes().isEmpty(),
        )
        waitUntilWithDiagnostics("Alpha EPG title '$ALPHA_EPG_TITLE' to appear in News preview") {
            composeRule.onAllNodes(previewTextMatcher(ALPHA_EPG_TITLE)).fetchSemanticsNodes().isNotEmpty()
        }
        val epgCountBeforePreviewNav = server.completedCount("get_short_epg")

        // Preview DPAD_DOWN moves focus only; OK confirms Gamma before tuning.
        assertNodeFocused(previewRowMatcher(ALPHA_NAME), "News preview list -> Alpha News")
        sendKey(KeyEvent.KEYCODE_DPAD_DOWN)
        assertNodeFocused(previewRowMatcher(GAMMA_NAME), "News preview list -> Gamma News")
        assertEquals(
            "Preview DPAD_DOWN must not tune Gamma before OK",
            ALPHA_NAME,
            vm.state.value.nowPlaying?.name,
        )
        assertFalse(
            "Preview DPAD_DOWN must not record Gamma in recent history before OK",
            gammaKey in vm.state.value.recent,
        )
        assertFalse(
            "Preview DPAD_DOWN must not publish Gamma EPG before OK",
            vm.state.value.epgMap.containsKey(gamma.url),
        )
        assertEquals(
            "Preview DPAD_DOWN must not request Gamma EPG before OK",
            epgCountBeforePreviewNav,
            server.completedCount("get_short_epg"),
        )
        assertTrue(
            "Preview root '$TAG_LIVE_PREVIEW' must stay visible after preview DPAD_DOWN",
            composeRule.onAllNodesWithTag(TAG_LIVE_PREVIEW).fetchSemanticsNodes().isNotEmpty(),
        )
        waitUntilWithDiagnostics("Alpha guide to remain displayed before Gamma confirmation") {
            composeRule.onAllNodes(previewTextMatcher(ALPHA_EPG_TITLE)).fetchSemanticsNodes().isNotEmpty()
        }

        // Preview DPAD_UP back to Alpha and DPAD_DOWN back to Gamma keep Alpha playing and guide untouched.
        sendKey(KeyEvent.KEYCODE_DPAD_UP)
        assertNodeFocused(previewRowMatcher(ALPHA_NAME), "News preview list -> Alpha News after DPAD_UP")
        assertEquals(
            "Preview DPAD_UP back to Alpha must keep Alpha playing",
            ALPHA_NAME,
            vm.state.value.nowPlaying?.name,
        )
        assertFalse(
            "Preview DPAD_UP must not record Gamma in recent history before OK",
            gammaKey in vm.state.value.recent,
        )

        sendKey(KeyEvent.KEYCODE_DPAD_DOWN)
        assertNodeFocused(previewRowMatcher(GAMMA_NAME), "News preview list -> Gamma News after second DPAD_DOWN")
        assertEquals(
            "Preview traversal back to Gamma must keep Alpha playing until OK",
            ALPHA_NAME,
            vm.state.value.nowPlaying?.name,
        )
        assertFalse(
            "Preview traversal must not record Gamma in recent history before OK",
            gammaKey in vm.state.value.recent,
        )
        assertFalse(
            "Preview traversal must not publish Gamma EPG before OK",
            vm.state.value.epgMap.containsKey(gamma.url),
        )
        assertEquals(
            "Preview traversal must not request Gamma EPG before OK",
            epgCountBeforePreviewNav,
            server.completedCount("get_short_epg"),
        )
        assertTrue(
            "Alpha guide must remain displayed while traversing preview before OK",
            composeRule.onAllNodes(previewTextMatcher(ALPHA_EPG_TITLE)).fetchSemanticsNodes().isNotEmpty(),
        )

        // First OK tunes the focused Gamma row while staying in preview.
        val expectedGammaEpgCompleted = server.completedCount("get_short_epg") + 1
        sendKey(KeyEvent.KEYCODE_DPAD_CENTER)
        awaitNowPlaying(vm, GAMMA_NAME, forbiddenName = BETA_NAME, reason = "first OK on focused Gamma in News preview")
        awaitPreviewVisible("staying in preview after first OK on Gamma")
        assertEquals(
            "First OK on a different focused channel must keep liveSession.isFullscreen false",
            false,
            vm.state.value.liveSession?.isFullscreen,
        )
        assertNodeFocused(previewRowMatcher(GAMMA_NAME), "News preview list -> Gamma News after first OK")
        waitUntilWithDiagnostics("Gamma to be recorded in recent history after first OK") {
            gammaKey in vm.state.value.recent
        }
        assertTrue(
            "Recent history must contain Gamma after first OK",
            gammaKey in vm.state.value.recent,
        )
        assertTrue(
            "Expected Gamma get_short_epg request to complete",
            server.awaitActionCompleted("get_short_epg", minCount = expectedGammaEpgCompleted),
        )
        waitUntilWithDiagnostics("Gamma EPG result to be published in epgMap after OK") {
            vm.state.value.epgMap.containsKey(gamma.url)
        }
        assertTrue(
            "Gamma News should have empty published EPG entries",
            vm.state.value.epgMap.getValue(gamma.url).isEmpty(),
        )
        waitUntilWithDiagnostics("empty-guide placeholder '${strings.noGuideAvailable}' to appear in preview") {
            runCatching {
                composeRule.onNode(previewTextMatcher(strings.noGuideAvailable)).assertIsDisplayed()
                true
            }.getOrDefault(false)
        }
        composeRule.onNode(previewTextMatcher(strings.noGuideAvailable)).assertIsDisplayed()
        assertTrue(
            "Beta EPG title must not appear in News preview",
            composeRule.onAllNodes(hasText(BETA_EPG_TITLE, substring = true)).fetchSemanticsNodes().isEmpty(),
        )
        assertEquals(
            "Preview must remain non-fullscreen while verifying Gamma guide",
            false,
            vm.state.value.liveSession?.isFullscreen,
        )

        // Second OK -> fullscreen on the already playing Gamma channel.
        assertNodeFocused(previewRowMatcher(GAMMA_NAME), "News preview list -> Gamma News before second OK")
        sendKey(KeyEvent.KEYCODE_DPAD_CENTER)
        awaitFullscreenPlaying(vm, GAMMA_NAME, "entering fullscreen on Gamma from News preview")

        // Fullscreen Down wraps to Alpha; Up returns to Gamma (must NEVER tune Beta).
        sendKey(KeyEvent.KEYCODE_DPAD_DOWN)
        awaitNowPlaying(vm, ALPHA_NAME, forbiddenName = BETA_NAME, reason = "fullscreen DPAD_DOWN wrap from Gamma to Alpha")

        sendKey(KeyEvent.KEYCODE_DPAD_UP)
        awaitNowPlaying(vm, GAMMA_NAME, forbiddenName = BETA_NAME, reason = "fullscreen DPAD_UP wrap from Alpha to Gamma")

        assertFalse(
            "$BETA_NAME must never be tuned in News category session",
            betaKey in vm.state.value.recent,
        )

        // Two Back presses: fullscreen -> preview -> original News browser with Alpha focused.
        sendKey(KeyEvent.KEYCODE_BACK)
        awaitPreviewVisible("first Back from News fullscreen")

        sendKey(KeyEvent.KEYCODE_BACK)
        waitUntilWithDiagnostics("BrowseScreen News (2) to reappear after second Back") {
            composeRule.onAllNodesWithTag(TAG_LIVE_PREVIEW).fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithText(strings.home).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("News (2)").fetchSemanticsNodes().isNotEmpty()
        }
        assertNodeFocused(hasText(ALPHA_NAME) and hasClickAction(), "Browser News -> Alpha News")
        composeRule.onNode(hasText(GAMMA_NAME) and hasClickAction()).assertIsNotFocused()
        server.throwIfFixtureErrors()
    }

    private fun launchMainActivityWithXtream(): ActivityScenario<MainActivity> {
        val intent = Intent(targetContext, MainActivity::class.java).apply {
            putExtra("xt_host", server.baseUrl)
            putExtra("xt_user", TEST_USER)
            putExtra("xt_pass", TEST_PASS)
        }
        return ActivityScenario.launch<MainActivity>(intent).also { scenario = it }
    }

    private fun obtainViewModel(activeScenario: ActivityScenario<MainActivity>): MainViewModel {
        lateinit var vm: MainViewModel
        activeScenario.onActivity { activity ->
            vm = ViewModelProvider(activity)[MainViewModel::class.java]
        }
        currentVm = vm
        return vm
    }

    private fun waitForHomeLiveReady(vm: MainViewModel) {
        waitUntilWithDiagnostics("catalog with 3 synthetic Live channels to load", timeoutMillis = 10_000L) {
            val names = vm.state.value.channels.map { it.name }.toSet()
            ALPHA_NAME in names && BETA_NAME in names && GAMMA_NAME in names
        }
        assertNodeFocused(
            hasText(strings.sectionTitle(Section.LIVE)) and hasClickAction(),
            "Home -> Live TV",
            timeoutMillis = 10_000L,
        )
    }

    private fun requireChannel(vm: MainViewModel, name: String): Channel =
        checkNotNull(vm.state.value.channels.firstOrNull { it.name == name }) {
            "Expected synthetic channel '$name' in loaded catalog, actual=${vm.state.value.channels.map { it.name }}"
        }

    private fun previewRowMatcher(channelName: String): SemanticsMatcher =
        hasAnyAncestor(hasTestTag(TAG_LIVE_PREVIEW_CHANNELS)) and hasText(channelName, substring = true)

    private fun previewTextMatcher(text: String): SemanticsMatcher =
        hasAnyAncestor(hasTestTag(TAG_LIVE_PREVIEW)) and hasText(text, substring = true)

    private fun awaitPreviewVisible(contextLabel: String) {
        waitUntilWithDiagnostics(
            "live preview root '$TAG_LIVE_PREVIEW' and list '$TAG_LIVE_PREVIEW_CHANNELS' ($contextLabel)",
        ) {
            composeRule.onAllNodesWithTag(TAG_LIVE_PREVIEW).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithTag(TAG_LIVE_PREVIEW_CHANNELS).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun awaitFullscreenPlaying(vm: MainViewModel, expectedName: String, contextLabel: String) {
        waitUntilWithDiagnostics(
            "fullscreen player on '$expectedName' with preview dismissed ($contextLabel)",
        ) {
            composeRule.onAllNodesWithTag(TAG_LIVE_PREVIEW).fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithText(strings.home).fetchSemanticsNodes().isEmpty() &&
                vm.state.value.nowPlaying?.name == expectedName
        }
        assertEquals(expectedName, vm.state.value.nowPlaying?.name)
    }

    private fun awaitNowPlaying(
        vm: MainViewModel,
        expectedName: String,
        forbiddenName: String,
        reason: String,
    ) {
        waitUntilWithDiagnostics("nowPlaying to become '$expectedName' ($reason)") {
            val currentName = vm.state.value.nowPlaying?.name
            assertNotEquals("Forbidden channel '$forbiddenName' was tuned during $reason", forbiddenName, currentName)
            currentName == expectedName
        }
        assertEquals(expectedName, vm.state.value.nowPlaying?.name)
    }

    private fun focusAndPressCenter(matcher: SemanticsMatcher, label: String) {
        waitUntilWithDiagnostics("node '$label' to be displayed") {
            runCatching {
                composeRule.onNode(matcher).assertIsDisplayed()
                true
            }.getOrDefault(false)
        }
        val node = composeRule.onNode(matcher)
        node.performSemanticsAction(SemanticsActions.RequestFocus)
        assertNodeFocused(matcher, label)
        node.performKeyInput { pressKey(Key.DirectionCenter) }
        composeRule.waitForIdle()
    }

    private fun sendKey(keyCode: Int) {
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(keyCode)
        composeRule.waitForIdle()
    }

    private fun clearAppState() {
        targetContext.getSharedPreferences("sources", Context.MODE_PRIVATE).edit().clear().commit()
        File(targetContext.filesDir, "playlist_cache.json").delete()
    }

    private fun epgResponse(title: String, startClock: String, endClock: String): LocalXtreamServer.HttpResponse {
        val encodedTitle = Base64.encodeToString(title.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)
        val nowSec = System.currentTimeMillis() / 1000L
        val startEpoch = nowSec - 600L
        val stopEpoch = nowSec + 3600L
        return LocalXtreamServer.HttpResponse(
            body = """{"epg_listings":[{"title":"$encodedTitle","start":"2026-01-01 $startClock:00","end":"2026-01-01 $endClock:00","start_timestamp":"$startEpoch","stop_timestamp":"$stopEpoch"}]}""",
        )
    }

    private fun summarizeNode(node: SemanticsNode): String {
        val tag = node.config.getOrNull(SemanticsProperties.TestTag).orEmpty()
        val text = node.config.getOrNull(SemanticsProperties.Text)
            ?.joinToString("|") { it.text }
            .orEmpty()
        val focused = node.config.getOrNull(SemanticsProperties.Focused) == true
        return buildString {
            append("id=${node.id}")
            if (tag.isNotEmpty()) append(" tag=\"$tag\"")
            if (focused) append(" focused=true")
            if (text.isNotEmpty()) append(" text=\"$text\"")
        }
    }

    private fun boundedTreeDump(): String = runCatching {
        val vmState = currentVm?.state?.value
        val focusedMatcher = SemanticsMatcher.expectValue(SemanticsProperties.Focused, true)
        val focusedNodes = runCatching {
            composeRule.onAllNodes(focusedMatcher, useUnmergedTree = false).fetchSemanticsNodes()
        }.getOrDefault(emptyList())
        val previewNodes = runCatching {
            composeRule.onAllNodesWithTag(TAG_LIVE_PREVIEW).fetchSemanticsNodes()
        }.getOrDefault(emptyList())
        val listNodes = runCatching {
            composeRule.onAllNodesWithTag(TAG_LIVE_PREVIEW_CHANNELS).fetchSemanticsNodes()
        }.getOrDefault(emptyList())
        val rootTree = composeRule.onRoot(useUnmergedTree = false).printToString(maxDepth = 6).take(3500)

        buildString {
            appendLine(
                "VM state: selectedSection=${vmState?.selectedSection}, " +
                    "nowPlaying=${vmState?.nowPlaying?.name}, " +
                    "favorites=${vmState?.favorites?.size}, " +
                    "epgKeys=${vmState?.epgMap?.keys?.size}",
            )
            appendLine("Preview tags: $TAG_LIVE_PREVIEW=${previewNodes.size}, $TAG_LIVE_PREVIEW_CHANNELS=${listNodes.size}")
            appendLine("Focused nodes (${focusedNodes.size}):")
            if (focusedNodes.isEmpty()) {
                appendLine("  <none>")
            } else {
                focusedNodes.take(5).forEach { appendLine("  - ${summarizeNode(it)}") }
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
                "Failed while waiting (${timeoutMillis}ms max) for: $stepDescription (${t.message})\n" +
                    "Diagnostics:\n${boundedTreeDump()}",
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

    companion object {
        private const val TEST_USER = "testuser"
        private const val TEST_PASS = "testpass"

        private const val TAG_LIVE_PREVIEW = "live_preview"
        private const val TAG_LIVE_PREVIEW_CHANNELS = "live_preview_channels"

        private const val ALPHA_NAME = "Alpha News"
        private const val BETA_NAME = "Beta Music"
        private const val GAMMA_NAME = "Gamma News"

        private const val ALPHA_EPG_TITLE = "Alpha Morning Bulletin"
        private const val BETA_EPG_TITLE = "Beta Acoustic Session"
    }
}
