package com.kidstv.player.scan

/**
 * 文件名解析：从 "小猪佩奇.S01E01.1080p.mkv" 这类命名里提取片名 / 年份 / 季集。
 */
data class ParsedName(
    val title: String,
    val year: String? = null,
    val season: Int? = null,
    val episode: Int? = null
)

object FilenameParser {

    private val SXXEXX = Regex("""[Ss](\d{1,2})[\s._-]*[Ee](\d{1,3})""")
    private val CN_SEASON_EPISODE = Regex("""第\s*(\d{1,2})\s*季.*?第\s*(\d{1,3})\s*[集话話]""")
    private val CN_EPISODE = Regex("""第\s*(\d{1,3})\s*[集话話]""")
    private val CN_SEASON = Regex("""第\s*(\d{1,2})\s*季""")
    private val LEADING_NUM = Regex("""^\s*(\d{1,3})\s*[._\-、,，:：]\s*""")
    /** 素材常带 ★NEW★ / ☆NEW☆ 这类更新标记，不属于标题 */
    private val NEW_TAG = Regex("""[★☆]\s*NEW\s*[★☆]\s*""")
    private val YEAR_IN_BRACKET = Regex("""[\(（\[【]((?:19|20)\d{2})[\)）\]】]""")
    private val YEAR_DOT = Regex("""[.\s_]((?:19|20)\d{2})[.\s_]""")
    private val BRACKET_GROUPS = Regex("""[\[【(（][^\]】)）]*[\]】)）]""")
    private val JUNK = Regex(
        """(?i)\b(1080p|720p|2160p|4k|8k|bluray|blu-ray|web-?dl|webrip|hdtv|x264|x265|h\.?264|h\.?265|hevc|avc|aac|ac3|eac3|dts|truehd|hdr10?|dv|remux|proper|repack|10bit|8bit|国语|粤语|中字|中文字幕|双语)\b"""
    )
    private val SEPARATORS = Regex("""[._]+""")
    private val EDGE_JUNK = Regex("""^[\s\-–—:：·]+|[\s\-–—:：·]+$""")
    private val MULTI_SPACE = Regex("""\s{2,}""")

    fun parse(fileName: String): ParsedName {
        val base = fileName.substringBeforeLast('.', fileName)
        var work = base
        var season: Int? = null
        var episode: Int? = null
        var year: String? = null

        SXXEXX.find(work)?.let { m ->
            season = m.groupValues[1].toIntOrNull()
            episode = m.groupValues[2].toIntOrNull()
            work = work.removeRange(m.range)
        }

        if (season == null && episode == null) {
            CN_SEASON_EPISODE.find(work)?.let { m ->
                season = m.groupValues[1].toIntOrNull()
                episode = m.groupValues[2].toIntOrNull()
                work = work.removeRange(m.range)
            }
        }
        if (episode == null) {
            CN_EPISODE.find(work)?.let { m ->
                episode = m.groupValues[1].toIntOrNull()
                work = work.removeRange(m.range)
            }
        }
        if (season == null) {
            CN_SEASON.find(work)?.let { m ->
                season = m.groupValues[1].toIntOrNull()
                work = work.removeRange(m.range)
            }
        }
        // 批量素材常以 "01 五個寶寳一起游泳" / "06_小貓咪燙傷了" 这类序号开头
        if (episode == null) {
            LEADING_NUM.find(work)?.let { m ->
                episode = m.groupValues[1].toIntOrNull()
                work = work.removeRange(m.range).trim()
            }
        }

        YEAR_IN_BRACKET.find(work)?.let { m ->
            year = m.groupValues[1]
            work = work.removeRange(m.range)
        }
        if (year == null) {
            YEAR_DOT.find(work)?.let { m ->
                year = m.groupValues[1]
                work = work.removeRange(m.range)
            }
        }

        var title = work
        title = NEW_TAG.replace(title, "")
        title = BRACKET_GROUPS.replace(title, " ")
        title = JUNK.replace(title, " ")
        title = SEPARATORS.replace(title, " ")
        title = MULTI_SPACE.replace(title, " ")
        title = EDGE_JUNK.replace(title, "")
        // YouTube 导出命名用 ｜/| 串接「频道 ｜ 关键词 ｜ 标签」，只保留第一段主题
        val firstSegment = title.substringBefore("｜").substringBefore("|").trim()
        if (firstSegment.length >= 2) title = firstSegment
        title = title.trim()
        if (title.isBlank()) title = base.trim()

        return ParsedName(title = title, year = year, season = season, episode = episode)
    }

    /**
     * 目录名往往就是剧名，但实际素材常是 YouTube 下载器的命名：
     *   【寶寶巴士 - 中文兒歌童謠 - 卡通動畫】科學小知識__和警長一起學 _ 寶寶巴士 Babybus
     * 直接整串当标题会让海报墙上一排卡片都显示成「【寶寶巴士·中文兒歌童謠…」，无法区分。
     * 规则：先砍 `__` 之后的描述段，再剥掉开头的【频道名】，最后清理表情号与多余分隔。
     */
    fun collectionTitleFromDir(dirPath: String, fallback: String): String {
        val raw = dirPath.substringAfterLast('/').trim()
        if (raw.isBlank() || raw.matches(Regex("""[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}"""))) return fallback

        var t = raw

        // 1) `__` 之后是上传者附加的描述关键词，信息密度低，直接丢弃
        val head = t.substringBefore("__").trim()
        if (head.length >= 2) t = head

        // 2) 剥掉开头的【频道名】；若剥完几乎为空，说明名字本身就在括号里，保留原文
        if (t.startsWith("【") || t.startsWith("[")) {
            val close = t.indexOfFirst { it == '】' || it == ']' }
            if (close in 1 until t.lastIndex) {
                val rest = t.substring(close + 1).trim()
                if (rest.length >= 2) t = rest
            }
        }

        // 3) 清理：下划线转空格、去掉表情号与变体选择符、压缩空白
        t = SEPARATORS.replace(t, " ")
        t = EMOJI.replace(t, "")
        t = MULTI_SPACE.replace(t, " ")
        t = t.trim(' ', '-', '–', '—', ':', '：', '·', '_', '|', '｜')

        // 4) 仍超长时，优先在 ` _ xxx ` / ` - xxx ` 这类分段处截断，避免硬切
        if (t.length > MAX_COLLECTION_TITLE) {
            val cut = t.lastIndexOf(" ", MAX_COLLECTION_TITLE)
            t = if (cut > MAX_COLLECTION_TITLE / 2) t.substring(0, cut) else t.take(MAX_COLLECTION_TITLE)
            t = t.trim(' ', '-', '–', '—', ':', '：', '·', '_', '|', '｜')
        }

        return t.ifBlank { fallback }
    }

    private const val MAX_COLLECTION_TITLE = 24

    // 表情号 + 变体选择符（U+FE0F），YouTube 目录名里很常见
    private val EMOJI = Regex("[\\x{1F000}-\\x{1FAFF}\\x{2600}-\\x{27BF}\\x{2B00}-\\x{2BFF}\\x{FE0F}\\x{200D}]")
}
