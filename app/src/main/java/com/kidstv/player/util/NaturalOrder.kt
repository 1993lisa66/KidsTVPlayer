package com.kidstv.player.util

import com.kidstv.player.data.db.MediaItemEntity

/**
 * 文件名自然序：`02_x` 排在 `10_y` 前面，而不是按字符串比成 `10` < `2`。
 *
 * 为什么不直接用数据库的 `ORDER BY season, episode, title`：
 * 素材大量是 `01_xxx.mp4` / `46_yyy.mp4` 这类编号命名，集号是从文件名里猜出来的，
 * 一旦刮削（TMDB / NFO）把 season/episode 改写成别的值或 null，集数顺序就会散架。
 * 实测出现过「第 2 集播完直接跳到第 46 集」——连播顺序和列表顺序一起乱。
 *
 * 文件名本身是家长排好的，按它做自然序最可靠：合集列表与自动连播共用这一个比较器，
 * 保证「列表里看到的顺序 = 连播的顺序」。
 */
object NaturalOrder {

    val byFileName: Comparator<MediaItemEntity> = Comparator { a, b ->
        compare(fileNameOf(a), fileNameOf(b))
    }

    private fun fileNameOf(item: MediaItemEntity): String =
        item.filePath.substringAfterLast('/')

    /** 逐段比较：连续数字按数值比，其余按字符比（忽略大小写） */
    fun compare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]
            val cb = b[j]

            if (ca.isDigit() && cb.isDigit()) {
                var endA = i
                var endB = j
                while (endA < a.length && a[endA].isDigit()) endA++
                while (endB < b.length && b[endB].isDigit()) endB++
                // 去掉前导零再比长度，长度相同才逐位比，避免大数字溢出
                val numA = a.substring(i, endA).trimStart('0')
                val numB = b.substring(j, endB).trimStart('0')
                val diff = if (numA.length != numB.length) {
                    numA.length - numB.length
                } else {
                    numA.compareTo(numB)
                }
                if (diff != 0) return diff
                i = endA
                j = endB
                continue
            }

            val x = ca.lowercaseChar()
            val y = cb.lowercaseChar()
            if (x != y) return x.compareTo(y)
            i++
            j++
        }
        return (a.length - i) - (b.length - j)
    }
}
