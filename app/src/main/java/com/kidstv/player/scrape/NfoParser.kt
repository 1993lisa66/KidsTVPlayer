package com.kidstv.player.scrape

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
    val poster: String? = null
)

/**
 * Kodi 风格 NFO 解析（movie.nfo / tvshow.nfo / episode.nfo / 片名.nfo）。
 * 只取本项目需要的字段，容错解析，坏文件直接返回 null。
 */
object NfoParser {

    private val NFO_NAMES = listOf("movie.nfo", "tvshow.nfo", "episode.nfo")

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
                            }
                        }
                    }

                    XmlPullParser.END_TAG -> {
                        if (parser.name?.equals("set", ignoreCase = true) == true) inSet = false
                    }
                }
                event = parser.next()
            }

            NfoData(title, year, overview, season, episode, set, poster)
        } catch (t: Throwable) {
            null
        } finally {
            runCatching { stream?.close() }
        }
    }

    /** 同目录本地封面候选（Kodi / TMM 常见命名） */
    fun findLocalPoster(videoFile: File): File? {
        val dir = videoFile.parentFile ?: return null
        val base = videoFile.name.substringBeforeLast('.', videoFile.name)
        val candidates = listOf(
            "poster.jpg", "poster.png", "folder.jpg", "folder.png",
            "$base-poster.jpg", "$base.jpg", "$base.png", "fanart.jpg"
        )
        return candidates.asSequence()
            .map { File(dir, it) }
            .firstOrNull { it.isFile && it.canRead() && it.length() > 0 }
    }
}
