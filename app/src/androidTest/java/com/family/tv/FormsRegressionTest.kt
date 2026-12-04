package com.family.tv

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.darkColorScheme
import com.family.tv.data.AppLanguage
import com.family.tv.data.PlaylistRepository
import com.family.tv.data.Source
import com.family.tv.data.SubtitleSize
import com.family.tv.ui.AppStrings
import com.family.tv.ui.PinDialog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

@OptIn(ExperimentalTvMaterial3Api::class, ExperimentalTestApi::class)
class PinStageRegressionTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val strings = AppStrings(AppLanguage.EN)

    @Test
    fun changePin_verifyOldPinThenCreateNewPin_acceptsNewPin() {
        var verifiedPin: String? = null
        var createdPin: String? = null
        var dismissed = false

        composeRule.setContent {
            var creating by remember { mutableStateOf(false) }
            MaterialTheme(colorScheme = darkColorScheme()) {
                PinDialog(
                    title = if (creating) strings.createPinTitle else strings.enterPinTitle,
                    strings = strings,
                    expectedPin = if (creating) null else "2468",
                    onSuccess = { enteredPin ->
                        if (!creating) {
                            verifiedPin = enteredPin
                            creating = true
                        } else {
                            createdPin = enteredPin
                        }
                    },
                    onDismiss = { dismissed = true },
                )
            }
        }

        composeRule.onNodeWithText(strings.enterPinTitle, substring = true).assertIsDisplayed()
        enterDigits("2468")
        composeRule.waitForIdle()

        assertEquals("2468", verifiedPin)
        composeRule.onNodeWithText(strings.createPinTitle, substring = true).assertIsDisplayed()

        enterDigits("1357")
        composeRule.waitForIdle()

        assertEquals("1357", createdPin)
        assertFalse(dismissed)
    }

    @Test
    fun wrongPin_showsErrorAndAllowsRetryWithBackspace() {
        var succeededPin: String? = null
        var dismissed = false

        composeRule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                PinDialog(
                    title = strings.enterPinTitle,
                    strings = strings,
                    expectedPin = "2468",
                    onSuccess = { succeededPin = it },
                    onDismiss = { dismissed = true },
                )
            }
        }

        enterDigits("9999")
        composeRule.waitForIdle()

        composeRule.onNodeWithText(strings.wrongPin).assertIsDisplayed()
        assertNull(succeededPin)

        enterDigits("249")
        activateKeypadKey("⌫")
        enterDigits("68")
        composeRule.waitForIdle()

        composeRule.onNodeWithText(strings.wrongPin).assertDoesNotExist()
        assertEquals("2468", succeededPin)
        assertFalse(dismissed)
    }

    @Test
    fun initialFocusAndCancelControl_dismissesWithoutSuccess() {
        var succeededPin: String? = null
        var dismissed = false

        composeRule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                PinDialog(
                    title = strings.enterPinTitle,
                    strings = strings,
                    expectedPin = "2468",
                    onSuccess = { succeededPin = it },
                    onDismiss = { dismissed = true },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("1").assertIsDisplayed().assertIsFocused()

        enterDigits("24")
        activateKeypadKey("✕")
        composeRule.waitForIdle()

        assertTrue(dismissed)
        assertNull(succeededPin)
    }

    private fun enterDigits(digits: String) {
        digits.forEach { digit ->
            activateKeypadKey(digit.toString())
        }
    }

    private fun activateKeypadKey(label: String) {
        val node = composeRule.onNodeWithText(label)
        node.performSemanticsAction(SemanticsActions.RequestFocus)
        composeRule.waitForIdle()
        node.assertIsFocused()
        node.performKeyInput { pressKey(Key.DirectionCenter) }
        composeRule.waitForIdle()
    }
}

@OptIn(ExperimentalTestApi::class)
class SavedPlaylistRegressionTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private val strings = AppStrings(AppLanguage.EN)
    private lateinit var targetContext: Context
    private var scenario: ActivityScenario<MainActivity>? = null

    @Before
    fun setUp() {
        targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        clearAppStorage()
    }

    @After
    fun tearDown() {
        scenario?.close()
        scenario = null
        clearAppStorage()
    }

    @Test
    fun manySavedPlaylists_scrollsToLastSavedSourceAndDemo() {
        val repo = PlaylistRepository(targetContext)
        repo.setAutoLoginEnabled(false)
        repo.setLanguage(AppLanguage.EN)
        val seeded = (1..14).map(::syntheticSource)
        seeded.forEach(repo::save)

        launchMainActivity()

        composeRule.onNodeWithText(seeded.first().label()).assertIsDisplayed()
        bringSavedListItemIntoView(seeded.last().label())
        bringSavedListItemIntoView(strings.demoPlaylist)
    }

    @Test
    fun savedPlaylist_removeControl_deletesOnlyTargetAndPreservesSettings() {
        val repo = PlaylistRepository(targetContext)
        repo.setAutoLoginEnabled(false)
        repo.setLanguage(AppLanguage.EN)
        repo.setSubtitleSize(SubtitleSize.LARGE)
        repo.setParentalPin("2468")

        val sourceA = syntheticSource(1)
        val sourceB = syntheticSource(2)
        val sourceC = syntheticSource(3)
        listOf(sourceA, sourceB, sourceC).forEach(repo::save)

        launchMainActivity()

        composeRule.onNodeWithText(sourceA.label()).assertIsDisplayed()
        composeRule.onNodeWithText(sourceB.label()).assertIsDisplayed()
        composeRule.onNodeWithText(sourceC.label()).assertIsDisplayed()

        val targetLabel = sourceB.label()
        val removeTargetMatcher = hasClickAction() and
            hasContentDescription("Remove", substring = true, ignoreCase = true) and
            hasContentDescription(targetLabel, substring = true)

        val removeNode = composeRule.onNode(removeTargetMatcher)
        removeNode.assertIsDisplayed()
        removeNode.performSemanticsAction(SemanticsActions.RequestFocus)
        composeRule.waitForIdle()
        removeNode.assertIsFocused()
        removeNode.performKeyInput { pressKey(Key.DirectionCenter) }
        composeRule.waitForIdle()

        composeRule.onNodeWithText(targetLabel).assertDoesNotExist()
        composeRule.onNodeWithText(sourceA.label()).assertIsDisplayed()
        composeRule.onNodeWithText(sourceC.label()).assertIsDisplayed()

        val freshRepo = PlaylistRepository(targetContext)
        assertEquals(listOf(sourceA, sourceC), freshRepo.saved())
        assertFalse(freshRepo.autoLoginEnabled())
        assertEquals(AppLanguage.EN, freshRepo.language())
        assertEquals(SubtitleSize.LARGE, freshRepo.subtitleSize())
        assertEquals("2468", freshRepo.parentalPin())
    }

    @Test
    fun shortSavedList_displaysSourcesAndConnectControlsWithoutNetwork() {
        val repo = PlaylistRepository(targetContext)
        repo.setAutoLoginEnabled(false)
        repo.setLanguage(AppLanguage.EN)

        val sourceA = syntheticSource(1)
        val sourceB = syntheticSource(2)
        listOf(sourceA, sourceB).forEach(repo::save)

        launchMainActivity()

        composeRule.onNodeWithText(strings.appTitle).assertIsDisplayed()
        composeRule.onNodeWithText(strings.savedPlaylists).assertIsDisplayed()
        composeRule.onNodeWithText(sourceA.label()).assertIsDisplayed()
        composeRule.onNodeWithText(sourceB.label()).assertIsDisplayed()
        composeRule.onNodeWithText(strings.demoPlaylist).assertIsDisplayed()

        composeRule.onNodeWithText(strings.xtreamLogin).assertIsDisplayed()
        composeRule.onNodeWithText(strings.connect).assertIsDisplayed().performClick()
        composeRule.onNodeWithText(strings.orM3u).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText(strings.loadUrl).performScrollTo().assertIsDisplayed().performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText(sourceA.label()).assertIsDisplayed()
        composeRule.onNodeWithText(sourceB.label()).assertIsDisplayed()
        composeRule.onNodeWithText("Error:", substring = true).assertDoesNotExist()
    }

    private fun launchMainActivity() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText(strings.savedPlaylists).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun bringSavedListItemIntoView(label: String) {
        val existing = composeRule.onAllNodesWithText(label).fetchSemanticsNodes()
        if (existing.isNotEmpty()) {
            val alreadyVisible = runCatching {
                composeRule.onNodeWithText(label).assertIsDisplayed()
            }.isSuccess
            if (!alreadyVisible) {
                composeRule.onNodeWithText(label).performScrollTo()
            }
        } else {
            composeRule.onNode(
                hasScrollAction() and !hasAnyDescendant(hasText(strings.xtreamLogin))
            ).performScrollToNode(hasText(label))
        }
        composeRule.onNodeWithText(label).assertIsDisplayed()
    }

    private fun syntheticSource(index: Int): Source.M3u {
        val padded = index.toString().padStart(2, '0')
        return Source.M3u("https://playlist-$padded.invalid/list.m3u")
    }

    private fun clearAppStorage() {
        targetContext.getSharedPreferences("sources", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        File(targetContext.filesDir, "playlist_cache.json").delete()
    }
}
