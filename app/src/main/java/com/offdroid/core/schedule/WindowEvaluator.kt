package com.offdroid.core.schedule

import com.offdroid.core.model.ScheduleWindow
import com.offdroid.core.model.WindowState
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

object WindowEvaluator {
    /**
     * Windows use the local wall clock. A window whose end is earlier than its start crosses midnight.
     * Empty list means downloads are always allowed.
     */
    fun evaluate(nowMs: Long, windows: List<ScheduleWindow>, zone: ZoneId): WindowState {
        if (windows.isEmpty()) return WindowState(open = true, nextBoundaryEpochMs = null)

        val now = Instant.ofEpochMilli(nowMs)
        val today = now.atZone(zone).toLocalDate()
        var open = false
        var next: Instant? = null

        for (window in windows) {
            val startTime = LocalTime.of(window.startMinute / 60, window.startMinute % 60)
            val endTime = LocalTime.of(window.endMinute / 60, window.endMinute % 60)
            for (offset in -1..8) {
                val date = today.plusDays(offset.toLong())
                if (date.dayOfWeek.value !in window.days) continue

                val start = ZonedDateTime.of(date, startTime, zone).toInstant()
                val endDate = if (window.endMinute <= window.startMinute) date.plusDays(1) else date
                val end = ZonedDateTime.of(endDate, endTime, zone).toInstant()

                if (!now.isBefore(start) && now.isBefore(end)) open = true
                if (start.isAfter(now) && (next == null || start.isBefore(next))) next = start
                if (end.isAfter(now) && (next == null || end.isBefore(next))) next = end
            }
        }
        return WindowState(open, next?.toEpochMilli())
    }

    fun validate(windows: List<ScheduleWindow>): String? {
        if (windows.size > 16) return "最多设置 16 个下载时段"
        for (window in windows) {
            if (window.days.isEmpty() || window.days.any { it !in 1..7 }) return "请为每个时段选择至少一天"
            if (window.startMinute !in 0..1439 || window.endMinute !in 0..1439) return "时间格式不正确"
            if (window.startMinute == window.endMinute) return "开始时间和结束时间不能相同"
        }
        return null
    }
}
