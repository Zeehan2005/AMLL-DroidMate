package io.github.zeehan2005.scoremuse.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.RequiresPermission
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import dev.amll.droidmate.R
import io.github.zeehan2005.scoremuse.MainActivity
import io.github.zeehan2005.scoremuse.global.LyricLine

/**
 * 实时更新样式所需的歌词时间。
 *
 * 歌名、歌手与播放进度均不展示，仅用已应用偏移的时间切分状态栏歌词。
 */
data class LyricLiveUpdateInfo(
    /** 已应用歌词偏移的时间，用于按逐字时间切割状态栏歌词 */
    val lyricTimeMs: Long,
)

/** 状态栏 chip 的单个显示字符，width 为终端列宽（中文/全角占 2 列） */
private data class ChipChar(
    val text: String,
    val width: Int,
    val startColumn: Int,
    val sourceOffset: Int,
)

/** 标识当前歌词行，换行后重新从行首开始标记 */
private data class LyricChipLineKey(
    val text: String,
    val startTime: Long,
    val endTime: Long,
)

/**
 * 歌词通知管理器
 *
 * 负责管理和显示歌词通知，让用户可以在锁屏或通知栏中看到当前播放的歌词。
 *
 * 主要功能：
 * - 创建通知渠道（Android O+）
 * - 显示/更新歌词通知（普通样式或 Android 实时更新样式）
 * - 权限检查（POST_NOTIFICATIONS）
 * - 点击通知打开应用
 * - 滑动删除通知时停止服务
 *
 * 通知特点：
 * - 普通样式使用 BigTextStyle 显示完整歌词
 * - 实时更新样式仅显示歌词与状态栏歌词片段，并请求系统提升为 Live Update
 * - 支持多行显示（主歌词 + 翻译 + 音译）
 * - 静音通知，不打扰用户
 * - 可设置为持续通知（ongoing）
 */
open class LyricNotificationManager(private val context: Context) {

    /** 缓存上一次显示的通知内容和状态，用于去重以避免触发系统频率限制 */
    private var lastNotificationText: String? = null
    private var lastOngoingState: Boolean? = null
    private var lastLiveUpdateKey: String? = null
    /** null 表示状态未知（新实例），true 表示通知已显示，false 表示通知已取消 */
    private var isNotificationActive: Boolean? = null
    /** 用户划掉实时通知后不再自动重建，直到播放结束或通知开关关闭 */
    private var dismissed = false
    /** 已显示过的歌词行与区间，用于从剩余未标记部分继续切下一段 */
    private var chipLineKey: LyricChipLineKey? = null
    private var chipShownRange: IntRange? = null

    @RequiresPermission(Manifest.permission.POST_NOTIFICATIONS)
    open fun showOrUpdate(
        currentLine: LyricLine?,
        ongoing: Boolean = true,
        liveUpdate: LyricLiveUpdateInfo? = null,
    ) {
        // 检查通知权限（Android 13+ 需要动态申请）
        if (!hasNotificationPermission()) return

        // 实时更新被用户划掉后不要重复发布
        if (dismissed && ongoing && liveUpdate != null) return

        // 切回普通样式时清除切段标记，下次开启实时更新从行首重新开始
        if (liveUpdate == null) resetChipState()

        // 创建通知渠道（Android 8.0+）
        createChannelIfNeeded()

        /** 构建通知文本（可能包含多行：主歌词 + 翻译 + 音译） */
        val safeLine = buildNotificationText(currentLine)
        val chipText = liveUpdate?.let { buildStatusChipText(currentLine, it) }
            ?.escapeNotificationText()
        val liveKey = buildLiveUpdateKey(liveUpdate, ongoing, chipText)

        // 性能优化：如果内容、ongoing 状态和样式状态都没有改变，且通知当前处于激活状态，则跳过本次更新
        // 这可以防止因频繁更新（如 100ms 一次）触发系统的 NotificationManager 频率限制
        if (isNotificationActive == true && safeLine == lastNotificationText &&
            ongoing == lastOngoingState && liveKey == lastLiveUpdateKey
        ) {
            return
        }

        /** 创建点击通知时打开应用的 PendingIntent */
        val contentIntent = createOpenAppIntent()

        /** 构建通知 */
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_lyric)  // 白色通知小图标，深色背景可见
            .setContentText(safeLine)  // 通知内容
            .setContentIntent(contentIntent)  // 点击意图
            .setDeleteIntent(createDeleteIntent())  // 删除意图（滑动删除时触发）
            .setOnlyAlertOnce(true)  // 只提醒一次
            .setSilent(true)  // 静音
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)  // 默认优先级
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)  // 锁屏可见
            .setShowWhen(false)  // 不显示时间
            .setCategory(NotificationCompat.CATEGORY_STATUS)  // 状态类通知
            .setOngoing(ongoing)  // 持续通知，不能被轻易划掉

        if (liveUpdate == null) {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(safeLine))
        } else {
            applyLiveUpdateStyle(builder, safeLine, ongoing, chipText)
        }

        val notification = builder.build()
        NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)

        // 更新缓存状态
        lastNotificationText = safeLine
        lastOngoingState = ongoing
        lastLiveUpdateKey = liveKey
        isNotificationActive = true
    }

    /**
     * 为实时更新样式设置通用标题、歌词正文和提升请求。
     *
     * 系统要求 Live Update 必须满足：ongoing、有 contentTitle、允许的标准样式、
     * 无自定义 RemoteViews、非分组摘要、未 colorized，且渠道重要性不为 IMPORTANCE_MIN。
     */
    private fun applyLiveUpdateStyle(
        builder: NotificationCompat.Builder,
        safeLine: String,
        ongoing: Boolean,
        chipText: String?,
    ) {
        // Live Update 必须有标题；这里不展示歌名或歌手，只保留应用名
        builder.setContentTitle(context.getString(R.string.app_name))
            .setStyle(NotificationCompat.BigTextStyle().bigText(safeLine))

        // 用户可以在系统设置中关闭本应用的实时通知，此时回退为普通持续通知
        if (ongoing && canPostPromotedNotifications()) {
            builder.setRequestPromotedOngoing(true)
            chipText?.let { builder.setShortCriticalText(it) }
        }
    }

    /** 样式状态去重：是否请求提升与 chip 歌词；通知正文覆盖歌词变化 */
    private fun buildLiveUpdateKey(
        info: LyricLiveUpdateInfo?,
        ongoing: Boolean,
        chipText: String?,
    ): String? {
        if (info == null) return null
        return listOf(
            ongoing && canPostPromotedNotifications(),
            chipText.orEmpty(),
        ).joinToString("|")
    }

    /**
     * 按播放进度依次切出状态栏 chip 文本。
     *
     * 已显示过的区间会被标记；播放位置仍在标记区间内时保持文本不变，
     * 进入未标记部分后从标记区间之后取最多 14 列。若到行尾仍不足 14 列，
     * 则向已标记部分倒推补足，保证行尾字符不会被漏掉。
     */
    private fun buildStatusChipText(
        currentLine: LyricLine?,
        info: LyricLiveUpdateInfo,
    ): String? {
        val line = currentLine ?: run {
            resetChipState()
            return null
        }
        // 保留原始空格：首尾空格也占列，且必须与逐字时间的偏移保持一致
        val text = line.text
        if (text.isBlank()) {
            resetChipState()
            return null
        }

        val chars = buildChipChars(text)
        if (chars.isEmpty()) {
            resetChipState()
            return null
        }

        val totalColumns = chars.sumOf { it.width }
        if (totalColumns <= STATUS_CHIP_COLUMNS) {
            chipLineKey = LyricChipLineKey(text, line.startTime, line.endTime)
            chipShownRange = chars.indices.first..chars.lastIndex
            return text
        }

        val key = LyricChipLineKey(text, line.startTime, line.endTime)
        if (chipLineKey != key) {
            chipLineKey = key
            chipShownRange = null
        }

        val currentIndex = findChipCurrentIndex(line, info, chars, totalColumns)
        val currentShown = chipShownRange
        var shown: IntRange
        if (currentShown == null || currentIndex < currentShown.first) {
            // 首次显示或向后拖动时，从行首重新开始标记
            shown = buildNextChipRange(chars, 0)
        } else if (currentIndex > currentShown.last) {
            // 播放位置越过已标记区间，从未标记部分继续切下一段
            shown = currentShown
            while (currentIndex > shown.last) {
                val nextStart = shown.last + 1
                if (nextStart >= chars.size) break
                shown = buildNextChipRange(chars, nextStart)
            }
        } else {
            shown = currentShown
        }
        chipShownRange = shown
        return renderChipRange(chars, shown)
    }

    /** 从 startIndex 起取最多 14 列；到行尾仍不足时向已标记部分倒推补足 */
    private fun buildNextChipRange(chars: List<ChipChar>, startIndex: Int): IntRange {
        val endIndex = findChipEndIndex(chars, startIndex)
        var start = startIndex
        var usedColumns = (startIndex..endIndex).sumOf { chars[it].width }
        if (endIndex == chars.lastIndex && usedColumns < STATUS_CHIP_COLUMNS) {
            while (start > 0) {
                val previous = chars[start - 1]
                if (usedColumns + previous.width > STATUS_CHIP_COLUMNS) break
                usedColumns += previous.width
                start--
            }
        }
        return start..endIndex
    }

    /** 从起始字符起，找到不超过 14 列的最远结束字符 */
    private fun findChipEndIndex(chars: List<ChipChar>, startIndex: Int): Int {
        var usedColumns = 0
        for (index in startIndex until chars.size) {
            val width = chars[index].width
            if (usedColumns + width > STATUS_CHIP_COLUMNS) return index - 1
            usedColumns += width
        }
        return chars.lastIndex
    }

    private fun renderChipRange(chars: List<ChipChar>, range: IntRange): String? =
        chars.subList(range.first, range.last + 1)
            .joinToString("") { it.text }
            .takeIf { it.isNotEmpty() }

    private fun resetChipState() {
        chipLineKey = null
        chipShownRange = null
    }

    /** 按 Unicode code point 拆分歌词，并记录每个字符占用的显示列数 */
    private fun buildChipChars(text: String): List<ChipChar> {
        val result = mutableListOf<ChipChar>()
        var offset = 0
        var column = 0
        while (offset < text.length) {
            val codePoint = text.codePointAt(offset)
            val width = chipCharWidth(codePoint)
            if (width > 0) {
                result.add(
                    ChipChar(
                        text = String(Character.toChars(codePoint)),
                        width = width,
                        startColumn = column,
                        sourceOffset = offset,
                    )
                )
                column += width
            }
            offset += Character.charCount(codePoint)
        }
        return result
    }

    /** 中文、全角、韩文和 emoji 按 2 列计算；空格始终算 1 列；组合字符不占列 */
    private fun chipCharWidth(codePoint: Int): Int {
        if (Character.getType(codePoint) in setOf(
                Character.NON_SPACING_MARK.toInt(),
                Character.ENCLOSING_MARK.toInt(),
                Character.COMBINING_SPACING_MARK.toInt(),
            )
        ) {
            return 0
        }
        if (Character.isSpaceChar(codePoint) || Character.isWhitespace(codePoint)) {
            return 1
        }
        return when {
            codePoint in 0x1100..0x115F -> 2
            codePoint == 0x2329 || codePoint == 0x232A -> 2
            codePoint in 0x2E80..0xA4CF && codePoint != 0x303F -> 2
            codePoint in 0xAC00..0xD7A3 -> 2
            codePoint in 0xF900..0xFAFF -> 2
            codePoint in 0xFE10..0xFE19 -> 2
            codePoint in 0xFE30..0xFE6F -> 2
            codePoint in 0xFF00..0xFF60 -> 2
            codePoint in 0xFFE0..0xFFE6 -> 2
            codePoint in 0x1F300..0x1FAFF -> 2
            codePoint in 0x20000..0x3FFFD -> 2
            else -> 1
        }
    }

    /** 找到当前播放位置对应的字符下标；逐字时间不可用时将行时长按列平分 */
    private fun findChipCurrentIndex(
        line: LyricLine,
        info: LyricLiveUpdateInfo,
        chars: List<ChipChar>,
        totalColumns: Int,
    ): Int {
        val words = line.words.filter { it.word.isNotBlank() }
        val hasWordTimings = words.any { it.endTime > it.startTime }
        if (hasWordTimings) {
            val index = words.indexOfFirst { info.lyricTimeMs in it.startTime..it.endTime }
                .takeIf { it >= 0 }
                ?: words.indexOfLast { it.startTime <= info.lyricTimeMs }.takeIf { it >= 0 }
                ?: 0

            var searchFrom = 0
            var foundOffset = -1
            for (wordIndex in 0..index) {
                val token = words[wordIndex].word
                val position = line.text.indexOf(token, searchFrom)
                if (position < 0) {
                    foundOffset = -1
                    break
                }
                if (wordIndex == index) {
                    foundOffset = position
                    break
                }
                searchFrom = position + token.length
            }
            if (foundOffset >= 0) {
                return chars.indexOfFirst { it.sourceOffset >= foundOffset }
                    .takeIf { it >= 0 } ?: 0
            }
        }

        val duration = line.endTime - line.startTime
        if (duration <= 0) return 0
        val progress = ((info.lyricTimeMs - line.startTime).toFloat() / duration).coerceIn(0f, 1f)
        val targetColumn = (progress * totalColumns).toInt().coerceIn(0, totalColumns - 1)
        return chars.indexOfFirst { targetColumn < it.startColumn + it.width }
            .takeIf { it >= 0 } ?: 0
    }

    private fun canPostPromotedNotifications(): Boolean {
        // Compat 在 API 36 以下返回 false，无需额外版本判断
        return NotificationManagerCompat.from(context).canPostPromotedNotifications()
    }

    /**
     * 转义歌词中的反斜杠与双引号，避免通知内容中的引号破坏系统对文本的解析。
     */
    private fun String.escapeNotificationText(): String =
        replace("\\", "\\\\").replace("\"", "\\\"")

    /**
     * 构建通知文本
     *
     * 将歌词行的多个部分（主歌词、翻译、音译）组合成多行文本。
     * 只显示非空的部分，并去除重复内容。
     *
     * @param currentLine 当前歌词行
     * @return 格式化后的通知文本
     */
    private fun buildNotificationText(currentLine: LyricLine?): String {
        if (currentLine == null) return ""

        val lines = listOf(
            currentLine.text,
            currentLine.translation,
            currentLine.transliteration
        )
            .mapNotNull { it?.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        return lines.joinToString(separator = "\n")
    }

    /** 用户主动划掉通知：停止自动重建，避免反复弹出被关闭的实时更新 */
    open fun onDismissedByUser() {
        dismissed = true
        cancelInternal()
    }

    open fun cancel() {
        dismissed = false
        cancelInternal()
    }

    private fun cancelInternal() {
        // 切段标记不再对应任何可见通知，立即清除
        resetChipState()

        // 如果通知已经不处于激活状态，则跳过取消操作，避免频繁调用 cancel() 触发频率限制
        // 如果状态为 null (未知)，则执行一次取消以确保安全
        if (isNotificationActive == false) return

        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)

        // 重置状态
        isNotificationActive = false
        lastNotificationText = null
        lastOngoingState = null
        lastLiveUpdateKey = null
    }

    private fun createDeleteIntent(): PendingIntent {
        val intent = Intent(ACTION_LYRIC_NOTIFICATION_DISMISSED)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(context, REQUEST_CODE_DELETE, intent, flags)
    }

    private fun hasNotificationPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun createOpenAppIntent(): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getActivity(context, REQUEST_CODE_OPEN_APP, intent, flags)
    }

    private fun createChannelIfNeeded() {

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing != null) return

        val channel = NotificationChannel(
            CHANNEL_ID,
            "实时歌词",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "显示当前播放歌词行"
            setShowBadge(false)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            setSound(null, null)
            enableVibration(false)
        }

        manager.createNotificationChannel(channel)
    }

    companion object {
        const val ACTION_LYRIC_NOTIFICATION_DISMISSED =
            "io.github.zeehan2005.scoremuse.service.ACTION_LYRIC_NOTIFICATION_DISMISSED"

        private const val CHANNEL_ID = "lyric_live_channel"
        private const val NOTIFICATION_ID = 20021
        private const val REQUEST_CODE_OPEN_APP = 9001
        private const val REQUEST_CODE_DELETE = 9002
        private const val STATUS_CHIP_COLUMNS = 14
    }
}
