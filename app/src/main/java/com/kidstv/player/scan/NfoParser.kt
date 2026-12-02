package com.kidstv.player.scan

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.File

data class NfoData(
    val title: String? = null,
    val year: String? = null,
    val overview: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val set: String? = null,
    val poster: String? = null,
    val genre: String? = null
)

/**
 * Kodi 风格 NFO 解析与回写（tvshow.nfo / movie.nfo / 片名.nfo）。
 *
 * 目录约定里，**合集信息就保存在合集文件夹**：
 *
 * ```
 * <合集目录>/tvshow.nfo     ← 合集级：title / year / plot(简介) / genre(标签)
 * <合集目录>/01_ xxx.mp4
 * <合集目录>/01_ xxx.nfo    ← 视频级（可选）：title / season / episode / plot
 * ```
 *
 * 只取本项目需要的字段，容错解析，坏文件直接返回 null。
 */
object NfoParser {

    /** 合集级 nfo 的候选文件名（写的时候固定用第一个，读的时候都能认） */
    private val COLLECTION_NFO_NAMES = listOf("tvshow.nfo", "collection.nfo", "movie.nfo")
    private val NFO_NAMES = listOf("movie.nfo", "tvshow.nfo", "episode.nfo")

    /** 找合集级 nfo：合集目录（或分季结构的上层目录）里的 tvshow.nfo */
    fun findCollectionNfo(dirs: List<File>): File? =
        dirs.asSequence()
            .flatMap { dir -> COLLECTION_NFO_NAMES.asSequence().map { File(dir, it) } }
            .firstOrNull { it.isFile && it.canRead() }

    /** 找视频级 nfo：同名 nfo 优先，再退到目录约定名 */
    fun findNfo(videoFile: File): File? {
        val dir = videoFile.parentFile ?: return null
        val base = videoFile.name.substringBeforeLast('.', videoFile.name)
        val candidates = buildList {
            add(File(dir, "$base.nfo"))
            NFO_NAMES.forEach { add(File(dir, it)) }
        }
        return candidates.firstOrNull { it.isFile && it.canRead() }
    }

    fun parse(file: File): NfoData? {
        var stream: java.io.InputStream? = null
        return try {
            // 注意：解析是流式的，必须等读完再关闭，不能用 use 提前关闭
            stream = file.inputStream()
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(stream, null)

            var title: String? = null
            var year: String? = null
            var overview: String? = null
            var season: Int? = null
            var episode: Int? = null
            var set: String? = null
            var poster: String? = null
            var genre: String? = null
            var tag = ""
            var inSet = false

            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        tag = parser.name?.lowercase() ?: ""
                        if (tag == "set") inSet = true
                    }

                    XmlPullParser.TEXT -> {
                        val text = parser.text?.trim().orEmpty()
                        if (text.isNotEmpty()) {
                            when {
                                inSet && tag == "name" -> set = text
                                tag == "title" -> if (title == null) title = text
                                tag == "year" -> if (year == null) year = text.take(4)
                                tag == "plot" -> if (overview == null) overview = text
                                tag == "outline" -> if (overview == null) overview = text
                                tag == "season" -> if (season == null) season = text.toIntOrNull()
                                tag == "episode" -> if (episode == null) episode = text.toIntOrNull()
                                tag == "poster" || tag == "thumb" -> if (poster == null) poster = text
                                tag == "genre" -> if (genre == null) genre = text
                            }
                        }
                    }

                    XmlPullParser.END_TAG -> {
                        if (parser.name?.equals("set", ignoreCase = true) == true) inSet = false
                    }
                }
                event = parser.next()
            }

            NfoData(title, year, overview, season, episode, set, poster, genre)
        } catch (t: Throwable) {
            null
        } finally {
            runCatching { stream?.close() }
        }
    }

    /**
     * 把合集信息写回文件夹（tvshow.nfo）。已有的 plot / genre 会被新值覆盖，
     * 其他字段保持原样——分类标签在网页端改过之后回写，就是这条通路。
     *
     * @return 写入成功与否（只读目录 / 权限失败返回 false，调用方静默即可）
     */
    fun writeCollectionNfo(
        dir: File?,
        title: String,
        year: String? = null,
        overview: String? = null,
        genre: String? = null
    ): Boolean {
        if (dir == null || !dir.isDirectory) return false
        val target = File(dir, "tvshow.nfo")

        // 先读旧文件，保留没被覆盖的字段
        val old = if (target.isFile) parse(target) else null
        val outTitle = title.takeIf { it.isNotBlank() } ?: old?.title ?: return false
        val outYear = year ?: old?.year
        val outOverview = overview ?: old?.overview
        val outGenre = genre ?: old?.genre

        return runCatching {
            val xml = buildString {
                append("<?xml version=\"1.0\" encoding=\"utf-8\" standalone=\"yes\"?>\n")
                append("<tvshow>\n")
                appendLine("  <title>${escape(outTitle)}</title>")
                outYear?.let { appendLine("  <year>${escape(it)}</year>") }
                outGenre?.let { appendLine("  <genre>${escape(it)}</genre>") }
                outOverview?.let { appendLine("  <plot>${escape(it)}</plot>") }
                append("</tvshow>\n")
            }
            target.writeText(xml, Charsets.UTF_8)
            true
        }.getOrDefault(false)
    }

    private fun escape(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
}
