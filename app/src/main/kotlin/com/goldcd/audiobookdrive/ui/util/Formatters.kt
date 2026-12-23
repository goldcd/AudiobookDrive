package com.goldcd.audiobookdrive.ui.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

object Formatters {

    fun formatDuration(ms: Long, forceHours: Boolean = false): String {
        val clamped = ms.coerceAtLeast(0L)
        val totalSec = clamped / 1000L
        val hours = totalSec / 3600L
        val minutes = (totalSec % 3600L) / 60L
        val seconds = totalSec % 60L
        return if (hours > 0L || forceHours) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    fun formatSignedDelta(deltaMs: Long): String {
        val sign = if (deltaMs >= 0L) "+" else "-"
        return "$sign${formatDuration(abs(deltaMs))}"
    }

    fun formatHumanDurationShort(ms: Long): String {
        if (ms <= 0L) return "Unknown length"
        val totalMin = (ms / 60_000L).coerceAtLeast(1L)
        val h = totalMin / 60L
        val m = totalMin % 60L
        return if (h > 0) "${h}h\u00A0${m}m" else "${m}m"
    }

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0\u00A0MB"
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        return when {
            bytes >= gb -> String.format(Locale.US, "%.2f\u00A0GB", bytes / gb)
            bytes >= mb -> String.format(Locale.US, "%.1f\u00A0MB", bytes / mb)
            else -> String.format(Locale.US, "%.0f\u00A0KB", bytes / kb)
        }
    }

    fun formatShortDate(epochMs: Long): String {
        if (epochMs <= 0L) return ""
        return runCatching {
            SimpleDateFormat("d MMM yyyy", Locale.getDefault())
                .format(Date(epochMs))
                .replace(' ', '\u00A0')
        }.getOrDefault("")
    }
}
