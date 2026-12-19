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

/**
 * 状态栏 chip 的单个显示列。
 *
 * 全角字符占两列：首列保存字符，次列 text 为空，保证切段时不会拆开一个字。
 */
private data class ChipSlot(
    val text: String,
    val sourceOffset: Int,
) {
    val isPlaceholder: Boolean get() = text.isEmpty()
}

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
     * 歌词行按显示列拆成列表：宽字符占“字符 + 空占位列”两格。
     * 已显示过的区间会被标记；播放位置仍在标记区间内时保持文本不变，
     * 进入未标记部分后从标记区间之后取最多 14 列。
     * 若末列后紧跟空占位列，则本段少取一列，使宽字符完整落到下一段。
     * 若到行尾仍不足 14 列，则向已标记部分倒推补足，保证行尾字符不会被漏掉。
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

        val slots = buildChipSlots(text)
        if (slots.isEmpty()) {
            resetChipState()
            return null
        }

        if (slots.size <= STATUS_CHIP_COLUMNS) {
            chipLineKey = LyricChipLineKey(text, line.startTime, line.endTime)
            chipShownRange = slots.indices.first..slots.lastIndex
            return text
        }

        val key = LyricChipLineKey(text, line.startTime, line.endTime)
        if (chipLineKey != key) {
            chipLineKey = key
            chipShownRange = null
        }

        val currentIndex = findChipCurrentIndex(line, info, slots)
        val currentShown = chipShownRange
        var shown: IntRange
        if (currentShown == null || currentIndex < currentShown.first) {
            // 首次显示或向后拖动时，从行首重新开始标记
            shown = buildNextChipRange(slots, 0)
        } else if (currentIndex > currentShown.last) {
            // 播放位置越过已标记区间，从未标记部分继续切下一段
            shown = currentShown
            while (currentIndex > shown.last) {
                val nextStart = shown.last + 1
                if (nextStart >= slots.size) break
                shown = buildNextChipRange(slots, nextStart)
            }
        } else {
            shown = currentShown
        }
        chipShownRange = shown
        return renderChipRange(slots, shown)
    }

    /**
     * 从 startIndex 起取最多 14 列。
     *
     * 若末列后紧跟空占位列，说明末列是宽字符的首列，本段回退一列，
     * 让这个字完整出现在下一段；到行尾仍不足 14 列时向已标记部分倒推补足。
     */
    private fun buildNextChipRange(slots: List<ChipSlot>, startIndex: Int): IntRange {
        var endIndex = findChipEndIndex(slots, startIndex)
        if (endIndex < slots.lastIndex && slots[endIndex + 1].isPlaceholder) {
            endIndex--
        }

        var start = startIndex
        var usedColumns = endIndex - start + 1
        if (endIndex == slots.lastIndex && usedColumns < STATUS_CHIP_COLUMNS) {
            while (start > 0) {
                if (slots[start - 1].isPlaceholder) {
                    // 空占位列属于前一个宽字符，需连同它的首列一起纳入
                    if (start < 2 || usedColumns + 2 > STATUS_CHIP_COLUMNS) break
                    usedColumns += 2
                    start -= 2
                } else {
                    if (usedColumns + 1 > STATUS_CHIP_COLUMNS) break
                    usedColumns++
                    start--
                }
            }
        }
        return start..endIndex
    }

    /** 每个槽位占一列，从 startIndex 起最多取 14 列 */
    private fun findChipEndIndex(slots: List<ChipSlot>, startIndex: Int): Int =
        (startIndex + STATUS_CHIP_COLUMNS - 1).coerceAtMost(slots.lastIndex)

    private fun renderChipRange(slots: List<ChipSlot>, range: IntRange): String? =
        slots.subList(range.first, range.last + 1)
            .joinToString("") { it.text }
            .takeIf { it.isNotEmpty() }

    private fun resetChipState() {
        chipLineKey = null
        chipShownRange = null
    }

    /** 按 Unicode code point 拆分歌词；宽字符拆成“字符 + 空占位列”两个槽位 */
    private fun buildChipSlots(text: String): List<ChipSlot> {
        val result = mutableListOf<ChipSlot>()
        var offset = 0
        while (offset < text.length) {
            val codePoint = text.codePointAt(offset)
            val width = chipCharWidth(codePoint)
            if (width > 0) {
                val char = String(Character.toChars(codePoint))
                result.add(ChipSlot(char, offset))
                repeat(width - 1) { result.add(ChipSlot("", offset)) }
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

    /** 找到当前播放位置对应的列槽位下标；时间轴单位无有效时间时按行时长平分列数 */
    private fun findChipCurrentIndex(
        line: LyricLine,
        info: LyricLiveUpdateInfo,
        slots: List<ChipSlot>,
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
                    // 时间轴单位可能只是音节而非空格单词，以该单位末字符为基准
                    foundOffset = position + token.offsetByCodePoints(token.length, -1)
                    break
                }
                searchFrom = position + token.length
            }
            if (foundOffset >= 0) {
                return slots.indexOfFirst { it.sourceOffset >= foundOffset }
                    .takeIf { it >= 0 } ?: 0
            }
        }

        val duration = line.endTime - line.startTime
        if (duration <= 0) return 0
        val progress = ((info.lyricTimeMs - line.startTime).toFloat() / duration).coerceIn(0f, 1f)
        val target = (progress * slots.size).toInt().coerceIn(0, slots.lastIndex)
        // 落在宽字符的占位列时回退到该字符首列，避免从半个字符开始显示
        return if (slots[target].isPlaceholder && target > 0) target - 1 else target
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
