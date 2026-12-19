package io.github.zeehan2005.scoremuse.global.viewmodel

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.amll.droidmate.data.converter.TTMLConverter
import io.github.zeehan2005.scoremuse.components.ServiceLocator
import io.github.zeehan2005.scoremuse.data.parser.global.LyricsFormat
import io.github.zeehan2005.scoremuse.data.repository.LyricsRepository
import io.github.zeehan2005.scoremuse.global.AppSettings
import io.github.zeehan2005.scoremuse.global.NowPlayingMusic
import io.github.zeehan2005.scoremuse.global.SongStructure
import io.github.zeehan2005.scoremuse.global.UnifiedLyrics
import io.github.zeehan2005.scoremuse.service.LyricNotificationManager
import io.github.zeehan2005.scoremuse.service.LyricsSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * 主视图模型 - 应用的核心状态管理器。
 *
 * 播放检测、歌词获取与实时活动通知由 [LyricsSession] 在 Application 生命周期内执行；
 * ViewModel 只负责向 UI 暴露状态，以及处理手动歌词导入等纯 UI 触发的操作。
 */
class MainViewModel(application: Application) : AndroidViewModel(application) {

    @Suppress("UNUSED_PARAMETER")
    private val context: Context = application.applicationContext

    private val session = LyricsSession

    internal var lyricsRepository: LyricsRepository
        get() = session.lyricsRepository!!
        set(value) {
            session.lyricsRepository = value
        }

    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal var lyricNotificationManager: LyricNotificationManager
        get() = session.notificationManagerForTest
        set(value) {
            session.lyricNotificationManager = value
        }

    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal val nowPlayingMusicMutable: MutableStateFlow<NowPlayingMusic?>
        get() = session.nowPlayingMusic
    val nowPlayingMusic: StateFlow<NowPlayingMusic?> = nowPlayingMusicMutable

    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal val lyricsMutable: MutableStateFlow<UnifiedLyrics?>
        get() = session.lyrics
    val lyrics: StateFlow<UnifiedLyrics?> = lyricsMutable

    val songStructures: StateFlow<List<SongStructure>> = session.songStructures

    private val _isSongStructureBarEnabled = MutableStateFlow(AppSettings.isSongStructureBarEnabled(context))
    val isSongStructureBarEnabled: StateFlow<Boolean> = _isSongStructureBarEnabled

    val isLoading: StateFlow<Boolean> = session.isLoading

    private val _errorMessage: MutableStateFlow<String?> get() = session.errorMessage

    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal var pausedNotificationSent: Boolean
        get() = session.pausedNotificationSent
        set(value) {
            session.pausedNotificationSent = value
        }

    private val preferenceListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == AppSettings.KEY_SONG_STRUCTURE_BAR_ENABLED) {
            _isSongStructureBarEnabled.value = AppSettings.isSongStructureBarEnabled(context)
        }
    }

    init {
        // Application.onCreate 通常已经启动；这里保持幂等，便于测试直接构造 ViewModel。
        session.start(context)
        Timber.plant(Timber.DebugTree())

        val prefs = context.getSharedPreferences("ScoreMuse_settings", Context.MODE_PRIVATE)
        prefs.registerOnSharedPreferenceChangeListener(preferenceListener)

        viewModelScope.launch {
            session.lyrics.collect { lyrics ->
                Timber.d("[MainViewModel] Lyrics state changed:")
                Timber.d("[MainViewModel]   Lyrics: ${lyrics?.let { "${it.lines.size} lines" } ?: "null"}")
                if (lyrics != null) {
                    Timber.d("[MainViewModel]   Title: ${lyrics.metadata.title}")
                    Timber.d("[MainViewModel]   Artist: ${lyrics.metadata.artist}")
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal fun updateLyricNotification(lyrics: UnifiedLyrics?, music: NowPlayingMusic?) {
        session.updateLyricNotification(lyrics, music)
    }

    internal fun getLyricTimeWithDeviceOffset(music: NowPlayingMusic?): Long =
        session.getLyricTimeWithDeviceOffset(music)

    fun fetchLyrics() = session.fetchLyrics()

    fun cancelFetchLyrics() = session.cancelFetchLyrics()

    private fun wasmFormatFor(format: LyricsFormat): String? = when (format) {
        LyricsFormat.LRC -> "lrc"
        LyricsFormat.ENHANCED_LRC -> "enhanced_lrc"
        LyricsFormat.QRC -> "qrc"
        LyricsFormat.KRC -> "krc"
        LyricsFormat.YRC -> "yrc"
        LyricsFormat.TTML -> "ttml"
        LyricsFormat.SCOREMUSE_XML, LyricsFormat.PLAIN_TEXT -> null
    }

    private suspend fun parseWithWasmPreferred(
        raw: String,
        format: LyricsFormat,
        title: String,
        artist: String
    ): UnifiedLyrics? {
        val wasmFormat = wasmFormatFor(format) ?: return null
        return try {
            val parser = ServiceLocator.provideWasmLyricParser(context)
            val lines = parser.parse(raw, wasmFormat)
            if (lines.isNullOrEmpty()) {
                null
            } else {
                TTMLConverter.fromLyricLines(lines, title = title, artist = artist)
            }
        } catch (e: Exception) {
            Timber.w(e, "[CustomLyrics] WASM parse failed (format=$format), falling back to Kotlin parser")
            null
        }
    }

    fun applyCustomLyricsInput(content: String, title: String, artist: String, source: String = "manual") {
        viewModelScope.launch {
            try {
                // 与 fetchLyrics() 保持一致：取消进行中的自动获取任务，防止自动结果覆盖手动歌词
                session.cancelFetchLyrics()

                _errorMessage.value = null

                val trimmed = content.trim()
                if (trimmed.isBlank()) {
                    _errorMessage.value = "歌词内容为空"
                    return@launch
                }

                session.isLoading.value = true

                val format = LyricsFormat.detect(trimmed)

                var parsed: UnifiedLyrics?
                var cachedXmlContent: String

                when (format) {
                    LyricsFormat.SCOREMUSE_XML, LyricsFormat.TTML -> {
                        Timber.d("[SongStructure] TTML/XML format detected, parsing directly to preserve metadata")
                        try {
                            parsed = TTMLConverter.fromLyrics(trimmed, processMetadata = true)
                            cachedXmlContent = trimmed
                        } catch (e: Exception) {
                            Timber.e(e, "[TTMLConverter] Failed to parse TTML/XML directly")
                            parsed = null
                            cachedXmlContent = ""
                        }
                    }
                    else -> {
                        val wasmParsed = withContext(Dispatchers.IO) {
                            parseWithWasmPreferred(
                                raw = trimmed,
                                format = format,
                                title = title.ifBlank { "自选歌词" },
                                artist = artist.ifBlank { "Unknown" }
                            )
                        }
                        if (wasmParsed != null) {
                            Timber.d("[CustomLyrics] Parsed with WASM lyricProcessor ($format)")
                            parsed = wasmParsed
                            cachedXmlContent = TTMLConverter.toTTMLString(wasmParsed)
                        } else {
                            Timber.i("[CustomLyrics] WASM parse unavailable, using Kotlin parser ($format)")
                            parsed = TTMLConverter.fromLyrics(
                                content = trimmed,
                                title = title.ifBlank { "自选歌词" },
                                artist = artist.ifBlank { "Unknown" }
                            )
                            cachedXmlContent = parsed?.let { TTMLConverter.toTTMLString(it) } ?: ""
                        }
                    }
                }

                if (parsed != null && cachedXmlContent.isNotBlank()) {
                    session.applyLyricsToState(
                        lyrics = parsed,
                        title = title.ifBlank { "自选歌词" },
                        artist = artist.ifBlank { "Unknown" },
                        source = source,
                        xmlContent = cachedXmlContent
                    )
                    session.updateLyricNotification(parsed, session.nowPlayingMusic.value)
                } else {
                    _errorMessage.value = "无法识别歌词格式"
                }
            } catch (e: Exception) {
                _errorMessage.value = "应用歌词失败：${e.message}"
                Timber.e(e, "[CustomLyrics] Error applying custom lyrics input")
            } finally {
                session.isLoading.value = false
            }
        }
    }

    fun play() = session.play()

    fun pause() = session.pause()

    fun skipToNext() = session.skipToNext()

    fun skipToPrevious() = session.skipToPrevious()

    fun seekTo(position: Long) {
        Timber.d("[PlaybackControl] seekTo(position=$position)")
        session.seekTo(position)
    }

    fun fastForward() = session.fastForward()

    fun rewind() = session.rewind()

    override fun onCleared() {
        val prefs = context.getSharedPreferences("ScoreMuse_settings", Context.MODE_PRIVATE)
        prefs.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        // 通知和媒体监听属于 LyricsSession，不能随 Activity/ViewModel 销毁而取消。
    }

    private fun updateSongStructures(lyrics: UnifiedLyrics) = session.updateSongStructures(lyrics)

    suspend fun refreshSongStructures() = session.refreshSongStructures()

    fun refreshSongStructuresNow() = session.refreshSongStructuresNow()

    fun refreshAlbumArt() = session.refreshAlbumArt()
}
