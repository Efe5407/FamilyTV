package com.family.tv

import android.content.Context
import android.graphics.BitmapFactory
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import coil.Coil
import coil.request.CachePolicy
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.SuccessResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import javax.net.ssl.SSLException

@RunWith(AndroidJUnit4::class)
class ImageTransportRegressionTest {

    private lateinit var appContext: Context

    @Before
    fun disableAutoLogin() {
        appContext = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        assertTrue(
            "Failed to disable auto-login before launching MainActivity",
            appContext.getSharedPreferences("sources", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("auto_login", false)
                .commit(),
        )
    }

    @Test
    fun httpLoopbackPngLoadsThroughInstalledLoaderWithUserAgent() {
        LoopbackImageServer.startHttp().use { server ->
            ActivityScenario.launch(MainActivity::class.java).use {
                val loader = Coil.imageLoader(appContext)
                val request = ImageRequest.Builder(appContext)
                    .data(server.url("/control-valid.png"))
                    .memoryCachePolicy(CachePolicy.DISABLED)
                    .diskCachePolicy(CachePolicy.DISABLED)
                    .build()

                val result = runBlocking { loader.execute(request) }

                assertTrue(
                    "Expected loopback HTTP PNG to load cleanly through installed ImageLoader, got $result",
                    result is SuccessResult,
                )
                val recorded = server.requests()
                assertTrue("Expected loopback HTTP server to receive the image request", recorded.isNotEmpty())
                val userAgent = recorded.last().headers["user-agent"].orEmpty()
                assertTrue(
                    "Expected installed ImageLoader to send a usable FamilyTV User-Agent header, got '$userAgent'",
                    userAgent.contains("FamilyTV/1.0"),
                )
            }
        }
    }

    @Test
    fun httpsLoopbackUntrustedEphemeralCertificateIsRejectedByInstalledLoader() {
        LoopbackImageServer.startHttpsWithEphemeralAndroidKeyStoreCert().use { server ->
            // Control check: verify over a socket pinned ONLY to this fixture's exact ephemeral cert
            // that the HTTPS fixture completes TLS and serves a valid decodable PNG.
            val controlResponse = server.fetchOverPinnedControlTls("/control-check.png")
            assertEquals("Expected HTTP 200 from control TLS fixture", 200, controlResponse.statusCode)
            assertTrue(
                "Expected control TLS socket to verify the exact ephemeral fixture certificate",
                controlResponse.peerCertificateMatched,
            )
            val decoded = BitmapFactory.decodeByteArray(controlResponse.body, 0, controlResponse.body.size)
            assertNotNull("Expected control TLS fixture to serve a valid PNG", decoded)
            try {
                assertTrue("Expected decoded control PNG to have positive dimensions", decoded!!.width > 0 && decoded.height > 0)
            } finally {
                decoded?.recycle()
            }

            ActivityScenario.launch(MainActivity::class.java).use {
                val loader = Coil.imageLoader(appContext)
                val request = ImageRequest.Builder(appContext)
                    .data(server.url("/untrusted-cert.png"))
                    .memoryCachePolicy(CachePolicy.DISABLED)
                    .diskCachePolicy(CachePolicy.DISABLED)
                    .build()

                val result = runBlocking { loader.execute(request) }

                assertTrue(
                    "Expected installed ImageLoader to reject untrusted self-signed loopback certificate, got $result",
                    result is ErrorResult,
                )
                val errorResult = result as ErrorResult
                assertTrue(
                    "Expected TLS/SSL rejection for untrusted certificate, got ${errorResult.throwable}",
                    hasSslExceptionInChain(errorResult.throwable),
                )
            }
        }
    }

    @Test
    fun imageErrorDoesNotLogSyntheticCredentialMarkerInCoilImgLogs() {
        LoopbackImageServer.startHttp(
            statusCode = 404,
            body = ByteArray(0),
            contentType = "text/plain",
        ).use { server ->
            val unique = UUID.randomUUID().toString().replace("-", "").take(12)
            val syntheticMarker = "SYNTH_TEST_CRED_$unique"
            val startSentinel = "IMG_TEST_START_$unique"
            val endSentinel = "IMG_TEST_END_$unique"
            val errorUrl = server.url("/synthetic/$syntheticMarker/poster.png?auth=$syntheticMarker")

            ActivityScenario.launch(MainActivity::class.java).use {
                val loader = Coil.imageLoader(appContext)
                val request = ImageRequest.Builder(appContext)
                    .data(errorUrl)
                    .memoryCachePolicy(CachePolicy.DISABLED)
                    .diskCachePolicy(CachePolicy.DISABLED)
                    .build()

                // Emit harmless test sentinels on this process's CoilImg tag so the bounded logcat
                // capture proves our PID-scoped log stream is active and flushed past execute()
                // completion without requiring production code to emit any log message.
                Log.i(COIL_LOG_TAG, startSentinel)
                val result = runBlocking { loader.execute(request) }
                Log.i(COIL_LOG_TAG, endSentinel)

                assertTrue(
                    "Expected HTTP 404 loopback image request to produce ErrorResult, got $result",
                    result is ErrorResult,
                )
                assertTrue(
                    "Expected loopback server to receive the failing image request",
                    server.requests().isNotEmpty(),
                )

                val capturedLogs = pollOwnProcessCoilLogs(
                    pid = Process.myPid(),
                    startSentinel = startSentinel,
                    endSentinel = endSentinel,
                    timeoutMs = 2_500L,
                )
                assertTrue(
                    "Expected PID-scoped CoilImg logcat capture to observe test sentinels",
                    capturedLogs.contains(startSentinel) && capturedLogs.contains(endSentinel),
                )

                val windowStart = capturedLogs.indexOf(startSentinel)
                val windowEnd = capturedLogs.indexOf(endSentinel, startIndex = windowStart)
                val requestLogWindow = capturedLogs.substring(windowStart, windowEnd + endSentinel.length)

                assertFalse(
                    "Expected CoilImg logs not to contain synthetic credential marker '$syntheticMarker'",
                    requestLogWindow.contains(syntheticMarker),
                )
            }
        }
    }

    private fun hasSslExceptionInChain(throwable: Throwable): Boolean {
        var current: Throwable? = throwable
        while (current != null) {
            if (current is SSLException) return true
            current = current.cause
        }
        return false
    }

    private fun pollOwnProcessCoilLogs(
        pid: Int,
        startSentinel: String,
        endSentinel: String,
        timeoutMs: Long,
    ): String {
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastOutput = ""
        while (true) {
            lastOutput = readOwnProcessCoilLogs(pid)
            if (lastOutput.contains(startSentinel) && lastOutput.contains(endSentinel)) {
                return lastOutput
            }
            if (System.currentTimeMillis() >= deadline) {
                return lastOutput
            }
            Thread.sleep(100L)
        }
    }

    private fun readOwnProcessCoilLogs(pid: Int): String {
        val pfd = InstrumentationRegistry.getInstrumentation()
            .uiAutomation
            .executeShellCommand("logcat -d --pid=$pid -s $COIL_LOG_TAG:V")
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().use { it.readText() }
    }

    companion object {
        private const val COIL_LOG_TAG = "CoilImg"
    }
}
