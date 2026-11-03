package com.kidstv.player.scrape

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import com.kidstv.player.data.MediaRepository
import com.kidstv.player.data.SettingsStore
import com.kidstv.player.data.db.MediaItemEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

data class ScrapeProgress(
    val running: Boolean = false,
    val done: Int = 0,
    val total: Int = 0,
    val current: String = ""
)

/**
 * 刮削引擎，三级降级：
 *   1. 本地 NFO + 同目录封面（零网络）
 *   2. TMDB 搜索 + 海报下载（需 Key）
 *   3. 视频首帧截图兜底
 */
class ScrapeEngine(
    private val context: Context,
    private val repository: MediaRepository,
    private val settings: SettingsStore
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _progress = MutableStateFlow(ScrapeProgress())
    val progress: StateFlow<ScrapeProgress> = _progress.asStateFlow()

    fun scrapeAsync() {
        scope.launch { runCatching { scrapePending() } }
    }

    suspend fun scrapePending(): Int {
        val items = repository.needScrape()
        if (items.isEmpty()) {
            _progress.value = ScrapeProgress()
            return 0
        }

        val tmdb = TmdbClient(settings.tmdb())
        val total = items.size
        var done = 0

        items.forEach { item ->
            _progress.value = ScrapeProgress(true, done, total, item.displayTitle)
            runCatching { scrapeOne(item, tmdb) }
            done++
        }

        _progress.value = ScrapeProgress(false, done, total, "")
        return done
    }

    private suspend fun scrapeOne(item: MediaItemEntity, tmdb: TmdbClient) {
        val video = File(item.filePath)
        if (!video.exists()) return

        var title = item.title
        var year = item.year
        var overview = item.overview
        var tmdbId = item.tmdbId
        var poster: String? = null

        // 1) NFO
        val nfo = NfoParser.findNfo(video)?.let { NfoParser.parse(it) }
        if (nfo != null) {
            if (!nfo.title.isNullOrBlank()) title = nfo.title
            if (!nfo.year.isNullOrBlank()) year = nfo.year
            if (!nfo.overview.isNullOrBlank() && overview.isNullOrBlank()) overview = nfo.overview

            val season = nfo.season ?: item.season
            val episode = nfo.episode ?: item.episode
            if (title != item.title || season != item.season || episode != item.episode) {
                repository.saveMeta(item.id, title, season, episode)
            }
        }

        // 2) 同目录封面
        val localPoster = NfoParser.findLocalPoster(video)
        if (localPoster != null) {
            poster = copyPoster(localPoster, item.id)
        }

        // 3) TMDB
        if (poster == null && tmdb.enabled) {
            val isEpisode = item.season != null || item.episode != null
            val match = if (isEpisode) {
                tmdb.searchTv(title) ?: tmdb.searchMovie(title, year)
            } else {
                tmdb.searchMovie(title, year) ?: tmdb.searchTv(title)
            }
            if (match != null) {
                tmdbId = match.id
                if (overview.isNullOrBlank()) overview = match.overview
                if (year.isNullOrBlank()) year = match.year
                val dest = posterFile(item.id)
                if (tmdb.downloadPoster(match.posterPath.orEmpty(), dest)) {
                    poster = dest.absolutePath
                }
            }
        }

        // 4) 首帧兜底
        if (poster == null || !File(poster).exists()) {
            poster = extractThumbnail(video, item.id)
        }

        repository.saveScrape(item.id, poster, overview, year, tmdbId)

        // 合集封面与简介只补空值，不覆盖家长手动设置
        item.collectionId?.let { collectionId ->
            val collection = repository.collection(collectionId)
            if (collection != null) {
                if (collection.posterPath.isNullOrBlank() && poster != null) {
                    repository.updateCollectionPoster(collectionId, poster)
                }
                if (collection.overview.isNullOrBlank() && !overview.isNullOrBlank()) {
                    repository.fillCollectionOverview(collectionId, overview)
                }
            }
        }
    }

    private fun posterDir(): File = File(context.filesDir, "posters").apply { mkdirs() }

    private fun posterFile(mediaId: Long): File = File(posterDir(), "$mediaId.jpg")

    private fun copyPoster(source: File, mediaId: Long): String? = runCatching {
        val dest = posterFile(mediaId)
        source.inputStream().use { input ->
            dest.outputStream().use { output -> input.copyTo(output) }
        }
        dest.takeIf { it.length() > 0 }?.absolutePath
    }.getOrNull()

    /**
     * 取首帧并压缩到 320 宽，避免 1.5GB 机型上大图 OOM。
     */
    private fun extractThumbnail(video: File, mediaId: Long): String? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(video.absolutePath)
            val frame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: return null
            val targetWidth = 320
            val scale = if (frame.width > targetWidth) targetWidth.toFloat() / frame.width else 1f
            val scaled = if (scale < 1f) {
                Bitmap.createScaledBitmap(
                    frame,
                    (frame.width * scale).toInt(),
                    (frame.height * scale).toInt(),
                    true
                )
            } else {
                frame
            }
            val dest = posterFile(mediaId)
            dest.outputStream().use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
            }
            if (scaled !== frame) scaled.recycle()
            frame.recycle()
            dest.takeIf { it.length() > 0 }?.absolutePath
        } catch (t: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }
}
