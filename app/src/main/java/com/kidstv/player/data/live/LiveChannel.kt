package com.kidstv.player.data.live

/**
 * 一个直播频道。
 *
 * 聚合源（各种 IPTV 仓库的成品 m3u）有个共同特征：同一个台写十几遍，
 * 每遍一个镜像地址。按行渲染就是一面「CCTV1 重复十二次」的墙 ——
 * 所以解析阶段就把它们按「分组 + 台名」合并成一条，镜像地址收进 [sources]，
 * 播放时由播放页逐个试，一个放不出来就换下一个。
 *
 * 只保留播放和展示要用的字段：节目单（EPG）在儿童影院里没有位置，
 * 孩子看的是「点开就播」，不需要看到接下来演什么。
 */
data class LiveChannel(
    val name: String,
    /** 分组名，来自 m3u 的 group-title；没有分组时为空串 */
    val group: String,
    /** 台标地址，可能为空（很多源不提供） */
    val logo: String?,
    /** 可播地址，按源里出现的顺序排列；同一个台的多个镜像都在这里 */
    val sources: List<String>
) {
    /** 起播地址（第一个镜像）。真正起播时会把整个 [sources] 交给播放页 */
    val url: String get() = sources.firstOrNull().orEmpty()

    /** 频道名的稳定标识：m3u 里没有 id，用「分组 + 名字」在列表里定位 */
    val key: String get() = "$group/$name"

    /** 镜像数量。>1 时播放页会在一个源放不出来时自动换源 */
    val mirrorCount: Int get() = sources.size
}

/** 订阅里的一个分组及其频道数 */
data class LiveGroup(
    val name: String,
    val count: Int
)

/**
 * 「测试订阅」的结果：让家长在保存前就能看到这份源里到底有什么。
 *
 * [total] 是合并后的频道数，[mirrors] 是合并前的地址条数 ——
 * 两个数差得越多，说明这份源里同一台塞的镜像越多，合并得越值。
 */
data class LiveProbe(
    val total: Int,
    val mirrors: Int,
    val groups: List<LiveGroup>
)

/** 直播源的两种来路 */
enum class LiveMode(val key: String) {
    /** 订阅地址：电视端自己去拉，适合放在自家局域网或能直连的地址 */
    URL("url"),

    /**
     * 导入文件：网页端把 .m3u 直接传上来，落在应用沙箱里。
     *
     * 这条路径是为「文件在手上、地址连不上」准备的 —— GitHub raw 和各种聚合
     * 站点的直链在国内网络下经常拉不动，而电视只有 2.4G Wi-Fi，
     * 与其让它反复超时，不如把几 MB 的播放列表一次性存到本地。
     */
    FILE("file");

    companion object {
        fun of(raw: String?): LiveMode = entries.firstOrNull { it.key == raw } ?: URL
    }
}

/**
 * 直播订阅配置。
 *
 * 刻意**不做分组过滤**：订阅里有什么就展示什么，分组只作为频道墙顶部的浏览胶囊。
 * 「哪些台孩子能看」这件事交给进门那道 PIN —— 家长不在场时进不去，
 * 进去了就是完整的台列表。少一层白名单，也就少一处「明明源里有、电视上找不到」的困惑。
 */
data class LiveConfig(
    /** M3U 订阅地址，例如 http://192.168.5.18:1905/interface.m3u */
    val url: String = DEFAULT_URL,
    /** 用地址还是用导入的文件；[LiveMode.FILE] 时不看 [url] */
    val mode: LiveMode = LiveMode.FILE,
    val enabled: Boolean = false,
    /**
     * 打开应用就直接进直播并起播。
     *
     * 默认关闭：这个 app 的主场景还是点播（本地片 + 网盘），开机就被拽进直播
     * 对想找动画片的孩子是打扰。把它做成开关，是因为当电视盒子用时确实需要
     * 「开机即看」—— 代价是绕过家长 PIN（开关由家长在网页端自己打开）。
     */
    val autoStart: Boolean = false
) {
    /** 文件模式下「有没有文件」要问 [LiveFileStore]，配置本身判不了，所以这里放行 */
    val usable: Boolean
        get() = enabled && (mode == LiveMode.FILE || url.isNotBlank())

    /** 只允许 http(s)：这份地址是家长自己填的，不该让 file:// 之类的 scheme 进来 */
    val normalizedUrl: String
        get() = url.trim().let {
            when {
                it.isEmpty() -> ""
                it.startsWith("http://") || it.startsWith("https://") -> it
                else -> "http://$it"
            }
        }

    companion object {
        /**
         * 内置默认源（`assets/live/live_lite.m3u`，CCSH/IPTV 的精简版）的等价在线地址。
         *
         * 直连 `raw.githubusercontent.com` 在国内网络下基本拉不动，统一走 ghfast 加速 ——
         * 和这份 m3u 里 logo / EPG 用的前缀是同一个。真拉了也能用，只是没有本地文件快。
         */
        const val DEFAULT_URL =
            "https://ghfast.top/https://raw.githubusercontent.com/CCSH/IPTV/refs/heads/main/live.m3u"

        /** 内置文件的等价直连地址，网页端「说明」里展示用 */
        const val DEFAULT_URL_RAW =
            "https://raw.githubusercontent.com/CCSH/IPTV/refs/heads/main/live.m3u"
    }
}
