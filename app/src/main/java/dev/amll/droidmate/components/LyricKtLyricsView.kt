package dev.amll.droidmate.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import io.github.zeehan2005.scoremuse.global.LyricLine
import io.github.zeehan2005.scoremuse.global.LyricWord
import io.github.zeehan2005.scoremuse.global.UnifiedLyrics
import io.github.zennmn.lyrickt.LyricSong
import io.github.zennmn.lyrickt.LyricToken
import io.github.zennmn.lyrickt.LyricVoice
import io.github.zennmn.lyrickt.NativeLyricsView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class InstalledSong(
    val source: UnifiedLyrics?,
    val prepared: NativeLyricsView.PreparedSong?,
)

/**
 * LyricKt 原生歌词视图。与 AMLLLyricsView 共用同一份 [UnifiedLyrics] 和播放时间轴，
 * 仅在 [LyricsVisualLayer] 中作为可切换的替代渲染器使用。
 */
@Composable
fun LyricKtLyricsView(
    lyrics: UnifiedLyrics?,
    currentTime: Long,
    isPlaying: Boolean,
    onLineSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val prepared by produceState<NativeLyricsView.PreparedSong?>(initialValue = null, key1 = lyrics) {
        value = lyrics?.let { source ->
            withContext(Dispatchers.Default) {
                NativeLyricsView.prepareSong(source.toLyricSong())
            }
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { context -> NativeLyricsView(context) },
        update = { view ->
            view.onSeek = onLineSeek
            val installed = view.tag as? InstalledSong
            val currentPrepared = prepared
            if (installed == null || installed.source !== lyrics || installed.prepared !== currentPrepared) {
                if (currentPrepared != null) {
                    view.setPreparedSong(currentPrepared, currentTime, isPlaying)
                } else {
                    view.setSong(null)
                }
                view.tag = InstalledSong(lyrics, currentPrepared)
            }
            view.syncPlayback(currentTime, isPlaying)
        },
    )
}

/** 把项目内部的统一歌词模型转换成 LyricKt 的渲染模型。 */
internal fun UnifiedLyrics.toLyricSong(): LyricSong {
    val ktLines = mutableListOf<io.github.zennmn.lyrickt.LyricLine>()
    for (line in lines) {
        val voice = line.toVoice()
        if (line.isBG && ktLines.isNotEmpty()) {
            // 当前模型的和声是独立行，LyricKt 把和声挂在对应主行的 background 声部上。
            val index = ktLines.lastIndex
            ktLines[index] = ktLines[index].copy(background = ktLines[index].background.merge(voice))
        } else {
            ktLines += io.github.zennmn.lyrickt.LyricLine(
                begin = line.startTime.coerceAtLeast(0L),
                end = line.endTime.coerceAtLeast(line.startTime).coerceAtLeast(0L),
                main = voice,
                duetRightAligned = line.isDuet.takeIf { it },
                agent = line.agent,
            )
        }
    }

    val hasWordTiming = ktLines.any { line -> line.main.tokens.any { it.end > it.begin } }
    return LyricSong(
        timing = if (hasWordTiming) "Word" else "Line",
        duration = metadata.duration.takeIf { it > 0L } ?: ktLines.maxOfOrNull { it.end } ?: 0L,
        lines = ktLines,
        credits = buildList {
            metadata.artist.takeIf { it.isNotBlank() }?.let { add(it) }
            metadata.album?.takeIf { it.isNotBlank() }?.let { add(it) }
        },
        language = metadata.language.orEmpty(),
    )
}

private fun LyricLine.toVoice(): LyricVoice = LyricVoice(
    text = text,
    tokens = words.map(LyricWord::toToken),
    translation = translation.orEmpty(),
    pronunciation = transliteration.orEmpty(),
)

private fun LyricWord.toToken(): LyricToken {
    val trimmed = word.trimEnd()
    val begin = startTime.coerceAtLeast(0L)
    return LyricToken(
        begin = begin,
        end = endTime.coerceAtLeast(begin),
        text = trimmed,
        spaceAfter = trimmed.length != word.length,
        pronunciation = romanWord.orEmpty(),
    )
}

private fun LyricVoice.merge(other: LyricVoice): LyricVoice = copy(
    text = joinText(text, other.text, separator = " "),
    tokens = tokens + other.tokens,
    translation = joinText(translation, other.translation, separator = " / "),
    pronunciation = joinText(pronunciation, other.pronunciation, separator = " / "),
)

private fun joinText(first: String, second: String, separator: String): String =
    listOf(first, second).filter { it.isNotBlank() }.joinToString(separator)
