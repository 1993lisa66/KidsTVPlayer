package com.kidstv.player.util

import java.io.File

/**
 * 找视频旁边的字幕（不依赖刮削，纯按文件名匹配）。
 *
 * 常见命名：
 * ```
 * 001_第001集.mkv
 * 001_第001集.srt            ← 同名，最优先
 * 001_第001集.zh.srt         ← 语言后缀
 * 001_第001集.chs.ass
 * 001_第001集.中文字幕.srt
 * Subs/001_第001集.srt       ← 子目录
 * ```
 *
 * 优先同名 → 中文/简中后缀 → 任意以视频名开头的字幕；同优先级里 .ass/.ssa 排在
 * .srt 前面（ASS 带排版，动画片基本都靠它）。
 */
object SubtitleFinder {

    private val EXTS = listOf("ass", "ssa", "srt", "vtt", "smi", "sub")

    /** 语言/版本后缀，用于给候选打分 */
    private val ZH_HINTS = listOf("zh", "chs", "chi", "sc", "cn", "中字", "中文", "简体", "简中")

    fun find(video: File): File? {
        val dir = video.parentFile ?: return null
        val base = video.nameWithoutExtension

        val pool = ArrayList<File>()
        collect(dir, base, pool)
        // 也看一眼 Subs / 字幕 子目录，很多压制组习惯把字幕放这里
        listOf("Subs", "subs", "字幕", "Subtitle").forEach { name ->
            val sub = File(dir, name)
            if (sub.isDirectory) collect(sub, base, pool)
        }
        if (pool.isEmpty()) return null

        return pool.sortedWith(
            compareByDescending<File> { it.nameWithoutExtension.equals(base, ignoreCase = true) }
                .thenByDescending { hasZhHint(it.name) }
                .thenByDescending { extRank(it) }
        ).firstOrNull()
    }

    private fun collect(dir: File, base: String, out: MutableList<File>) {
        val files = dir.listFiles() ?: return
        files.forEach { file ->
            if (file.isDirectory || !file.isFile) return@forEach
            val ext = file.extension.lowercase()
            if (ext !in EXTS) return@forEach
            // 只认「以视频名开头」的字幕，避免把隔壁那集的字幕挂上来
            if (!file.name.startsWith(base, ignoreCase = true)) return@forEach
            out.add(file)
        }
    }

    private fun hasZhHint(name: String): Boolean {
        val lower = name.lowercase()
        return ZH_HINTS.any { lower.contains(it) }
    }

    /** ASS/SSA 排前：带样式，动画字幕基本靠它 */
    private fun extRank(file: File): Int = when (file.extension.lowercase()) {
        "ass", "ssa" -> 3
        "srt" -> 2
        "vtt", "smi", "sub" -> 1
        else -> 0
    }

    /** ExoPlayer 需要显式的 MIME，猜错会直接忽略字幕 */
    fun mimeOf(file: File): String = when (file.extension.lowercase()) {
        "ass", "ssa" -> "text/x-ssa"
        "vtt" -> "text/vtt"
        "smi" -> "application/x-subrip"
        else -> "application/x-subrip"
    }
}
