@file:OptIn(ExperimentalTvMaterial3Api::class, ExperimentalTestApi::class)

package com.family.tv

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.core.content.ContextCompat
import androidx.test.platform.app.InstrumentationRegistry
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.darkColorScheme
import com.family.tv.data.AppLanguage
import com.family.tv.data.Channel
import com.family.tv.data.Section
import com.family.tv.ui.AppStrings
import com.family.tv.ui.HomeScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.math.abs

class HomeArtworkRegressionTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val strings = AppStrings(AppLanguage.EN)

    @Test
    fun illustratedHomeCards_keepCounts_andDpadSelection() {
        val channels = buildList {
            repeat(3) { i ->
                add(
                    Channel(
                        name = "Live Channel ${i + 1}",
                        group = "News",
                        url = "http://127.0.0.1/live/${i + 1}.m3u8",
                        logo = null,
                        tvgId = null,
                        section = Section.LIVE,
                    )
                )
            }
            repeat(2) { i ->
                add(
                    Channel(
                        name = "Movie ${i + 1}",
                        group = "Action",
                        url = "http://127.0.0.1/movies/${i + 1}.mp4",
                        logo = null,
                        tvgId = null,
                        section = Section.MOVIES,
                    )
                )
            }
            repeat(4) { i ->
                add(
                    Channel(
                        name = "Series ${i + 1}",
                        group = "Drama",
                        url = "",
                        logo = null,
                        tvgId = null,
                        section = Section.SERIES,
                        seriesId = 100 + i,
                    )
                )
            }
        }

        val selectedSections = mutableListOf<Section>()

        composeRule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize(), shape = RectangleShape) {
                    HomeScreen(
                        channels = channels,
                        lastVisitedSection = Section.LIVE,
                        strings = strings,
                        onSelectSection = { selectedSections += it },
                        onOpenSettings = {},
                        onSwitchSource = {},
                    )
                }
            }
        }

        composeRule.waitForIdle()

        // Decorative brand and card artwork must exist in the unmerged semantics tree without click actions.
        val artTags = listOf(
            "home_brand",
            "home_art_live",
            "home_art_movies",
            "home_art_series",
        )
        for (tag in artTags) {
            composeRule.onNodeWithTag(tag, useUnmergedTree = true)
                .assertExists()
                .assertIsDisplayed()
                .assert(!hasClickAction())
        }

        // Section titles and counts must remain intact on the merged cards, with Live initially focused.
        val liveCard = hasText(strings.sectionTitle(Section.LIVE)) and hasText(strings.channelsCount(3))
        val moviesCard = hasText(strings.sectionTitle(Section.MOVIES)) and hasText(strings.titlesCount(2))
        val seriesCard = hasText(strings.sectionTitle(Section.SERIES)) and hasText(strings.showsCount(4))

        composeRule.onNode(liveCard).assertIsDisplayed().assertIsFocused()
        composeRule.onNode(moviesCard).assertIsDisplayed().assertIsNotFocused()
        composeRule.onNode(seriesCard).assertIsDisplayed().assertIsNotFocused()

        // DPAD Right -> Movies focused -> DPAD Center invokes Movies callback.
        pressDpad(composeRule.onNode(liveCard), Key.DirectionRight)
        composeRule.onNode(moviesCard).assertIsFocused()
        pressDpad(composeRule.onNode(moviesCard), Key.DirectionCenter)
        assertEquals(listOf(Section.MOVIES), selectedSections)

        // DPAD Right -> Series focused -> DPAD Center invokes Series callback.
        pressDpad(composeRule.onNode(moviesCard), Key.DirectionRight)
        composeRule.onNode(seriesCard).assertIsFocused()
        pressDpad(composeRule.onNode(seriesCard), Key.DirectionCenter)
        assertEquals(listOf(Section.MOVIES, Section.SERIES), selectedSections)

        // DPAD Left twice -> Live focused -> DPAD Center invokes Live callback.
        pressDpad(composeRule.onNode(seriesCard), Key.DirectionLeft)
        composeRule.onNode(moviesCard).assertIsFocused()
        pressDpad(composeRule.onNode(moviesCard), Key.DirectionLeft)
        composeRule.onNode(liveCard).assertIsFocused()
        pressDpad(composeRule.onNode(liveCard), Key.DirectionCenter)
        assertEquals(listOf(Section.MOVIES, Section.SERIES, Section.LIVE), selectedSections)
    }

    @Test
    fun launcherArtwork_resourcesResolveAndRender() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val resources = context.resources
        val packageName = context.packageName

        val logoId = resources.getIdentifier("family_tv_logo", "drawable", packageName)
        val bannerId = resources.getIdentifier("family_tv_banner", "drawable", packageName)
        val liveArtId = resources.getIdentifier("home_live_art", "drawable", packageName)
        val moviesArtId = resources.getIdentifier("home_movies_art", "drawable", packageName)
        val seriesArtId = resources.getIdentifier("home_series_art", "drawable", packageName)
        val iconId = resources.getIdentifier("family_tv_icon", "mipmap", packageName)

        val resolved = linkedMapOf(
            "drawable/family_tv_logo" to logoId,
            "drawable/family_tv_banner" to bannerId,
            "drawable/home_live_art" to liveArtId,
            "drawable/home_movies_art" to moviesArtId,
            "drawable/home_series_art" to seriesArtId,
            "mipmap/family_tv_icon" to iconId,
        )
        for ((name, id) in resolved) {
            assertNotEquals("Expected resource $name to resolve to a nonzero ID", 0, id)
        }
        assertEquals(
            "Expected all branding and home artwork resource IDs to be distinct",
            resolved.size,
            resolved.values.toSet().size,
        )

        val appInfo = context.packageManager.getApplicationInfo(packageName, 0)
        assertEquals(
            "Expected application icon to reference mipmap/family_tv_icon",
            iconId,
            appInfo.icon,
        )
        assertEquals(
            "Expected application banner to reference drawable/family_tv_banner",
            bannerId,
            appInfo.banner,
        )

        val bannerDrawable = ContextCompat.getDrawable(context, bannerId)
        assertNotNull("Expected drawable/family_tv_banner to load", bannerDrawable)
        val intrinsicW = bannerDrawable!!.intrinsicWidth
        val intrinsicH = bannerDrawable.intrinsicHeight
        assertTrue(
            "Expected drawable/family_tv_banner to have positive intrinsic bounds, got ${intrinsicW}x${intrinsicH}",
            intrinsicW > 0 && intrinsicH > 0,
        )
        val bannerAspect = intrinsicW.toFloat() / intrinsicH.toFloat()
        assertTrue(
            "Expected drawable/family_tv_banner to have 16:9 aspect ratio (~1.78), got $bannerAspect (${intrinsicW}x${intrinsicH})",
            abs(bannerAspect - (16f / 9f)) <= 0.1f,
        )
        assertDrawableRendersNonFlatArtwork(
            label = "drawable/family_tv_banner",
            drawable = bannerDrawable,
            width = 320,
            height = 180,
        )

        val otherTargets = listOf(
            Triple("drawable/family_tv_logo", logoId, 160 to 160),
            Triple("drawable/home_live_art", liveArtId, 240 to 160),
            Triple("drawable/home_movies_art", moviesArtId, 240 to 160),
            Triple("drawable/home_series_art", seriesArtId, 240 to 160),
            Triple("mipmap/family_tv_icon", iconId, 160 to 160),
        )
        for ((label, resId, size) in otherTargets) {
            val drawable = ContextCompat.getDrawable(context, resId)
            assertNotNull("Expected $label to load", drawable)
            assertDrawableRendersNonFlatArtwork(
                label = label,
                drawable = drawable!!,
                width = size.first,
                height = size.second,
            )
        }
    }

    private fun pressDpad(node: SemanticsNodeInteraction, key: Key) {
        node.performKeyInput {
            keyDown(key)
            advanceEventTime(50L)
            keyUp(key)
        }
        composeRule.waitForIdle()
    }

    private fun assertDrawableRendersNonFlatArtwork(
        label: String,
        drawable: Drawable,
        width: Int,
        height: Int,
    ) {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, width, height)
            drawable.draw(canvas)

            var opaquePixels = 0
            val distinctColors = HashSet<Int>()
            val stepX = (width / 16).coerceAtLeast(1)
            val stepY = (height / 16).coerceAtLeast(1)
            var y = 0
            while (y < height) {
                var x = 0
                while (x < width) {
                    val pixel = bitmap.getPixel(x, y)
                    if (android.graphics.Color.alpha(pixel) > 0) {
                        opaquePixels++
                        distinctColors.add(pixel)
                    }
                    x += stepX
                }
                y += stepY
            }

            assertTrue(
                "Expected $label to render nontransparent pixels when drawn at ${width}x${height}",
                opaquePixels > 0,
            )
            assertTrue(
                "Expected $label to render non-flat artwork (>= 2 distinct colors), found ${distinctColors.size}",
                distinctColors.size >= 2,
            )
        } finally {
            bitmap.recycle()
        }
    }
}
