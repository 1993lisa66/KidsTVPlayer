package com.kidstv.player.data.live

/**
 * 一个直播频道。
 *
 * 只保留播放和展示要用的四个字段 —— 节目单（EPG）这件事在儿童影院里没有位置，
 * 孩子看的是「点开就播」，不需要看到接下来演什么。
 */
data class LiveChannel(
    val name: String,
    /** 分组名，来自 m3u 的 group-title；没有分组时为空串 */
    val group: String,
    /** 台标地址，可能为空（很多源不提供） */
    val logo: String?,
    /** 播放地址，通常是 m3u8 */
    val url: String
) {
    /** 频道名的稳定标识：m3u 里没有 id，用「分组 + 名字」在列表里定位 */
    val key: String get() = "$group/$name"
}

/** 订阅里的一个分组及其频道数，网页端勾选分组时用 */
data class LiveGroup(
    val name: String,
    val count: Int
)

/** 「测试订阅」的结果：让家长在保存前就能看到这份源里到底有什么 */
data class LiveProbe(
    val total: Int,
    val groups: List<LiveGroup>
)

/**
 * 直播订阅配置。
 *
 * 刻意**不做分组过滤**：订阅里有什么就展示什么，分组只作为频道墙顶部的浏览胶囊。
 * 「哪些台孩子能看」这件事交给进门那道 PIN —— 家长不在场时进不去，
 * 进去了就是完整的台列表。少一层白名单，也就少一处「明明源里有、电视上找不到」的困惑。
 */
data class LiveConfig(
    /** M3U 订阅地址，例如 http://192.168.5.18:1905/interface.m3u */
    val url: String = "",
    val enabled: Boolean = false
) {
    val usable: Boolean get() = enabled && url.isNotBlank()

    /** 只允许 http(s)：这份地址是家长自己填的，不该让 file:// 之类的 scheme 进来 */
    val normalizedUrl: String
        get() = url.trim().let {
            when {
                it.isEmpty() -> ""
                it.startsWith("http://") || it.startsWith("https://") -> it
                else -> "http://$it"
            }
        }
}
