package com.family.tv.data

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

enum class AppLanguage(val code: String, val displayName: String) {
    EN("en", "English"),
    TR("tr", "Türkçe"),
}

enum class SubtitleSize(val key: String, val spValue: Float) {
    NORMAL("normal", 20f),
    LARGE("large", 26f),
    XLARGE("xlarge", 32f),
}

data class WatchProgress(
    val positionMs: Long,
    val durationMs: Long,
) {
    val fraction: Float
        get() = if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f

    val isInProgress: Boolean
        get() = fraction in 0.01f..0.949f
}

class PlaylistRepository(private val context: Context) {
    class FetchedPlaylist(
        val source: Source,
        val channels: List<Channel>,
        internal val xtreamClient: XtreamClient?,
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()
    private val prefs = context.getSharedPreferences("sources", Context.MODE_PRIVATE)
    private val cacheFile = File(context.filesDir, "playlist_cache.json")
    @Volatile
    private var xtream: XtreamClient? = null
    @Volatile
    private var activeScope: String = UNASSIGNED_SCOPE

    init {
        migrateLegacyPreferencesIfNeeded()
        activeScope = lastSource()?.let(::scopeId) ?: UNASSIGNED_SCOPE
    }

    // ---- source/account scope & legacy migration ----
    private fun scopeId(source: Source): String {
        val canonical = when (source) {
            Source.Demo -> JSONArray().put("demo").toString()
            is Source.M3u -> JSONArray().put("m3u").put(source.url.trim()).toString()
            is Source.Xtream -> JSONArray()
                .put("xt")
                .put(normalizeXtreamHost(source.host))
                .put(source.user)
                .toString()
        }
        return sha256Hex(canonical)
    }

    private fun scopedKey(base: String, scope: String = activeScope): String =
        "$SCOPED_PREFIX$scope:$base"

    private fun normalizeXtreamHost(rawHost: String): String {
        var s = rawHost.trim()
        if (!s.startsWith("http://", ignoreCase = true) && !s.startsWith("https://", ignoreCase = true)) {
            s = "http://$s"
        }
        val parsed = s.toHttpUrlOrNull()
        if (parsed != null) {
            val host = if (':' in parsed.host) "[${parsed.host}]" else parsed.host
            val defaultPort = HttpUrl.defaultPort(parsed.scheme)
            return if (parsed.port != defaultPort) {
                "${parsed.scheme}://$host:${parsed.port}"
            } else {
                "${parsed.scheme}://$host"
            }
        }
        return runCatching {
            val uri = URI(s)
            val scheme = uri.scheme?.lowercase() ?: "http"
            val authority = uri.rawAuthority?.takeIf { it.isNotBlank() }?.lowercase()
                ?: error("Missing authority")
            "$scheme://$authority"
        }.getOrElse {
            val schemeEnd = s.indexOf("://")
            if (schemeEnd > 0) {
                s.substring(0, schemeEnd).lowercase() + s.substring(schemeEnd).trimEnd('/')
            } else {
                s.trimEnd('/')
            }
        }
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val out = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            out.append(HEX_CHARS[v ushr 4])
            out.append(HEX_CHARS[v and 0x0F])
        }
        return out.toString()
    }

    private fun migrateLegacyPreferencesIfNeeded() {
        if (prefs.getBoolean(KEY_LEGACY_MIGRATED, false)) return
        val hasLegacyData = LEGACY_PREF_KEYS.any { prefs.contains(it) }
        if (!hasLegacyData) return

        val explicitLastSource = prefs.getString("last_source", null)?.let(::decode)
        val targetScope = explicitLastSource?.let(::scopeId) ?: UNASSIGNED_SCOPE
        prefs.edit {
            if (prefs.contains("favorites")) {
                val dst = scopedKey("favorites", targetScope)
                if (!prefs.contains(dst)) {
                    putStringSet(dst, prefs.getStringSet("favorites", emptySet())?.toSet() ?: emptySet())
                }
                remove("favorites")
            }
            if (prefs.contains("recent")) {
                val dst = scopedKey("recent", targetScope)
                if (!prefs.contains(dst)) {
                    prefs.getString("recent", null)?.let { putString(dst, it) }
                }
                remove("recent")
            }
            if (prefs.contains("watch_progress")) {
                val dst = scopedKey("watch_progress", targetScope)
                if (!prefs.contains(dst)) {
                    prefs.getString("watch_progress", null)?.let { putString(dst, it) }
                }
                remove("watch_progress")
            }
            if (prefs.contains("series_last_ep")) {
                val dst = scopedKey("series_last_ep", targetScope)
                if (!prefs.contains(dst)) {
                    prefs.getString("series_last_ep", null)?.let { putString(dst, it) }
                }
                remove("series_last_ep")
            }
            if (prefs.contains("locked_categories")) {
                val dst = scopedKey("locked_categories", targetScope)
                if (!prefs.contains(dst)) {
                    putStringSet(dst, prefs.getStringSet("locked_categories", emptySet())?.toSet() ?: emptySet())
                }
                remove("locked_categories")
            }
            if (prefs.contains("adult_locks_seeded")) {
                if (prefs.getBoolean("adult_locks_seeded", false)) {
                    val dst = scopedKey(KEY_LEGACY_ADULT_SEEDED, targetScope)
                    if (!prefs.contains(dst)) {
                        putBoolean(dst, true)
                    }
                }
                remove("adult_locks_seeded")
            }

            putBoolean(KEY_LEGACY_MIGRATED, true)
        }
    }

    // ---- saved sources ----
    private fun encode(s: Source): String? = when (s) {
        Source.Demo -> null
        is Source.M3u -> JSONObject().put("t", "m3u").put("url", s.url).toString()
        is Source.Xtream -> JSONObject().put("t", "xt").put("h", s.host).put("u", s.user).put("p", s.pass).toString()
    }

    private fun decode(text: String): Source? = runCatching {
        val o = JSONObject(text)
        when (o.getString("t")) {
            "m3u" -> Source.M3u(o.getString("url"))
            else -> Source.Xtream(o.getString("h"), o.getString("u"), o.getString("p"))
        }
    }.getOrNull()

    fun saved(): List<Source> =
        prefs.getStringSet("items", emptySet())!!.mapNotNull(::decode).sortedBy { it.label() }

    fun save(s: Source) {
        val e = encode(s) ?: return
        prefs.edit {
            putStringSet("items", prefs.getStringSet("items", emptySet())!! + e)
            putString("last_source", e)
        }
    }

    fun lastSource(): Source? {
        val raw = prefs.getString("last_source", null)
        return raw?.let(::decode) ?: saved().firstOrNull()
    }

    fun forget(s: Source) {
        val e = encode(s) ?: return
        prefs.edit {
            putStringSet("items", prefs.getStringSet("items", emptySet())!! - e)
            if (prefs.getString("last_source", null) == e) {
                remove("last_source")
                runCatching { cacheFile.delete() }.fold(onSuccess = {}, onFailure = {})
            }
        }
    }

    // ---- instant startup cache ----
    fun loadCachedChannels(source: Source): List<Channel> = runCatching {
        val encodedSource = encode(source) ?: return emptyList()
        if (!cacheFile.exists()) return emptyList()
        val root = JSONObject(cacheFile.readText())
        if (root.optString("source") != encodedSource) return emptyList()
        val arr = root.optJSONArray("channels") ?: return emptyList()
        List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            Channel(
                name = o.getString("n"),
                group = o.getString("g"),
                url = o.getString("u"),
                logo = o.optString("l").takeIf { it.isNotEmpty() },
                tvgId = o.optString("t").takeIf { it.isNotEmpty() },
                section = Section.valueOf(o.getString("s")),
                seriesId = if (o.has("sid")) o.getInt("sid") else null,
            )
        }
    }.getOrDefault(emptyList())

    suspend fun stageCache(source: Source, channels: List<Channel>): File? {
        val encodedSource = encode(source) ?: return null
        val created = AtomicReference<File?>(null)
        return try {
            withContext(Dispatchers.IO) {
                val arr = JSONArray()
                channels.forEach { ch ->
                    val o = JSONObject()
                        .put("n", ch.name)
                        .put("g", ch.group)
                        .put("u", ch.url)
                        .put("s", ch.section.name)
                    if (!ch.logo.isNullOrEmpty()) o.put("l", ch.logo)
                    if (!ch.tvgId.isNullOrEmpty()) o.put("t", ch.tvgId)
                    if (ch.seriesId != null) o.put("sid", ch.seriesId)
                    arr.put(o)
                }
                val root = JSONObject()
                    .put("source", encodedSource)
                    .put("channels", arr)
                val temp = File.createTempFile("playlist_cache_", ".tmp", context.filesDir)
                created.set(temp)
                temp.writeText(root.toString())
                temp
            }
        } catch (e: CancellationException) {
            created.getAndSet(null)?.let { file ->
                withContext(NonCancellable + Dispatchers.IO) {
                    discardStagedCache(file)
                }
            }
            throw e
        } catch (_: Throwable) {
            created.getAndSet(null)?.let { file ->
                withContext(NonCancellable + Dispatchers.IO) {
                    discardStagedCache(file)
                }
            }
            null
        }
    }

    fun commitStagedCache(stagedFile: File?): Boolean {
        if (stagedFile == null) return true
        return runCatching { stagedFile.renameTo(cacheFile) }.getOrDefault(false)
    }

    fun discardStagedCache(stagedFile: File?) {
        if (stagedFile != null) {
            runCatching { stagedFile.delete() }.fold(onSuccess = {}, onFailure = {})
        }
    }

    fun attachClient(source: Source) {
        activeScope = scopeId(source)
        xtream = when (source) {
            is Source.Xtream -> XtreamClient(client, source.host, source.user, source.pass)
            Source.Demo, is Source.M3u -> null
        }
    }

    internal fun attachPreparedClient(source: Source, prepared: XtreamClient?) {
        activeScope = scopeId(source)
        xtream = prepared
    }

    fun detachClient() {
        xtream = null
    }

    // ---- parental lock (4-digit PIN + locked categories) ----
    fun parentalPin(): String? = prefs.getString("parental_pin", null)?.takeIf { it.length == 4 }

    fun setParentalPin(pin: String?) {
        prefs.edit {
            if (pin.isNullOrBlank()) {
                remove("parental_pin")
            } else {
                putString("parental_pin", pin)
            }
        }
    }

    fun lockedCategories(): Set<String> =
        prefs.getStringSet(scopedKey("locked_categories"), emptySet())?.toSet() ?: emptySet()

    fun toggleLockedCategory(catKey: String): Set<String> {
        val current = lockedCategories().toMutableSet()
        if (!current.add(catKey)) current.remove(catKey)
        val observedKey = scopedKey(KEY_OBSERVED_ADULT_CATEGORIES)
        val observed = prefs.getStringSet(observedKey, emptySet())?.toMutableSet() ?: mutableSetOf()
        observed.add(catKey)
        prefs.edit {
            putStringSet(scopedKey("locked_categories"), current)
            putStringSet(observedKey, observed)
        }
        return current
    }

    fun autoSeedAdultLocks(channels: List<Channel>): Set<String> {
        val scope = activeScope
        val adultCatKeys = channels
            .filter { ch -> ADULT_KEYWORDS.any { kw -> ch.group.contains(kw, ignoreCase = true) } }
            .map { categoryLockKey(it.section, it.group) }
            .toSet()

        val observedKey = scopedKey(KEY_OBSERVED_ADULT_CATEGORIES, scope)
        val observed = prefs.getStringSet(observedKey, emptySet())?.toSet() ?: emptySet()
        val legacySeededKey = scopedKey(KEY_LEGACY_ADULT_SEEDED, scope)
        val legacySeeded = prefs.getBoolean(legacySeededKey, false)

        if (legacySeeded) {
            val updatedObserved = observed + adultCatKeys
            prefs.edit {
                putStringSet(observedKey, updatedObserved)
                remove(legacySeededKey)
            }
            return lockedCategories()
        }

        val newlyEncountered = adultCatKeys - observed
        if (newlyEncountered.isEmpty()) return lockedCategories()

        val mergedLocks = lockedCategories() + newlyEncountered
        val updatedObserved = observed + newlyEncountered
        prefs.edit {
            putStringSet(scopedKey("locked_categories", scope), mergedLocks)
            putStringSet(observedKey, updatedObserved)
        }
        return mergedLocks
    }

    // ---- app settings (auto-login, language, subtitle size) ----
    fun autoLoginEnabled(): Boolean = prefs.getBoolean("auto_login", true)

    fun setAutoLoginEnabled(enabled: Boolean) {
        prefs.edit { putBoolean("auto_login", enabled) }
    }

    fun language(): AppLanguage =
        if (prefs.getString("language", "en") == "tr") AppLanguage.TR else AppLanguage.EN

    fun setLanguage(lang: AppLanguage) {
        prefs.edit { putString("language", lang.code) }
    }

    fun subtitleSize(): SubtitleSize = when (prefs.getString("subtitle_size", "normal")) {
        "large" -> SubtitleSize.LARGE
        "xlarge" -> SubtitleSize.XLARGE
        else -> SubtitleSize.NORMAL
    }

    fun setSubtitleSize(size: SubtitleSize) {
        prefs.edit { putString("subtitle_size", size.key) }
    }

    // ---- watch progress ----
    fun allProgress(): Map<String, WatchProgress> = runCatching {
        val root = JSONObject(prefs.getString(scopedKey("watch_progress"), "{}") ?: "{}")
        buildMap {
            root.keys().forEach { url ->
                val obj = root.optJSONObject(url) ?: return@forEach
                val pos = obj.optLong("p", 0L)
                val dur = obj.optLong("d", 0L)
                if (pos > 0L && dur > 0L) put(url, WatchProgress(pos, dur))
            }
        }
    }.getOrDefault(emptyMap())

    fun saveProgress(url: String, positionMs: Long, durationMs: Long): Map<String, WatchProgress> {
        if (url.isBlank() || durationMs <= 0L) return allProgress()
        val key = scopedKey("watch_progress")
        val root = runCatching { JSONObject(prefs.getString(key, "{}") ?: "{}") }.getOrDefault(JSONObject())
        val ratio = positionMs.toFloat() / durationMs.toFloat()
        if (positionMs < 5_000L) {
            return allProgress()
        } else if (ratio >= 0.95f) {
            root.put(url, JSONObject().put("p", durationMs).put("d", durationMs))
        } else {
            root.put(url, JSONObject().put("p", positionMs).put("d", durationMs))
        }
        prefs.edit { putString(key, root.toString()) }
        return allProgress()
    }

    fun seriesEpisodeMap(): Map<Int, String> = runCatching {
        val root = JSONObject(prefs.getString(scopedKey("series_last_ep"), "{}") ?: "{}")
        buildMap {
            root.keys().forEach { k ->
                val id = k.toIntOrNull() ?: return@forEach
                val url = root.optString(k)
                if (url.isNotBlank()) put(id, url)
            }
        }
    }.getOrDefault(emptyMap())

    fun recordSeriesEpisode(seriesId: Int, episodeUrl: String): Map<Int, String> {
        val key = scopedKey("series_last_ep")
        val root = runCatching { JSONObject(prefs.getString(key, "{}") ?: "{}") }.getOrDefault(JSONObject())
        root.put(seriesId.toString(), episodeUrl)
        prefs.edit { putString(key, root.toString()) }
        return seriesEpisodeMap()
    }

    fun clearProgress(): Map<String, WatchProgress> {
        prefs.edit {
            remove("watch_progress")
            remove("series_last_ep")
            remove("recent")
            prefs.all.keys.forEach { key ->
                if (key.startsWith(SCOPED_PREFIX) &&
                    (key.endsWith(":watch_progress") || key.endsWith(":series_last_ep") || key.endsWith(":recent"))
                ) {
                    remove(key)
                }
            }
        }
        return emptyMap()
    }

    // ---- favorites & recently watched ----
    fun favorites(): Set<String> =
        prefs.getStringSet(scopedKey("favorites"), emptySet())?.toSet() ?: emptySet()

    fun toggleFavorite(key: String): Set<String> {
        val current = favorites().toMutableSet()
        if (!current.add(key)) current.remove(key)
        prefs.edit { putStringSet(scopedKey("favorites"), current) }
        return current
    }

    fun recent(): List<String> = runCatching {
        val arr = JSONArray(prefs.getString(scopedKey("recent"), "[]"))
        List(arr.length()) { i -> arr.getString(i) }
    }.getOrDefault(emptyList())

    fun recordRecent(key: String): List<String> {
        val updated = (listOf(key) + recent().filterNot { it == key }).take(30)
        val arr = JSONArray().apply { updated.forEach(::put) }
        prefs.edit { putString(scopedKey("recent"), arr.toString()) }
        return updated
    }

    // ---- loading & Xtream info ----
    private fun requireUsableCatalog(source: Source, channels: List<Channel>): List<Channel> {
        val hasUsableEntry = channels.any {
            it.url.isNotBlank() || (it.section == Section.SERIES && it.seriesId != null)
        }
        if (!hasUsableEntry) {
            val detail = when (source) {
                Source.Demo -> "Demo playlist contains no playable channels, movies, or series"
                is Source.M3u -> "Playlist contains no playable channels, movies, or series"
                is Source.Xtream -> "Provider returned no channels, movies, or series"
            }
            error(detail)
        }
        return channels
    }

    suspend fun fetch(source: Source): FetchedPlaylist = when (source) {
        Source.Demo -> withContext(Dispatchers.IO) {
            val channels = requireUsableCatalog(
                source,
                context.assets.open("sample.m3u").bufferedReader().use(M3uParser::parse),
            )
            FetchedPlaylist(source, channels, null)
        }
        is Source.M3u -> withContext(Dispatchers.IO) {
            val req = Request.Builder().url(source.url).header("User-Agent", "FamilyTV/1.0").build()
            val channels = requireUsableCatalog(
                source,
                client.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) error("HTTP ${r.code}")
                    M3uParser.parse(r.body.charStream().buffered())
                },
            )
            FetchedPlaylist(source, channels, null)
        }
        is Source.Xtream -> {
            val c = XtreamClient(client, source.host, source.user, source.pass)
            val channels = requireUsableCatalog(source, c.loadAll())
            FetchedPlaylist(source, channels, c)
        }
    }

    suspend fun load(source: Source): List<Channel> {
        val fetched = fetch(source)
        var staged: File? = null
        try {
            staged = stageCache(source, fetched.channels)
            if (commitStagedCache(staged)) {
                staged = null
            }
            attachPreparedClient(source, fetched.xtreamClient)
            return fetched.channels
        } finally {
            staged?.let { file ->
                withContext(NonCancellable + Dispatchers.IO) {
                    discardStagedCache(file)
                }
            }
        }
    }

    suspend fun seriesDetails(seriesId: Int): SeriesDetails {
        val activeClient = xtream ?: return SeriesDetails()
        return withContext(Dispatchers.IO) { activeClient.seriesDetails(seriesId) }
    }

    suspend fun vodInfo(movieUrl: String): VodInfo? {
        val vodId = extractStreamId(movieUrl) ?: return null
        val activeClient = xtream ?: return null
        return withContext(Dispatchers.IO) { activeClient.vodInfo(vodId) }
    }

    suspend fun shortEpg(liveUrl: String): List<EpgProgram> {
        val streamId = extractStreamId(liveUrl) ?: return emptyList()
        val activeClient = xtream ?: return emptyList()
        return withContext(Dispatchers.IO) { activeClient.shortEpg(streamId) }
    }

    companion object {
        private const val SCOPED_PREFIX = "scoped:"
        private const val UNASSIGNED_SCOPE = "unassigned"
        private const val KEY_LEGACY_MIGRATED = "scoped_prefs_legacy_migrated_v1"
        private const val KEY_LEGACY_ADULT_SEEDED = "legacy_adult_seeded"
        private const val KEY_OBSERVED_ADULT_CATEGORIES = "observed_adult_categories"
        private const val HEX_CHARS = "0123456789abcdef"

        private val LEGACY_PREF_KEYS = listOf(
            "favorites",
            "recent",
            "watch_progress",
            "series_last_ep",
            "locked_categories",
            "adult_locks_seeded",
        )

        private val ADULT_KEYWORDS = listOf(
            "xxx", "adult", "+18", "18+", "yetiskin", "yetişkin", "erotik", "porno",
        )

        fun channelKey(ch: Channel): String =
            "${ch.section.name}:${ch.seriesId ?: ch.url.ifBlank { ch.name }}"

        fun categoryLockKey(section: Section, group: String): String =
            "${section.name}:$group"

        fun extractStreamId(url: String): Int? =
            url.substringAfterLast('/').substringBefore('.').toIntOrNull()
    }
}