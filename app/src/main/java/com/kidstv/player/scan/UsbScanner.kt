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
 */
class UsbScanner(
    private val context: Context,
    private val repository: MediaRepository,
    private val settings: SettingsStore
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

        suspend fun flush() {
            if (pending.isEmpty()) return
            added += repository.saveScanned(pending.toList())
            pending.clear()
        }

        roots.forEach { root ->
            walk(root).forEach { file ->
                runCatching {
                    val dirPath = file.parent ?: ""
                    val existing = repository.mediaByPath(file.absolutePath)
                    val parsed = FilenameParser.parse(file.name)
                    val collectionId = collectionCache[dirPath] ?: repository.ensureCollection(
                        dirPath,
                        FilenameParser.collectionTitleFromDir(dirPath, parsed.title)
                    ).also { collectionCache[dirPath] = it }

                    pending.add(toEntity(file, parsed, collectionId, existing).also { seenIds.add(it.id) })
                    found++
                }
                if (pending.size >= BATCH_SIZE) {
                    flush()
                    _state.value = ScanState.Scanning(found)
                }
            }
        }
        flush()

        repository.refreshOnlineState(seenIds.toList())
        repository.cleanupEmptyCollections()
        _state.value = ScanState.Done(found, added, skipped)
        Log.i(
            TAG,
            "扫描完成：共 $found 个视频，新增 $added 个，跳过 $skipped 个不可读条目，" +
                "耗时 ${System.currentTimeMillis() - startedAt}ms"
        )
        if (skipped > 0) {
            Log.w(TAG, "有 $skipped 个文件/目录因名字过长或含特殊字符无法被系统读取，已跳过（不会出现在列表里）")
        }

        // 编码/时长探测要逐个开 MediaExtractor，783 个文件能把扫描拖到一个小时。
        // 改为扫描结束后后台补全，列表先出来，时长稍后自动填上。
        scope.launch { probeMissing() }

        return ScanResult(found, added, skipped)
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

    private fun toEntity(
        file: File,
        parsed: com.kidstv.player.scan.ParsedName,
        collectionId: Long,
        existing: MediaItemEntity?
    ): MediaItemEntity = MediaItemEntity(
        id = mediaId(file.absolutePath, file.length(), file.lastModified()),
        collectionId = collectionId,
        title = parsed.title,
        year = parsed.year ?: existing?.year,
        overview = existing?.overview,
        season = parsed.season ?: existing?.season,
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
                if (child.name.startsWith(".")) continue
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
