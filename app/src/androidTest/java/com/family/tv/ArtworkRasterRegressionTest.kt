package com.family.tv

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.DisplayMetrics
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream

class ArtworkRasterRegressionTest {

    @Test
    fun rasterArtwork_matchesOriginalDesignAcrossDensities() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val targetContext = instrumentation.targetContext
        val testContext = instrumentation.context

        val exportRoot = File(targetContext.cacheDir, EXPORT_DIR_NAME)
        assertTrue(
            "Expected export directory to exist or be creatable: ${exportRoot.name}",
            exportRoot.exists() || exportRoot.mkdirs(),
        )

        // Pass 1: Render and export all 16 native reference vectors (4 artworks x 4 densities)
        // to lossless PNGs before asserting production drawable types so RED runs emit all exports.
        for (variant in DENSITY_VARIANTS) {
            val variantExportDir = File(exportRoot, variant.qualifier)
            assertTrue(
                "Expected density export directory to exist or be creatable: ${variant.qualifier}",
                variantExportDir.exists() || variantExportDir.mkdirs(),
            )
            for (spec in ARTWORK_SPECS) {
                val widthPx = spec.pixelWidth(variant.densityDpi)
                val heightPx = spec.pixelHeight(variant.densityDpi)
                val referenceDrawable = loadReferenceDrawable(testContext, spec.name)
                val referenceBitmap = renderToBitmap(referenceDrawable, widthPx, heightPx, variant.densityDpi)
                try {
                    val exportFile = File(variantExportDir, "${spec.name}.png")
                    val compressed = FileOutputStream(exportFile).use { output ->
                        referenceBitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
                    }
                    assertTrue(
                        "Expected PNG export to succeed for ${variant.qualifier}/${spec.name}",
                        compressed,
                    )
                    assertTrue(
                        "Expected exported PNG to be non-empty for ${variant.qualifier}/${spec.name}",
                        exportFile.length() > 0L,
                    )
                    Log.i(
                        TAG,
                        "Exported reference ${variant.qualifier}/${spec.name} (${widthPx}x${heightPx}, ${exportFile.length()} bytes)",
                    )
                } finally {
                    referenceBitmap.recycle()
                }
            }
        }

        // Pass 2: Verify production drawables resolve to BitmapDrawables with exact intrinsic
        // dimensions and exact ARGB pixel parity for every configured density variant.
        for (variant in DENSITY_VARIANTS) {
            val config = Configuration(targetContext.resources.configuration).apply {
                densityDpi = variant.densityDpi
            }
            val configuredTarget = targetContext.createConfigurationContext(config)
            assertEquals(
                "Expected configured target context to use ${variant.qualifier} (${variant.densityDpi}dpi)",
                variant.densityDpi,
                configuredTarget.resources.displayMetrics.densityDpi,
            )

            val targetPackage = configuredTarget.packageName
            for (spec in ARTWORK_SPECS) {
                val widthPx = spec.pixelWidth(variant.densityDpi)
                val heightPx = spec.pixelHeight(variant.densityDpi)
                val resId = configuredTarget.resources.getIdentifier(spec.name, "drawable", targetPackage)
                assertNotEquals(
                    "Expected drawable/${spec.name} to resolve to a nonzero resource ID at ${variant.qualifier}",
                    0,
                    resId,
                )

                val actualDrawable = ContextCompat.getDrawable(configuredTarget, resId)
                assertNotNull("Expected drawable/${spec.name} to load at ${variant.qualifier}", actualDrawable)
                assertTrue(
                    "Expected drawable/${spec.name} to be a BitmapDrawable at ${variant.qualifier}, but was ${actualDrawable!!::class.java.name}",
                    actualDrawable is BitmapDrawable,
                )
                assertEquals(
                    "Expected drawable/${spec.name} intrinsicWidth at ${variant.qualifier} to match original vector",
                    widthPx,
                    actualDrawable.intrinsicWidth,
                )
                assertEquals(
                    "Expected drawable/${spec.name} intrinsicHeight at ${variant.qualifier} to match original vector",
                    heightPx,
                    actualDrawable.intrinsicHeight,
                )

                val referenceDrawable = loadReferenceDrawable(testContext, spec.name)
                val expectedBitmap = renderToBitmap(referenceDrawable, widthPx, heightPx, variant.densityDpi)
                val actualBitmap = renderToBitmap(actualDrawable, widthPx, heightPx, variant.densityDpi)
                try {
                    val expectedPixels = extractArgbPixels(expectedBitmap)
                    val actualPixels = extractArgbPixels(actualBitmap)
                    assertArrayEquals(
                        "Expected exact ARGB pixel match for drawable/${spec.name} at ${variant.qualifier} (${widthPx}x${heightPx})",
                        expectedPixels,
                        actualPixels,
                    )
                } finally {
                    expectedBitmap.recycle()
                    actualBitmap.recycle()
                }
            }
        }
    }

    private fun loadReferenceDrawable(testContext: Context, artworkName: String): Drawable {
        val refName = "$REFERENCE_PREFIX$artworkName"
        val refId = testContext.resources.getIdentifier(refName, "drawable", testContext.packageName)
        assertNotEquals("Expected test fixture drawable/$refName to resolve to a nonzero resource ID", 0, refId)
        val drawable = ContextCompat.getDrawable(testContext, refId)
        assertNotNull("Expected test fixture drawable/$refName to load", drawable)
        return drawable!!
    }

    private fun renderToBitmap(drawable: Drawable, width: Int, height: Int, densityDpi: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            density = densityDpi
        }
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, width, height)
        drawable.draw(canvas)
        return bitmap
    }

    private fun extractArgbPixels(bitmap: Bitmap): IntArray {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return pixels
    }

    private data class DensityVariant(val qualifier: String, val densityDpi: Int)

    private data class ArtworkSpec(val name: String, val widthDp: Int, val heightDp: Int) {
        fun pixelWidth(densityDpi: Int): Int = (widthDp * densityDpi) / DisplayMetrics.DENSITY_DEFAULT
        fun pixelHeight(densityDpi: Int): Int = (heightDp * densityDpi) / DisplayMetrics.DENSITY_DEFAULT
    }

    private companion object {
        const val TAG = "ArtworkRasterRegression"
        const val REFERENCE_PREFIX = "artwork_reference_"
        const val EXPORT_DIR_NAME = "artwork-export"

        val DENSITY_VARIANTS = listOf(
            DensityVariant("mdpi", DisplayMetrics.DENSITY_MEDIUM),
            DensityVariant("hdpi", DisplayMetrics.DENSITY_HIGH),
            DensityVariant("xhdpi", DisplayMetrics.DENSITY_XHIGH),
            DensityVariant("xxhdpi", DisplayMetrics.DENSITY_XXHIGH),
        )

        // Native test vector fixtures halve only intrinsic width/height metadata to avoid
        // storing needlessly large test vector caches; rendering at these explicit original
        // logical dp sizes scaled per density preserves exact original vector geometry and colors.
        val ARTWORK_SPECS = listOf(
            ArtworkSpec("family_tv_banner", 320, 180),
            ArtworkSpec("home_live_art", 320, 300),
            ArtworkSpec("home_movies_art", 320, 300),
            ArtworkSpec("home_series_art", 320, 300),
        )
    }
}
