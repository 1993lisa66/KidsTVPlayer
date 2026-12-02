package com.kidstv.player.scan

import android.content.Context
import android.util.Log
import com.kidstv.player.data.MediaRepository
import com.kidstv.player.data.SettingsStore
import com.kidstv.player.data.db.CollectionEntity
import com.kidstv.player.data.db.MediaItemEntity
import com.kidstv.player.data.source.RemotePath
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

data class CoverProgress(
    val running: Boolean = false,
    val done: Int = 0,
    val total: Int = 0,
    val current: String = ""
)

/**
 * 封面生成器：**封面与信息的家在媒体文件夹里**（零网络）。
 *
 * ```
 * <合集目录>/poster.jpg                  ← 合集封面（家长放的 / AI 生成的 / 截帧回写的）
 * <合集目录>/tvshow.nfo                  ← 合集信息（标题 / 年份 / 标签 / 简介）
 * <合集目录>/01_ xxx.mp4
 * <合集目录>/01_ xxx-thumb.jpg           ← 视频封面（截帧后回写，换设备 / 重装都不丢）
 * ```
 *
 * 应用私有目录 posters/ 只是显示缓存；这一趟跑下来会保证上面三样尽量都在文件夹里。
 * 顺序：
 *   1. 合集：目录里（含分季结构的上层目录）的 poster.jpg → 导入缓存
 *   2. 视频：目录里同名 -thumb.jpg → 导入；没有就用合集封面；再没有才截帧，
 *      截帧结果除了进缓存还**回写** `<视频名>-thumb.jpg`
 *   3. 合集兜底：截帧出来的第一张缩略图升格为合集封面，回写 poster.jpg
 *   4. 收尾跑一次自动分类（目录结构优先，关键词兜底）
 */
class CoverGenerator(
    private val context: Context,
    private val repository: MediaRepository,
    private val settings: SettingsStore
) {

    /**
     * 专用低优先级单线程：解码几百个文件时若和 UI 抢 CPU，
     * 遥控器会明显卡顿。降到最低优先级并主动让出时间片。
     */
    private val coverDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "cover-generator").apply {
            priority = Thread.MIN_PRIORITY
            isDaemon = true
        }
    }.asCoroutineDispatcher()

    private val scope = CoroutineScope(SupervisorJob() + coverDispatcher)
    private val _progress = MutableStateFlow(CoverProgress())
    val progress: StateFlow<CoverProgress> = _progress.asStateFlow()

    fun generateAsync() {
        if (_progress.value.running) return
        scope.launch { runCatching { generate() } }
    }

    suspend fun generate(): Int {
        if (_progress.value.running) return 0
        val startedAt = System.currentTimeMillis()

        val roots = StorageLocator.resolveScanRoots(settings.roots())
        val collections = repository.allCollections()
        val collectionCover = HashMap<Long, String?>()

        // ---- 1) 合集封面：目录里现成的 poster.jpg ----
        var dirCovers = 0
        collections.forEach { collection ->
            val dest = CoverHelper.collectionPosterFile(context, collection.id)
            val current = collection.posterPath?.takeIf { it.isNotBlank() }
            val source = CoverHelper.findPosterUpward(
                collection.dirPath?.let(::File),
                rootOf(collection.dirPath, roots)
            )
            // 什么时候用文件夹里的图覆盖缓存：
            //  · 缓存为空 / 文件丢了
            //  · 缓存就是我们导入的那张（c<id>.jpg），而文件夹里的图更新了
            //     —— 家长直接往文件夹里换海报、或拷进来一套新封面，就靠这条生效
            // 家长在应用内换过封面时 current 指向的也是 c<id>.jpg（同时回写了文件夹），
            // 两边是同一张图，重导只会重新压一次，不会丢内容。
            val stale = current.isNullOrBlank() || !File(current).exists() ||
                (current == dest.absolutePath && source != null &&
                    source.lastModified() > dest.lastModified())
            if (source != null && stale) {
                if (CoverHelper.importCover(source, dest)) {
                    repository.updateCollectionPoster(collection.id, dest.absolutePath)
                    collectionCover[collection.id] = dest.absolutePath
                    dirCovers++
                    return@forEach
                }
            }
            if (!current.isNullOrBlank() && File(current).exists()) {
                collectionCover[collection.id] = current
            }
        }

        // ---- 2) 视频封面：-thumb.jpg 优先 → 合集封面 → 截帧 + 回写 ----
        val pending = ArrayList<Pair<CollectionEntity, List<MediaItemEntity>>>()
        collections.forEach { collection ->
            val items = repository.collectionMedia(collection.id).filter {
                !it.offline && !RemotePath.isRemote(it.filePath)
            }
            if (items.isNotEmpty()) pending.add(collection to items)
        }
        val total = pending.sumOf { it.second.size }
        var done = 0
        var frames = 0
        var thumbs = 0

        Log.i(TAG, "封面生成开始：合集 ${collections.size} 个（目录封面 $dirCovers 张），视频 $total 条")

        pending.forEach { (collection, items) ->
            items.forEach { item ->
                _progress.value = CoverProgress(true, done, total, item.displayTitle)
                runCatching { coverOne(item, collectionCover[collection.id]) }
                    .onSuccess { result ->
                        when (result) {
                            CoverResult.IMPORTED_THUMB -> thumbs++
                            CoverResult.FRAME -> frames++
                            else -> Unit
                        }
                    }
                done++
                if (done % 25 == 0) {
                    Log.i(TAG, "封面进度 $done/$total：新截帧 $frames，导入缩略图 $thumbs")
                }
                delay(ITEM_GAP_MS)
            }
        }

        // ---- 3) 合集兜底：拿第一张自有的视频封面当合集封面，并回写 poster.jpg ----
        var adopted = 0
        collections.forEach { collection ->
            if (collectionCover[collection.id] != null) return@forEach
            val items = repository.collectionMedia(collection.id)
            val first = items.firstOrNull { item ->
                val own = CoverHelper.posterFile(context, item.id)
                item.posterPath == own.absolutePath && own.exists()
            } ?: return@forEach
            val own = CoverHelper.posterFile(context, first.id)
            val dest = CoverHelper.collectionPosterFile(context, collection.id)
            if (runCatching { own.copyTo(dest, overwrite = true) }.isSuccess) {
                repository.updateCollectionPoster(collection.id, dest.absolutePath)
                collectionCover[collection.id] = dest.absolutePath
                // 回写合集目录，poster.jpg 从此随文件夹走
                collection.dirPath?.let { dir ->
                    writeBack(dest, File(dir, "poster.jpg"))
                }
                adopted++
            }
        }

        _progress.value = CoverProgress(false, done, total, "")
        Log.i(
            TAG,
            "封面生成完成：$done 条（截帧 $frames / 导入缩略图 $thumbs），" +
                "目录封面 $dirCovers 张，升格合集封面 $adopted 张，" +
                "耗时 ${System.currentTimeMillis() - startedAt}ms"
        )

        classifyQuietly()
        return done
    }

    private enum class CoverResult { IMPORTED_THUMB, FRAME, SHARED, SKIP }

    /**
     * 单条视频的封面落位。**每个视频都要有自己的封面**（详情页一集一格才有区分度）：
     * 文件夹缩略图（含家长新换的）> 自己的缓存缩略图 > 截帧 + 回写文件夹；
     * 截帧失败才退回合集封面顶着（不至于占位图）。
     */
    private suspend fun coverOne(item: MediaItemEntity, collectionCover: String?): CoverResult {
        val own = CoverHelper.posterFile(context, item.id)
        val hasOwn = own.exists() && item.posterPath == own.absolutePath

        val video = File(item.filePath)
        if (!video.exists()) return CoverResult.SKIP

        // 1) 文件夹里同名缩略图（新生成 / 家长换过）→ 导入缓存
        val folderThumb = CoverHelper.videoThumb(video)
        if (folderThumb.isFile &&
            (!own.exists() || folderThumb.lastModified() > own.lastModified())
        ) {
            if (CoverHelper.importImage(folderThumb, own)) {
                repository.setMediaPoster(item.id, own.absolutePath)
                return CoverResult.IMPORTED_THUMB
            }
        }

        // 2) 已经有自己的缩略图：不动缓存，但把缓存里的封面补一份到文件夹
        //    （覆盖旧版本截帧、文件夹里还没有 -thumb.jpg 的存量数据）
        if (hasOwn) {
            writeBack(own, folderThumb)
            return CoverResult.SKIP
        }

        // 3) 截帧，并回写 <视频名>-thumb.jpg 到媒体文件夹
        var duration = item.durationMs
        if (duration <= 0L) {
            duration = probeDuration(video)
            if (duration > 0L) repository.saveDuration(item.id, duration)
        }
        if (CoverHelper.extractBestFrame(video, duration, own)) {
            repository.setMediaPoster(item.id, own.absolutePath)
            writeBack(own, folderThumb)
            return CoverResult.FRAME
        }

        // 4) 截不出帧（文件损坏 / 网盘远端）：退回合集封面
        if (collectionCover != null && File(collectionCover).exists()) {
            if (item.posterPath != collectionCover) {
                repository.setMediaPoster(item.id, collectionCover)
            }
            return CoverResult.SHARED
        }
        return CoverResult.SKIP
    }

    /** 截帧出来的封面写一份到媒体文件夹；只读 U 盘 / 权限失败就静默跳过（缓存里仍有） */
    private fun writeBack(source: File, dest: File) {
        runCatching {
            if (dest.isFile && dest.lastModified() >= source.lastModified()) return@runCatching
            dest.parentFile?.mkdirs()
            source.copyTo(dest, overwrite = true)
        }
    }

    private fun rootOf(dirPath: String?, roots: List<File>): String? {
        if (dirPath.isNullOrBlank()) return null
        val path = dirPath.trimEnd('/')
        return roots.map { it.absolutePath.trimEnd('/') }
            .filter { it.isNotEmpty() }
            .firstOrNull { path == it || path.startsWith("$it/") }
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

    /** 分类失败不该让整轮封面生成失败，所以吞掉异常只记日志 */
    private suspend fun classifyQuietly() {
        runCatching { repository.classifyCollections() }
            .onSuccess { if (it > 0) Log.i(TAG, "自动分类完成：$it 个合集") }
            .onFailure { Log.w(TAG, "自动分类失败：${it.message}") }
    }

    companion object {
        const val TAG = "KidsTV"

        /** 每处理一条让出一次 CPU，保证遥控器焦点移动不卡 */
        private const val ITEM_GAP_MS = 60L
    }
}
