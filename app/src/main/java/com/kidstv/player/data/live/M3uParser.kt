package com.kidstv.player.data.live

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/**
 * M3U / M3U8 播放列表解析。
 *
 * 只认两种行：
 *   - `#EXTINF:<时长> 属性...,频道名`
 *   - 紧跟着的地址行
 * 另外兼容 `#EXTGRP:分组`（部分广电源用它给后续频道归组）。
 *
 * 关键的一件事是**合并镜像**：聚合源里 CCTV1 常常连着写十几遍，每遍一个地址。
 * 它们共用一个「分组 + 台名」，这里合并成一条频道、地址按顺序收进 `sources`，
 * 播放页在一个放不出来时往后换。不合并的话频道墙就是一面重复的墙，
 * 而且第一个镜像挂了就再也点不开。
 *
 * 不依赖第三方库：格式就这么点东西，多引一个包不如把边界情况写清楚。
 */
object M3uParser {

    /**
     * 属性解析。值一定在双引号里，所以用 `key="value"` 整体匹配，
     * 避免 `group-title="体育,赛事"` 这种值里带逗号的情况被逗号切坏。
     *
     * `[^"]*` 也顺带吃住了值里的空格 —— 有些源的 tvg-logo 就长这样：
     * `logo/20261108 07:31.png`。
     */
    private val ATTR = Regex("([A-Za-z0-9_-]+)=\"([^\"]*)\"")

    /** 一个台最多留这么多个镜像：再多只是把「试一遍」的时间拉长 */
    private const val MAX_MIRRORS = 20

    /** 合并用的名字归一：连续空白（含全角空格）压成一个，用于比较 */
    private val SPACES = Regex("[\\s\\u00A0\\u3000]+")

    fun parse(text: String): List<LiveChannel> {
        // LinkedHashMap：保持源里的顺序，频道墙的排列和家长的预期一致
        val merged = LinkedHashMap<String, LiveChannel>()
        var pending: Pending? = null
        // #EXTGRP 在部分源里出现在 EXTINF 之前，用它给「下一个频道」预置分组
        var pendingGroup = ""

        for (raw in text.lineSequence()) {
            val line = raw.trim().removePrefix("\uFEFF")
            if (line.isEmpty()) continue

            when {
                line.startsWith("#EXTM3U") -> {
                    // 头部常带 `x-tvg-url="…/e.xml.gz"`（EPG 地址）。这里不消费：
                    // 儿童影院不做节目单，存下来只多一份会过期的东西。
                    pending = null
                    pendingGroup = ""
                }

                line.startsWith("#EXTINF") -> {
                    val attrs = ATTR.findAll(line).associate {
                        it.groupValues[1].lowercase() to it.groupValues[2]
                    }
                    // 频道名在最后一个属性引号之后；没有属性时在第一个逗号之后。
                    // 不能用 split(',')：属性值里可能带逗号，名字里也可能带逗号。
                    val quoteEnd = line.lastIndexOf('"')
                    val tail = if (quoteEnd >= 0) {
                        line.substring(quoteEnd + 1)
                    } else {
                        line.substringAfter(':', "")
                    }
                    val name = tail.substringAfter(',', tail).trim()
                        .ifBlank { attrs["tvg-name"].orEmpty().trim() }
                        .ifBlank { "未命名频道" }

                    pending = Pending(
                        name = name,
                        group = attrs["group-title"]?.trim().orEmpty().ifBlank { pendingGroup },
                        logo = cleanLogo(attrs["tvg-logo"])
                    )
                }

                line.startsWith("#EXTGRP:") -> {
                    val group = line.substringAfter(':').trim()
                    // 有「待配对」的 EXTINF 就补给这一条，否则留给下一条
                    pending = pending?.let { it.copy(group = it.group.ifBlank { group }) }
                    pendingGroup = group
                }

                line.startsWith("#") -> {
                    // 其他指令（#EXTVLCOPT、#KODIPROP 等）一律忽略：
                    // 它们大多是给 VLC/Kodi 的提示，ExoPlayer 不认，也不该透传
                }

                else -> {
                    val current = pending
                    if (current != null && isPlayable(line)) {
                        merge(merged, current, line)
                    }
                    pending = null
                    pendingGroup = ""
                }
            }
        }
        return merged.values
            // 「更新时间」不是频道：很多聚合源会在开头塞一条记录「这份列表是哪天更新的」，
            // 台名长这样：`20261108 07:31`，地址是一段随手拍的宣传流。
            // 它既播不出内容，又会在频道墙顶上占一个分组、在「全部」里占第一行。
            .filterNot { it.group == UPDATE_GROUP }
            .map { it.copy(sources = sortByQuality(it.sources)) }
    }

    /** 聚合源用这个分组名标记「列表更新时间」，不是真的频道 */
    private const val UPDATE_GROUP = "更新时间"

    /**
     * 镜像按清晰度排一遍。
     *
     * 同一台的多路镜像里，画质常常差得很远（`/3m1080p/cctv1.m3u8` 和
     * `/live/cctv1.m3u8` 可能是两个清晰度）。而源里的第一条往往是最早收录、
     * 也最旧的那个流 —— 用户看到「这个台怎么这么糊」，多半就是起播选到了它。
     *
     * 只按地址里的标记排序，判不出来的一律保持源里的顺序（稳定排序）：
     * 瞎猜只会把原本能用的首选地址换掉。
     */
    private fun sortByQuality(sources: List<String>): List<String> =
        sources.sortedByDescending { qualityScore(it) }

    fun qualityOf(url: String): Int = qualityScore(url)

    private fun qualityScore(url: String): Int {
        val value = url.lowercase()
        return when {
            value.contains("4k") || value.contains("2160") || value.contains("uhd") -> 50
            value.contains("1080") || value.contains("fhd") -> 40
            // `hd` 会误命中一些无关键（hdzhibo / chd），但最坏也只是换个顺序，
            // 而漏掉它等于白白丢掉最常见的一个「高清」标记
            value.contains("hd") || value.contains("gaoqing") -> 30
            value.contains("720") -> 20
            value.contains("sd") || value.contains("biaoqing") -> 5
            else -> 10
        }
    }

    /**
     * 文件解码。
     *
     * 国内流传的 m3u 一半是 GBK（老的 Windows 编辑器存的），按 UTF-8 读会得到
     * 一整屏乱码台名。先按 UTF-8 严格解，抛错再退回 GBK —— 顺序不能反：
     * UTF-8 的中文被当 GBK 解一样是乱码，而 GBK 文本里有非法 UTF-8 字节序列，
     * 严格模式能可靠地把它认出来。
     */
    fun decode(bytes: ByteArray): String {
        val utf8 = runCatching {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        }.getOrNull()
        if (utf8 != null) return utf8
        return runCatching { String(bytes, charset("GBK")) }
            .getOrElse { String(bytes, Charsets.UTF_8) }
    }

    /** 台标地址：只要 http(s)，并把空格转义 —— URL 里出现裸空格 Glide 和 OkHttp 都会拒绝 */
    private fun cleanLogo(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (!value.startsWith("http", ignoreCase = true)) return null
        return value.replace(" ", "%20").replace("\u3000", "%20")
    }

    /** 只收 http(s)：源里偶尔混着本地路径或 `rtmp://`，那些在这台机器上放不出来 */
    private fun isPlayable(url: String): Boolean =
        url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)

    private fun merge(
        target: LinkedHashMap<String, LiveChannel>,
        item: Pending,
        url: String
    ) {
        val key = dedupeKey(item.group, item.name)
        val existing = target[key]
        if (existing == null) {
            target[key] = LiveChannel(item.name, item.group, item.logo, listOf(url))
            return
        }
        // 先按源里的顺序收，最后统一按清晰度重排（见 sortByQuality）：
        // 同一个台后面的几遍往往只是「备胎」，保留原顺序才能保证
        // 判不出画质时行为可复现 —— 每次起播都从同一个地址开始。
        val sources = when {
            existing.sources.size >= MAX_MIRRORS -> existing.sources
            existing.sources.contains(url) -> existing.sources
            else -> existing.sources + url
        }
        target[key] = existing.copy(
            // 第一条没给台标时，用后面某条补上
            logo = existing.logo ?: item.logo,
            sources = sources
        )
    }

    /** 「分组 + 台名」归一后比较：`CCTV1` / `cctv1` / 末尾多空格 是同一个台 */
    private fun dedupeKey(group: String, name: String): String =
        normalize(group) + '|' + normalize(name)

    private fun normalize(value: String): String =
        SPACES.replace(value.trim(), " ").lowercase()

    private data class Pending(
        val name: String,
        val group: String,
        val logo: String?
    )
}
