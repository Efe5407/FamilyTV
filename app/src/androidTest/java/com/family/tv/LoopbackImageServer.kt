package com.family.tv

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.annotation.RequiresApi
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStreamReader
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509KeyManager
import javax.security.auth.x500.X500Principal

internal data class RecordedImageRequest(
    val method: String,
    val target: String,
    val headers: Map<String, String>,
)

internal data class ControlTlsResponse(
    val statusCode: Int,
    val body: ByteArray,
    val peerCertificateMatched: Boolean,
)

internal class LoopbackImageServer private constructor(
    private val scheme: String,
    private val serverSocket: ServerSocket,
    private val statusCode: Int,
    private val responseBody: ByteArray,
    private val contentType: String,
    private val keyStoreAlias: String?,
    private val ephemeralCertificate: X509Certificate?,
) : Closeable {

    private val running = AtomicBoolean(true)
    private val recordedRequests = CopyOnWriteArrayList<RecordedImageRequest>()
    private val activeSockets = CopyOnWriteArrayList<Socket>()
    private val workerPool: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "LoopbackImageServer-worker").apply { isDaemon = true }
    }
    private val acceptThread: Thread = Thread(::acceptLoop, "LoopbackImageServer-accept").apply {
        isDaemon = true
        start()
    }

    val port: Int
        get() = serverSocket.localPort

    val baseUrl: String
        get() = "$scheme://127.0.0.1:$port"

    fun url(path: String): String {
        val normalized = if (path.startsWith("/")) path else "/$path"
        return "$baseUrl$normalized"
    }

    fun requests(): List<RecordedImageRequest> = recordedRequests.toList()

    /**
     * Fetches [path] over a test-owned TLS socket pinned solely to this fixture's exact
     * ephemeral certificate (never installing any global or permissive trust manager).
     */
    fun fetchOverPinnedControlTls(path: String): ControlTlsResponse {
        val cert = checkNotNull(ephemeralCertificate) {
            "Control TLS fetch is only supported for HTTPS fixtures"
        }
        val normalizedPath = if (path.startsWith("/")) path else "/$path"

        val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("ephemeral_fixture_cert", cert)
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(trustStore)
        }
        val clientSslContext = SSLContext.getInstance("TLS").apply {
            init(null, tmf.trustManagers, null)
        }

        val socket = clientSslContext.socketFactory.createSocket(
            InetAddress.getByName("127.0.0.1"),
            port,
        ) as SSLSocket

        return socket.use { sslSocket ->
            sslSocket.soTimeout = 5_000
            sslSocket.startHandshake()
            val peerMatched = sslSocket.session.peerCertificates.firstOrNull() == cert

            val requestBytes = buildString {
                append("GET ").append(normalizedPath).append(" HTTP/1.1\r\n")
                append("Host: 127.0.0.1:").append(port).append("\r\n")
                append("Connection: close\r\n")
                append("\r\n")
            }.toByteArray(Charsets.US_ASCII)
            sslSocket.outputStream.write(requestBytes)
            sslSocket.outputStream.flush()

            val rawResponse = sslSocket.inputStream.readBytes()
            val separatorIndex = findHeaderBodySeparator(rawResponse)
            check(separatorIndex >= 0) { "Malformed HTTP response from loopback TLS fixture" }

            val headerText = String(rawResponse, 0, separatorIndex, Charsets.US_ASCII)
            val statusLine = headerText.lineSequence().firstOrNull().orEmpty()
            val code = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
                ?: error("Unable to parse HTTP status line: $statusLine")
            val bodyBytes = rawResponse.copyOfRange(separatorIndex + 4, rawResponse.size)

            ControlTlsResponse(
                statusCode = code,
                body = bodyBytes,
                peerCertificateMatched = peerMatched,
            )
        }
    }

    private fun acceptLoop() {
        while (running.get() && !serverSocket.isClosed) {
            val client = try {
                serverSocket.accept()
            } catch (_: IOException) {
                break
            }
            activeSockets.add(client)
            workerPool.execute {
                handleClient(client)
            }
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 5_000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.US_ASCII))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(' ')
            val method = parts.getOrNull(0).orEmpty()
            val target = parts.getOrNull(1).orEmpty()

            val headers = linkedMapOf<String, String>()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val name = line.substring(0, colon).trim().lowercase(Locale.US)
                    val value = line.substring(colon + 1).trim()
                    headers[name] = value
                }
            }
            recordedRequests.add(RecordedImageRequest(method = method, target = target, headers = headers))

            val reason = when (statusCode) {
                200 -> "OK"
                404 -> "Not Found"
                500 -> "Internal Server Error"
                else -> "Error"
            }
            val responseHeaders = buildString {
                append("HTTP/1.1 ").append(statusCode).append(' ').append(reason).append("\r\n")
                append("Content-Type: ").append(contentType).append("\r\n")
                append("Content-Length: ").append(responseBody.size).append("\r\n")
                append("Connection: close\r\n")
                append("\r\n")
            }.toByteArray(Charsets.US_ASCII)

            val out = socket.getOutputStream()
            out.write(responseHeaders)
            if (responseBody.isNotEmpty()) {
                out.write(responseBody)
            }
            out.flush()
        } catch (_: SSLException) {
            // Expected when a client cleanly rejects the untrusted ephemeral certificate.
        } catch (_: IOException) {
            // Expected on client disconnect or during server shutdown.
        } finally {
            activeSockets.remove(socket)
            runCatching { socket.close() }.fold(onSuccess = {}, onFailure = {})
        }
    }

    override fun close() {
        running.set(false)
        runCatching { serverSocket.close() }.fold(onSuccess = {}, onFailure = {})
        activeSockets.forEach { socket -> runCatching { socket.close() }.fold(onSuccess = {}, onFailure = {}) }
        activeSockets.clear()
        workerPool.shutdownNow()
        runCatching { workerPool.awaitTermination(2, TimeUnit.SECONDS) }.fold(onSuccess = {}, onFailure = {})
        runCatching { acceptThread.join(2_000) }.fold(onSuccess = {}, onFailure = {})
        keyStoreAlias?.let { deleteKeyStoreAlias(it) }
    }

    companion object {
        private const val ANDROID_KEY_STORE = "AndroidKeyStore"

        fun createValidTestPng(): ByteArray {
            val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
            return try {
                bitmap.eraseColor(Color.rgb(33, 150, 243))
                ByteArrayOutputStream().use { out ->
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                        "Failed to encode synthetic test PNG"
                    }
                    out.toByteArray()
                }
            } finally {
                bitmap.recycle()
            }
        }

        fun startHttp(
            statusCode: Int = 200,
            body: ByteArray = createValidTestPng(),
            contentType: String = "image/png",
        ): LoopbackImageServer {
            val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
            return LoopbackImageServer(
                scheme = "http",
                serverSocket = socket,
                statusCode = statusCode,
                responseBody = body,
                contentType = contentType,
                keyStoreAlias = null,
                ephemeralCertificate = null,
            )
        }

        fun startHttpsWithEphemeralAndroidKeyStoreCert(
            body: ByteArray = createValidTestPng(),
            contentType: String = "image/png",
        ): LoopbackImageServer {
            val alias = "familytv_img_tls_test_${UUID.randomUUID().toString().replace("-", "")}"
            try {
                val now = System.currentTimeMillis()
                val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(
                        KeyProperties.DIGEST_NONE,
                        KeyProperties.DIGEST_SHA256,
                        KeyProperties.DIGEST_SHA384,
                        KeyProperties.DIGEST_SHA512,
                    )
                    .setCertificateSubject(X500Principal("CN=127.0.0.1"))
                    .setCertificateSerialNumber(BigInteger.valueOf(now))
                    .setCertificateNotBefore(Date(now - 3_600_000L))
                    .setCertificateNotAfter(Date(now + 86_400_000L))
                    .build()

                val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEY_STORE)
                kpg.initialize(spec)
                kpg.generateKeyPair()

                val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
                val privateKey = keyStore.getKey(alias, null) as PrivateKey
                val certificate = keyStore.getCertificate(alias) as X509Certificate

                val sslContext = SSLContext.getInstance("TLS").apply {
                    init(arrayOf(createSingleKeyManager(alias, privateKey, certificate)), null, null)
                }
                val serverSocket = sslContext.serverSocketFactory.createServerSocket(
                    0,
                    16,
                    InetAddress.getByName("127.0.0.1"),
                )
                return LoopbackImageServer(
                    scheme = "https",
                    serverSocket = serverSocket,
                    statusCode = 200,
                    responseBody = body,
                    contentType = contentType,
                    keyStoreAlias = alias,
                    ephemeralCertificate = certificate,
                )
            } catch (t: Throwable) {
                deleteKeyStoreAlias(alias)
                throw t
            }
        }

        private fun deleteKeyStoreAlias(alias: String) {
            runCatching {
                val ks = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
                if (ks.containsAlias(alias)) {
                    ks.deleteEntry(alias)
                }
            }.fold(onSuccess = {}, onFailure = {})
        }

        private fun createSingleKeyManager(
            alias: String,
            privateKey: PrivateKey,
            certificate: X509Certificate,
        ): KeyManager {
            val chain = arrayOf(certificate)
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                createExtendedKeyManager(alias, privateKey, chain)
            } else {
                object : X509KeyManager {
                    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
                    override fun chooseClientAlias(
                        keyType: Array<out String>?,
                        issuers: Array<out Principal>?,
                        socket: Socket?,
                    ): String? = null

                    override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
                        if (isEcKeyType(keyType)) arrayOf(alias) else null

                    override fun chooseServerAlias(
                        keyType: String?,
                        issuers: Array<out Principal>?,
                        socket: Socket?,
                    ): String? = if (isEcKeyType(keyType)) alias else null

                    override fun getCertificateChain(requestedAlias: String?): Array<X509Certificate>? =
                        if (requestedAlias == alias) chain else null

                    override fun getPrivateKey(requestedAlias: String?): PrivateKey? =
                        if (requestedAlias == alias) privateKey else null
                }
            }
        }

        @RequiresApi(Build.VERSION_CODES.N)
        private fun createExtendedKeyManager(
            alias: String,
            privateKey: PrivateKey,
            chain: Array<X509Certificate>,
        ): X509ExtendedKeyManager = object : X509ExtendedKeyManager() {
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
            override fun chooseClientAlias(
                keyType: Array<out String>?,
                issuers: Array<out Principal>?,
                socket: Socket?,
            ): String? = null

            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
                if (isEcKeyType(keyType)) arrayOf(alias) else null

            override fun chooseServerAlias(
                keyType: String?,
                issuers: Array<out Principal>?,
                socket: Socket?,
            ): String? = if (isEcKeyType(keyType)) alias else null

            override fun chooseEngineServerAlias(
                keyType: String?,
                issuers: Array<out Principal>?,
                engine: SSLEngine?,
            ): String? = if (isEcKeyType(keyType)) alias else null

            override fun getCertificateChain(requestedAlias: String?): Array<X509Certificate>? =
                if (requestedAlias == alias) chain else null

            override fun getPrivateKey(requestedAlias: String?): PrivateKey? =
                if (requestedAlias == alias) privateKey else null
        }

        private fun isEcKeyType(keyType: String?): Boolean =
            keyType != null && (keyType.equals("EC", ignoreCase = true) || keyType.startsWith("EC_", ignoreCase = true))

        private fun findHeaderBodySeparator(bytes: ByteArray): Int {
            for (i in 0..bytes.size - 4) {
                if (
                    bytes[i] == '\r'.code.toByte() &&
                    bytes[i + 1] == '\n'.code.toByte() &&
                    bytes[i + 2] == '\r'.code.toByte() &&
                    bytes[i + 3] == '\n'.code.toByte()
                ) {
                    return i
                }
            }
            return -1
        }
    }
}
