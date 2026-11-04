package com.kidstv.player.util

/**
 * 「剧名 + 季号」拆分结果。
 *
 * @property title 去掉季号与清晰度等噪声后的剧名；目录名本身只有「第1季」时为空串
 * @property season 解析出的季号；null 表示名字里根本没有季信息（不是分季剧）
 */
data class SeriesRef(
    val title: String,
    val season: Int? = null
) {
    /** 名字里带季号才算分季剧；否则 `第1集` 这种也会被当成季 */
    val isSeason: Boolean get() = season != null
}

/**
 * 分季目录命名解析。
 *
 * 素材站上的分季剧几乎只有这几种写法，统一在这里拆开，
 * 扫描入库和首页聚合共用同一套规则，避免两处判断不一致：
 *
 * ```
 * 汪汪队立大功 第1季 4K   → (汪汪队立大功, 1)
 * 宝宝巴士 奇妙汉字 第2季  → (宝宝巴士 奇妙汉字, 2)
 * 小猪佩奇 Season 03      → (小猪佩奇, 3)
 * 小猪佩奇 S01            → (小猪佩奇, 1)
 * 第1季                    → ("", 1)          ← 嵌套结构下季目录本身
 * 宝宝巴士 安全知识        → (宝宝巴士 安全知识, null)
 * ```
 */
object SeriesNaming {

    /** 第1季 / 第 12 季 / 第一季 / 第三部 */
    private val CN_SEASON = Regex("""第\s*([0-9]{1,3}|[一二三四五六七八九十]{1,3})\s*[季部]""")

    /** Season 1 / season03 / SEASON 12 */
    private val EN_SEASON = Regex("""(?i)\bseason\s*0*([0-9]{1,3})\b""")

    /** S01 / S1 / S12，前后必须是分隔符或边界，避免把 S1 赛车里的普通字符吃掉 */
    private val S_SEASON = Regex("""(?i)(?:^|[\s._\-\[(（])s0*([0-9]{1,3})(?:$|[\s._\-\])）_])""")

    /**
     * 季号之后剩下的尾巴几乎都是清晰度/语言/压制标签，不属于剧名。
     * 只在拆掉季号后再清理一遍，否则「4K」会被当成剧名的一部分。
     */
    private val NOISE = Regex(
        """(?i)\b(?:4k|8k|2160p|1080p|720p|480p|uhd|hdr10?|bluray|blu-ray|web-?dl|webrip|hdtv|x264|x265|h\.?264|h\.?265|hevc|aac|ac3|国粤双语|国语|粤语|双语|中字|中文字幕|高清|超清|蓝光|修复版|完整版|全集|合集|未删减)\b"""
    )

    private val EDGE = Regex("""^[\s\-–—:：·_()（）\[\]【】]+|[\s\-–—:：·_()（）\[\]【】]+$""")
    private val MULTI_SPACE = Regex("""\s{2,}""")

    /** 剧名上限，超长说明这串不是标题而是描述，宁可截断也别撑爆卡片 */
    private const val MAX_TITLE = 30

    fun parse(raw: String): SeriesRef {
        val text = raw.trim()
        if (text.isEmpty()) return SeriesRef("")

        // 三种写法并存时（"汪汪队 S01 第一季"）取最靠前的那个，后面的当作噪声清掉
        val hit = listOf(CN_SEASON, EN_SEASON, S_SEASON)
            .mapNotNull { re -> re.find(text)?.let { it to re } }
            .minByOrNull { it.first.range.first }
            ?: return SeriesRef(clean(text), null)

        val match = hit.first
        val season = parseNumber(match.groupValues[1])
            ?: return SeriesRef(clean(text), null)

        val rest = text.removeRange(match.range)
        return SeriesRef(clean(rest), season)
    }

    /** 只做剧名清理，不认季号（合集的展示名用得上） */
    fun cleanTitle(raw: String): String = clean(raw)

    private fun clean(source: String): String {
        var t = NOISE.replace(source, " ")
        // 季号被摘掉后会残留「 ｜ 」「 - 」这类连接符
        t = t.replace(Regex("""\s*[|｜]\s*"""), " ")
        t = EDGE.replace(t, "")
        t = MULTI_SPACE.replace(t, " ")
        t = t.trim()
        if (t.length > MAX_TITLE) {
            val cut = t.lastIndexOf(' ', MAX_TITLE)
            t = if (cut > MAX_TITLE / 2) t.substring(0, cut) else t.take(MAX_TITLE)
            t = t.trim()
        }
        return t
    }

    /** 阿拉伯数字直接用；中文数字支持到 99（「第十二季」这种） */
    private fun parseNumber(raw: String): Int? {
        raw.toIntOrNull()?.let { return it }
        if (raw.isEmpty()) return null
        val digits = mapOf(
            '一' to 1, '二' to 2, '三' to 3, '四' to 4, '五' to 5,
            '六' to 6, '七' to 7, '八' to 8, '九' to 9
        )
        val ten = '十'
        return when {
            raw == "十" -> 10
            raw.length == 1 -> digits[raw[0]]
            raw.length == 2 && raw[1] == ten -> digits[raw[0]]?.times(10)
            raw.length == 2 && raw[0] == ten -> digits[raw[1]]?.plus(10)
            raw.length == 3 && raw[1] == ten -> {
                val a = digits[raw[0]] ?: return null
                val b = digits[raw[2]] ?: return null
                a * 10 + b
            }

            else -> null
        }
    }
}
