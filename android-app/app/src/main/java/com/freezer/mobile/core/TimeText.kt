package com.freezer.mobile.core

import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/** Relative and absolute time text for the sync banners and log rows. */
object TimeText {

    private val isoMillis: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

    private val isoSeconds: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC)

    private val localDate: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneId.systemDefault())

    /** ISO-8601 UTC with millis, the shape `/api/logs` rows use. */
    fun nowIso(): String = isoMillis.format(Instant.now())

    fun nowMillis(): Long = System.currentTimeMillis()

    fun toIso(epochMillis: Long): String = isoMillis.format(Instant.ofEpochMilli(epochMillis))

    /** Parses the server's `updatedAt`/`at` values, tolerating both precisions. */
    fun parseIso(raw: String?): Instant? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        return runCatching { Instant.parse(text) }.getOrNull()
            ?: runCatching {
                java.time.LocalDateTime.parse(text.replace("Z", ""), DateTimeFormatter.ISO_LOCAL_DATE_TIME)
                    .toInstant(ZoneOffset.UTC)
            }.getOrNull()
    }

    /** `3 小时前`, `刚刚`, `2 天前` - used by the offline banner. */
    fun relative(epochMillis: Long, now: Long = nowMillis()): String {
        if (epochMillis <= 0L) return "从未同步"
        val instant = Instant.ofEpochMilli(epochMillis)
        val current = Instant.ofEpochMilli(now)
        val minutes = ChronoUnit.MINUTES.between(instant, current)
        return when {
            minutes < 1 -> "刚刚"
            minutes < 60 -> "$minutes 分钟前"
            minutes < 60 * 24 -> "${minutes / 60} 小时前"
            minutes < 60 * 24 * 30 -> "${minutes / (60 * 24)} 天前"
            else -> localDate.format(instant)
        }
    }

    fun dateOf(epochMillis: Long): String =
        if (epochMillis <= 0L) "" else localDate.format(Instant.ofEpochMilli(epochMillis))

    /** True when a value looks like an ISO timestamp rather than a plain `2026-03-01` date. */
    fun looksLikeTimestamp(raw: String?): Boolean {
        val text = raw?.trim().orEmpty()
        return text.contains('T') && (text.endsWith("Z") || text.contains('+'))
    }

    fun secondsIso(instant: Instant): String = isoSeconds.format(instant)
}
