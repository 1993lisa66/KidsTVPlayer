package com.kidstv.player.util

import java.util.Locale

object Formats {

    /** 秒 → "1 小时 05 分" / "12 分 30 秒" */
    fun watchTime(seconds: Long): String {
        val s = seconds.coerceAtLeast(0)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return when {
            h > 0 -> String.format(Locale.CHINA, "%d 小时 %02d 分", h, m)
            m > 0 -> String.format(Locale.CHINA, "%d 分 %02d 秒", m, sec)
            else -> String.format(Locale.CHINA, "%d 秒", sec)
        }
    }

    /** 毫秒 → "12:34" / "1:02:03" */
    fun clock(millis: Long): String {
        val total = (millis / 1000).coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) {
            String.format(Locale.CHINA, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.CHINA, "%02d:%02d", m, s)
        }
    }

    /**
     * 季集号。整套界面只说中文：以前这里给的是 `S01E05`，
     * 而旁边按钮写「第 1 季」，同一屏两种记法，孩子对不上。
     */
    fun episodeLabel(season: Int?, episode: Int?): String = when {
        season != null && season > 1 && episode != null ->
            String.format(Locale.CHINA, "第%d季·第%d集", season, episode)
        episode != null -> String.format(Locale.CHINA, "第 %d 集", episode)
        else -> ""
    }

    /** 字节 → "820 MB" / "1.4 GB"，遥控器列表里用，不做逐位精确 */
    fun size(bytes: Long): String {
        if (bytes <= 0L) return ""
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1.0 -> String.format(Locale.CHINA, "%.1f GB", gb)
            mb >= 1.0 -> String.format(Locale.CHINA, "%.0f MB", mb)
            else -> String.format(Locale.CHINA, "%.0f KB", kb)
        }
    }
}
