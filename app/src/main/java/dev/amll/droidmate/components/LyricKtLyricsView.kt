package dev.amll.droidmate.components

import android.content.Context
import android.graphics.Typeface
import android.os.Build
import android.view.MotionEvent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import dev.amll.droidmate.global.AMLLSettings
import io.github.zeehan2005.scoremuse.global.LyricLine
import io.github.zeehan2005.scoremuse.global.LyricWord
import io.github.zeehan2005.scoremuse.global.UnifiedLyrics
import io.github.zennmn.lyrickt.DefaultLyricInkTheme
import io.github.zennmn.lyrickt.LyricInkTheme
import io.github.zennmn.lyrickt.LyricSong
import io.github.zennmn.lyrickt.LyricToken
import io.github.zennmn.lyrickt.LyricTypography
import io.github.zennmn.lyrickt.LyricVoice
import io.github.zennmn.lyrickt.NativeLyricsView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** AMLL core 默认 alignPosition=0.35 且 alignAnchor=Center，LyricKt 用相同的行中心高度对齐。 */
private const val AMLL_FOCUS_POSITION_RATIO = 0.35f

/** LyricKt 定时歌词的默认主字号（LyricMotion.karaokeMainSp 为库内部常量），与 AMLL 默认 28px 对应。 */
private const val LYRICKT_BASE_MAIN_SP = 34f

/** 组件设置页在 LyricKt 模式下可生效的设置快照。 */
data class LyricKtAppearance(
    val fontFamily: String,
    val fontWeight: Int?,
    val fontSizePx: Int?,
    val blurEnabled: Boolean,
    val springEnabled: Boolean,
    val enabledFontIds: Set<String>,
) {
    companion object {
        fun from(context: Context): LyricKtAppearance = LyricKtAppearance(
            fontFamily = AMLLSettings.getAmllFontFamily(context),
            fontWeight = AMLLSettings.getAmllFontWeight(context),
            fontSizePx = AMLLSettings.getAmllLyricFontSize(context),
            blurEnabled = AMLLSettings.isAmllAnimationBlurEnabled(context) ?: false,
            springEnabled = AMLLSettings.isAmllAnimationSpringEnabled(context) ?: true,
            enabledFontIds = AMLLSettings.getEnabledAmllFontFileIds(context).toSet(),
        )
    }
}

/** 决定字体栈的持久化设置；作为 AndroidView 的重建 key。 */
private data class LyricKtFontStackSpec(
    val fontFamily: String,
    val enabledFontIds: Set<String>,
)

private data class LyricKtViewState(
    val source: UnifiedLyrics?,
    val prepared: NativeLyricsView.PreparedSong?,
    val fontWeight: Int?,
    val typography: LyricTypography,
    val blurEnabled: Boolean,
    val springEnabled: Boolean,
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
    appearance: LyricKtAppearance,
    onLineSeek: (Long) -> Unit,
    onLyricsClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val onLyricsClickState = rememberUpdatedState(onLyricsClick)
    val prepared by produceState<NativeLyricsView.PreparedSong?>(initialValue = null, key1 = lyrics) {
        value = lyrics?.let { source ->
            withContext(Dispatchers.Default) {
                NativeLyricsView.prepareSong(source.toLyricSong())
            }
        }
    }

    // 主题字体只能在构造 View 时传入；字体栈内容变化时用 AndroidView 的 key 重建视图。
    val fontStackSpec = remember(context, appearance.fontFamily, appearance.enabledFontIds) {
        LyricKtFontStackSpec(appearance.fontFamily, appearance.enabledFontIds)
    }
    val fontStack = remember(context, fontStackSpec) { LyricFontStack(context, fontStackSpec) }
    val typography = remember(appearance.fontSizePx) { appearance.toTypography() }

    key(fontStackSpec) {
        AndroidView(
            modifier = modifier,
            factory = { viewContext ->
                NativeLyricsView(viewContext, LyricKtFontTheme(fontStack)).apply {
                    // 原生 RecyclerView 会消费触摸事件，外层 Compose 的点击检测收不到 UP，
                    // 因此在 DOWN 时就把触摸交给宿主，与 AMLL 模式下点击/滑动唤醒控件一致。
                    setOnTouchListener { _, event ->
                        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                            onLyricsClickState.value?.invoke()
                        }
                        false
                    }
                    addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                        setFocusCenter(height * AMLL_FOCUS_POSITION_RATIO)
                    }
                }
            },
            update = { view ->
                view.onSeek = { target ->
                    onLineSeek(target)
                    // 点击预览只在宿主确认跳转后才继续推进，MediaSession 无完成回调，需立即确认。
                    view.confirmSeek(target, isPlaying, requestedPositionMs = target)
                }
                val installed = view.tag as? LyricKtViewState
                val currentPrepared = prepared
                if (installed?.source !== lyrics || installed?.prepared !== currentPrepared) {
                    if (currentPrepared != null) {
                        view.setPreparedSong(currentPrepared, currentTime, isPlaying)
                    } else {
                        view.setSong(null)
                    }
                }
                if (installed?.fontWeight != appearance.fontWeight) {
                    // 0 让 LyricKt 使用各层默认字重；仅用户显式设置时才覆盖。
                    view.setFontWeight(appearance.fontWeight ?: 0)
                    view.refreshTypeface()
                }
                if (installed?.typography != typography) {
                    view.setTypography(typography)
                }
                if (installed?.blurEnabled != appearance.blurEnabled) {
                    view.setDistanceBlur(appearance.blurEnabled, 0)
                }
                if (installed?.springEnabled != appearance.springEnabled) {
                    // LyricKt 不提供弹簧开关，轻量模式是最接近的原生实现：保留逐字扫光，
                    // 关闭滚动/缩放等装饰动效与距离模糊。
                    view.setLightweightMode(!appearance.springEnabled)
                }
                view.tag = LyricKtViewState(
                    source = lyrics,
                    prepared = currentPrepared,
                    fontWeight = appearance.fontWeight,
                    typography = typography,
                    blurEnabled = appearance.blurEnabled,
                    springEnabled = appearance.springEnabled,
                )
                view.syncPlayback(currentTime, isPlaying)
            },
        )
    }
}

/** 字号滑块的 28px 默认值对应 LyricKt 默认字号，按此比例缩放全部文字与间距随动项。 */
private fun LyricKtAppearance.toTypography(): LyricTypography {
    val sizeSp = fontSizePx?.takeIf { it > 0 }?.toFloat()
        ?.let { it / AMLLSettings.DEFAULT_AMLL_LYRIC_FONT_SIZE * LYRICKT_BASE_MAIN_SP }
        ?: LYRICKT_BASE_MAIN_SP
    return LyricTypography(textSizeOffsetSp = sizeSp - LYRICKT_BASE_MAIN_SP)
}

private fun normalizeFontTokens(value: String): List<String> =
    value.split(',').map(::normalizeFontToken).filter(String::isNotBlank)

private fun normalizeFontToken(value: String): String =
    value.lowercase().replace(Regex("[^a-z0-9]"), "")

/** Android 没有 Apple/Windows 的字体族名，按 CSS 通用族和常见别名回落到系统字体。 */
private fun systemFontFamily(name: String): String? {
    val token = normalizeFontToken(name)
    return when {
        token.startsWith("sansserif") -> when {
            token.contains("medium") -> "sans-serif-medium"
            token.contains("condensed") -> "sans-serif-condensed"
            token.contains("light") -> "sans-serif-light"
            else -> "sans-serif"
        }
        token == "serif" || token == "timesnewroman" -> "serif"
        token == "monospace" || token == "menlo" || token == "consolas" -> "monospace"
        token in setOf(
            "systemui", "applesystem", "sans", "roboto", "arial", "helvetica",
            "pingfangsc", "sfprodisplay", "segoeui", "microsoftyahei", "notosans",
        ) -> "sans-serif"
        else -> null
    }
}

private val fontCoverageCache = mutableMapOf<String, LyricFontCoverage>()

private fun coverageFor(path: String): LyricFontCoverage =
    fontCoverageCache.getOrPut(path) { LyricFontCoverage.from(path) }

/**
 * 按 font-family 的顺序为码点选字体。自定义字体用 cmap 判断覆盖字形，系统族名视为最终兜底；
 * 没有匹配的自定义字体时返回 null，让 LyricKt 使用系统字体。
 */
private class LyricFontStack(context: Context, spec: LyricKtFontStackSpec) {
    private sealed interface Entry {
        fun typeface(weight: Int): Typeface?

        data class FileEntry(val path: String, val coverage: LyricFontCoverage) : Entry {
            private val typefaces = mutableMapOf<Int, Typeface?>()
            override fun typeface(weight: Int): Typeface? = typefaces.getOrPut(weight) {
                runCatching<Typeface> {
                    Typeface.Builder(File(path))
                        .setWeight(weight)
                        .setFallback("sans-serif")
                        .build()
                }.getOrNull()
            }
        }

        data class SystemEntry(val family: String) : Entry {
            private val typefaces = mutableMapOf<Int, Typeface?>()
            override fun typeface(weight: Int): Typeface? = typefaces.getOrPut(weight) {
                runCatching<Typeface> { Typeface.create(family, Typeface.NORMAL).withWeight(weight) }.getOrNull()
            }
        }
    }

    private val entries: List<Entry> = buildEntries(context, spec)

    fun baseTypeface(weight: Int): Typeface? = entries.firstOrNull()?.typeface(weight)

    fun typefaceForCodePoint(codePoint: Int, weight: Int): Typeface? {
        for (entry in entries) {
            when (entry) {
                is Entry.FileEntry -> if (entry.coverage.contains(codePoint)) {
                    val typeface = entry.typeface(weight)
                    if (typeface != null) return typeface
                }
                is Entry.SystemEntry -> {
                    val typeface = entry.typeface(weight)
                    if (typeface != null) return typeface
                }
            }
        }
        return null
    }

    private companion object {
        fun buildEntries(context: Context, spec: LyricKtFontStackSpec): List<Entry> {
            val files = AMLLSettings.getAmllFontFiles(context)
                .filter { it.id in spec.enabledFontIds && File(it.absolutePath).exists() }
            val usedIds = mutableSetOf<String>()
            val importedNamed = mutableListOf<Entry>()
            val systemNamed = mutableListOf<Entry>()

            for (token in spec.fontFamily.split(',').map { it.trim().trim('"', '\'') }
                .filter(String::isNotBlank)) {
                val normalized = normalizeFontToken(token)
                val matched = files.firstOrNull { file ->
                    val family = normalizeFontToken(file.fontFamilyName)
                    family == normalized || family.contains(normalized) && normalized.length >= 3
                }
                if (matched != null && usedIds.add(matched.id)) {
                    importedNamed += Entry.FileEntry(matched.absolutePath, coverageFor(matched.absolutePath))
                    continue
                }
                val family = systemFontFamily(token) ?: continue
                systemNamed += Entry.SystemEntry(family)
            }

            // 已启用但 font-family 未点名的导入字体也插在系统族名之前，保证启用开关始终有效。
            val extra = files.filterNot { it.id in usedIds }
                .map { Entry.FileEntry(it.absolutePath, coverageFor(it.absolutePath)) }
            return importedNamed + extra + systemNamed
        }
    }
}

/** 解析 TTF/ OT 的 cmap 表；Android 的 Paint.hasGlyph() 包含系统 fallback，不能直接用来判断单个文件。 */
private class LyricFontCoverage(private val ranges: List<IntRange>) {
    fun contains(codePoint: Int): Boolean {
        var low = 0
        var high = ranges.lastIndex
        while (low <= high) {
            val middle = (low + high) ushr 1
            val range = ranges[middle]
            when {
                codePoint < range.first -> high = middle - 1
                codePoint > range.last -> low = middle + 1
                else -> return true
            }
        }
        return false
    }

    companion object {
        fun from(path: String): LyricFontCoverage = runCatching {
            val bytes = File(path).readBytes()
            val ranges = mutableListOf<IntRange>()
            for (offset in fontOffsets(bytes)) ranges += cmapRanges(bytes, offset)
            LyricFontCoverage(mergeRanges(ranges))
        }.getOrDefault(LyricFontCoverage(emptyList()))

        private fun u16(bytes: ByteArray, offset: Int): Int =
            ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

        private fun u32(bytes: ByteArray, offset: Int): Long =
            (u16(bytes, offset).toLong() shl 16) or u16(bytes, offset + 2).toLong()

        private fun fontOffsets(bytes: ByteArray): List<Int> {
            if (bytes.size < 12) return emptyList()
            if (u32(bytes, 0) == 0x74746366L) { // ttcf
                val count = u32(bytes, 8).toInt().coerceAtMost(64)
                return (0 until count).mapNotNull { index ->
                    val offset = u32(bytes, 12 + index * 4)
                    offset.takeIf { it < bytes.size }?.toInt()
                }
            }
            return listOf(0)
        }

        private fun cmapRanges(bytes: ByteArray, base: Int): List<IntRange> {
            if (base + 12 > bytes.size) return emptyList()
            val tableCount = u16(bytes, base + 4).coerceAtMost(64)
            var cmap = -1
            for (index in 0 until tableCount) {
                val record = base + 12 + index * 16
                if (record + 16 > bytes.size) break
                if (u32(bytes, record) == 0x636D6170L) { // cmap
                    // TTC 表目录里的偏移从文件开头算起，普通 sfnt 的 base 为 0，二者一致。
                    cmap = u32(bytes, record + 8).toInt()
                    break
                }
            }
            if (cmap < 0 || cmap + 4 > bytes.size) return emptyList()
            val subtableCount = u16(bytes, cmap + 2).coerceAtMost(64)
            val candidates = mutableListOf<Pair<Int, Int>>()
            for (index in 0 until subtableCount) {
                val record = cmap + 4 + index * 8
                if (record + 8 > bytes.size) break
                val offset = cmap + u32(bytes, record + 4).toInt()
                if (offset + 2 > bytes.size) continue
                val format = u16(bytes, offset)
                val priority = when {
                    format == 12 && u16(bytes, record) == 3 && u16(bytes, record + 2) == 10 -> 0
                    format == 4 && u16(bytes, record) == 3 && u16(bytes, record + 2) == 1 -> 1
                    format == 4 -> 2
                    format == 12 -> 3
                    else -> continue
                }
                candidates += priority to offset
            }
            for ((_, offset) in candidates.sortedBy { it.first }) {
                val ranges = when (u16(bytes, offset)) {
                    12 -> format12Ranges(bytes, offset)
                    4 -> format4Ranges(bytes, offset)
                    else -> emptyList()
                }
                if (ranges.isNotEmpty()) return ranges
            }
            return emptyList()
        }

        private fun format12Ranges(bytes: ByteArray, offset: Int): List<IntRange> {
            if (offset + 16 > bytes.size) return emptyList()
            val count = u32(bytes, offset + 12).toInt().coerceAtMost(65_536)
            val ranges = mutableListOf<IntRange>()
            for (index in 0 until count) {
                val group = offset + 16 + index * 12
                if (group + 12 > bytes.size) break
                val start = u32(bytes, group).toInt()
                val end = u32(bytes, group + 4).toInt()
                val glyphId = u32(bytes, group + 8)
                if (start in 0..0x10FFFF && end in start..0x10FFFF && glyphId != 0L) ranges += start..end
            }
            return ranges
        }

        private fun format4Ranges(bytes: ByteArray, offset: Int): List<IntRange> {
            if (offset + 14 > bytes.size) return emptyList()
            val segmentCountX2 = u16(bytes, offset + 6)
            if (segmentCountX2 == 0 || segmentCountX2 % 2 != 0) return emptyList()
            val count = segmentCountX2 / 2
            val endBase = offset + 14
            val startBase = endBase + segmentCountX2 + 2
            val deltaBase = startBase + segmentCountX2
            val rangeBase = deltaBase + segmentCountX2
            if (rangeBase + segmentCountX2 > bytes.size) return emptyList()
            val ranges = mutableListOf<IntRange>()
            for (index in 0 until count) {
                val start = u16(bytes, startBase + index * 2)
                val end = u16(bytes, endBase + index * 2)
                if (start > end || start == 0xFFFF) continue
                val delta = u16(bytes, deltaBase + index * 2)
                val rangeOffsetPosition = rangeBase + index * 2
                val rangeOffset = u16(bytes, rangeOffsetPosition)
                if (rangeOffset == 0) {
                    if ((start + delta) and 0xFFFF != 0) ranges += start..end
                } else {
                    for (codePoint in start..end) {
                        val glyphPosition = rangeOffsetPosition + rangeOffset + (codePoint - start) * 2
                        if (glyphPosition + 2 > bytes.size) break
                        val glyphId = u16(bytes, glyphPosition)
                        if (glyphId != 0 && (glyphId + delta) and 0xFFFF != 0) ranges += codePoint..codePoint
                    }
                }
            }
            return ranges
        }

        private fun mergeRanges(input: List<IntRange>): List<IntRange> {
            if (input.isEmpty()) return emptyList()
            val sorted = input.sortedBy { it.first }
            val result = mutableListOf<IntRange>()
            var current = sorted.first()
            for (range in sorted.drop(1)) {
                if (range.first <= current.last + 1) {
                    current = current.first..maxOf(current.last, range.last)
                } else {
                    result += current
                    current = range
                }
            }
            result += current
            return result
        }
    }
}

private class LyricKtFontTheme(
    private val stack: LyricFontStack,
) : LyricInkTheme {
    private val typefaces = mutableMapOf<Int, Typeface?>()

    override fun typeface(context: Context, sizeSp: Float, weight: Int, exactWeight: Boolean): Typeface? {
        val resolvedWeight = weight.coerceIn(1, 1000)
        return typefaces.getOrPut(resolvedWeight) { stack.baseTypeface(resolvedWeight) }
    }

    override fun typefaceForCodePoint(
        context: Context,
        codePoint: Int,
        weight: Int,
        exactWeight: Boolean,
    ): Typeface? = stack.typefaceForCodePoint(codePoint, weight.coerceIn(1, 1000))

    override fun rowPressBackground(context: Context) = DefaultLyricInkTheme.rowPressBackground(context)
    override fun attributionBadge(context: Context) = DefaultLyricInkTheme.attributionBadge(context)
}

private fun Typeface.withWeight(weight: Int): Typeface = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
    Typeface.create(this, weight, false)
} else {
    Typeface.create(this, if (weight >= 700) Typeface.BOLD else Typeface.NORMAL)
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
