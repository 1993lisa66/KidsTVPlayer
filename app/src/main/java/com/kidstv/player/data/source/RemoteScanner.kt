package com.kidstv.player.data.source

import android.content.Context
import android.util.Log
import com.kidstv.player.data.MediaRepository
import com.kidstv.player.data.SettingsStore
import com.kidstv.player.data.db.MediaItemEntity
import com.kidstv.player.scan.FilenameParser
import com.kidstv.player.scan.LibraryLayout
import com.kidstv.player.scan.UsbScanner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

sealed class RemoteScanState {
    object Idle : RemoteScanState()
    data class Scanning(val dirs: Int, val files: Int) : RemoteScanState()
    data class Done(val found: Int, val added: Int, val covers: Int) : RemoteScanState()
    data class Failed(val message: String) : RemoteScanState()
}

/**
 * 把网盘里的目录扫进媒体库。
 *
 * 定位和 [UsbScanner] 完全对称：同样走「目录即分类 → 文件名解析 → 合集归组 → 入库」，
 * 区别只在于枚举文件的方式从 `File.listFiles()` 换成了 [StorageSource]。
 * 网盘内容进来之后，海报墙、分类、刮削、进度、历史全部自动复用现成那套。
 *
 * 对协议完全无感知：Alist 还是 WebDAV 由 [sourceProvider] 决定，
 * 这里只认接口上的 `list / imageUrl / authHeaders`。
 *
 * 刻意**不做**的事：
 *   - 不探测编码/时长（远端得先整段下载才能开 MediaExtractor，1.5GB 机型上不可能），
 *     时长由播放时的 ExoPlayer / VLC 回写，列表先显示 `--:--`；
 *   - 不并行拉目录。串行慢一点，但服务端和电视内存都扛不住几十个并发请求。
 *
 * 扫描根取 [SourceConfig.rootPath]。它同时是「网盘」浏览入口的起点，
 * 家长把它指到内容根（例如 `/夸克/儿童`），分类才会是「动画 / 科普」而不是「夸克」。
 */
class RemoteScanner(
    private val context: Context,
    private val repository: MediaRepository,
    private val settings: SettingsStore,
    /** 每次同步现取客户端，配置改了（换协议/换地址/换账号）不用重启应用 */
    private val sourceProvider: suspend () -> StorageSource
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    private val _state = MutableStateFlow<RemoteScanState>(RemoteScanState.Idle)
    val state: StateFlow<RemoteScanState> = _state.asStateFlow()

    /** 封面下载单独一个客户端：读超时短一些，拉不到图就跳过，不能拖住整轮同步 */
    private val http by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    fun scanAsync() {
        scope.launch {
            runCatching { scan() }
                .onFailure {
                    Log.w(TAG, "网盘同步失败：${it.message}")
                    _state.value = RemoteScanState.Failed(it.message ?: "同步失败")
                }
        }
    }

    suspend fun scan(): RemoteScanState.Done? = mutex.withLock { doScan() }

    private suspend fun doScan(): RemoteScanState.Done? {
        val startedAt = System.currentTimeMillis()
        val config = settings.source()
        if (!config.usable) {
            _state.value = RemoteScanState.Failed("还没有配置网盘")
            return null
        }

        val source = sourceProvider()
        val root = config.normalizedRoot

        _state.value = RemoteScanState.Scanning(0, 0)
        Log.i(TAG, "网盘同步开始，${source.kind.label} 根目录 $root")

        var dirs = 0
        var found = 0
        var added = 0
        var covers = 0

        val pending = ArrayList<MediaItemEntity>(BATCH_SIZE)
        val seenIds = HashSet<Long>()

        // 同一目录下的文件共享合集，省掉重复的 ensureCollection 查询
        val collectionCache = HashMap<String, Long>()
        // 目录级「剧名 + 季号」，一季几十集不必每集都算一遍
        val namingCache = HashMap<String, LibraryLayout.Seasoning>()
        // 已处理过封面的合集，一个合集只下载一张图
        val coverChecked = HashSet<Long>()

        suspend fun flush() {
            if (pending.isEmpty()) return
            added += repository.saveScanned(pending.toList())
            pending.clear()
        }

        // 广度优先：先近后远，家长看到的进度更像「在往前走」
        val queue = ArrayDeque<Pair<String, Int>>()
        queue.addLast(root to 0)

        try {
            while (queue.isNotEmpty() && dirs < MAX_DIRS && found < MAX_FILES) {
                val (dirPath, depth) = queue.removeFirst()

                val entries = try {
                    source.list(dirPath)
                } catch (t: Throwable) {
                    // 单个目录读失败（权限、坏字符、接口抖动）不该让整轮同步报废
                    Log.w(TAG, "跳过目录「$dirPath」：${t.message}")
                    continue
                }
                dirs++

                if (depth < MAX_DEPTH) {
                    entries.asSequence()
                        .filter { it.isDir && !LibraryLayout.isJunkDir(it.name) && !it.name.startsWith("_") }
                        .forEach { queue.addLast(it.path to depth + 1) }
                }

                val videos = entries.filter {
                    !it.isDir && StorageSource.isUsableVideo(it.name, it.size)
                }
                if (videos.isEmpty()) {
                    _state.value = RemoteScanState.Scanning(dirs, found)
                    continue
                }

                val segments = relativeSegments(dirPath, root)
                val category = LibraryLayout.categoryOfSegments(segments)
                val naming = namingCache.getOrPut(dirPath) { LibraryLayout.seasoningOf(segments) }

                val cached = collectionCache[dirPath]
                val collectionId = cached ?: awaitCollection(
                    source = source,
                    dirPath = dirPath,
                    category = category,
                    naming = naming,
                    entries = entries,
                    coverChecked = coverChecked
                ) { covers++ }.also { collectionCache[dirPath] = it }

                for (entry in videos) {
                    if (found >= MAX_FILES) break
                    val parsed = FilenameParser.parse(entry.name)
                    val encoded = RemotePath.encode(entry.path)
                    val existing = repository.mediaByPath(encoded)
                    // 本地条目的 fileModified 是毫秒，这里统一换算，
                    // 免得同一张表里混着两种单位
                    val modifiedMs = entry.modifiedSec * 1000L
                    pending.add(
                        MediaItemEntity(
                            // 路径没变就沿用旧 id，播放进度跟着文件走。
                            // 新条目用「路径 + 大小 + 时间」算，网盘上的文件被换成另一个
                            // 同名文件时大小会变，这时换新 id 才是对的
                            id = existing?.id
                                ?: UsbScanner.mediaId(encoded, entry.size, modifiedMs),
                            collectionId = collectionId,
                            title = parsed.title,
                            year = parsed.year ?: existing?.year,
                            overview = existing?.overview,
                            season = naming.season ?: parsed.season ?: existing?.season,
                            episode = parsed.episode ?: existing?.episode,
                            filePath = encoded,
                            fileSize = entry.size,
                            fileModified = modifiedMs,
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
                        ).also { seenIds.add(it.id) }
                    )
                    found++
                    if (pending.size >= BATCH_SIZE) {
                        flush()
                        _state.value = RemoteScanState.Scanning(dirs, found)
                    }
                }
                _state.value = RemoteScanState.Scanning(dirs, found)
            }
            flush()
        } finally {
            // 中途失败也要把已经扫到的落库并刷新在线状态，否则网盘一抖整库就空了
            if (seenIds.isNotEmpty()) {
                repository.refreshRemoteOnlineState(seenIds.toList())
            }
            repository.cleanupEmptyCollections()
        }

        val done = RemoteScanState.Done(found, added, covers)
        _state.value = done
        // 手动同步和冷启动自动同步都会走到这里，时间戳统一在成功时写
        runCatching { settings.markRemoteSynced() }
        Log.i(
            TAG,
            "网盘同步完成：$dirs 个目录，$found 个视频，新增 $added 个，" +
                "封面 $covers 张，耗时 ${System.currentTimeMillis() - startedAt}ms"
        )
        return done
    }

    /**
     * 取或建合集，顺带把目录里的 poster.jpg 下载下来当封面。
     *
     * 封面必须在同步阶段拿：刮削流程靠 `File(item.filePath)` 找同目录图片，
     * 网盘条目在本地根本没有文件，不在这里下好，海报墙就只能等 TMDB 那一档。
     */
    private suspend fun awaitCollection(
        source: StorageSource,
        dirPath: String,
        category: String?,
        naming: LibraryLayout.Seasoning,
        entries: List<RemoteEntry>,
        coverChecked: HashSet<Long>,
        onCover: () -> Unit
    ): Long {
        // 根目录本身也放视频时 substringAfterLast 会得到空串，给个兜底名字
        val fallback = dirPath.trimEnd('/').substringAfterLast('/').ifBlank { "网盘" }
        val title = FilenameParser.collectionTitleFromDir(dirPath, fallback).ifBlank { fallback }
        val id = repository.ensureCollection(
            dirPath = RemotePath.encode(dirPath),
            title = title,
            category = category,
            seriesTitle = naming.seriesTitle,
            season = naming.season
        )
        if (!coverChecked.add(id)) return id

        val collection = repository.collection(id) ?: return id
        val current = collection.posterPath
        if (!current.isNullOrBlank() && File(current).exists()) return id

        val image = entries.asSequence()
            .filter { !it.isDir && StorageSource.isImage(it.name) }
            .minByOrNull { coverRank(it.name) }
            ?: return id

        val dest = File(File(context.filesDir, "posters").apply { mkdirs() }, "c$id.jpg")
        val saved = runCatching { download(source, image.path, dest) }.getOrDefault(false)
        if (saved) {
            repository.updateCollectionPoster(id, dest.absolutePath)
            onCover()
            Log.i(TAG, "网盘合集封面「${image.name}」→ $title")
        }
        return id
    }

    /** poster / cover / folder 优先，其次任意图片 */
    private fun coverRank(name: String): Int = when (name.substringBeforeLast('.').lowercase()) {
        "poster" -> 0
        "cover" -> 1
        "folder" -> 2
        else -> 3
    }

    private suspend fun download(source: StorageSource, path: String, dest: File): Boolean {
        val url = source.imageUrl(path)
        val headers = source.authHeaders
        val tmp = File(dest.parentFile, dest.name + ".part")
        val ok = withContext(Dispatchers.IO) {
            runCatching {
                val request = Request.Builder()
                    .url(url)
                    .apply { headers.forEach { (k, v) -> header(k, v) } }
                    .build()
                http.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use false
                    val body = response.body ?: return@use false
                    body.byteStream().use { input ->
                        tmp.outputStream().use { output -> input.copyTo(output) }
                    }
                    true
                }
            }.getOrDefault(false)
        }
        if (!ok || tmp.length() <= 0L) {
            tmp.delete()
            return false
        }
        return tmp.renameTo(dest)
    }

    /** 目录相对扫描根切出来的路径段，用于判分类与季号 */
    private fun relativeSegments(dirPath: String, root: String): List<String> {
        val normalizedRoot = root.trimEnd('/')
        val relative = when {
            normalizedRoot.isEmpty() || normalizedRoot == "/" -> dirPath
            dirPath.startsWith(normalizedRoot) -> dirPath.removePrefix(normalizedRoot)
            else -> dirPath
        }
        return relative.split('/').filter { it.isNotBlank() }
    }

    companion object {
        private const val TAG = "KidsTV"
        private const val BATCH_SIZE = 50
        private const val MAX_DEPTH = 6

        /** 一次同步的目录 / 文件上限：防止家长把根目录设在 `/` 时把整个网盘拉一遍 */
        private const val MAX_DIRS = 500
        private const val MAX_FILES = 3000
    }
}
