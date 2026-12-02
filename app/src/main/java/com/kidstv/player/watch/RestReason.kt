package com.kidstv.player.watch

/** 熄屏原因。 */
enum class RestReason {
    /** 本轮观看时长用尽 —— 长按 OK 答题可再续一轮 */
    SESSION,

    /** 今日累计时长达到上限 —— 答题不能解锁，只能等跨天或家长重置 */
    DAILY
}
