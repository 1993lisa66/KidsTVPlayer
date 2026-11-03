package com.kidstv.player.scrape

import android.content.Context
import android.util.Log
import com.kidstv.player.data.MediaRepository
import com.kidstv.player.data.SettingsStore
import com.kidstv.player.data.db.MediaItemEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.Executors

data class ScrapeProgress(
    val running: Boolean = false,
    val done: Int = 0,
    val total: Int = 0,
    val current: String = "",
    /** 当前使用到的数据源，便于家长判断"为什么没刮到" */
    val source: String = ""
)

/**
 * 刮削引擎，三级降级：
 *   1. 本地 NFO + 同目录封面（零网络）
 *   2. TMDB 搜索 + 海报下载（需 Key）
 *   3. 视频第 1/3 处截帧兜底
 *
 * 关键优化：TMDB 按「合集」查询与下载，一次网络请求供整集合集复用，
 * 913 个文件只需十几次网络调用，而不是逐个查。
 */
class ScrapeEngine(
    private val context: Context,
    private val repository: MediaRepository,
    private val settings: SettingsStore
) {

    /**
     * 专用低优先级单线程：解码 913 个文件时若和 UI 抢 CPU，
     * 遥控器会明显卡顿（实测占到 211% CPU）。这里降到最低优先级并主动让出时间片。
     */
    private val scrapeDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "scrape-cover").apply {
            priority = Thread.MIN_PRIORITY
            isDaemon = true
        }
    }.asCoroutineDispatcher()

    private val scope = CoroutineScope(SupervisorJob() + scrapeDispatcher)
    private val _progress = MutableStateFlow(ScrapeProgress())
    val progress: StateFlow<ScrapeProgress> = _progress.asStateFlow()

    fun scrapeAsync(force: Boolean = false) {
        if (_progress.value.running) return
        scope.launch { runCatching { scrapePending(force) } }
    }

    /** 只重刮一个合集（家长手动触发，不碰全库） */
    fun scrapeCollectionAsync(collectionId: Long) {
        scope.launch { runCatching { scrapeCollection(collectionId) } }
    }

    suspend fun scrapePending(force: Boolean = false): Int {
        if (force) repository.resetScrape()

        val items = repository.needScrape()
        if (items.isEmpty()) {
            // 没有待刮的也要补分类：新扫描进来的合集可能一条都不用刮
            classifyQuietly()
            _progress.value = ScrapeProgress()
            return 0
        }

        val tmdb = TmdbClient(settings.tmdb())
        val total = items.size
        val state = RunState(tmdb)
        var done = 0

        Log.i(TAG, "开始刮削 ${total} 条，TMDB=${if (tmdb.enabled) "启用" else "未配置"}")

        items.forEach { item ->
            _progress.value = ScrapeProgress(true, done, total, item.displayTitle, state.lastSource)
            if (runCatching { scrapeOne(item, state) }.getOrDefault(false)) state.produced++
            done++
            if (done % 25 == 0) {
                Log.i(TAG, "刮削进度 $done/$total：新封面 ${state.produced}，无封面 ${done - state.produced}")
            }
            delay(ITEM_GAP_MS)
        }

        _progress.value = ScrapeProgress(false, done, total, "", state.lastSource)
        Log.i(TAG, "刮削完成 $done 条，其中拿到封面 ${state.produced} 条，失败 ${done - state.produced} 条")
        classifyQuietly()
        return done
    }

    suspend fun scrapeCollection(collectionId: Long): Int {
        val items = repository.collectionMedia(collectionId)
        if (items.isEmpty()) return 0
        val state = RunState(TmdbClient(settings.tmdb()))
        var done = 0
        items.forEach { item ->
            _progress.value = ScrapeProgress(true, done, items.size, item.displayTitle, state.lastSource)
            runCatching { scrapeOne(item, state, force = true) }
            done++
            delay(ITEM_GAP_MS)
        }
        _progress.value = ScrapeProgress(false, done, items.size, "", state.lastSource)
        return done
    }

    /** 一次刮削任务的共享缓存：TMDB 匹配结果与已下载的合集海报 */
    private class RunState(val tmdb: TmdbClient) {
        val matchCache = HashMap<String, TmdbMatch?>()
        val downloadedCollections = HashMap<Long, File?>()
        var lastSource: String = ""

        /** 本次真正产出封面的条数，用于判断采集链是否有效 */
        var produced: Int = 0
    }

    /** @return 本条是否拿到了封面（拿不到时仍会写 scraped=1，避免每次启动都重试同一批死文件） */
    private suspend fun scrapeOne(item: MediaItemEntity, state: RunState, force: Boolean = false): Boolean {
        val video = File(item.filePath)
        if (!video.exists()) {
            // 文件不在了：标记为已处理，否则每次启动都会重扫这一条
            Log.w(TAG, "源文件不可达（父目录存在=${video.parentFile?.exists()}）：${video.name.take(40)}")
            repository.saveScrape(item.id, item.posterPath, item.overview, item.year, item.tmdbId)
            return item.posterPath != null
        }

        var title = item.title
        var year = item.year
        var overview = item.overview
        var tmdbId = item.tmdbId
        var poster: String? = item.posterPath?.takeIf { File(it).exists() }

        // 1) NFO（本地优先，零网络）
        val nfo = runCatching { NfoParser.findNfo(video)?.let { NfoParser.parse(it) } }.getOrNull()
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

        // 2) 同目录图片
        val dirImages = CoverHelper.localImages(video.parentFile)
        if (poster == null) {
            val preferred = CoverHelper.preferredImage(dirImages)
            if (preferred != null) {
                val dest = posterFile(item.id)
                if (CoverHelper.importImage(preferred, dest)) {
                    poster = dest.absolutePath
                    state.lastSource = "本地图片"
                }
            }
        }

        // 3) TMDB：按合集匹配一次，海报下载一次，整集合集复用
        if (poster == null && state.tmdb.enabled) {
            val collectionId = item.collectionId
            val collection = collectionId?.let { repository.collection(it) }
            val query = collection?.title ?: title
            val isEpisode = item.season != null || item.episode != null

            val key = "$collectionId|$query|$isEpisode"
            val match = state.matchCache.getOrPut(key) {
                if (isEpisode) {
                    state.tmdb.searchTv(query) ?: state.tmdb.searchMovie(query, year)
                } else {
                    state.tmdb.searchMovie(query, year) ?: state.tmdb.searchTv(query)
                }
            }

            if (match != null) {
                tmdbId = match.id
                if (overview.isNullOrBlank()) overview = match.overview
                if (year.isNullOrBlank()) year = match.year

                val downloaded = if (collectionId != null) {
                    state.downloadedCollections.getOrPut(collectionId) {
                        downloadCollectionPoster(collectionId, match, state.tmdb)
                    }
                } else {
                    downloadCollectionPoster(-item.id, match, state.tmdb)
                }

                if (downloaded != null) {
                    val dest = posterFile(item.id)
                    if (copyFile(downloaded, dest)) {
                        poster = dest.absolutePath
                        state.lastSource = "TMDB"
                    }
                }
            }
        }

        // 4) 视频截帧兜底（取 1/3 处，避开片头黑场）
        if (poster == null || !File(poster).exists()) {
            val dest = posterFile(item.id)
            var duration = item.durationMs
            if (duration <= 0L) {
                duration = probeDuration(video)
                if (duration > 0L) repository.saveDuration(item.id, duration)
            }
            if (CoverHelper.extractBestFrame(video, duration, dest)) {
                poster = dest.absolutePath
                state.lastSource = "视频截图"
            }
        }

        repository.saveScrape(item.id, poster, overview, year, tmdbId)

        // 合集封面/简介只补空值，不覆盖家长手动设置的
        item.collectionId?.let { collectionId ->
            val collection = repository.collection(collectionId)
            if (collection != null) {
                val collectionHasPoster =
                    !collection.posterPath.isNullOrBlank() && File(collection.posterPath).exists()
                if (!collectionHasPoster) {
                    val fromCollection = collectionPosterFile(collectionId)
                    if (fromCollection.exists()) {
                        repository.updateCollectionPoster(collectionId, fromCollection.absolutePath)
                    } else if (poster != null) {
                        repository.updateCollectionPoster(collectionId, poster)
                    }
                }
                if (collection.overview.isNullOrBlank() && !overview.isNullOrBlank()) {
                    repository.fillCollectionOverview(collectionId, overview)
                }
            }
        }
        return poster != null
    }

    /** 分类失败不该让整轮刮削失败，所以吞掉异常只记日志 */
    private suspend fun classifyQuietly() {
        runCatching { repository.classifyCollections() }
            .onSuccess { if (it > 0) Log.i(TAG, "自动分类完成：$it 个合集") }
            .onFailure { Log.w(TAG, "自动分类失败：${it.message}") }
    }

    private fun downloadCollectionPoster(collectionKey: Long, match: TmdbMatch, tmdb: TmdbClient): File? {
        val dest = collectionPosterFile(collectionKey)
        if (dest.exists() && dest.length() > 0) return dest
        return if (tmdb.downloadPoster(match.posterPath.orEmpty(), dest)) dest else null
    }

    private fun probeDuration(video: File): Long {
        val retriever = android.media.MediaMetadataRetriever()
        return try {
            retriever.setDataSource(video.absolutePath)
            retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
        } catch (t: Throwable) {
            0L
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun copyFile(source: File, dest: File): Boolean = runCatching {
        dest.parentFile?.mkdirs()
        source.inputStream().use { input ->
            dest.outputStream().use { output -> input.copyTo(output) }
        }
        dest.length() > 0
    }.getOrDefault(false)

    fun posterDir(): File = File(context.filesDir, "posters").apply { mkdirs() }

    fun posterFile(mediaId: Long): File = File(posterDir(), "m$mediaId.jpg")

    fun collectionPosterFile(collectionId: Long): File =
        File(posterDir(), "c$collectionId.jpg")

    companion object {
        const val TAG = "KidsTV"

        /** 每处理一条让出一次 CPU，保证遥控器焦点移动不卡 */
        private const val ITEM_GAP_MS = 60L
    }
}
