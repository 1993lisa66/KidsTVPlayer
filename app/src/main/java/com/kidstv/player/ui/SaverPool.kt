package com.kidstv.player.ui

import com.kidstv.player.R
import com.kidstv.player.data.SaverDeck
import com.kidstv.player.data.SettingsStore

/**
 * 熄屏 / 休息图池（PS10-02 / PS10-03）。
 *
 * 规则来自规格 §「熄屏等待」：
 *  1. 池子 12 张 16:9 插画，每次随机抽 1 张；
 *  2. **相邻两次绝不重复**（排除上一张）；
 *  3. 一副牌出完才重洗 —— 不是每次独立随机，否则 12 张里总有两张反复出现；
 *  4. 游标落 DataStore，杀进程后接着走，不会每次开机都从同一张开始。
 *
 * 以前是「随机起点 + 顺序轮播」：起点一样就整串一样，而且靠运气才不重复。
 */
object SaverPool {

    /** drawable-nodpi/rest_01..12.jpg，全部为 AI 生成的猫咪插画，1080p */
    private val ALL = intArrayOf(
        R.drawable.rest_01, R.drawable.rest_02, R.drawable.rest_03, R.drawable.rest_04,
        R.drawable.rest_05, R.drawable.rest_06, R.drawable.rest_07, R.drawable.rest_08,
        R.drawable.rest_09, R.drawable.rest_10, R.drawable.rest_11, R.drawable.rest_12
    )

    val size: Int get() = ALL.size

    /** 抽下一张，并把游标写回 DataStore。吊牌为空时现场洗一副。 */
    suspend fun next(settings: SettingsStore): Int {
        val saved = settings.saverDeck()
        // 排除上一张：即使 DataStore 里被写脏了也不会连着出同一张
        val deck = saved.remaining
            .filter { it in ALL.indices && it != saved.last }
            .toMutableList()

        if (deck.isEmpty()) {
            val shuffled = ALL.indices.shuffled().toMutableList()
            // 新一轮第一张不能等于上一张，否则「一轮出完才复位」的接缝处会重复
            if (shuffled.size > 1 && shuffled.first() == saved.last) {
                val other = shuffled.indexOfFirst { it != saved.last }
                if (other > 0) {
                    val head = shuffled[0]
                    shuffled[0] = shuffled[other]
                    shuffled[other] = head
                }
            }
            deck.addAll(shuffled)
        }

        val pick = deck.removeAt(0)
        settings.saveSaverDeck(SaverDeck(last = pick, remaining = deck))
        return ALL[pick]
    }
}
