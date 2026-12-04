package com.family.tv

import android.content.Context
import android.content.Intent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.family.tv.data.AppLanguage
import com.family.tv.data.Channel
import com.family.tv.data.PlaylistRepository
import com.family.tv.data.Section
import com.family.tv.data.Source
import com.family.tv.ui.AppStrings
import com.family.tv.ui.MainViewModel
import com.family.tv.ui.UiState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class AutoLoginLoadingRegressionTest {

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private val activeLatches = mutableListOf<CountDownLatch>()

    @Before
    fun setUp() {
        resetAppState()
    }

    @After
    fun tearDown() {
        activeLatches.forEach { it.countDown() }
        activeLatches.clear()
        resetAppState()
    }

    @Test
    fun autoLogin_uncachedSavedAccount_showsLoadingScreenWithoutSetupForm_thenOpensHome() {
        val context = targetContext()
        val strings = AppStrings(AppLanguage.EN)
        val authArrived = registerLatch()
        val releaseAuth = registerLatch()
        val user = "demo_auto_user"
        val pass = "demo_auto_pass"

        LocalXtreamServer(
            expectedUser = user,
            expectedPass = pass,
            responseOverride = { action, _ ->
                if (action == null) {
                    authArrived.countDown()
                    releaseAuth.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                }
                null
            },
        ).use { server ->
            val source = Source.Xtream(server.host, user, pass)
            val repo = PlaylistRepository(context)
            repo.save(source)
            repo.setAutoLoginEnabled(true)

            ActivityScenario.launch(MainActivity::class.java).use {
                try {
                    assertTrue(
                        "Expected startup auto-login auth request to reach local fixture",
                        authArrived.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS),
                    )
                    assertLoadingScreenWithoutSetupForm(
                        strings = strings,
                        forbiddenTexts = listOf(server.host, server.baseUrl, user, pass, source.label()),
                    )
                } finally {
                    releaseAuth.countDown()
                }

                assertHomeDisplayed(strings)
                assertNoProgressIndicator()
                assertNoEditableNodes()
                assertTrue(
                    "Expected local fixture requests to settle",
                    server.awaitIdle(SERVER_TIMEOUT_MS),
                )
            }
            server.throwIfFixtureErrors()
        }
    }

    @Test
    fun autoLogin_uncachedFailure_returnsToUsableSetupWithError() {
        val context = targetContext()
        val strings = AppStrings(AppLanguage.EN)
        val authArrived = registerLatch()
        val releaseAuth = registerLatch()
        val user = "failing_auto_user"
        val pass = "failing_auto_pass"

        LocalXtreamServer(
            expectedUser = user,
            expectedPass = pass,
            responseOverride = { action, _ ->
                if (action == null) {
                    authArrived.countDown()
                    releaseAuth.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    LocalXtreamServer.HttpResponse(
                        statusCode = 500,
                        statusText = "Internal Server Error",
                        body = "",
                    )
                } else {
                    null
                }
            },
        ).use { server ->
            val source = Source.Xtream(server.host, user, pass)
            val repo = PlaylistRepository(context)
            repo.save(source)
            repo.setAutoLoginEnabled(true)

            ActivityScenario.launch(MainActivity::class.java).use {
                try {
                    assertTrue(
                        "Expected startup auto-login auth request to reach local fixture",
                        authArrived.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS),
                    )
                    assertLoadingScreenWithoutSetupForm(
                        strings = strings,
                        forbiddenTexts = listOf(server.host, server.baseUrl, user, pass, source.label()),
                    )
                } finally {
                    releaseAuth.countDown()
                }

                assertSetupDisplayed(strings)
                composeRule.waitUntil(timeoutMillis = UI_TIMEOUT_MS) {
                    composeRule.onAllNodes(
                        hasText("Error:", substring = true),
                        useUnmergedTree = true,
                    ).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
                }
                assertTrue(
                    "Expected failed startup request to complete",
                    server.awaitActionCompleted(null, minCount = 1, timeoutMs = SERVER_TIMEOUT_MS),
                )
            }
            server.throwIfFixtureErrors()
        }
    }

    @Test
    fun autoLogin_cachedSavedAccount_opensHomeImmediatelyWhileRefreshDelayedAndFails() {
        val context = targetContext()
        val strings = AppStrings(AppLanguage.EN)
        val refreshArrived = registerLatch()
        val releaseRefresh = registerLatch()
        val user = "cached_auto_user"
        val pass = "cached_auto_pass"

        LocalXtreamServer(
            expectedUser = user,
            expectedPass = pass,
            responseOverride = { action, _ ->
                if (action == null) {
                    refreshArrived.countDown()
                    releaseRefresh.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    LocalXtreamServer.HttpResponse(
                        statusCode = 500,
                        statusText = "Internal Server Error",
                        body = "",
                    )
                } else {
                    null
                }
            },
        ).use { server ->
            val source = Source.Xtream(server.host, user, pass)
            val repo = PlaylistRepository(context)
            repo.save(source)
            repo.setAutoLoginEnabled(true)

            val cachedChannels = listOf(
                Channel(
                    name = "Cached News HD",
                    group = "News",
                    url = "${server.baseUrl}/live/$user/$pass/101.ts",
                    logo = null,
                    tvgId = "news.hd",
                    section = Section.LIVE,
                ),
            )
            runBlocking {
                val staged = repo.stageCache(source, cachedChannels)
                assertTrue("Expected staged cache commit to succeed", repo.commitStagedCache(staged))
            }
            assertEquals(1, repo.loadCachedChannels(source).size)

            ActivityScenario.launch(MainActivity::class.java).use {
                try {
                    assertHomeDisplayed(strings)
                    assertNoProgressIndicator()
                    assertNoEditableNodes()
                    assertTrue(
                        "Expected background refresh request to start while Home is open",
                        refreshArrived.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS),
                    )
                } finally {
                    releaseRefresh.countDown()
                }

                assertTrue(
                    "Expected background refresh request to complete",
                    server.awaitActionCompleted(null, minCount = 1, timeoutMs = SERVER_TIMEOUT_MS),
                )
                assertTrue(
                    "Expected local fixture requests to settle",
                    server.awaitIdle(SERVER_TIMEOUT_MS),
                )
                composeRule.waitForIdle()
                assertHomeDisplayed(strings)
                assertNoProgressIndicator()
                val errorNodes = composeRule.onAllNodes(
                    hasText("Error:", substring = true),
                    useUnmergedTree = true,
                ).fetchSemanticsNodes(atLeastOneRootRequired = false)
                assertEquals(
                    "Expected failed background refresh not to surface Setup error",
                    0,
                    errorNodes.size,
                )
            }
            server.throwIfFixtureErrors()
        }
    }

    @Test
    fun autoLogin_disabled_showsSetupImmediatelyWithoutNetworkRequest() {
        val context = targetContext()
        val strings = AppStrings(AppLanguage.EN)

        LocalXtreamServer(expectedUser = "disabled_user", expectedPass = "disabled_pass").use { server ->
            val source = Source.Xtream(server.host, "disabled_user", "disabled_pass")
            val repo = PlaylistRepository(context)
            repo.save(source)
            repo.setAutoLoginEnabled(false)

            ActivityScenario.launch(MainActivity::class.java).use {
                assertSetupDisplayed(strings)
                composeRule.waitForIdle()
                assertEquals(
                    "Expected no startup network requests when auto-login is disabled",
                    0,
                    server.totalCompletedCount(),
                )
            }
            server.throwIfFixtureErrors()
        }
    }

    @Test
    fun autoLogin_noLastSource_showsSetupImmediately() {
        val strings = AppStrings(AppLanguage.EN)

        ActivityScenario.launch(MainActivity::class.java).use {
            assertSetupDisplayed(strings)
        }
    }

    @Test
    fun autoLogin_explicitNewerSourceIntent_supersedesPendingStartupLoad() {
        val context = targetContext()
        val strings = AppStrings(AppLanguage.EN)
        val releaseStale = registerLatch()

        LocalXtreamServer(
            expectedUser = "stale_user",
            expectedPass = "stale_pass",
            responseOverride = { action, _ ->
                if (action == null) {
                    releaseStale.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    LocalXtreamServer.HttpResponse(
                        statusCode = 500,
                        statusText = "Internal Server Error",
                        body = "",
                    )
                } else {
                    null
                }
            },
        ).use { staleServer ->
            LocalXtreamServer(expectedUser = "fresh_user", expectedPass = "fresh_pass").use { freshServer ->
                val repo = PlaylistRepository(context)
                repo.save(Source.Xtream(staleServer.host, "stale_user", "stale_pass"))
                repo.setAutoLoginEnabled(true)

                val intent = Intent(context, MainActivity::class.java).apply {
                    putExtra("xt_host", freshServer.host)
                    putExtra("xt_user", "fresh_user")
                    putExtra("xt_pass", "fresh_pass")
                }

                ActivityScenario.launch<MainActivity>(intent).use {
                    try {
                        assertHomeDisplayed(strings)
                        assertNoProgressIndicator()
                    } finally {
                        releaseStale.countDown()
                    }

                    assertTrue(
                        "Expected stale fixture to become idle",
                        staleServer.awaitIdle(SERVER_TIMEOUT_MS),
                    )
                    assertTrue(
                        "Expected fresh fixture to become idle",
                        freshServer.awaitIdle(SERVER_TIMEOUT_MS),
                    )
                    composeRule.waitForIdle()
                    assertHomeDisplayed(strings)
                    assertNoProgressIndicator()
                }
                freshServer.throwIfFixtureErrors()
            }
            staleServer.throwIfFixtureErrors()
        }
    }

    @Test
    fun autoLogin_turkishLanguage_showsLocalizedLoadingScreen_andPreservesPendingLoadAcrossRecreation() {
        val context = targetContext()
        val strings = AppStrings(AppLanguage.TR)
        val authArrived = registerLatch()
        val releaseAuth = registerLatch()
        val authRequestCount = AtomicInteger(0)
        val user = "tr_auto_user"
        val pass = "tr_auto_pass"

        LocalXtreamServer(
            expectedUser = user,
            expectedPass = pass,
            responseOverride = { action, _ ->
                if (action == null) {
                    authRequestCount.incrementAndGet()
                    authArrived.countDown()
                    releaseAuth.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                }
                null
            },
        ).use { server ->
            val source = Source.Xtream(server.host, user, pass)
            val repo = PlaylistRepository(context)
            repo.setLanguage(AppLanguage.TR)
            repo.save(source)
            repo.setAutoLoginEnabled(true)

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                try {
                    assertTrue(
                        "Expected startup auto-login auth request to reach local fixture",
                        authArrived.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS),
                    )
                    assertLoadingScreenWithoutSetupForm(
                        strings = strings,
                        forbiddenTexts = listOf(server.host, server.baseUrl, user, pass, source.label()),
                    )
                    assertTrue(
                        "Expected autoLoginLoading=true while pending",
                        readUiState(scenario).autoLoginLoading,
                    )

                    scenario.recreate()

                    assertLoadingScreenWithoutSetupForm(
                        strings = strings,
                        forbiddenTexts = listOf(server.host, server.baseUrl, user, pass, source.label()),
                    )
                    assertTrue(
                        "Expected autoLoginLoading=true to survive recreation",
                        readUiState(scenario).autoLoginLoading,
                    )
                    assertEquals(
                        "Expected recreation not to trigger duplicate startup login",
                        1,
                        authRequestCount.get(),
                    )
                } finally {
                    releaseAuth.countDown()
                }

                assertHomeDisplayed(strings)
                assertNoProgressIndicator()
                assertNoEditableNodes()
                val settled = readUiState(scenario)
                assertFalse("Expected autoLoginLoading cleared on Home", settled.autoLoginLoading)
                assertFalse("Expected loading cleared on Home", settled.loading)
                assertEquals(
                    "Expected only one startup auth request",
                    1,
                    authRequestCount.get(),
                )
                assertTrue(
                    "Expected local fixture requests to settle",
                    server.awaitIdle(SERVER_TIMEOUT_MS),
                )
            }
            server.throwIfFixtureErrors()
        }
    }

    @Test
    fun autoLogin_closePlaylistDuringPendingStartup_cancelsAndClearsLoadingState() {
        val context = targetContext()
        val strings = AppStrings(AppLanguage.EN)
        val authArrived = registerLatch()
        val releaseAuth = registerLatch()
        val user = "cancel_auto_user"
        val pass = "cancel_auto_pass"

        LocalXtreamServer(
            expectedUser = user,
            expectedPass = pass,
            responseOverride = { action, _ ->
                if (action == null) {
                    authArrived.countDown()
                    releaseAuth.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                }
                null
            },
        ).use { server ->
            val source = Source.Xtream(server.host, user, pass)
            val repo = PlaylistRepository(context)
            repo.save(source)
            repo.setAutoLoginEnabled(true)

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                try {
                    assertTrue(
                        "Expected startup auto-login auth request to reach local fixture",
                        authArrived.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS),
                    )
                    assertLoadingScreenWithoutSetupForm(
                        strings = strings,
                        forbiddenTexts = listOf(server.host, server.baseUrl, user, pass, source.label()),
                    )

                    scenario.onActivity { activity ->
                        ViewModelProvider(activity)[MainViewModel::class.java].closePlaylist()
                    }

                    assertSetupDisplayed(strings)
                    val closedState = readUiState(scenario)
                    assertFalse("Expected autoLoginLoading cleared after closePlaylist", closedState.autoLoginLoading)
                    assertFalse("Expected loading cleared after closePlaylist", closedState.loading)
                    assertTrue("Expected channels empty after closePlaylist", closedState.channels.isEmpty())
                } finally {
                    releaseAuth.countDown()
                }

                assertTrue(
                    "Expected local fixture to become idle after cancellation",
                    server.awaitIdle(SERVER_TIMEOUT_MS),
                )
                composeRule.waitForIdle()
                assertSetupDisplayed(strings)
                val settled = readUiState(scenario)
                assertFalse("Expected autoLoginLoading to remain false", settled.autoLoginLoading)
                assertFalse("Expected loading to remain false", settled.loading)
                assertNull("Expected no error after closePlaylist", settled.error)
                assertTrue("Expected cancelled startup not to populate channels", settled.channels.isEmpty())
            }
            server.throwIfFixtureErrors()
        }
    }

    @Test
    fun autoLogin_backgroundLoadSupersedingPendingStartup_clearsStartupAndGenericLoadingFlags() {
        val context = targetContext()
        val strings = AppStrings(AppLanguage.EN)
        val staleArrived = registerLatch()
        val releaseStale = registerLatch()
        val freshArrived = registerLatch()
        val releaseFresh = registerLatch()

        LocalXtreamServer(
            expectedUser = "stale_bg_user",
            expectedPass = "stale_bg_pass",
            responseOverride = { action, _ ->
                if (action == null) {
                    staleArrived.countDown()
                    releaseStale.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    LocalXtreamServer.HttpResponse(
                        statusCode = 500,
                        statusText = "Internal Server Error",
                        body = "",
                    )
                } else {
                    null
                }
            },
        ).use { staleServer ->
            LocalXtreamServer(
                expectedUser = "fresh_bg_user",
                expectedPass = "fresh_bg_pass",
                responseOverride = { action, _ ->
                    if (action == null) {
                        freshArrived.countDown()
                        releaseFresh.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        LocalXtreamServer.HttpResponse(
                            statusCode = 500,
                            statusText = "Internal Server Error",
                            body = "",
                        )
                    } else {
                        null
                    }
                },
            ).use { freshServer ->
                val repo = PlaylistRepository(context)
                val staleSource = Source.Xtream(staleServer.host, "stale_bg_user", "stale_bg_pass")
                val freshSource = Source.Xtream(freshServer.host, "fresh_bg_user", "fresh_bg_pass")
                repo.save(staleSource)
                repo.setAutoLoginEnabled(true)

                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    try {
                        assertTrue(
                            "Expected startup auto-login request to reach stale fixture",
                            staleArrived.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS),
                        )
                        assertLoadingScreenWithoutSetupForm(
                            strings = strings,
                            forbiddenTexts = listOf(
                                staleServer.host,
                                staleServer.baseUrl,
                                "stale_bg_user",
                                "stale_bg_pass",
                                staleSource.label(),
                            ),
                        )

                        scenario.onActivity { activity ->
                            ViewModelProvider(activity)[MainViewModel::class.java]
                                .load(freshSource, background = true)
                        }

                        assertSetupDisplayed(strings)
                        val superseded = readUiState(scenario)
                        assertFalse(
                            "Expected background load supersede to clear autoLoginLoading",
                            superseded.autoLoginLoading,
                        )
                        assertFalse(
                            "Expected background load supersede to clear generic loading",
                            superseded.loading,
                        )
                        assertTrue(
                            "Expected superseding background load request to reach fresh fixture",
                            freshArrived.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS),
                        )
                    } finally {
                        releaseStale.countDown()
                        releaseFresh.countDown()
                    }

                    assertTrue(
                        "Expected stale fixture to become idle",
                        staleServer.awaitIdle(SERVER_TIMEOUT_MS),
                    )
                    assertTrue(
                        "Expected fresh fixture to become idle",
                        freshServer.awaitIdle(SERVER_TIMEOUT_MS),
                    )
                    composeRule.waitForIdle()
                    assertSetupDisplayed(strings)
                    val settled = readUiState(scenario)
                    assertFalse("Expected autoLoginLoading cleared after settle", settled.autoLoginLoading)
                    assertFalse("Expected loading cleared after settle", settled.loading)
                    assertNull("Expected failed background supersede not to surface Setup error", settled.error)
                    assertTrue("Expected channels empty after failed background supersede", settled.channels.isEmpty())
                }
                freshServer.throwIfFixtureErrors()
            }
            staleServer.throwIfFixtureErrors()
        }
    }

    private fun readUiState(scenario: ActivityScenario<MainActivity>): UiState {
        val ref = AtomicReference<UiState>()
        scenario.onActivity { activity ->
            ref.set(ViewModelProvider(activity)[MainViewModel::class.java].state.value)
        }
        return ref.get()
    }

    private fun registerLatch(): CountDownLatch =
        CountDownLatch(1).also { activeLatches += it }

    private fun targetContext(): Context =
        InstrumentationRegistry.getInstrumentation().targetContext

    private fun resetAppState() {
        val context = targetContext()
        context.getSharedPreferences("sources", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        context.filesDir.listFiles()?.forEach { file ->
            if (file.name == "playlist_cache.json" ||
                (file.name.startsWith("playlist_cache_") && file.name.endsWith(".tmp"))
            ) {
                file.delete()
            }
        }
    }

    private fun assertLoadingScreenWithoutSetupForm(
        strings: AppStrings,
        forbiddenTexts: List<String>,
    ) {
        composeRule.waitUntil(timeoutMillis = UI_TIMEOUT_MS) {
            composeRule.onAllNodes(hasText(strings.appTitle), useUnmergedTree = true)
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isNotEmpty()
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText(strings.signingIn).assertIsDisplayed()
        composeRule.onNodeWithText(strings.loadingSavedPlaylist).assertIsDisplayed()

        val progressNodes = composeRule.onAllNodes(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo),
            useUnmergedTree = true,
        ).fetchSemanticsNodes(atLeastOneRootRequired = false)
        assertTrue(
            "Expected a progress indicator while saved-account auto-login is loading",
            progressNodes.isNotEmpty(),
        )

        assertNoEditableNodes()

        listOf(
            strings.usernameLabel,
            strings.passwordLabel,
            strings.connect,
            strings.xtreamLogin,
            strings.savedPlaylists,
        ).forEach { setupLabel ->
            val matches = composeRule.onAllNodes(
                hasText(setupLabel),
                useUnmergedTree = true,
            ).fetchSemanticsNodes(atLeastOneRootRequired = false)
            assertEquals(
                "Expected setup label '$setupLabel' to be hidden during auto-login loading",
                0,
                matches.size,
            )
        }

        forbiddenTexts.filter { it.isNotBlank() }.forEach { secret ->
            val matches = composeRule.onAllNodes(
                hasText(secret, substring = true, ignoreCase = true),
                useUnmergedTree = true,
            ).fetchSemanticsNodes(atLeastOneRootRequired = false)
            assertEquals(
                "Expected auto-login loading screen not to expose '$secret'",
                0,
                matches.size,
            )
        }
    }

    private fun assertHomeDisplayed(strings: AppStrings) {
        composeRule.waitUntil(timeoutMillis = UI_TIMEOUT_MS) {
            composeRule.onAllNodes(hasText(strings.chooseWhatToWatch), useUnmergedTree = true)
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isNotEmpty()
        }
        composeRule.onNodeWithText(strings.chooseWhatToWatch).assertIsDisplayed()
        composeRule.onNodeWithText(strings.sectionTitle(Section.LIVE)).assertIsDisplayed()
        composeRule.onNodeWithText(strings.switchPlaylist).assertIsDisplayed()
    }

    private fun assertSetupDisplayed(strings: AppStrings) {
        composeRule.waitUntil(timeoutMillis = UI_TIMEOUT_MS) {
            composeRule.onAllNodes(hasText(strings.xtreamLogin), useUnmergedTree = true)
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isNotEmpty()
        }
        composeRule.onNodeWithText(strings.xtreamLogin).assertIsDisplayed()
        composeRule.onNodeWithText(strings.connect).assertIsDisplayed()
        val editableNodes = composeRule.onAllNodes(
            hasSetTextAction(),
            useUnmergedTree = true,
        ).fetchSemanticsNodes(atLeastOneRootRequired = false)
        assertTrue("Expected editable credential fields on Setup screen", editableNodes.isNotEmpty())
        assertNoProgressIndicator()
    }

    private fun assertNoProgressIndicator() {
        val progressNodes = composeRule.onAllNodes(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo),
            useUnmergedTree = true,
        ).fetchSemanticsNodes(atLeastOneRootRequired = false)
        assertEquals("Expected no progress indicator", 0, progressNodes.size)
    }

    private fun assertNoEditableNodes() {
        val editableNodes = composeRule.onAllNodes(
            hasSetTextAction(),
            useUnmergedTree = true,
        ).fetchSemanticsNodes(atLeastOneRootRequired = false)
        assertEquals("Expected no editable credential fields", 0, editableNodes.size)
    }

    companion object {
        private const val UI_TIMEOUT_MS = 10_000L
        private const val SERVER_TIMEOUT_MS = 10_000L
        private const val LATCH_TIMEOUT_SECONDS = 15L
    }
}
