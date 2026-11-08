package com.kidstv.player.scrape

import android.content.Context
import android.util.Log
import com.kidstv.player.data.MediaRepository
import com.kidstv.player.data.SettingsStore
import com.kidstv.player.data.source.RemotePath
import com.kidstv.player.data.db.CollectionEntity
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

    /** 一次刮削任务的共享缓存：合集封面只解一次 */
    private class RunState(val tmdb: TmdbClient) {
        /** 合集 id → 封面路径（value 为 null 表示这个合集确实没有封面，不再重试） */
        val coverCache = HashMap<Long, String?>()
        var lastSource: String = ""

        /** 本次真正产出封面的条数，用于判断采集链是否有效 */
        var produced: Int = 0
    }

    /**
     * 合集封面解析：目录封面 > TMDB > 无。
     *
     * 目录结构约定里，封面由家长放在合集目录（poster.jpg），
     * 这里只是兜底：扫描阶段没导入成功（老库升级、手动换图）时再补一次。
     * 结果按合集缓存，一个合集只解一次——900 个视频不会再触发 900 次查图/联网/截帧。
     */
    private suspend fun resolveCollectionCover(
        collection: CollectionEntity?,
        dir: File?,
        state: RunState
    ): String? {
        if (collection == null) return null
        if (state.coverCache.containsKey(collection.id)) return state.coverCache[collection.id]

        // 1) 已有可用封面（扫描导入 / 家长手动设置）
        val existing = collection.posterPath?.takeIf { it.isNotBlank() && File(it).exists() }
        if (existing != null) {
            state.coverCache[collection.id] = existing
            return existing
        }

        // 2) 目录里的图片
        val dirSource = CoverHelper.preferredImage(CoverHelper.localImages(dir))
        if (dirSource != null) {
            val dest = collectionPosterFile(collection.id)
            if (CoverHelper.importCover(dirSource, dest)) {
                repository.updateCollectionPoster(collection.id, dest.absolutePath)
                state.lastSource = "目录封面"
                state.coverCache[collection.id] = dest.absolutePath
                return dest.absolutePath
            }
        }

        // 3) TMDB（每个合集只查一次）
        if (state.tmdb.enabled) {
            val match = state.tmdb.searchTv(collection.title)
                ?: state.tmdb.searchMovie(collection.title, null)
            if (match != null) {
                if (collection.overview.isNullOrBlank() && !match.overview.isNullOrBlank()) {
                    repository.fillCollectionOverview(collection.id, match.overview)
                }
                val dest = collectionPosterFile(collection.id)
                if (state.tmdb.downloadPoster(match.posterPath.orEmpty(), dest)) {
                    repository.updateCollectionPoster(collection.id, dest.absolutePath)
                    state.lastSource = "TMDB"
                    state.coverCache[collection.id] = dest.absolutePath
                    return dest.absolutePath
                }
            }
        }

        state.coverCache[collection.id] = null
        return null
    }

    /** @return 本条是否拿到了封面（拿不到时仍会写 scraped=1，避免每次启动都重试同一批死文件） */
    private suspend fun scrapeOne(item: MediaItemEntity, state: RunState, force: Boolean = false): Boolean {
        val video = File(item.filePath)
        val remote = RemotePath.isRemote(item.filePath)
        if (!remote && !video.exists()) {
            // 文件不在了：标记为已处理，否则每次启动都会重扫这一条
            Log.w(TAG, "源文件不可达（父目录存在=${video.parentFile?.exists()}）：${video.name.take(40)}")
            repository.saveScrape(item.id, item.posterPath, item.overview, item.year, item.tmdbId)
            return item.posterPath != null
        }

        var title = item.title
        var year = item.year
        var overview = item.overview
        val tmdbId = item.tmdbId

        // 1) NFO（本地优先，零网络）。网盘条目本地没有配套文件，读不到就跳过
        val nfo = if (remote) {
            null
        } else {
            runCatching { NfoParser.findNfo(video)?.let { NfoParser.parse(it) } }.getOrNull()
        }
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

        val collection = item.collectionId?.let { repository.collection(it) }

        // 2) 合集封面：目录图片优先，整集合集共用一张
        val cover = resolveCollectionCover(collection, video.parentFile, state)

        // 3) 没有合集封面时才逐集截帧兜底（目录规范下不会走到这里）。
        //    网盘条目截不了帧：远端没有本地文件，MediaMetadataRetriever 打不开，
        //    能用的只有同步阶段导入的目录封面和这一步的 TMDB 海报。
        val poster: String? = when {
            cover != null -> cover
            remote -> item.posterPath?.takeIf { File(it).exists() }
            else -> item.posterPath?.takeIf { File(it).exists() } ?: framePoster(item, video, state)
        }

        repository.saveScrape(item.id, poster, overview, year, tmdbId)

        // 合集简介只补空值，不覆盖家长手动填的
        if (collection != null && collection.overview.isNullOrBlank() && !overview.isNullOrBlank()) {
            repository.fillCollectionOverview(collection.id, overview)
        }
        return poster != null
    }

    /** 最后一档兜底：视频第 1/3 处截帧（避开片头黑场） */
    private suspend fun framePoster(
        item: MediaItemEntity,
        video: File,
        state: RunState
    ): String? {
        val dest = posterFile(item.id)
        var duration = item.durationMs
        if (duration <= 0L) {
            duration = probeDuration(video)
            if (duration > 0L) repository.saveDuration(item.id, duration)
        }
        return if (CoverHelper.extractBestFrame(video, duration, dest)) {
            state.lastSource = "视频截图"
            dest.absolutePath
        } else {
            null
        }
    }

    /** 分类失败不该让整轮刮削失败，所以吞掉异常只记日志 */
    private suspend fun classifyQuietly() {
        runCatching { repository.classifyCollections() }
            .onSuccess { if (it > 0) Log.i(TAG, "自动分类完成：$it 个合集") }
            .onFailure { Log.w(TAG, "自动分类失败：${it.message}") }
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
