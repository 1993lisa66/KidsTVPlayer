package com.kidstv.player.scan

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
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
    data class Done(val found: Int, val added: Int) : ScanState()
    object NoStorage : ScanState()
    data class Failed(val message: String) : ScanState()
}

data class ScanResult(val found: Int, val added: Int)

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

    fun scanAsync() {
        scope.launch {
            runCatching { scan() }
                .onFailure { _state.value = ScanState.Failed(it.message ?: "扫描失败") }
        }
    }

    suspend fun scan(): ScanResult = mutex.withLock { doScan() }

    private suspend fun doScan(): ScanResult {
        _state.value = ScanState.Scanning(0)

        // 先全部标记离线；本次扫到的文件会在入库时自动置回在线
        repository.markAllOffline()

        val roots = StorageLocator.resolveScanRoots(settings.roots())
        if (roots.isEmpty()) {
            _state.value = ScanState.NoStorage
            return ScanResult(0, 0)
        }

        var found = 0
        var added = 0

        roots.forEach { root ->
            walk(root).forEach { file ->
                runCatching {
                    val existing = repository.mediaByPath(file.absolutePath)
                    repository.saveScanned(listOf(buildItem(file, existing)))
                    found++
                    if (existing == null) added++
                }
                if (found > 0 && found % 20 == 0) {
                    _state.value = ScanState.Scanning(found)
                }
            }
        }

        repository.cleanupEmptyCollections()
        _state.value = ScanState.Done(found, added)
        return ScanResult(found, added)
    }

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
                } else if (StorageLocator.containsVideo(child)) {
                    visited++
                    yield(child)
                    if (visited >= MAX_FILES) break
                }
            }
        }
    }

    private suspend fun buildItem(file: File, existing: MediaItemEntity?): MediaItemEntity {
        val parsed = FilenameParser.parse(file.name)
        val dirPath = file.parent ?: ""
        val collectionTitle = FilenameParser.collectionTitleFromDir(dirPath, parsed.title)
        val collectionId = repository.ensureCollection(dirPath, collectionTitle)

        val id = mediaId(file.absolutePath, file.length(), file.lastModified())

        // 已入库且已有时长的不再重复探测（省 IO）
        val probe = if (existing == null || existing.durationMs <= 0L) probe(file) else null

        return MediaItemEntity(
            id = id,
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
            codec = probe?.codec ?: existing?.codec,
            width = probe?.width ?: existing?.width ?: 0,
            height = probe?.height ?: existing?.height ?: 0,
            durationMs = probe?.durationMs ?: existing?.durationMs ?: 0L,
            positionMs = existing?.positionMs ?: 0L,
            offline = false,
            scraped = existing?.scraped ?: false,
            tmdbId = existing?.tmdbId
        )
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
        private const val MAX_DEPTH = 8
        private const val MAX_FILES = 5000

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
