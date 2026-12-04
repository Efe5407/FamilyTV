package com.family.tv.ui

import android.app.Application
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.family.tv.BuildConfig
import com.family.tv.data.AppLanguage
import com.family.tv.data.Channel
import com.family.tv.data.EpgProgram
import com.family.tv.data.Episode
import com.family.tv.data.PlaylistRepository
import com.family.tv.data.Section
import com.family.tv.data.Source
import com.family.tv.data.SubtitleSize
import com.family.tv.data.VodInfo
import com.family.tv.data.WatchProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    data class Available(val versionName: String, val apkUrl: String) : UpdateState
    data class Downloading(val percent: Int) : UpdateState
    data class ReadyToInstall(val apkFile: File, val needsPermission: Boolean = false) : UpdateState
    data class Error(val message: String) : UpdateState
}

data class LivePlaybackSession(
    val channels: List<Channel>,
    val listTitle: String,
    val isFullscreen: Boolean = false,
)

data class UiState(
    val loading: Boolean = false,
    val autoLoginLoading: Boolean = false,
    val error: String? = null,
    val channels: List<Channel> = emptyList(),
    val selectedSection: Section? = null,
    val lastVisitedSection: Section = Section.LIVE,
    val settingsOpen: Boolean = false,
    val favorites: Set<String> = emptySet(),
    val recent: List<String> = emptyList(),
    val watchProgress: Map<String, WatchProgress> = emptyMap(),
    val seriesLastEpisode: Map<Int, String> = emptyMap(),
    val nowPlaying: Channel? = null,
    val nextEpisode: Episode? = null,
    val liveSession: LivePlaybackSession? = null,
    val saved: List<Source> = emptyList(),
    val series: Channel? = null,
    val seriesInfo: VodInfo? = null,
    val episodes: List<Episode>? = null,
    val selectedMovie: Channel? = null,
    val selectedMovieInfo: VodInfo? = null,
    val loadingMovieInfo: Boolean = false,
    val epgMap: Map<String, List<EpgProgram>> = emptyMap(),
    val parentalPin: String? = null,
    val lockedCategories: Set<String> = emptySet(),
    val unlockedCategoriesSession: Set<String> = emptySet(),
    val language: AppLanguage = AppLanguage.EN,
    val autoLogin: Boolean = true,
    val subtitleSize: SubtitleSize = SubtitleSize.NORMAL,
    val updateState: UpdateState = UpdateState.Idle,
)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val repo = PlaylistRepository(app)
    private val updateClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val _state = MutableStateFlow(
        UiState(
            saved = repo.saved(),
            favorites = repo.favorites(),
            recent = repo.recent(),
            watchProgress = repo.allProgress(),
            seriesLastEpisode = repo.seriesEpisodeMap(),
            parentalPin = repo.parentalPin(),
            lockedCategories = repo.lockedCategories(),
            language = repo.language(),
            autoLogin = repo.autoLoginEnabled(),
            subtitleSize = repo.subtitleSize(),
        )
    )
    val state: StateFlow<UiState> = _state

    private data class EpgRequestKey(val epoch: Long, val url: String)

    private var loadGeneration: Long = 0L
    private var acceptedSourceEpoch: Long = 0L
    private var activeSource: Source? = null
    private var activeLoadJob: Job? = null
    private var movieInfoRequestGen: Long = 0L
    private var movieInfoJob: Job? = null
    private var seriesDetailsRequestGen: Long = 0L
    private var seriesDetailsJob: Job? = null
    private val epgInFlight = mutableMapOf<EpgRequestKey, Job>()
    private val epgExpiryMs = mutableMapOf<String, Long>()

    init {
        if (repo.autoLoginEnabled()) {
            repo.lastSource()?.let(::startAutoLogin)
        }
    }

    private fun beginLoadRequest(): Long {
        activeLoadJob?.cancel()
        activeLoadJob = null
        loadGeneration += 1L
        return loadGeneration
    }

    private fun invalidateMovieInfoRequest(): Long {
        movieInfoJob?.cancel()
        movieInfoJob = null
        movieInfoRequestGen += 1L
        return movieInfoRequestGen
    }

    private fun invalidateSeriesDetailsRequest(): Long {
        seriesDetailsJob?.cancel()
        seriesDetailsJob = null
        seriesDetailsRequestGen += 1L
        return seriesDetailsRequestGen
    }

    private fun clearEpgRuntimeState() {
        val jobs = epgInFlight.values.toList()
        epgInFlight.clear()
        epgExpiryMs.clear()
        jobs.forEach { it.cancel() }
    }

    private fun computeEpgExpiryMs(programs: List<EpgProgram>, nowMs: Long): Long? {
        if (programs.isEmpty()) return null
        val endEpochs = programs.mapNotNull { it.endEpochMs }
        if (endEpochs.isNotEmpty()) {
            return minOf(endEpochs.min(), nowMs + MAX_EPG_CACHE_TTL_MS)
        }
        return nowMs + FALLBACK_EPG_CACHE_TTL_MS
    }

    private fun startAutoLogin(src: Source) {
        val gen = beginLoadRequest()
        _state.update { it.copy(autoLoginLoading = true, loading = false, error = null) }
        activeLoadJob = viewModelScope.launch {
            val cached = withContext(Dispatchers.IO) { repo.loadCachedChannels(src) }
            if (loadGeneration != gen) return@launch
            if (cached.isNotEmpty()) {
                acceptCachedSource(src, cached)
                executeLoad(src, background = true, gen = gen)
            } else {
                _state.update { it.copy(loading = true, error = null) }
                executeLoad(src, background = false, gen = gen)
            }
        }
    }

    fun load(source: Source, background: Boolean = false) {
        val gen = beginLoadRequest()
        if (background) {
            _state.update { it.copy(loading = false, autoLoginLoading = false) }
        } else {
            _state.update { it.copy(loading = true, autoLoginLoading = false, error = null) }
        }
        activeLoadJob = viewModelScope.launch {
            executeLoad(source, background = background, gen = gen)
        }
    }

    private suspend fun executeLoad(source: Source, background: Boolean, gen: Long) {
        var stagedFile: File? = null
        try {
            val fetched = repo.fetch(source)
            if (loadGeneration != gen) return
            stagedFile = repo.stageCache(source, fetched.channels)
            if (loadGeneration != gen) return
            if (acceptLoadedSource(gen, fetched, stagedFile)) {
                stagedFile = null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!background && loadGeneration == gen) {
                _state.update {
                    it.copy(
                        loading = false,
                        autoLoginLoading = false,
                        error = e.message ?: "Failed to load",
                    )
                }
            }
        } finally {
            stagedFile?.let { file ->
                withContext(NonCancellable + Dispatchers.IO) {
                    repo.discardStagedCache(file)
                }
            }
        }
    }

    private fun acceptCachedSource(source: Source, cached: List<Channel>) {
        repo.attachClient(source)
        if (activeSource != source) {
            activeSource = source
            acceptedSourceEpoch += 1L
            clearEpgRuntimeState()
        }
        val locks = repo.autoSeedAdultLocks(cached)
        val favorites = repo.favorites()
        val recent = repo.recent()
        val watchProgress = repo.allProgress()
        val seriesLastEpisode = repo.seriesEpisodeMap()
        _state.update {
            sanitizeLiveSession(
                it.copy(
                    loading = false,
                    autoLoginLoading = false,
                    error = null,
                    channels = cached,
                    lockedCategories = locks,
                    favorites = favorites,
                    recent = recent,
                    watchProgress = watchProgress,
                    seriesLastEpisode = seriesLastEpisode,
                )
            )
        }
    }

    private fun acceptLoadedSource(
        gen: Long,
        fetched: PlaylistRepository.FetchedPlaylist,
        stagedFile: File?,
    ): Boolean {
        if (loadGeneration != gen) return false
        val cacheCommitted = repo.commitStagedCache(stagedFile)
        repo.attachPreparedClient(fetched.source, fetched.xtreamClient)
        repo.save(fetched.source)
        val locks = repo.autoSeedAdultLocks(fetched.channels)
        val favorites = repo.favorites()
        val recent = repo.recent()
        val watchProgress = repo.allProgress()
        val seriesLastEpisode = repo.seriesEpisodeMap()
        val isSourceChange = activeSource != null && activeSource != fetched.source
        if (activeSource != fetched.source) {
            activeSource = fetched.source
            acceptedSourceEpoch += 1L
            clearEpgRuntimeState()
        }
        if (isSourceChange) {
            invalidateMovieInfoRequest()
            invalidateSeriesDetailsRequest()
        }
        _state.update { current ->
            val base = current.copy(
                loading = false,
                autoLoginLoading = false,
                error = null,
                channels = fetched.channels,
                lockedCategories = locks,
                favorites = favorites,
                recent = recent,
                watchProgress = watchProgress,
                seriesLastEpisode = seriesLastEpisode,
                saved = repo.saved(),
            )
            if (isSourceChange) {
                base.copy(
                    selectedSection = null,
                    settingsOpen = false,
                    nowPlaying = null,
                    nextEpisode = null,
                    liveSession = null,
                    series = null,
                    seriesInfo = null,
                    episodes = null,
                    selectedMovie = null,
                    selectedMovieInfo = null,
                    loadingMovieInfo = false,
                    epgMap = emptyMap(),
                    unlockedCategoriesSession = emptySet(),
                )
            } else {
                sanitizeLiveSession(base)
            }
        }
        return cacheCommitted
    }

    fun forget(source: Source) { repo.forget(source); _state.update { it.copy(saved = repo.saved()) } }

    fun selectSection(section: Section) {
        _state.update {
            it.copy(
                selectedSection = section,
                lastVisitedSection = section,
                settingsOpen = false,
            )
        }
    }

    fun closeSection() {
        invalidateMovieInfoRequest()
        _state.update {
            it.copy(
                selectedSection = null,
                selectedMovie = null,
                selectedMovieInfo = null,
                loadingMovieInfo = false,
            )
        }
    }

    fun openSettings() { _state.update { it.copy(settingsOpen = true) } }
    fun closeSettings() { _state.update { it.copy(settingsOpen = false) } }

    fun setLanguage(lang: AppLanguage) {
        repo.setLanguage(lang)
        _state.update { it.copy(language = lang) }
    }

    fun setAutoLogin(enabled: Boolean) {
        repo.setAutoLoginEnabled(enabled)
        _state.update { it.copy(autoLogin = enabled) }
    }

    fun setSubtitleSize(size: SubtitleSize) {
        repo.setSubtitleSize(size)
        _state.update { it.copy(subtitleSize = size) }
    }

    // ---- GitHub Releases Updater ----
    fun checkForUpdate() {
        if (_state.value.updateState is UpdateState.Checking ||
            _state.value.updateState is UpdateState.Downloading
        ) return

        _state.update { it.copy(updateState = UpdateState.Checking) }
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val req = Request.Builder()
                        .url("https://api.github.com/repos/Efe5407/FamilyTV/releases/latest")
                        .header("Accept", "application/vnd.github+json")
                        .header("User-Agent", "FamilyTV/${BuildConfig.VERSION_NAME}")
                        .build()

                    updateClient.newCall(req).execute().use { resp ->
                        if (resp.code == 404) return@withContext UpdateState.UpToDate
                        if (!resp.isSuccessful) error("HTTP ${resp.code}")
                        val json = JSONObject(resp.body.string())
                        val rawTag = json.optString("tag_name").trim().removePrefix("v").removePrefix("V")
                        val assets = json.optJSONArray("assets")
                        var apkUrl: String? = null
                        if (assets != null) {
                            for (i in 0 until assets.length()) {
                                val asset = assets.getJSONObject(i)
                                val name = asset.optString("name")
                                if (name.endsWith(".apk", ignoreCase = true)) {
                                    apkUrl = asset.optString("browser_download_url")
                                    break
                                }
                            }
                        }

                        if (rawTag.isNotBlank() && !apkUrl.isNullOrBlank() &&
                            isNewerVersion(rawTag, BuildConfig.VERSION_NAME)
                        ) {
                            UpdateState.Available(versionName = rawTag, apkUrl = apkUrl)
                        } else {
                            UpdateState.UpToDate
                        }
                    }
                }
            }.onSuccess { result ->
                _state.update { it.copy(updateState = result) }
            }.onFailure { e ->
                _state.update { it.copy(updateState = UpdateState.Error(e.message ?: "Network error")) }
            }
        }
    }

    fun downloadAndInstallUpdate(apkUrl: String) {
        if (_state.value.updateState is UpdateState.Downloading) return
        _state.update { it.copy(updateState = UpdateState.Downloading(0)) }

        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val app = getApplication<Application>()
                    val targetFile = File(app.cacheDir, "familytv-update.apk")
                    if (targetFile.exists()) targetFile.delete()

                    val req = Request.Builder()
                        .url(apkUrl)
                        .header("User-Agent", "FamilyTV/${BuildConfig.VERSION_NAME}")
                        .build()

                    updateClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) error("HTTP ${resp.code}")
                        val body = resp.body
                        val totalBytes = body.contentLength()
                        var downloaded = 0L
                        var lastPct = -1

                        body.byteStream().use { input ->
                            targetFile.outputStream().use { output ->
                                val buf = ByteArray(16 * 1024)
                                while (true) {
                                    val read = input.read(buf)
                                    if (read == -1) break
                                    output.write(buf, 0, read)
                                    downloaded += read
                                    if (totalBytes > 0L) {
                                        val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                        if (pct != lastPct) {
                                            lastPct = pct
                                            _state.update { it.copy(updateState = UpdateState.Downloading(pct)) }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    targetFile
                }
            }.onSuccess { apkFile ->
                triggerApkInstall(apkFile)
            }.onFailure { e ->
                _state.update { it.copy(updateState = UpdateState.Error(e.message ?: "Download failed")) }
            }
        }
    }

    fun triggerApkInstall(apkFile: File) {
        val app = getApplication<Application>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !app.packageManager.canRequestPackageInstalls()) {
            _state.update { it.copy(updateState = UpdateState.ReadyToInstall(apkFile, needsPermission = true)) }
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                "package:${app.packageName}".toUri()
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { app.startActivity(permIntent) }.fold(onSuccess = {}, onFailure = {})
            return
        }

        _state.update { it.copy(updateState = UpdateState.ReadyToInstall(apkFile, needsPermission = false)) }
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", apkFile)
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { app.startActivity(installIntent) }.fold(onSuccess = {}, onFailure = {})
    }

    private fun isNewerVersion(remote: String, local: String): Boolean {
        val rParts = remote.split(".").map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val lParts = local.split(".").map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val maxLen = maxOf(rParts.size, lParts.size)
        for (i in 0 until maxLen) {
            val r = rParts.getOrElse(i) { 0 }
            val l = lParts.getOrElse(i) { 0 }
            if (r > l) return true
            if (r < l) return false
        }
        return false
    }

    // ---- Parental Lock ----
    private fun isCategoryLocked(state: UiState, section: Section, group: String): Boolean {
        if (state.parentalPin == null) return false
        val key = PlaylistRepository.categoryLockKey(section, group)
        return key in state.lockedCategories && key !in state.unlockedCategoriesSession
    }

    private fun isChannelAllowed(state: UiState, channel: Channel): Boolean =
        !isCategoryLocked(state, channel.section, channel.group)

    private fun liveChannelIdentity(channel: Channel): String =
        "${channel.url}\u0000${channel.name}\u0000${channel.group}"

    private fun resolveAllowedCatalogLivePool(
        state: UiState,
        candidates: List<Channel>,
    ): List<Channel> {
        if (candidates.isEmpty()) return emptyList()
        val catalogByIdentity = LinkedHashMap<String, Channel>()
        val catalogByKey = LinkedHashMap<String, Channel>()
        for (ch in state.channels) {
            if (ch.section == Section.LIVE && isChannelAllowed(state, ch)) {
                val identity = liveChannelIdentity(ch)
                if (!catalogByIdentity.containsKey(identity)) {
                    catalogByIdentity[identity] = ch
                }
                val channelKey = PlaylistRepository.channelKey(ch)
                if (!catalogByKey.containsKey(channelKey)) {
                    catalogByKey[channelKey] = ch
                }
            }
        }
        val seenIdentities = HashSet<String>()
        val resolved = ArrayList<Channel>(candidates.size)
        for (candidate in candidates) {
            if (candidate.section != Section.LIVE) continue
            val canonical = catalogByIdentity[liveChannelIdentity(candidate)]
                ?: catalogByKey[PlaylistRepository.channelKey(candidate)]
                ?: continue
            if (!isChannelAllowed(state, canonical)) continue
            val identity = liveChannelIdentity(canonical)
            if (seenIdentities.add(identity)) {
                resolved += canonical
            }
        }
        return resolved
    }

    private fun findMatchingChannel(pool: List<Channel>, target: Channel): Channel? {
        val identity = liveChannelIdentity(target)
        val exact = pool.firstOrNull { liveChannelIdentity(it) == identity }
        if (exact != null) return exact
        val key = PlaylistRepository.channelKey(target)
        return pool.firstOrNull { PlaylistRepository.channelKey(it) == key }
    }

    private fun sanitizeLiveSession(state: UiState): UiState {
        val session = state.liveSession ?: return state
        val current = state.nowPlaying
        if (current == null || current.section != Section.LIVE) {
            return state.copy(liveSession = null)
        }
        val eligible = resolveAllowedCatalogLivePool(state, session.channels)
        val matchedCurrent = findMatchingChannel(eligible, current)
        if (eligible.isEmpty() || matchedCurrent == null || !isChannelAllowed(state, matchedCurrent)) {
            return state.copy(nowPlaying = null, nextEpisode = null, liveSession = null)
        }
        val oldCountSuffix = "(${session.channels.size})"
        val updatedListTitle = if (
            eligible.size < session.channels.size &&
            session.listTitle.endsWith(oldCountSuffix)
        ) {
            session.listTitle.removeSuffix(oldCountSuffix) + "(${eligible.size})"
        } else {
            session.listTitle
        }
        return state.copy(
            nowPlaying = matchedCurrent,
            liveSession = session.copy(
                channels = eligible,
                listTitle = updatedListTitle,
            ),
        )
    }

    fun setParentalPin(pin: String?) {
        repo.setParentalPin(pin)
        _state.update {
            sanitizeLiveSession(
                it.copy(
                    parentalPin = repo.parentalPin(),
                    unlockedCategoriesSession = emptySet(),
                )
            )
        }
    }

    fun toggleLockedCategory(section: Section, group: String) {
        val key = PlaylistRepository.categoryLockKey(section, group)
        val updated = repo.toggleLockedCategory(key)
        _state.update {
            sanitizeLiveSession(
                it.copy(
                    lockedCategories = updated,
                    unlockedCategoriesSession = it.unlockedCategoriesSession - key,
                )
            )
        }
    }

    fun unlockCategoryForSession(section: Section, group: String) {
        val key = PlaylistRepository.categoryLockKey(section, group)
        _state.update { it.copy(unlockedCategoriesSession = it.unlockedCategoriesSession + key) }
    }

    // ---- Watch Progress & Favorites ----
    fun saveWatchProgress(url: String, positionMs: Long, durationMs: Long) {
        val updated = repo.saveProgress(url, positionMs, durationMs)
        _state.update { it.copy(watchProgress = updated) }
    }

    fun clearWatchProgress() {
        val cleared = repo.clearProgress()
        _state.update { it.copy(watchProgress = cleared, seriesLastEpisode = emptyMap(), recent = emptyList()) }
    }

    fun toggleFavorite(c: Channel) {
        val key = PlaylistRepository.channelKey(c)
        val updated = repo.toggleFavorite(key)
        _state.update { it.copy(favorites = updated) }
    }

    // ---- EPG Program Guide ----
    fun fetchEpgIfNeeded(ch: Channel) {
        if (ch.section != Section.LIVE || ch.url.isBlank()) return
        val currentState = _state.value
        if (!isChannelAllowed(currentState, ch)) return
        val nowMs = System.currentTimeMillis()
        val existing = currentState.epgMap[ch.url]
        val expiresAt = epgExpiryMs[ch.url]
        if (!existing.isNullOrEmpty() && expiresAt != null && nowMs < expiresAt) return
        val epoch = acceptedSourceEpoch
        val requestKey = EpgRequestKey(epoch, ch.url)
        if (epgInFlight[requestKey]?.isActive == true) return
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val programs = repo.shortEpg(ch.url)
                if (acceptedSourceEpoch != epoch) return@launch
                val fetchedAtMs = System.currentTimeMillis()
                val nextExpiry = computeEpgExpiryMs(programs, fetchedAtMs)
                if (nextExpiry != null) {
                    epgExpiryMs[ch.url] = nextExpiry
                } else {
                    epgExpiryMs.remove(ch.url)
                }
                _state.update { it.copy(epgMap = it.epgMap + (ch.url to programs)) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (acceptedSourceEpoch != epoch) return@launch
                epgExpiryMs.remove(ch.url)
                _state.update { it.copy(epgMap = it.epgMap + (ch.url to emptyList())) }
            } finally {
                if (epgInFlight[requestKey] === coroutineContext[Job]) {
                    epgInFlight.remove(requestKey)
                }
            }
        }
        epgInFlight[requestKey] = job
        job.start()
    }

    // ---- Open Live, Movie Info, or Series ----
    fun open(c: Channel) {
        if (!isChannelAllowed(_state.value, c)) return
        if (c.section == Section.MOVIES) {
            val epoch = acceptedSourceEpoch
            val requestGen = invalidateMovieInfoRequest()
            _state.update {
                it.copy(
                    selectedMovie = c,
                    selectedMovieInfo = null,
                    loadingMovieInfo = true,
                )
            }
            val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    val info = repo.vodInfo(c.url)
                    if (acceptedSourceEpoch != epoch || movieInfoRequestGen != requestGen) return@launch
                    _state.update { s ->
                        if (acceptedSourceEpoch == epoch &&
                            movieInfoRequestGen == requestGen &&
                            s.selectedMovie?.url == c.url
                        ) {
                            s.copy(selectedMovieInfo = info, loadingMovieInfo = false)
                        } else {
                            s
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (acceptedSourceEpoch != epoch || movieInfoRequestGen != requestGen) return@launch
                    _state.update { s ->
                        if (acceptedSourceEpoch == epoch &&
                            movieInfoRequestGen == requestGen &&
                            s.selectedMovie?.url == c.url
                        ) {
                            s.copy(selectedMovieInfo = null, loadingMovieInfo = false)
                        } else {
                            s
                        }
                    }
                } finally {
                    if (movieInfoJob === coroutineContext[Job]) {
                        movieInfoJob = null
                    }
                }
            }
            movieInfoJob = job
            job.start()
            return
        }

        val id = c.seriesId
        if (id == null) {
            val updatedRecent = repo.recordRecent(PlaylistRepository.channelKey(c))
            fetchEpgIfNeeded(c)
            _state.update { it.copy(nowPlaying = c, nextEpisode = null, liveSession = null, recent = updatedRecent) }
            return
        }
        val epoch = acceptedSourceEpoch
        val requestGen = invalidateSeriesDetailsRequest()
        _state.update { it.copy(series = c, seriesInfo = null, episodes = null) }
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val details = repo.seriesDetails(id)
                if (acceptedSourceEpoch != epoch || seriesDetailsRequestGen != requestGen) return@launch
                _state.update { s ->
                    if (acceptedSourceEpoch == epoch &&
                        seriesDetailsRequestGen == requestGen &&
                        s.series?.seriesId == id
                    ) {
                        s.copy(seriesInfo = details.info, episodes = details.episodes)
                    } else {
                        s
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (acceptedSourceEpoch != epoch || seriesDetailsRequestGen != requestGen) return@launch
                _state.update { s ->
                    if (acceptedSourceEpoch == epoch &&
                        seriesDetailsRequestGen == requestGen &&
                        s.series?.seriesId == id
                    ) {
                        s.copy(episodes = emptyList())
                    } else {
                        s
                    }
                }
            } finally {
                if (seriesDetailsJob === coroutineContext[Job]) {
                    seriesDetailsJob = null
                }
            }
        }
        seriesDetailsJob = job
        job.start()
    }

    fun openLivePreview(channel: Channel, displayedChannels: List<Channel>, listTitle: String) {
        val currentState = _state.value
        if (channel.section != Section.LIVE || !isChannelAllowed(currentState, channel)) return
        val pool = resolveAllowedCatalogLivePool(currentState, displayedChannels)
        val target = findMatchingChannel(pool, channel) ?: return
        if (!isChannelAllowed(currentState, target)) return
        val updatedRecent = repo.recordRecent(PlaylistRepository.channelKey(target))
        fetchEpgIfNeeded(target)
        _state.update {
            it.copy(
                nowPlaying = target,
                nextEpisode = null,
                liveSession = LivePlaybackSession(
                    channels = pool,
                    listTitle = listTitle,
                    isFullscreen = false,
                ),
                recent = updatedRecent,
            )
        }
    }

    fun tuneLivePreview(channel: Channel) {
        val currentState = _state.value
        val session = currentState.liveSession ?: return
        val eligible = resolveAllowedCatalogLivePool(currentState, session.channels)
        if (eligible.isEmpty()) {
            _state.update { it.copy(nowPlaying = null, nextEpisode = null, liveSession = null) }
            return
        }
        val target = findMatchingChannel(eligible, channel) ?: return
        if (!isChannelAllowed(currentState, target)) return
        val isSameChannel = currentState.nowPlaying != null &&
            PlaylistRepository.channelKey(currentState.nowPlaying) == PlaylistRepository.channelKey(target)
        if (isSameChannel) {
            _state.update {
                it.copy(
                    nowPlaying = target,
                    liveSession = session.copy(channels = eligible),
                )
            }
            return
        }
        val updatedRecent = repo.recordRecent(PlaylistRepository.channelKey(target))
        fetchEpgIfNeeded(target)
        _state.update {
            it.copy(
                nowPlaying = target,
                nextEpisode = null,
                liveSession = session.copy(channels = eligible),
                recent = updatedRecent,
            )
        }
    }

    fun showLiveFullscreen(channel: Channel? = null) {
        val currentState = _state.value
        val session = currentState.liveSession ?: return
        val eligible = resolveAllowedCatalogLivePool(currentState, session.channels)
        if (eligible.isEmpty()) {
            _state.update { it.copy(nowPlaying = null, nextEpisode = null, liveSession = null) }
            return
        }
        val requested = channel ?: currentState.nowPlaying ?: return
        val target = findMatchingChannel(eligible, requested)
        if (target == null || !isChannelAllowed(currentState, target)) {
            val currentStillValid = currentState.nowPlaying?.let { findMatchingChannel(eligible, it) } != null
            if (!currentStillValid) {
                _state.update { it.copy(nowPlaying = null, nextEpisode = null, liveSession = null) }
            }
            return
        }
        val isSameChannel = currentState.nowPlaying != null &&
            PlaylistRepository.channelKey(currentState.nowPlaying) == PlaylistRepository.channelKey(target)
        if (isSameChannel) {
            _state.update {
                it.copy(
                    nowPlaying = target,
                    nextEpisode = null,
                    liveSession = session.copy(channels = eligible, isFullscreen = true),
                )
            }
            return
        }
        val updatedRecent = repo.recordRecent(PlaylistRepository.channelKey(target))
        fetchEpgIfNeeded(target)
        _state.update {
            it.copy(
                nowPlaying = target,
                nextEpisode = null,
                liveSession = session.copy(channels = eligible, isFullscreen = true),
                recent = updatedRecent,
            )
        }
    }

    fun backFromLive() {
        val currentState = _state.value
        val session = currentState.liveSession
        if (session == null || !session.isFullscreen) {
            stopPlaying()
            return
        }
        val eligible = resolveAllowedCatalogLivePool(currentState, session.channels)
        val current = currentState.nowPlaying
        val matchedCurrent = current?.let { findMatchingChannel(eligible, it) }
        if (eligible.isEmpty() || matchedCurrent == null || !isChannelAllowed(currentState, matchedCurrent)) {
            stopPlaying()
            return
        }
        _state.update {
            it.copy(
                nowPlaying = matchedCurrent,
                liveSession = session.copy(channels = eligible, isFullscreen = false),
            )
        }
    }

    fun playSelectedMovie() {
        val current = _state.value
        val movie = current.selectedMovie ?: return
        if (!isChannelAllowed(current, movie)) return
        invalidateMovieInfoRequest()
        val updatedRecent = repo.recordRecent(PlaylistRepository.channelKey(movie))
        _state.update {
            it.copy(
                nowPlaying = movie,
                liveSession = null,
                selectedMovie = null,
                selectedMovieInfo = null,
                loadingMovieInfo = false,
                nextEpisode = null,
                recent = updatedRecent,
            )
        }
    }

    fun closeMovieInfo() {
        invalidateMovieInfoRequest()
        _state.update { it.copy(selectedMovie = null, selectedMovieInfo = null, loadingMovieInfo = false) }
    }

    fun playEpisode(e: Episode) {
        val current = _state.value
        val s = current.series ?: return
        if (!isChannelAllowed(current, s)) return
        val title = "${s.name} – S${e.season}E${e.number}"
        val eps = current.episodes.orEmpty()
        val idx = eps.indexOfFirst { it.season == e.season && it.number == e.number && it.url == e.url }
        val nextEp = if (idx >= 0 && idx + 1 < eps.size) eps[idx + 1] else null
        val updatedSeriesMap = s.seriesId?.let { repo.recordSeriesEpisode(it, e.url) } ?: current.seriesLastEpisode
        val updatedRecent = repo.recordRecent(PlaylistRepository.channelKey(s))
        _state.update {
            it.copy(
                nowPlaying = s.copy(name = title, url = e.url, seriesId = null),
                liveSession = null,
                nextEpisode = nextEp,
                seriesLastEpisode = updatedSeriesMap,
                recent = updatedRecent,
            )
        }
    }

    fun playNextEpisode() {
        val next = _state.value.nextEpisode ?: return
        playEpisode(next)
    }

    fun switchChannel(delta: Int) {
        val currentState = _state.value
        val current = currentState.nowPlaying ?: return
        if (current.section != Section.LIVE) return
        val session = currentState.liveSession
        if (session != null) {
            val pool = resolveAllowedCatalogLivePool(currentState, session.channels)
            if (pool.isEmpty()) {
                _state.update { it.copy(nowPlaying = null, nextEpisode = null, liveSession = null) }
                return
            }
            val matchedCurrent = findMatchingChannel(pool, current)
            val idx = if (matchedCurrent != null) pool.indexOf(matchedCurrent) else -1
            if (idx == -1) {
                _state.update { it.copy(nowPlaying = null, nextEpisode = null, liveSession = null) }
                return
            }
            if (pool.size == 1) {
                _state.update {
                    it.copy(
                        nowPlaying = matchedCurrent,
                        liveSession = session.copy(channels = pool),
                    )
                }
                return
            }
            val nextIdx = ((idx + delta) % pool.size + pool.size) % pool.size
            val nextChannel = pool[nextIdx]
            if (!isChannelAllowed(currentState, nextChannel)) return
            val updatedRecent = repo.recordRecent(PlaylistRepository.channelKey(nextChannel))
            fetchEpgIfNeeded(nextChannel)
            _state.update {
                it.copy(
                    nowPlaying = nextChannel,
                    nextEpisode = null,
                    liveSession = session.copy(channels = pool),
                    recent = updatedRecent,
                )
            }
            return
        }
        val inGroup = currentState.channels.filter {
            it.section == Section.LIVE && it.group == current.group && isChannelAllowed(currentState, it)
        }
        val pool = if (inGroup.size > 1) {
            inGroup
        } else {
            currentState.channels.filter { it.section == Section.LIVE && isChannelAllowed(currentState, it) }
        }
        if (pool.isEmpty()) return
        val idx = pool.indexOfFirst { it.url == current.url && it.name == current.name }
        val nextIdx = if (idx == -1) 0 else ((idx + delta) % pool.size + pool.size) % pool.size
        val nextChannel = pool[nextIdx]
        if (!isChannelAllowed(currentState, nextChannel)) return
        val updatedRecent = repo.recordRecent(PlaylistRepository.channelKey(nextChannel))
        fetchEpgIfNeeded(nextChannel)
        _state.update { it.copy(nowPlaying = nextChannel, nextEpisode = null, recent = updatedRecent) }
    }

    fun stopPlaying() { _state.update { it.copy(nowPlaying = null, nextEpisode = null, liveSession = null) } }
    fun closeSeries() {
        invalidateSeriesDetailsRequest()
        _state.update { it.copy(series = null, seriesInfo = null, episodes = null) }
    }
    fun closePlaylist() {
        beginLoadRequest()
        invalidateMovieInfoRequest()
        invalidateSeriesDetailsRequest()
        acceptedSourceEpoch += 1L
        activeSource = null
        clearEpgRuntimeState()
        repo.detachClient()
        _state.update {
            it.copy(
                loading = false,
                autoLoginLoading = false,
                error = null,
                channels = emptyList(),
                selectedSection = null,
                settingsOpen = false,
                nowPlaying = null,
                nextEpisode = null,
                liveSession = null,
                series = null,
                seriesInfo = null,
                episodes = null,
                selectedMovie = null,
                selectedMovieInfo = null,
                loadingMovieInfo = false,
                epgMap = emptyMap(),
                unlockedCategoriesSession = emptySet(),
            )
        }
    }

    companion object {
        private const val FALLBACK_EPG_CACHE_TTL_MS = 5L * 60L * 1000L
        private const val MAX_EPG_CACHE_TTL_MS = 6L * 60L * 60L * 1000L
    }
}