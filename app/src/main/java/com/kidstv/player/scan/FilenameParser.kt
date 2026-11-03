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
        title = BRACKET_GROUPS.replace(title, " ")
        title = JUNK.replace(title, " ")
        title = SEPARATORS.replace(title, " ")
        title = MULTI_SPACE.replace(title, " ")
        title = EDGE_JUNK.replace(title, "")
        title = title.trim()
        if (title.isBlank()) title = base.trim()

        return ParsedName(title = title, year = year, season = season, episode = episode)
    }

    /** 没有季集信息时，目录名往往就是剧名 */
    fun collectionTitleFromDir(dirPath: String, fallback: String): String {
        val name = dirPath.substringAfterLast('/').trim()
        return if (name.isBlank() || name.matches(Regex("""[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}"""))) fallback else name
    }
}
