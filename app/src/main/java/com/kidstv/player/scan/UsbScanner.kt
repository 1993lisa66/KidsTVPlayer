package com.kidstv.player.scan

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.security.MessageDigest

sealed class ScanState {
    object Idle : ScanState()
    data class Scanning(val scanned: Int) : ScanState()
    data class Done(val found: Int, val added: Int, val skipped: Int = 0) : ScanState()
    object NoStorage : ScanState()
    data class Failed(val message: String) : ScanState()
}

data class ScanResult(val found: Int, val added: Int, val skipped: Int = 0)

/**
 * U 盘扫描：枚举配置目录 → 解析文件名 → 探测编码 → 入库。
 * 全部在 IO 线程串行执行，1.5GB 机型上刻意不做并行，避免 I/O 抖动。
 *
 * 扫完顺带导入目录里的封面与 nfo 信息（封面兜底交给 [CoverGenerator]）。
 */
class UsbScanner(
    private val context: Context,
    private val repository: MediaRepository,
    private val settings: SettingsStore,
    private val coverGenerator: CoverGenerator
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    private val _state = MutableStateFlow<ScanState>(ScanState.Idle)
    val state: StateFlow<ScanState> = _state.asStateFlow()

    /** 本次扫描中 readdir 能看到、但 stat 失败（系统层不可达）的条目数 */
    private var skipped = 0

    fun scanAsync() {
        scope.launch {
            runCatching { scan() }
                .onFailure { _state.value = ScanState.Failed(it.message ?: "扫描失败") }
        }
    }

    suspend fun scan(): ScanResult = mutex.withLock { doScan() }

    private suspend fun doScan(): ScanResult {
        val startedAt = System.currentTimeMillis()
        _state.value = ScanState.Scanning(0)
        skipped = 0

        val roots = StorageLocator.resolveScanRoots(settings.roots())
        if (roots.isEmpty()) {
            // 没插盘 / 挂载点消失：这时才需要把整库置离线，首页才会正确显示"没有 U 盘"
            Log.w(TAG, "扫描中止：未找到可用的存储挂载点")
            repository.markAllOffline()
            _state.value = ScanState.NoStorage
            return ScanResult(0, 0)
        }
        Log.i(TAG, "扫描开始，根目录 ${roots.size} 个：${roots.joinToString()}")

        var found = 0
        var added = 0
        val pending = ArrayList<MediaItemEntity>(BATCH_SIZE)

        // 本次扫到的 id，扫描结束后用它统一刷新离线标记。
        // 不在扫描开始时 markAllOffline：首页只显示 offline = 0 的合集，
        // 那样会让整个媒体库在每次扫盘时瞬间消失几秒。
        val seenIds = HashSet<Long>()

        // 同一目录下的文件共享合集，缓存掉重复的 ensureCollection 查询
        val collectionCache = HashMap<String, Long>()

        // 目录级的「剧名 + 季号」解析结果。seasonOf 要 listFiles 判断父目录是不是剧名层，
        // 一季 27 集不能每次都看一遍目录
        val namingCache = HashMap<String, LibraryLayout.Seasoning>()

        // 已经复用过的旧记录 id：U 盘上挪一个文件后按指纹认回旧行，
        // 同一个旧行只能被一个文件认领，否则两集播放进度会互相覆盖
        val reusedIds = HashSet<Long>()

        // 已处理过封面的合集：21 个合集只需导入 21 次，而不是每个视频都去找一遍图
        val coverChecked = HashSet<Long>()
        var covers = 0

        // 视频级 nfo（同名 .nfo）：带简介/年份的，扫描结束后统一写库
        val nfoMeta = HashMap<Long, NfoData>()

        suspend fun flush() {
            if (pending.isEmpty()) return
            added += repository.saveScanned(pending.toList())
            pending.clear()
        }

        roots.forEach { root ->
            walk(root).forEach { file ->
                runCatching {
                    val dirPath = file.parent ?: ""
                    val parsed = FilenameParser.parse(file.name)
                    // 目录即分类：<根>/<分类>/<合集>/<集>.mp4
                    val dirCategory = LibraryLayout.categoryOf(dirPath, root.absolutePath)
                    // 分季剧：<分类>/<剧名>/<第N季>/ 或平铺的 <分类>/<剧名 第N季>/
                    val naming = namingCache.getOrPut(dirPath) {
                        LibraryLayout.seasonOf(dirPath, root.absolutePath)
                    }
                    val collectionId = collectionCache[dirPath] ?: repository.ensureCollection(
                        dirPath,
                        FilenameParser.collectionTitleFromDir(dirPath, parsed.title),
                        dirCategory,
                        naming.seriesTitle,
                        naming.season
                    ).also { collectionCache[dirPath] = it }

                    // 合集封面 + 合集信息（nfo）：目录约定里它们都放在合集目录，
                    // 扫完就能显示，截帧只是没放图时的兜底
                    if (coverChecked.add(collectionId)) {
                        if (importCollectionCover(collectionId, file.parentFile, root)) {
                            covers++
                        }
                        importCollectionInfo(collectionId, file.parentFile, root)
                    }

                    // 先按路径找自己；找不到说明文件被挪过位置（整理目录 / 换盘），
                    // 再按「大小 + 修改时间」找回原记录，复用 id 保住播放进度
                    val existing = repository.mediaByPath(file.absolutePath)
                        ?: repository.movedMedia(file, reusedIds)?.also { reusedIds.add(it.id) }

                    val entity = toEntity(file, parsed, collectionId, existing, naming, existing?.id)
                        .also { seenIds.add(it.id) }
                    pending.add(entity)

                    // 视频级 nfo：简介 / 年份补进来（标题仍以文件名为准，nfo 会在重扫时被覆盖）
                    val itemNfo = runCatching {
                        val nfoFile = NfoParser.findNfo(file)
                        if (nfoFile != null) NfoParser.parse(nfoFile) else null
                    }.getOrNull()
                    if (itemNfo != null &&
                        (!itemNfo.overview.isNullOrBlank() || !itemNfo.year.isNullOrBlank())
                    ) {
                        nfoMeta[entity.id] = itemNfo
                    }
                    found++
                }
                if (pending.size >= BATCH_SIZE) {
                    flush()
                    _state.value = ScanState.Scanning(found)
                }
            }
        }
        flush()

        applyNfoMeta(nfoMeta)

        repository.refreshOnlineState(seenIds.toList())
        repository.cleanupEmptyCollections()
        // 目录整理过（平铺 → 剧名/季）：把重复的旧记录并回去，进度和封面不白丢
        val healed = repository.healMovedDuplicates()
        if (healed > 0) Log.i(TAG, "合并目录移动产生的重复记录 $healed 条")
        _state.value = ScanState.Done(found, added, skipped)
        Log.i(
            TAG,
            "扫描完成：共 $found 个视频，新增 $added 个，跳过 $skipped 个不可读条目，" +
                "导入封面 $covers 张，耗时 ${System.currentTimeMillis() - startedAt}ms"
        )
        if (skipped > 0) {
            Log.w(TAG, "有 $skipped 个文件/目录因名字过长或含特殊字符无法被系统读取，已跳过（不会出现在列表里）")
        }

        // 编码/时长探测要逐个开 MediaExtractor，783 个文件能把扫描拖到一个小时。
        // 改为扫描结束后后台补全，列表先出来，时长稍后自动填上。
        scope.launch { probeMissing() }

        // 封面兜底（截帧 + 回写文件夹）：同样放后台，列表先用目录里现成的封面
        scope.launch { runCatching { coverGenerator.generate() } }

        return ScanResult(found, added, skipped)
    }

    /** 扫描收集到的视频级 nfo 统一写库：只补空值，不覆盖已有信息 */
    private suspend fun applyNfoMeta(meta: Map<Long, NfoData>) {
        if (meta.isEmpty()) return
        var applied = 0
        meta.forEach { (id, nfo) ->
            val current = repository.media(id) ?: return@forEach
            val overview = nfo.overview?.takeIf { it.isNotBlank() } ?: current.overview
            val year = nfo.year?.takeIf { it.isNotBlank() } ?: current.year
            if (overview != current.overview || year != current.year) {
                repository.saveScrape(id, current.posterPath, overview, year, current.tmdbId)
                applied++
            }
        }
        if (applied > 0) Log.i(TAG, "NFO 信息导入：$applied 条")
    }

    /** 后台补齐扫描阶段跳过的编码/分辨率/时长 */
    private suspend fun probeMissing() {
        val pending = repository.needProbe()
        if (pending.isEmpty()) return
        val startedAt = System.currentTimeMillis()
        var done = 0
        pending.forEach { item ->
            val p = probe(File(item.filePath)) ?: return@forEach
            repository.saveProbe(item.id, p.codec, p.width, p.height, p.durationMs)
            done++
        }
        Log.i(TAG, "探测补全：$done/${pending.size} 个，耗时 ${System.currentTimeMillis() - startedAt}ms")
    }

    /**
     * 从合集目录里导入封面。
     *
     * 目录约定里封面就是家长自己放的 poster.jpg（通常已是 16:9），
     * 扫描阶段直接拷到应用私有目录，首页立刻有图。
     * 分季剧的封面通常放在剧名层（`剧名/poster.jpg`），所以从视频目录一路向上找。
     *
     * 已有封面时只在两种情况下重导：
     *   1. 这张封面本来就是我们从这个目录导进去的（`posters/c<id>.jpg`）；
     *   2. 目录里的图比它新（家长换了封面）。
     * 家长在电视上手动设过的封面（别的文件）不动。
     *
     * @return 是否真的写入了新封面
     */
    private suspend fun importCollectionCover(collectionId: Long, dir: File?, root: File): Boolean {
        val collection = repository.collection(collectionId) ?: return false
        val dest = File(File(context.filesDir, "posters").apply { mkdirs() }, "c$collectionId.jpg")
        val source = CoverHelper.findPosterUpward(dir, root.absolutePath) ?: return false

        val current = collection.posterPath
        if (!current.isNullOrBlank() && File(current).exists()) {
            // 不是我们导入的那张 = 家长手动设的封面，保持不动
            if (current != dest.absolutePath) return false
            // 是我们导入的，但目录里的图没更新，也不用重拷
            if (source.lastModified() <= dest.lastModified()) return false
        }

        if (!CoverHelper.importCover(source, dest)) return false
        if (current != dest.absolutePath) {
            repository.updateCollectionPoster(collectionId, dest.absolutePath)
        }
        return true
    }

    /**
     * 从合集目录（含分季结构的上层）导入合集信息（tvshow.nfo）。
     *
     * 简介（plot）只补空值：家长在网页端改过的简介不会被重扫覆盖。
     */
    private suspend fun importCollectionInfo(collectionId: Long, dir: File?, root: File) {
        val dirs = upwardDirs(dir, root.absolutePath)
        val nfo = NfoParser.findCollectionNfo(dirs) ?: return
        val data = runCatching { NfoParser.parse(nfo) }.getOrNull() ?: return
        if (!data.overview.isNullOrBlank()) {
            repository.fillCollectionOverview(collectionId, data.overview)
        }
    }

    /** 从视频目录到扫描根的目录链（含自身），找合集级文件用 */
    private fun upwardDirs(dir: File?, rootPath: String?): List<File> {
        val out = ArrayList<File>(4)
        var node: File? = dir?.absoluteFile
        val root = rootPath?.trimEnd('/')?.takeIf { it.isNotEmpty() }
        var hops = 0
        while (node != null && hops < 4) {
            out.add(node)
            val path = node.absolutePath.trimEnd('/')
            if (root != null && path == root) break
            node = node.parentFile
            hops++
        }
        return out
    }

    /**
     * @param existing 同一文件的历史记录（按路径命中，或按指纹认回的移动文件）
     * @param naming 所在目录的剧/季归属
     * @param reuseId 沿用历史记录的 id。**不能省略**：id 里带路径，文件一挪位置就变，
     *                不沿用的话播放进度、已看完标记会全部重新开始
     */
    private fun toEntity(
        file: File,
        parsed: ParsedName,
        collectionId: Long,
        existing: MediaItemEntity?,
        naming: LibraryLayout.Seasoning,
        reuseId: Long?
    ): MediaItemEntity = MediaItemEntity(
        id = reuseId ?: mediaId(file.absolutePath, file.length(), file.lastModified()),
        collectionId = collectionId,
        title = parsed.title,
        year = parsed.year ?: existing?.year,
        overview = existing?.overview,
        // 季号以目录为准：分季目录里所有文件都属于这一季，文件名里的季号往往是错的
        season = naming.season ?: parsed.season ?: existing?.season,
        episode = parsed.episode ?: existing?.episode,
        filePath = file.absolutePath,
        fileSize = file.length(),
        fileModified = file.lastModified(),
        posterPath = existing?.posterPath,
        codec = existing?.codec,
        width = existing?.width ?: 0,
        height = existing?.height ?: 0,
        durationMs = existing?.durationMs ?: 0L,
        positionMs = existing?.positionMs ?: 0L,
        lastPlayedAt = existing?.lastPlayedAt ?: 0L,
        offline = false,
        scraped = existing?.scraped ?: false,
        tmdbId = existing?.tmdbId
    )

    private fun walk(root: File): Sequence<File> = sequence {
        val stack = ArrayDeque<Pair<File, Int>>()
        stack.addLast(root to 0)
        var visited = 0
        while (stack.isNotEmpty() && visited < MAX_FILES) {
            val (dir, depth) = stack.removeLast()
            val children = dir.listFiles() ?: continue
            for (child in children) {
                // 隐藏目录（macOS 的 ._xxx / .Trash）、整理脚本留下的 _trash/_legacy 备份，
                // 以及 Windows 的 $RECYCLE.BIN 都不是给小孩看的内容，整棵子树跳过；
                // 否则里面的视频会被当成一个「分类」冒到分类条上
                if (LibraryLayout.isJunkDir(child.name) || (child.isDirectory && child.name.startsWith("_"))) continue
                if (child.isDirectory) {
                    if (depth < MAX_DEPTH) stack.addLast(child to depth + 1)
                    continue
                }
                if (!child.exists()) {
                    // readdir 能列出，但 stat 直接 ENOENT：exFAT 上名字过长或含特殊字符的条目
                    // 在 sdcardfs 层不可解析，读取/解码/播放全都做不了，不能当视频入库
                    skipped++
                    continue
                }
                if (StorageLocator.containsVideo(child)) {
                    visited++
                    yield(child)
                    if (visited >= MAX_FILES) break
                }
            }
        }
    }

    private data class Probe(val codec: String?, val width: Int, val height: Int, val durationMs: Long)

    private fun probe(file: File): Probe? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            var codec: String? = null
            var width = 0
            var height = 0
            var durationMs = 0L
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("video/")) continue
                codec = mime
                if (format.containsKey(MediaFormat.KEY_WIDTH)) {
                    width = format.getInteger(MediaFormat.KEY_WIDTH)
                }
                if (format.containsKey(MediaFormat.KEY_HEIGHT)) {
                    height = format.getInteger(MediaFormat.KEY_HEIGHT)
                }
                if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    durationMs = format.getLong(MediaFormat.KEY_DURATION) / 1000L
                }
                break
            }
            Probe(codec, width, height, durationMs)
        } catch (t: Throwable) {
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    companion object {
        const val TAG = "KidsTV"
        private const val MAX_DEPTH = 8
        private const val MAX_FILES = 5000

        /** 攒批入库，避免每个文件一次事务（783 个文件时差异接近一个数量级） */
        private const val BATCH_SIZE = 50

        /** 「路径 + 大小 + 修改时间」→ 稳定 id，U 盘重插后仍命中同一记录 */
        fun mediaId(path: String, size: Long, modified: Long): Long {
            val digest = MessageDigest.getInstance("SHA-1")
                .digest("$path|$size|$modified".toByteArray())
            var value = 0L
            for (i in 0 until 8) {
                value = (value shl 8) or (digest[i].toLong() and 0xFF)
            }
            return value and Long.MAX_VALUE
        }
    }
}
