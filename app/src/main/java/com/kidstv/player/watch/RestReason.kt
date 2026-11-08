package com.kidstv.player.watch

/** 熄屏原因。只保留「本轮时长用尽」一种，枚举留着是为了给遮罩传参、后续扩展。 */
enum class RestReason {
    /** 本轮观看时长用尽 —— 长按 OK 答题可再续一轮 */
    SESSION
}
