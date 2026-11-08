package com.kidstv.player.data.live

/**
 * M3U / M3U8 播放列表解析。
 *
 * 只认两种行：
 *   - `#EXTINF:<时长> 属性...,频道名`
 *   - 紧跟着的地址行
 * 另外兼容 `#EXTGRP:分组`（部分广电源用它给后续频道归组）。
 *
 * 不依赖第三方库：格式就这么点东西，多引一个包不如把边界情况写清楚。
 */
object M3uParser {

    /**
     * 属性解析。值一定在双引号里，所以用 `key="value"` 整体匹配，
     * 避免 `group-title="体育,赛事"` 这种值里带逗号的情况被逗号切坏。
     */
    private val ATTR = Regex("([A-Za-z0-9_-]+)=\"([^\"]*)\"")

    fun parse(text: String): List<LiveChannel> {
        val result = ArrayList<LiveChannel>()
        var pending: LiveChannel? = null
        // #EXTGRP 在部分源里出现在 EXTINF 之前，用它给「下一个频道」预置分组
        var pendingGroup = ""

        for (raw in text.lineSequence()) {
            val line = raw.trim().removePrefix("\uFEFF")
            if (line.isEmpty()) continue

            when {
                line.startsWith("#EXTM3U") -> {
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

                    pending = LiveChannel(
                        name = name,
                        group = attrs["group-title"]?.trim().orEmpty().ifBlank { pendingGroup },
                        logo = attrs["tvg-logo"]?.trim()?.takeIf { it.startsWith("http") },
                        url = ""
                    )
                }

                line.startsWith("#EXTGRP:") -> {
                    val group = line.substringAfter(':').trim()
                    // 有「待配对」的 EXTINF 就补给这一条，否则留给下一条
                    pending = pending?.copy(group = pending?.group?.takeIf { it.isNotBlank() } ?: group)
                    pendingGroup = group
                }

                line.startsWith("#") -> {
                    // 其他指令（#EXTVLCOPT、#KODIPROP 等）一律忽略：
                    // 它们大多是给 VLC/Kodi 的提示，ExoPlayer 不认，也不该透传
                }

                else -> {
                    val channel = pending
                    if (channel != null && isPlayable(line)) {
                        result.add(channel.copy(url = line))
                    }
                    pending = null
                    pendingGroup = ""
                }
            }
        }
        return result
    }

    /** 只收 http(s)：源里偶尔混着本地路径或 `rtmp://`，那些在这台机器上放不出来 */
    private fun isPlayable(url: String): Boolean =
        url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)
}
