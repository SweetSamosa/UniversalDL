package com.sweetsamosa.universaldl.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID

data class SearchResult(
    val id: String,
    val title: String,
    val subtitle: String,
    val thumbnail: String,
    val url: String,
    val source: String
)

data class SearchState(
    val query: String = "",
    val busy: Boolean = false,
    val results: List<SearchResult> = emptyList(),
    val error: String = ""
)

data class ClipState(
    val url: String = "",
    val info: MediaInfo? = null,
    val busy: Boolean = false,
    val status: String = "",
    val progress: Float = -1f,
    val startHours: Int = 0,
    val startMinutes: Int = 0,
    val startSeconds: Int = 0,
    val endHours: Int = 0,
    val endMinutes: Int = 0,
    val endSeconds: Int = 0,
    val maxHeight: Int = 1080,
    val isAudioOnly: Boolean = false,
    val videoFormat: String = "mp4"
)

data class UpdateInfo(
    val version: String,
    val url: String,
    val releaseNotes: String
)

enum class TaskStatus { QUEUED, DOWNLOADING, COMPLETED, FAILED, CANCELLED }

data class DownloadTask(
    val id: String = UUID.randomUUID().toString(),
    val url: String,
    val procId: String = "dl_${UUID.randomUUID().toString().take(8)}",
    val opts: Options,
    val title: String = "",
    val thumbnail: String? = null,
    val metadataLoaded: Boolean = false,
    val progress: Float = -1f,
    val statusText: String = "Queued",
    val state: TaskStatus = TaskStatus.QUEUED,
    val filesSaved: Int = 0
)

data class UiState(
    val url: String = "",
    val parsedUrls: List<String> = emptyList(),
    val info: MediaInfo? = null,
    val opts: Options = Options(),
    val applySelectedFormatToAll: Boolean = false,
    val status: String = "Starting engine…",
    val batchNotice: String = "",
    val autoDownloadCountdownSec: Int = 0,
    val progress: Float = -1f,   // 0..1 = determinate, <0 = indeterminate (while busy)
    val busy: Boolean = false,
    val fetching: Boolean = false,
    val ready: Boolean = false,
    val hasCookies: Boolean = false,
    val downloads: List<DownloadedItem> = emptyList(),
    val activeTasks: List<DownloadTask> = emptyList(),
    val currentTab: Int = 0, // 0 = Home, 1 = Search, 2 = Clip Cutter, 3 = Downloads, 4 = Settings
    val searchState: SearchState = SearchState(),
    val clipState: ClipState = ClipState(),
    val downloadCompletedEvent: Long = 0L,
    val engineStatus: String = "",
    val ytVersion: String = "",
    val gdlVersion: String = "",
    val isDownloadedForCurrentOpts: Boolean = false,
    val hasNewDownloads: Boolean = false,
    val isAmoledLyrics: Boolean = false,
    val outsideDownloadEnabled: Boolean = false,
    val defaultOutsideVideoFormat: String = "mp4",
    val defaultOutsideMaxHeight: Int = 1080,
    val defaultOutsideAudioFormat: String = "mp3",
    val updateInfo: UpdateInfo? = null,
    val showUpdateDialog: Boolean = false
)

/** Process-wide owner of all work, so downloads outlive the Activity (the foreground service keeps the process alive). */
object Manager {
    const val MAX_CONCURRENT_DOWNLOADS = 3
    const val MAX_LINKS_PER_BATCH = 10
    private const val PREFS_NAME = "universaldl_settings"
    private const val KEY_AMOLED = "amoled_lyrics"
    private const val KEY_OUTSIDE_ENABLED = "outside_download_enabled"
    private const val KEY_OUTSIDE_VIDEO_FMT = "outside_video_format"
    private const val KEY_OUTSIDE_MAX_HEIGHT = "outside_max_height"
    private const val KEY_OUTSIDE_AUDIO_FMT = "outside_audio_format"

    val ui = MutableStateFlow(UiState())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private const val PROC = "dl"
    private var app: Context? = null
    private var fetchJob: Job? = null
    private var autoDownloadJob: Job? = null
    private val downloadSemaphore = Semaphore(MAX_CONCURRENT_DOWNLOADS)
    private val metadataSemaphore = Semaphore(2)
    private var readySignal = CompletableDeferred<Boolean>()
    private val taskJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()
    private val taskCancelledIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun edit(f: UiState.() -> UiState) = ui.update { it.f() }
    private fun msg(e: Throwable): String {
        val text = e.message ?: e.toString()
        if (text.contains("Sign in to confirm", ignoreCase = true) ||
            text.contains("confirm you're not a bot", ignoreCase = true) ||
            (text.contains("bot", ignoreCase = true) && text.contains("sign in", ignoreCase = true))) {
            return "YouTube bot check triggered. Please import cookies.txt in Settings or Update Engines."
        }
        if (text.contains("login", ignoreCase = true) || text.contains("redirected to login", ignoreCase = true) || text.contains("302", ignoreCase = true)) {
            return "Instagram requires login for this private post. Please import cookies.txt in Settings."
        }
        if (text.contains("cannot parse data", ignoreCase = true) || text.contains("unable to extract", ignoreCase = true)) {
            return "Engine could not parse this link. Please tap 'Update Engines' in Settings or check if post is private."
        }
        if (text.contains("Unsupported URL", ignoreCase = true)) {
            return "Could not extract media format from this link. Try selecting Audio or Image format, or check if link is valid."
        }
        val errLine = text.lines().firstOrNull { it.contains("ERROR:", ignoreCase = true) }
            ?: text.lines().lastOrNull { it.isNotBlank() }
            ?: e.javaClass.simpleName
        return errLine.removePrefix("ERROR:").trim()
    }
    private fun cookieFile(ctx: Context) = File(ctx.filesDir, "cookies.txt")
    private fun cookies(ctx: Context) = cookieFile(ctx).takeIf { it.length() > 0 }

    fun init(ctx: Context) {
        if (app != null) {
            refreshDownloads()
            return
        }
        val a = ctx.applicationContext
        app = a
        val prefs = a.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedAmoled = prefs.getBoolean(KEY_AMOLED, false)
        val savedOutside = prefs.getBoolean(KEY_OUTSIDE_ENABLED, false)
        val savedVidFmt = prefs.getString(KEY_OUTSIDE_VIDEO_FMT, "mp4") ?: "mp4"
        val savedMaxHeight = prefs.getInt(KEY_OUTSIDE_MAX_HEIGHT, 1080)
        val savedAudFmt = prefs.getString(KEY_OUTSIDE_AUDIO_FMT, "mp3") ?: "mp3"

        edit {
            copy(
                hasCookies = cookies(a) != null,
                isAmoledLyrics = savedAmoled,
                outsideDownloadEnabled = savedOutside,
                defaultOutsideVideoFormat = savedVidFmt,
                defaultOutsideMaxHeight = savedMaxHeight,
                defaultOutsideAudioFormat = savedAudFmt
            )
        }

        if (savedOutside) {
            runCatching { OutsideDownloadService.start(a) }
        }

        checkAppUpdate(a)

        scope.launch {
            try {
                Downloader.sanitizePythonEnv()
                YoutubeDL.getInstance().init(a)
                FFmpeg.getInstance().init(a)
                val ytVer = Downloader.version(a) ?: "Installed"
                val gdlVer = runCatching { Gallery.version(a) }.getOrDefault("Installed")
                edit { copy(ready = true, status = "Ready", ytVersion = ytVer, gdlVersion = gdlVer) }
                if (!readySignal.isCompleted) readySignal.complete(true)
                runCatching { Downloader.updateEngine(a) }
                runCatching {
                    Gallery.update(a)
                    val newGdlVer = runCatching { Gallery.version(a) }.getOrDefault("")
                    if (newGdlVer.isNotBlank()) edit { copy(gdlVersion = newGdlVer) }
                }
            } catch (e: Exception) {
                edit { copy(status = "Engine failed: ${msg(e)}") }
                if (!readySignal.isCompleted) readySignal.complete(false)
            }
            refreshDownloads()
        }
    }

    fun setTab(tab: Int) = edit {
        copy(
            currentTab = tab,
            hasNewDownloads = if (tab == 3) false else hasNewDownloads
        )
    }

    fun toggleAmoledLyrics() {
        val valNew = !ui.value.isAmoledLyrics
        edit { copy(isAmoledLyrics = valNew) }
        app?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)?.edit()?.putBoolean(KEY_AMOLED, valNew)?.apply()
    }

    fun setOutsideDownloadEnabled(ctx: Context, enabled: Boolean) {
        val a = ctx.applicationContext
        app = app ?: a
        edit { copy(outsideDownloadEnabled = enabled) }
        a.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_OUTSIDE_ENABLED, enabled)
            .apply()
        if (enabled) {
            runCatching { OutsideDownloadService.start(a) }
        } else {
            runCatching { OutsideDownloadService.stop(a) }
        }
    }

    fun setDefaultOutsideFormat(
        videoFormat: String = ui.value.defaultOutsideVideoFormat,
        maxHeight: Int = ui.value.defaultOutsideMaxHeight,
        audioFormat: String = ui.value.defaultOutsideAudioFormat
    ) {
        edit {
            copy(
                defaultOutsideVideoFormat = videoFormat,
                defaultOutsideMaxHeight = maxHeight,
                defaultOutsideAudioFormat = audioFormat
            )
        }
        app?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)?.edit()
            ?.putString(KEY_OUTSIDE_VIDEO_FMT, videoFormat)
            ?.putInt(KEY_OUTSIDE_MAX_HEIGHT, maxHeight)
            ?.putString(KEY_OUTSIDE_AUDIO_FMT, audioFormat)
            ?.apply()
    }

    fun defaultOptionsFor(kind: Kind): Options {
        val s = ui.value
        return Options(
            kind = kind,
            videoFormat = s.defaultOutsideVideoFormat,
            maxHeight = s.defaultOutsideMaxHeight,
            audioFormat = s.defaultOutsideAudioFormat
        )
    }

    fun formatSummary(opts: Options): String = when (opts.kind) {
        Kind.VIDEO -> {
            val res = when {
                opts.maxHeight <= 0 -> "Best"
                opts.maxHeight >= 2160 -> "4K (${opts.maxHeight}p)"
                opts.maxHeight >= 1440 -> "2K (${opts.maxHeight}p)"
                else -> "${opts.maxHeight}p"
            }
            "VIDEO • ${opts.videoFormat.uppercase()} • $res"
        }
        Kind.AUDIO -> "AUDIO • ${opts.audioFormat.uppercase()}"
        Kind.GIF -> "GIF • 480p 12fps"
        Kind.IMAGE -> "IMAGE • Original"
    }

    fun setUrl(u: String, fromPasteOrShare: Boolean = false) {
        val rawExtracted = LinkDetector.extractUrls(u)
        val wasTrimmed = rawExtracted.size > MAX_LINKS_PER_BATCH
        val extracted = rawExtracted.take(MAX_LINKS_PER_BATCH)
        val notice = if (wasTrimmed) "Limit is $MAX_LINKS_PER_BATCH links at a time — kept first $MAX_LINKS_PER_BATCH" else ""

        if (extracted.isEmpty()) {
            fetchJob?.cancel()
            autoDownloadJob?.cancel()
            edit {
                copy(
                    url = u,
                    parsedUrls = emptyList(),
                    info = null,
                    batchNotice = "",
                    autoDownloadCountdownSec = 0,
                    isDownloadedForCurrentOpts = false
                )
            }
            return
        }

        if (extracted.size > 1) {
            fetchJob?.cancel()
            val displayText = if (wasTrimmed) extracted.joinToString("\n") else u
            edit {
                copy(
                    url = displayText,
                    parsedUrls = extracted,
                    info = null,
                    batchNotice = notice,
                    isDownloadedForCurrentOpts = false,
                    status = if (activeTasks.any { it.state == TaskStatus.DOWNLOADING || it.state == TaskStatus.QUEUED }) status else "${extracted.size} / $MAX_LINKS_PER_BATCH links ready"
                )
            }
            scheduleAutoDownload()
            return
        }

        val single = extracted.first()
        val detectedKind = LinkDetector.detect(single)
        val displayUrl = if (u.contains('\n') && !wasTrimmed) u else single
        edit {
            copy(
                url = displayUrl,
                parsedUrls = listOf(single),
                info = null,
                batchNotice = notice,
                isDownloadedForCurrentOpts = false,
                opts = if (applySelectedFormatToAll) opts else opts.copy(kind = detectedKind)
            )
        }

        fetchJob?.cancel()
        fetchJob = scope.launch {
            delay(400) // Debounce auto-fetch when typing
            val resolved = LinkDetector.resolveRedirects(single)
            val newKind = LinkDetector.detect(resolved)
            edit {
                if (parsedUrls.size == 1 && parsedUrls.first() == single) {
                    copy(
                        url = if (url.contains('\n')) url else resolved,
                        parsedUrls = listOf(resolved),
                        opts = if (applySelectedFormatToAll) opts else opts.copy(kind = newKind)
                    )
                } else this
            }
            fetchInternal(resolved)
        }

        val looksComplete = fromPasteOrShare ||
            LinkDetector.detectOutsideMediaKind(single) != null ||
            single.substringAfter("://").contains('/')
        if (looksComplete) {
            scheduleAutoDownload()
        }
    }

    fun appendUrls(rawText: String) {
        val incoming = LinkDetector.extractUrls(rawText)
        if (incoming.isEmpty()) {
            if (ui.value.url.isBlank()) setUrl(rawText, fromPasteOrShare = true)
            return
        }
        val combined = (ui.value.parsedUrls + incoming).distinct()
        val wasTrimmed = combined.size > MAX_LINKS_PER_BATCH
        val capped = combined.take(MAX_LINKS_PER_BATCH)
        setUrl(capped.joinToString("\n"), fromPasteOrShare = true)
        if (wasTrimmed) {
            edit { copy(batchNotice = "Limit is $MAX_LINKS_PER_BATCH links at a time — kept first $MAX_LINKS_PER_BATCH") }
        }
    }

    fun removeUrl(urlToRemove: String) {
        val remaining = ui.value.parsedUrls.filterNot { it == urlToRemove }
        setUrl(remaining.joinToString("\n"), fromPasteOrShare = false)
    }

    fun setOpts(o: Options) {
        edit { copy(opts = o, applySelectedFormatToAll = true, isDownloadedForCurrentOpts = false) }
        if (ui.value.parsedUrls.isNotEmpty()) {
            scheduleAutoDownload()
        }
    }

    fun useAutoFormat() {
        edit { copy(applySelectedFormatToAll = false) }
        if (ui.value.parsedUrls.size == 1) {
            val detected = LinkDetector.detect(ui.value.parsedUrls.first())
            edit { copy(opts = opts.copy(kind = detected)) }
        }
        if (ui.value.parsedUrls.isNotEmpty()) {
            scheduleAutoDownload()
        }
    }

    fun cancelAutoDownload() {
        autoDownloadJob?.cancel()
        edit {
            val hasRunning = activeTasks.any { it.state == TaskStatus.QUEUED || it.state == TaskStatus.DOWNLOADING }
            copy(
                autoDownloadCountdownSec = 0,
                status = if (hasRunning) status else "${parsedUrls.size} link(s) paused — tap Download when ready"
            )
        }
    }

    private fun scheduleAutoDownload() {
        autoDownloadJob?.cancel()
        val count = ui.value.parsedUrls.size
        if (count == 0) {
            edit { copy(autoDownloadCountdownSec = 0) }
            return
        }
        autoDownloadJob = scope.launch {
            for (sec in 2 downTo 1) {
                if (ui.value.parsedUrls.isEmpty()) return@launch
                edit { copy(autoDownloadCountdownSec = sec) }
                delay(1000)
            }
            edit { copy(autoDownloadCountdownSec = 0) }
            if (ui.value.parsedUrls.isNotEmpty()) {
                download()
            }
        }
    }

    fun cancelFetch() {
        fetchJob?.cancel()
        fetchJob = null
        autoDownloadJob?.cancel()
        autoDownloadJob = null
        edit {
            val hasRunning = activeTasks.any { it.state == TaskStatus.QUEUED || it.state == TaskStatus.DOWNLOADING }
            copy(
                fetching = false,
                autoDownloadCountdownSec = 0,
                status = if (hasRunning) status else "Cancelled"
            )
        }
    }

    fun fetch() {
        val u = ui.value.parsedUrls.firstOrNull() ?: ui.value.url.trim()
        if (u.isBlank()) return
        fetchJob?.cancel()
        fetchJob = scope.launch { fetchInternal(u) }
    }

    private fun fetchInternal(url: String) {
        val a = app ?: return
        if (ui.value.fetching || url.isBlank()) return
        edit {
            val hasRunning = activeTasks.any { it.state == TaskStatus.QUEUED || it.state == TaskStatus.DOWNLOADING }
            copy(fetching = true, status = if (hasRunning) status else "Fetching info…")
        }
        try {
            val i = Downloader.info(url, cookies(a))
            edit {
                val hasRunning = activeTasks.any { it.state == TaskStatus.QUEUED || it.state == TaskStatus.DOWNLOADING }
                copy(info = i, status = if (hasRunning) status else "Ready")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val m = msg(e)
            edit {
                val hasRunning = activeTasks.any { it.state == TaskStatus.QUEUED || it.state == TaskStatus.DOWNLOADING }
                copy(
                    info = MediaInfo("", "", null, 0),
                    status = if (hasRunning) status else "No preview ($m). Downloading directly…"
                )
            }
        } finally {
            edit { copy(fetching = false) }
        }
    }

    fun download() {
        val ctx = app ?: return
        autoDownloadJob?.cancel()
        fetchJob?.cancel()
        val st = ui.value
        val urls = st.parsedUrls.ifEmpty {
            val single = st.url.trim()
            if (single.isBlank()) emptyList() else LinkDetector.extractUrls(single).ifEmpty { listOf(single) }
        }.take(MAX_LINKS_PER_BATCH)
        if (urls.isEmpty()) return

        val prefillInfo = mutableMapOf<String, MediaInfo>()
        if (urls.size == 1 && st.info != null) {
            val validTitle = st.info.title.takeIf { it.isNotBlank() && !it.startsWith("http", ignoreCase = true) }
            if (validTitle != null || st.info.thumbnail != null) {
                prefillInfo[LinkDetector.normalizeUrl(urls.first())] = st.info
            }
        }

        val items = if (st.applySelectedFormatToAll || urls.size == 1) {
            urls.map { it to st.opts }
        } else {
            urls.map { link ->
                val detected = LinkDetector.detect(link)
                link to st.opts.copy(kind = detected)
            }
        }

        // Clear the link bar so the user can immediately paste the next batch of up to 10 links.
        edit {
            copy(
                url = "",
                parsedUrls = emptyList(),
                info = null,
                fetching = false,
                batchNotice = "",
                autoDownloadCountdownSec = 0
            )
        }
        enqueueDownloads(ctx, items, prefillInfo)
    }

    fun downloadAllAs(kind: Kind) {
        val ctx = app ?: return
        val st = ui.value
        val urls = st.parsedUrls.ifEmpty { return }
        enqueueDownloads(ctx, urls.map { it to st.opts.copy(kind = kind) })
    }

    fun enqueueDownloads(
        ctx: Context,
        items: List<Pair<String, Options>>,
        prefillInfo: Map<String, MediaInfo> = emptyMap()
    ) {
        val a = ctx.applicationContext
        if (app == null) init(a)
        if (items.isEmpty()) return

        val newTasks = items.map { (url, opts) ->
            val norm = LinkDetector.normalizeUrl(url)
            val cached = prefillInfo[norm]
            val cachedTitle = cached?.title?.takeIf { it.isNotBlank() && !it.startsWith("http", ignoreCase = true) }.orEmpty()
            DownloadTask(
                url = norm,
                opts = opts,
                title = cachedTitle,
                thumbnail = cached?.thumbnail,
                metadataLoaded = cachedTitle.isNotBlank() && cached?.thumbnail != null,
                statusText = "Queued…"
            )
        }

        edit {
            val updated = activeTasks + newTasks
            val activeCount = updated.count { it.state == TaskStatus.QUEUED || it.state == TaskStatus.DOWNLOADING }
            copy(
                activeTasks = updated,
                busy = true,
                progress = if (activeCount == 1) 0f else progress,
                status = if (newTasks.size == 1) "Starting…" else "Queued ${newTasks.size} downloads ($activeCount active)…"
            )
        }
        runCatching { a.startForegroundService(Intent(a, DownloadService::class.java)) }

        newTasks.forEach { task ->
            if (!task.metadataLoaded) {
                fetchTaskMetadata(a, task)
            }
            launchTask(a, task)
        }
    }

    private fun fetchTaskMetadata(ctx: Context, task: DownloadTask) {
        scope.launch {
            if (!ui.value.ready) {
                runCatching { readySignal.await() }
            }
            if (task.id in taskCancelledIds) return@launch
            val fetched = runCatching {
                metadataSemaphore.withPermit {
                    if (task.id in taskCancelledIds) return@withPermit null
                    Downloader.info(task.url, cookies(ctx))
                }
            }.getOrNull()

            val cleanTitle = fetched?.title
                ?.trim()
                ?.takeIf { it.isNotBlank() && !it.startsWith("http://", ignoreCase = true) && !it.startsWith("https://", ignoreCase = true) }
                .orEmpty()
            updateTask(task.id) { current ->
                current.copy(
                    title = cleanTitle.ifBlank { current.title },
                    thumbnail = fetched?.thumbnail ?: current.thumbnail,
                    metadataLoaded = true
                )
            }
        }
    }

    private fun launchTask(ctx: Context, task: DownloadTask) {
        taskCancelledIds.remove(task.id)
        val job = scope.launch {
            if (!ui.value.ready) {
                updateTask(task.id) { it.copy(statusText = "Waiting for engine…") }
                runCatching { readySignal.await() }
            }
            if (task.id in taskCancelledIds) {
                updateTask(task.id) { it.copy(state = TaskStatus.CANCELLED, statusText = "Cancelled", progress = -1f) }
                syncAggregateStatus()
                return@launch
            }

            try {
                downloadSemaphore.withPermit {
                    if (task.id in taskCancelledIds) {
                        updateTask(task.id) { it.copy(state = TaskStatus.CANCELLED, statusText = "Cancelled", progress = -1f) }
                        return@withPermit
                    }

                    updateTask(task.id) {
                        it.copy(state = TaskStatus.DOWNLOADING, progress = 0f, statusText = "Starting…")
                    }
                    syncAggregateStatus()

                    val n = Downloader.download(ctx, task.url, task.opts, task.procId, cookies(ctx)) { p, text ->
                        updateTask(task.id) { it.copy(progress = p, statusText = text) }
                        syncAggregateStatus()
                    }

                    if (n > 0) {
                        updateTask(task.id) {
                            it.copy(
                                state = TaskStatus.COMPLETED,
                                progress = 1f,
                                filesSaved = n,
                                statusText = "Saved $n file(s)"
                            )
                        }
                        edit {
                            copy(
                                isDownloadedForCurrentOpts = if (parsedUrls.size <= 1 && url.contains(task.url)) true else isDownloadedForCurrentOpts,
                                hasNewDownloads = if (currentTab != 3) true else hasNewDownloads,
                                downloadCompletedEvent = System.currentTimeMillis()
                            )
                        }
                        refreshDownloads()
                    } else {
                        updateTask(task.id) {
                            it.copy(
                                state = TaskStatus.FAILED,
                                progress = -1f,
                                statusText = "Nothing was downloaded"
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                val cancelledNow = task.id in taskCancelledIds || Downloader.isCancelled(task.procId)
                updateTask(task.id) {
                    it.copy(
                        state = if (cancelledNow) TaskStatus.CANCELLED else TaskStatus.FAILED,
                        progress = -1f,
                        statusText = if (cancelledNow) "Cancelled" else msg(e)
                    )
                }
            } finally {
                taskJobs.remove(task.id)
                syncAggregateStatus()
            }
        }
        taskJobs[task.id] = job
    }

    private fun updateTask(taskId: String, f: (DownloadTask) -> DownloadTask) {
        edit {
            copy(activeTasks = activeTasks.map { if (it.id == taskId) f(it) else it })
        }
    }

    private fun syncAggregateStatus() {
        edit {
            val running = activeTasks.filter { it.state == TaskStatus.DOWNLOADING || it.state == TaskStatus.QUEUED }
            if (running.isNotEmpty()) {
                val avgProgress = running.mapNotNull { t -> t.progress.takeIf { it >= 0f } }
                    .takeIf { it.isNotEmpty() }
                    ?.average()?.toFloat() ?: -1f
                val text = if (running.size == 1) {
                    running.first().statusText
                } else {
                    val downloadingNow = running.count { it.state == TaskStatus.DOWNLOADING }
                    val done = activeTasks.count { it.state == TaskStatus.COMPLETED }
                    "Downloading $downloadingNow active • ${running.size} left" + (if (done > 0) " • $done done" else "")
                }
                copy(busy = true, progress = avgProgress, status = text)
            } else {
                val saved = activeTasks.sumOf { if (it.state == TaskStatus.COMPLETED) it.filesSaved else 0 }
                val failed = activeTasks.count { it.state == TaskStatus.FAILED }
                val summary = when {
                    activeTasks.isEmpty() -> status
                    saved > 0 && failed > 0 -> "Saved $saved file(s), $failed failed"
                    saved > 0 -> "Saved $saved file(s) to Downloads"
                    failed > 0 -> "Failed ($failed item(s))"
                    else -> "Cancelled"
                }
                copy(busy = false, progress = -1f, status = summary)
            }
        }
    }

    fun cancelTask(taskId: String) {
        taskCancelledIds.add(taskId)
        val task = ui.value.activeTasks.firstOrNull { it.id == taskId } ?: return
        val anyOtherImageDownloading = ui.value.activeTasks.any {
            it.id != taskId && it.state == TaskStatus.DOWNLOADING && it.opts.kind == Kind.IMAGE
        }
        Downloader.cancel(task.procId, cancelGallery = !anyOtherImageDownloading)
        taskJobs.remove(taskId)?.cancel()
        updateTask(taskId) { it.copy(state = TaskStatus.CANCELLED, statusText = "Cancelled", progress = -1f) }
        syncAggregateStatus()
    }

    fun cancelAllTasks() {
        val active = ui.value.activeTasks.filter { it.state == TaskStatus.QUEUED || it.state == TaskStatus.DOWNLOADING }
        active.forEach { taskCancelledIds.add(it.id) }
        Downloader.cancelAll(active.map { it.procId })
        active.forEach { taskJobs.remove(it.id)?.cancel() }
        edit {
            copy(
                activeTasks = activeTasks.map { t ->
                    if (t.state == TaskStatus.QUEUED || t.state == TaskStatus.DOWNLOADING) {
                        t.copy(state = TaskStatus.CANCELLED, statusText = "Cancelled", progress = -1f)
                    } else t
                }
            )
        }
        syncAggregateStatus()
    }

    fun retryTask(taskId: String) {
        val a = app ?: return
        val task = ui.value.activeTasks.firstOrNull { it.id == taskId } ?: return
        val retryItem = task.copy(
            procId = "dl_${UUID.randomUUID().toString().take(8)}",
            state = TaskStatus.QUEUED,
            progress = -1f,
            statusText = "Queued…",
            filesSaved = 0
        )
        updateTask(taskId) { retryItem }
        edit { copy(busy = true) }
        runCatching { a.startForegroundService(Intent(a, DownloadService::class.java)) }
        launchTask(a, retryItem)
    }

    fun removeTask(taskId: String) {
        val task = ui.value.activeTasks.firstOrNull { it.id == taskId }
        if (task != null && (task.state == TaskStatus.QUEUED || task.state == TaskStatus.DOWNLOADING)) {
            cancelTask(taskId)
        }
        edit { copy(activeTasks = activeTasks.filterNot { it.id == taskId }) }
        syncAggregateStatus()
    }

    fun clearFinishedTasks() {
        edit {
            copy(activeTasks = activeTasks.filter { it.state == TaskStatus.QUEUED || it.state == TaskStatus.DOWNLOADING })
        }
    }

    fun refreshDownloads() {
        val a = app ?: return
        scope.launch {
            val list = DownloadHistory.load(a)
            edit {
                copy(
                    downloads = list,
                    hasNewDownloads = if (list.size > downloads.size && currentTab != 3) true else hasNewDownloads
                )
            }
        }
    }

    private var clipFetchJob: Job? = null

    fun setClipUrl(u: String) {
        val trimmed = u.trim()
        val normalized = LinkDetector.normalizeUrl(trimmed)
        edit {
            copy(clipState = clipState.copy(url = normalized, info = null, status = ""))
        }
        if (normalized.startsWith("http://", ignoreCase = true) || normalized.startsWith("https://", ignoreCase = true)) {
            clipFetchJob?.cancel()
            clipFetchJob = scope.launch {
                delay(400)
                val resolved = LinkDetector.resolveRedirects(normalized)
                edit { copy(clipState = clipState.copy(url = resolved)) }
                fetchClipInfoInternal(resolved)
            }
        }
    }

    fun fetchClipInfo() {
        val u = ui.value.clipState.url.trim()
        if (u.isNotBlank()) {
            clipFetchJob?.cancel()
            clipFetchJob = scope.launch { fetchClipInfoInternal(u) }
        }
    }

    private fun fetchClipInfoInternal(url: String) {
        val a = app ?: return
        if (ui.value.clipState.busy || url.isBlank()) return
        edit { copy(clipState = clipState.copy(busy = true, progress = -1f, status = "Fetching video info…")) }
        try {
            val i = Downloader.info(url, cookies(a))
            val totalSec = i.seconds
            val h = totalSec / 3600
            val m = (totalSec % 3600) / 60
            val s = totalSec % 60
            edit {
                copy(
                    clipState = clipState.copy(
                        info = i,
                        status = "Video loaded",
                        endHours = if (clipState.endHours == 0 && clipState.endMinutes == 0 && clipState.endSeconds == 0) h else clipState.endHours,
                        endMinutes = if (clipState.endHours == 0 && clipState.endMinutes == 0 && clipState.endSeconds == 0) m else clipState.endMinutes,
                        endSeconds = if (clipState.endHours == 0 && clipState.endMinutes == 0 && clipState.endSeconds == 0) s else clipState.endSeconds
                    )
                )
            }
        } catch (e: Exception) {
            edit { copy(clipState = clipState.copy(status = "Could not fetch preview: ${msg(e)}")) }
        } finally {
            edit { copy(clipState = clipState.copy(busy = false)) }
        }
    }

    fun updateClipState(f: ClipState.() -> ClipState) {
        edit { copy(clipState = clipState.f()) }
    }

    fun downloadClip() {
        val ctx = app ?: return
        val cs = ui.value.clipState
        val urlToDl = cs.url.trim()
        if (urlToDl.isBlank()) return

        val startTotal = cs.startHours * 3600 + cs.startMinutes * 60 + cs.startSeconds
        val endTotal = cs.endHours * 3600 + cs.endMinutes * 60 + cs.endSeconds

        if (endTotal <= startTotal) {
            edit { copy(clipState = clipState.copy(status = "End timestamp must be greater than start timestamp.")) }
            return
        }

        val startStr = String.format(java.util.Locale.US, "%02d:%02d:%02d", cs.startHours, cs.startMinutes, cs.startSeconds)
        val endStr = String.format(java.util.Locale.US, "%02d:%02d:%02d", cs.endHours, cs.endMinutes, cs.endSeconds)

        val opts = Options(
            kind = if (cs.isAudioOnly) Kind.AUDIO else Kind.VIDEO,
            videoFormat = cs.videoFormat,
            maxHeight = cs.maxHeight,
            audioFormat = "mp3",
            clipStart = startStr,
            clipEnd = endStr
        )

        edit { copy(clipState = clipState.copy(busy = true, progress = 0f, status = "Trimming clip ($startStr -> $endStr)…")) }
        runCatching { ctx.startForegroundService(Intent(ctx, DownloadService::class.java)) }

        scope.launch {
            try {
                val n = Downloader.download(ctx, urlToDl, opts, PROC, cookies(ctx)) { p, text ->
                    edit { copy(clipState = clipState.copy(progress = p, status = text)) }
                }
                val finalStatus = if (n > 0) "✂️ Clip saved successfully to Downloads!" else "Nothing was downloaded"
                edit {
                    copy(
                        clipState = clipState.copy(status = finalStatus),
                        hasNewDownloads = if (n > 0 && currentTab != 2) true else hasNewDownloads,
                        downloadCompletedEvent = if (n > 0) System.currentTimeMillis() else downloadCompletedEvent
                    )
                }
                refreshDownloads()
            } catch (e: Exception) {
                val m = if (Downloader.cancelled) "Cancelled" else "Clip failed: ${msg(e)}"
                edit { copy(clipState = clipState.copy(status = m)) }
            } finally {
                edit { copy(clipState = clipState.copy(busy = false, progress = -1f)) }
            }
        }
    }

    fun cancelClip() = Downloader.cancel(PROC)

    fun cancel() = cancelAllTasks()

    fun updateEngine() {
        val a = app ?: return
        scope.launch {
            edit { copy(busy = true, progress = -1f, engineStatus = "Updating yt-dlp…") }
            val ytRes = try {
                val status = Downloader.updateEngine(a)
                val newVer = Downloader.version(a) ?: ""
                if (newVer.isNotBlank()) edit { copy(ytVersion = newVer) }
                "yt-dlp: ${status?.name ?: "DONE"}"
            } catch (e: Exception) {
                "yt-dlp update failed: ${msg(e)}"
            }

            edit { copy(engineStatus = "$ytRes\nUpdating gallery-dl…") }
            val gdRes = try {
                val res = Gallery.update(a)
                val newVer = runCatching { Gallery.version(a) }.getOrDefault("")
                if (newVer.isNotBlank()) edit { copy(gdlVersion = newVer) }
                res
            } catch (e: Exception) {
                "gallery-dl update failed: ${msg(e)}"
            }

            val finalMsg = "Update Completed:\n• $ytRes\n• $gdRes"
            edit { copy(busy = false, engineStatus = finalMsg) }
        }
    }

    /** cookies.txt (Netscape format) from a logged-in browser: unlocks private/age-gated posts. */
    fun importCookies(ctx: Context, uri: Uri) {
        scope.launch {
            try {
                ctx.contentResolver.openInputStream(uri)?.use { i -> cookieFile(ctx).outputStream().use { i.copyTo(it) } }
                edit { copy(hasCookies = cookies(ctx) != null, status = "Cookies imported") }
            } catch (e: Exception) {
                edit { copy(status = "Cookie import failed: ${msg(e)}") }
            }
        }
    }

    fun clearCookies(ctx: Context) {
        cookieFile(ctx).delete()
        edit { copy(hasCookies = false, status = "Cookies removed") }
    }

    fun setSearchQuery(q: String) {
        edit { copy(searchState = searchState.copy(query = q)) }
    }

    fun performSearch() {
        val q = ui.value.searchState.query.trim()
        if (q.isBlank() || ui.value.searchState.busy) return
        
        edit { copy(searchState = searchState.copy(busy = true, error = "", results = emptyList())) }
        
        scope.launch(Dispatchers.IO) {
            try {
                val saavnDeferred = async { runCatching { fetchSaavn(q) }.getOrDefault(emptyList()) }
                val ytDeferred = async { runCatching { fetchYtMusic(q) }.getOrDefault(emptyList()) }
                
                val saavn = saavnDeferred.await()
                val yt = ytDeferred.await()
                
                val combined = mutableListOf<SearchResult>()
                val maxLen = maxOf(saavn.size, yt.size)
                for (i in 0 until maxLen) {
                    if (i < saavn.size) combined.add(saavn[i])
                    if (i < yt.size) combined.add(yt[i])
                }
                
                if (combined.isEmpty()) {
                    edit { copy(searchState = searchState.copy(busy = false, error = "No results found.")) }
                } else {
                    edit { copy(searchState = searchState.copy(busy = false, results = combined)) }
                }
            } catch (e: Exception) {
                edit { copy(searchState = searchState.copy(busy = false, error = "Search failed: ${e.message ?: "Unknown"}")) }
            }
        }
    }

    private fun fetchSaavn(query: String): List<SearchResult> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "https://www.jiosaavn.com/api.php?__call=search.getResults&_format=json&_marker=0&api_version=4&ctx=web6dot0&q=$encoded&n=20&p=1"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            setRequestProperty("User-Agent", "Mozilla/5.0")
            connectTimeout = 10000
            readTimeout = 10000
        }
        val jsonStr = conn.inputStream.bufferedReader().use { it.readText() }
        val obj = JSONObject(jsonStr)
        val results = obj.optJSONArray("results") ?: return emptyList()
        
        val list = mutableListOf<SearchResult>()
        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val id = item.optString("id")
            val title = unescapeHtml(item.optString("title"))
            val subtitle = unescapeHtml(item.optString("subtitle"))
            val image = item.optString("image").replace("150x150", "500x500")
            val permaUrl = item.optString("perma_url")
            if (permaUrl.isNotBlank()) {
                list.add(SearchResult(id, title, subtitle, image, permaUrl, "JioSaavn"))
            }
        }
        return list
    }

    private fun fetchYtMusic(query: String): List<SearchResult> {
        val list = mutableListOf<SearchResult>()
        runCatching {
            val py = com.chaquo.python.Python.getInstance()
            val module = py.getModule("ytmusic")
            val jsonStr = module.callAttr("search", query).toString()
            
            val arr = org.json.JSONArray(jsonStr)
            for (i in 0 until arr.length()) {
                val item = arr.getJSONObject(i)
                val id = item.optString("id")
                val title = item.optString("title")
                val subtitle = item.optString("subtitle")
                val thumb = item.optString("thumbnail")
                val url = item.optString("url")
                if (url.isNotBlank()) {
                    list.add(SearchResult(id, title, subtitle, thumb, url, "YT Music"))
                }
            }
        }.onFailure {
            // Fallback to iTunes if python script fails or Chaquopy isn't loaded
            return fetchITunes(query)
        }
        return list
    }

    private fun fetchITunes(query: String): List<SearchResult> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "https://itunes.apple.com/search?term=$encoded&entity=song&limit=15"
        val conn = runCatching {
            (URL(url).openConnection() as HttpURLConnection).apply {
                setRequestProperty("User-Agent", "Mozilla/5.0")
                connectTimeout = 8000
                readTimeout = 8000
            }
        }.getOrNull() ?: return emptyList()

        val jsonStr = runCatching {
            if (conn.responseCode == 200) conn.inputStream.bufferedReader().use { it.readText() } else ""
        }.getOrDefault("")
        conn.disconnect()
        if (jsonStr.isBlank()) return emptyList()

        val obj = runCatching { JSONObject(jsonStr) }.getOrNull() ?: return emptyList()
        val results = obj.optJSONArray("results") ?: return emptyList()
        
        val list = mutableListOf<SearchResult>()
        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val trackName = unescapeHtml(item.optString("trackName"))
            val artistName = unescapeHtml(item.optString("artistName"))
            var thumb = item.optString("artworkUrl100")
            if (thumb.isNotBlank()) thumb = thumb.replace("100x100bb", "500x500bb")
            val trackViewUrl = item.optString("trackViewUrl")
            if (trackViewUrl.isNotBlank()) {
                val cleanUrl = trackViewUrl.substringBefore("?")
                list.add(SearchResult(cleanUrl, trackName, artistName, thumb, cleanUrl, "iTunes Music"))
            }
        }
        return list
    }

    private fun unescapeHtml(text: String): String {
        return text.replace("&quot;", "\"").replace("&amp;", "&").replace("&#039;", "'").replace("&lt;", "<").replace("&gt;", ">")
    }

    fun checkAppUpdate(ctx: Context) {
        scope.launch {
            try {
                val currentVersion = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "1.0"
                val url = "https://api.github.com/repos/SweetSamosa/UniversalDL/releases/latest"
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    setRequestProperty("Accept", "application/vnd.github.v3+json")
                    connectTimeout = 8000
                    readTimeout = 8000
                }
                val jsonStr = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val obj = JSONObject(jsonStr)
                val tagName = obj.optString("tag_name", "").removePrefix("v")
                
                if (tagName.isNotBlank() && isNewerVersion(tagName, currentVersion)) {
                    val body = obj.optString("body", "A new version of UniversalDL is available.")
                    val assets = obj.optJSONArray("assets")
                    var downloadUrl = ""
                    if (assets != null && assets.length() > 0) {
                        downloadUrl = assets.getJSONObject(0).optString("browser_download_url", "")
                    }
                    if (downloadUrl.isEmpty()) {
                        downloadUrl = obj.optString("html_url", "https://github.com/SweetSamosa/UniversalDL/releases/latest")
                    }
                    
                    edit { copy(
                        updateInfo = UpdateInfo(tagName, downloadUrl, body),
                        showUpdateDialog = true
                    ) }
                }
            } catch (e: Exception) {
                // Ignore network errors on background update check
            }
        }
    }

    fun dismissUpdateDialog() {
        edit { copy(showUpdateDialog = false) }
    }

    private fun isNewerVersion(remote: String, local: String): Boolean {
        val rParts = remote.split(".").map { it.toIntOrNull() ?: 0 }
        val lParts = local.split(".").map { it.toIntOrNull() ?: 0 }
        val len = maxOf(rParts.size, lParts.size)
        for (i in 0 until len) {
            val r = rParts.getOrElse(i) { 0 }
            val l = lParts.getOrElse(i) { 0 }
            if (r > l) return true
            if (r < l) return false
        }
        return false
    }
}
