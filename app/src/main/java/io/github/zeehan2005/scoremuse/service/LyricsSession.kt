package io.github.zeehan2005.scoremuse.service

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import dev.amll.droidmate.data.converter.TTMLConverter
import dev.amll.droidmate.R
import io.github.zeehan2005.scoremuse.components.ServiceLocator
import io.github.zeehan2005.scoremuse.components.AudioDeviceHelper
import io.github.zeehan2005.scoremuse.data.parser.global.SongStructureParser
import io.github.zeehan2005.scoremuse.data.repository.LyricsCacheRepository
import io.github.zeehan2005.scoremuse.data.repository.LyricsRepository
import io.github.zeehan2005.scoremuse.global.AppSettings
import io.github.zeehan2005.scoremuse.global.LyricLine
import io.github.zeehan2005.scoremuse.global.NowPlayingMusic
import io.github.zeehan2005.scoremuse.global.SongStructure
import io.github.zeehan2005.scoremuse.global.UnifiedLyrics
import io.github.zeehan2005.scoremuse.ui.getAppNameFromPackage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.Locale

/**
 * 应用级的播放/歌词会话。
 *
 * 媒体轮询、歌词获取和实时活动通知曾由 MainViewModel 持有，随着主 Activity 进入后台
 * 并被销毁，viewModelScope 会被取消：缓存歌曲能立即从本地读出，而未缓存歌曲的网络
 * 获取会被中断，实时活动因通知长期缺少歌词而消失。
 *
 * 这里把这条链路放在 Application 生命周期内，Activity 重建或退到后台都不会中断获取，
 * 获取完成后也会直接刷新通知，不依赖 UI 层的 Flow 收集器是否还活着。
 */
object LyricsSession {

    /** 跟随进程存活，而不是跟随任何 Activity/ViewModel */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var appContext: Context
    private var started = false

    val nowPlayingMusic = MutableStateFlow<NowPlayingMusic?>(null)
    val lyrics = MutableStateFlow<UnifiedLyrics?>(null)
    val songStructures = MutableStateFlow<List<SongStructure>>(emptyList())
    val isLoading = MutableStateFlow(false)
    val errorMessage = MutableStateFlow<String?>(null)

    /** 保留可注入点，便于测试替换 */
    internal var lyricsRepository: LyricsRepository? = null
    internal var lyricNotificationManager: LyricNotificationManager? = null
    internal var mediaInfoService: MediaInfoService? = null

    internal var pausedNotificationSent = false

    /** 歌词内容变化时需要重新发布一次通知，即使当前处于暂停状态 */
    private var lastNotifiedLyrics: UnifiedLyrics? = null

    @Volatile
    internal var fetchLyricsJob: Job? = null

    private val cacheRepository: LyricsCacheRepository
        get() = ServiceLocator.provideLyricsCacheRepository(appContext)

    private val notificationManager: LyricNotificationManager
        get() = lyricNotificationManager ?: LyricNotificationManager(appContext).also {
            lyricNotificationManager = it
        }

    /** 供 MainViewModel 的测试注入点使用 */
    internal val notificationManagerForTest: LyricNotificationManager
        get() = notificationManager

    @Synchronized
    fun start(context: Context) {
        if (started) return
        started = true
        appContext = context.applicationContext

        lyricsRepository = ServiceLocator.provideLyricsRepository(appContext)
        val media = MediaInfoService(appContext)
        mediaInfoService = media

        ContextCompat.registerReceiver(
            appContext,
            deleteReceiver,
            IntentFilter(LyricNotificationManager.ACTION_LYRIC_NOTIFICATION_DISMISSED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        prefs.registerOnSharedPreferenceChangeListener(preferenceListener)

        media.startListening()

        scope.launch {
            media.nowPlayingMusic.collect { onMusicChanged(it) }
        }
        scope.launch {
            combine(lyrics, nowPlayingMusic) { currentLyrics, music ->
                currentLyrics to music
            }.collect { (currentLyrics, music) ->
                updateLyricNotification(currentLyrics, music)
            }
        }
        Timber.i("[LyricsSession] Started in application scope")
    }

    private val prefs: android.content.SharedPreferences
        get() = appContext.getSharedPreferences("ScoreMuse_settings", Context.MODE_PRIVATE)

    private val deleteReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == LyricNotificationManager.ACTION_LYRIC_NOTIFICATION_DISMISSED) {
                Timber.i("[NotificationListener] Lyric notification dismissed by user")
                notificationManager.onDismissedByUser()
            }
        }
    }

    private val preferenceListener =
        android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                AppSettings.KEY_LYRIC_NOTIFICATION_ENABLED,
                AppSettings.KEY_LYRIC_LIVE_UPDATE_ENABLED,
                -> updateLyricNotification(lyrics.value, nowPlayingMusic.value)
            }
        }

    private fun onMusicChanged(music: NowPlayingMusic?) {
        val previous = nowPlayingMusic.value
        val isMusicChanged = previous?.title != music?.title || previous?.artist != music?.artist

        if (isMusicChanged) {
            // 暂停状态下切歌也要发布一次新歌的通知，避免通知停留在上一首。
            pausedNotificationSent = false
        }

        nowPlayingMusic.value = music

        if (!isMusicChanged || music == null) return

        val cached = cacheRepository.findBySong(music.title, music.artist)
        val shouldBypassCache = cached?.source?.let {
            it.contains("kugou", ignoreCase = true) || it.contains("酷狗")
        } ?: false
        if (cached != null && !shouldBypassCache) {
            val parsed = LyricsRepository.parseTTML(cached.xmlContent)
            if (parsed != null) {
                lyrics.value = parsed
                updateSongStructures(parsed)
                errorMessage.value = null
                Timber.i("[CacheManager] Loaded lyrics from cache (startup): ${cached.title} - ${cached.artist} (${cached.source})")
                return
            }
        }

        lyrics.value = null
        songStructures.value = emptyList()
        Timber.d("[LyricsMatcher] Music changed, auto-fetching lyrics...")
        fetchLyrics()
    }

    fun fetchLyrics() {
        val music = nowPlayingMusic.value
        if (music == null) {
            errorMessage.value = "未检测到播放信息"
            return
        }

        fetchLyricsJob?.cancel()
        val job = scope.launch {
            errorMessage.value = null
            currentCoroutineContext()[Job]?.let { fetchLyricsJob = it }

            val cached = cacheRepository.findBySong(music.title, music.artist)
            if (cached != null) {
                val parsed = LyricsRepository.parseTTML(cached.xmlContent)
                if (parsed != null) {
                    lyrics.value = parsed
                    updateSongStructures(parsed)
                    errorMessage.value = null
                    isLoading.value = false
                    Timber.d("[CacheManager] Loaded lyrics from cache: ${cached.title} - ${cached.artist} (${cached.source})")
                    updateLyricNotification(parsed, nowPlayingMusic.value)
                    return@launch
                }
            }

            lyrics.value = null
            songStructures.value = emptyList()
            isLoading.value = true
            // 未缓存歌曲在网络获取期间也必须保持通知可用，否则实时活动会被系统取消。
            updateLyricNotification(null, nowPlayingMusic.value)

            try {
                ensureActive()

                Timber.d("[LyricsMatcher] Fetching lyrics for: ${music.title} - ${music.artist}")

                val sourceName = getAppNameFromPackage(appContext, music.packageName)
                val repository = lyricsRepository ?: ServiceLocator.provideLyricsRepository(appContext)
                val result = repository.fetchLyricsAuto(
                    title = music.title,
                    artist = music.artist,
                    currentSourceName = sourceName
                )

                ensureActive()

                if (result.isSuccess && result.lyrics != null) {
                    applyLyricsToState(
                        lyrics = result.lyrics,
                        title = music.title,
                        artist = music.artist,
                        source = result.source ?: "auto",
                        xmlContent = TTMLConverter.toTTMLString(result.lyrics)
                    )
                    // 不依赖 UI 的 Flow 收集器：后台时 Activity 可能已经销毁。
                    updateLyricNotification(result.lyrics, nowPlayingMusic.value)
                    Timber.i("[LyricsMatcher] Successfully fetched lyrics from ${result.source}")
                } else {
                    errorMessage.value = result.errorMessage ?: "获取歌词失败"
                    Timber.e("[LyricsMatcher] Failed to fetch lyrics: ${result.errorMessage}")
                    updateLyricNotification(lyrics.value, nowPlayingMusic.value)
                }
            } catch (e: CancellationException) {
                Timber.i("[LyricsMatcher] fetchLyrics cancelled (isLoading -> false)")
                throw e
            } catch (e: Exception) {
                errorMessage.value = "错误：${e.message}"
                Timber.e(e, "[LyricsMatcher] Error fetching lyrics")
                updateLyricNotification(lyrics.value, nowPlayingMusic.value)
            } finally {
                // 切歌时旧任务被取消、新任务已启动，旧任务的 finally 不能清掉新任务的加载态。
                if (fetchLyricsJob == currentCoroutineContext()[Job]) {
                    isLoading.value = false
                    fetchLyricsJob = null
                }
                updateLyricNotification(lyrics.value, nowPlayingMusic.value)
            }
        }
        fetchLyricsJob = job
    }

    fun cancelFetchLyrics() {
        val job = fetchLyricsJob
        if (job != null && job.isActive) {
            Timber.i("[LyricsMatcher] cancelFetchLyrics() called -> cancelling running fetchLyrics job")
            job.cancel()
        }
        fetchLyricsJob = null
        isLoading.value = false
    }

    fun applyLyricsToState(
        lyrics: UnifiedLyrics,
        title: String,
        artist: String,
        source: String,
        xmlContent: String
    ) {
        this.lyrics.value = lyrics
        updateSongStructures(lyrics)
        errorMessage.value = null
        cacheRepository.upsert(
            title = title,
            artist = artist,
            source = source,
            xmlContent = xmlContent
        )
    }

    @SuppressLint("MissingPermission")
    internal fun updateLyricNotification(currentLyrics: UnifiedLyrics?, music: NowPlayingMusic?) {
        if (!AppSettings.isLyricNotificationEnabled(appContext)) {
            notificationManager.cancel()
            return
        }

        // 切歌后新歌词的获取期间歌词会短暂为 null。
        // 此时不能 cancel()：取消通知会终止 Android 实时更新活动，之后重新
        // notify() 只会创建新的实时活动，表现为切歌时活动被掐断。
        if (music == null) {
            notificationManager.cancel()
            return
        }

        val time = getLyricTimeWithDeviceOffset(music)
        var currentLine = currentLyrics?.lines?.let { lines ->
            lines.firstOrNull { time in it.startTime..it.endTime }
                ?: lines.lastOrNull { it.startTime <= time }
                // 尚未进入首句时也显示第一句，不要误显示“暂无歌词”
                ?: lines.firstOrNull()
        }
        if (currentLine == null) {
            // 空文本无法维持实时活动；后台网络获取可能耗时数十秒，期间展示加载占位。
            val textRes = if (isLoading.value || fetchLyricsJob?.isActive == true) {
                R.string.lyric_loading
            } else {
                R.string.lyric_unavailable
            }
            currentLine = LyricLine(startTime = time, endTime = time, text = appContext.getString(textRes))
        }

        val liveUpdate = if (AppSettings.isLyricLiveUpdateEnabled(appContext)) {
            LyricLiveUpdateInfo(lyricTimeMs = time)
        } else {
            null
        }

        // 播放位置每 100ms 更新一次；歌词内容变化时即使暂停也要重新发布通知。
        if (currentLyrics !== lastNotifiedLyrics) {
            lastNotifiedLyrics = currentLyrics
            pausedNotificationSent = false
        }

        if (!music.isPlaying) {
            if (!pausedNotificationSent) {
                notificationManager.showOrUpdate(currentLine, ongoing = false, liveUpdate = liveUpdate)
                pausedNotificationSent = true
            }
            return
        }

        pausedNotificationSent = false
        notificationManager.showOrUpdate(currentLine, ongoing = true, liveUpdate = liveUpdate)
    }

    internal fun getLyricTimeWithDeviceOffset(music: NowPlayingMusic?): Long {
        if (music == null) return 0L
        val base = music.currentPosition
        val device = AudioDeviceHelper.getCurrentOutputDeviceName(appContext)
        val source = music.packageName ?: "*"
        val offset = AppSettings.getLyricTimingOffset(
            appContext, music.title, music.artist, device, source
        ) ?: 0L
        if (offset == 0L) return base
        Timber.d("[LyricsMatcher] Applying lyric offset: $offset ms (song='${music.title}' artist='${music.artist}' device='$device' source='$source')")
        return base + offset
    }

    fun updateSongStructures(lyrics: UnifiedLyrics) {
        scope.launch {
            try {
                val inferredEndTime = lyrics.lines.maxOfOrNull { it.endTime } ?: 0L
                val songDuration = nowPlayingMusic.value?.duration?.takeIf { it > 0 }
                    ?: lyrics.metadata.duration.takeIf { it > 0 }
                    ?: inferredEndTime.takeIf { it > 0 }?.plus(5_000L)
                    ?: 0L
                Timber.d("[SongStructure] Using songDuration=${songDuration}ms (nowPlaying=${nowPlayingMusic.value?.duration}, meta=${lyrics.metadata.duration}, inferred=${inferredEndTime})")

                val metadataStructures = lyrics.metadata.songStructures
                val source = if (!metadataStructures.isNullOrEmpty()) "metadata" else "inferred"
                val structures = SongStructureParser.parseStructure(lyrics.lines, metadataStructures, songDuration)
                songStructures.value = structures

                val formatTime = { millis: Long ->
                    val totalSeconds = millis / 1000
                    String.format(Locale.ROOT, "%d:%02d", totalSeconds / 60, totalSeconds % 60)
                }
                val summary = if (structures.isEmpty()) {
                    "none"
                } else {
                    structures.mapIndexed { index, structure ->
                        "[$index] ${structure.label}: ${formatTime(structure.startTime)} - ${formatTime(structure.endTime)}"
                    }.joinToString("; ")
                }
                Timber.d("[SongStructure] Parsed ${structures.size} structures (source=$source): $summary")

                if (structures.size == 1 && structures[0].label == "段落 1") {
                    Timber.i("[SongStructure] ⚠️ Fallback result: single paragraph structure")
                }
            } catch (e: Exception) {
                Timber.e("[SongStructure] ❌ Failed to parse song structure: ${e.message}")
                songStructures.value = emptyList()
            }
        }
    }

    suspend fun refreshSongStructures() {
        val pendingJob = fetchLyricsJob
        val currentJob = currentCoroutineContext()[Job]
        if (pendingJob != null && pendingJob.isActive && pendingJob != currentJob) {
            Timber.i("[SongStructure] refreshSongStructures: awaiting pending fetchLyricsJob...")
            try {
                pendingJob.join()
            } catch (_: CancellationException) {
                Timber.w("[SongStructure] refreshSongStructures cancelled while waiting for fetchLyricsJob")
                return
            }
        }

        val currentLyrics = lyrics.value
        if (currentLyrics == null) {
            Timber.w("[SongStructure] refreshSongStructures: no lyrics available, skipping")
            return
        }
        updateSongStructures(currentLyrics)
        Timber.i("[SongStructure] Refreshing song structures")
    }

    fun refreshSongStructuresNow() {
        val currentLyrics = lyrics.value
        if (currentLyrics == null) {
            Timber.w("[SongStructure] refreshSongStructuresNow: no lyrics available, skipping")
            return
        }
        updateSongStructures(currentLyrics)
        Timber.i("[SongStructure] Refreshing song structures (sync)")
    }

    fun refreshAlbumArt() {
        val music = nowPlayingMusic.value
        val refreshKey = music?.let { "${it.packageName ?: "unknown"}_${it.title}_${it.artist}" }
        mediaInfoService?.refreshAlbumArt(refreshKey)
        if (music != null) {
            nowPlayingMusic.value = music.copy(albumArtUri = null)
        }
        Timber.i("[MainViewModel] refreshAlbumArt invoked (key=$refreshKey)")
    }

    fun play() {
        mediaInfoService?.play()
    }

    fun pause() {
        mediaInfoService?.pause()
    }

    fun skipToNext() {
        mediaInfoService?.skipToNext()
    }

    fun skipToPrevious() {
        mediaInfoService?.skipToPrevious()
    }

    fun seekTo(position: Long) {
        mediaInfoService?.seekTo(position)
    }

    fun fastForward() {
        mediaInfoService?.fastForward()
    }

    fun rewind() {
        mediaInfoService?.rewind()
    }
}
