package com.kidstv.player.watch

/** 熄屏原因：决定遮罩上是否出算术题 */
enum class RestReason {
    /** 本轮观看时长用尽 —— 可答题续看 */
    SESSION,

    /** 今日总量用尽 —— 当日锁定，答题无效 */
    DAILY_LIMIT
}
