package com.kidstv.player.web

import android.content.Context
import android.util.Log
import com.kidstv.player.core.ServiceLocator
import com.kidstv.player.data.MediaRepository
import com.kidstv.player.data.SettingsStore
import com.kidstv.player.data.WatchConfig
import com.kidstv.player.data.live.LiveConfig
import com.kidstv.player.data.live.LiveFileStore
import com.kidstv.player.data.live.LiveMode
import com.kidstv.player.data.live.LiveProbe
import com.kidstv.player.data.source.RemotePath
import com.kidstv.player.data.source.RemoteScanState
import com.kidstv.player.data.source.SourceConfig
import com.kidstv.player.data.source.SourceKind
import com.kidstv.player.data.source.StorageSource
import com.kidstv.player.scan.CategoryClassifier
import com.kidstv.player.scan.NfoParser
import com.kidstv.player.scan.ScanState
import com.kidstv.player.scan.StorageLocator
import com.kidstv.player.watch.WatchController
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * 局域网设置页。
 *
 * 电视遥控器只能做"选择题"——没有数字键、没有软键盘，精确分钟数、
 * 媒体路径这类输入在电视上根本没法填。所以把这些全部搬到手机/电脑浏览器：
 * 电视端只负责显示地址和访问码。
 *
 * 不引第三方 Web 框架：只服务一个静态页 + 十来个 JSON 接口，
 * 直接 ServerSocket 实现，省掉一个依赖，1.5GB 机型上也少一份运行时开销。
 */
class LanServer(
    private val context: Context,
    private val settings: SettingsStore,
    private val repository: MediaRepository
) {

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var running = false

    /** 网页端文件管理：沙箱校验 + 落盘都在这里，LanServer 只负责路由 */
    private val files = FileManager(settings)

    private val workers = Executors.newFixedThreadPool(WORKER_COUNT) { runnable ->
        Thread(runnable, "lan-config").apply { isDaemon = true }
    }

    /** 实际监听端口，绑定失败会顺延 */
    var port: Int = 0
        private set

    fun start() {
        if (running) return
        running = true
        thread(name = "lan-accept", isDaemon = true) {
            val socket = bind()
            if (socket == null) {
                running = false
                return@thread
            }
            serverSocket = socket
            port = socket.localPort
            // 电视上的 8899 被系统服务常驻占用，默认从 8900 起，避免每次换端口
            val code = runBlocking { settings.lanCode() }
            Log.i(TAG, "局域网设置已启动：http://${localIp()}:$port 访问码 $code")
            while (running) {
                val client = try {
                    socket.accept()
                } catch (t: Throwable) {
                    if (running) Log.w(TAG, "accept 失败：${t.message}")
                    break
                }
                workers.execute { handleSafely(client) }
            }
        }
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun bind(): ServerSocket? {
        for (candidate in PORT_RANGE) {
            try {
                return ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(candidate))
                }
            } catch (t: Throwable) {
                Log.w(TAG, "端口 $candidate 绑定失败：${t.message}")
            }
        }
        return null
    }

    // ------------------------------------------------------------------
    // 请求处理
    // ------------------------------------------------------------------

    private fun handleSafely(client: Socket) {
        try {
            client.soTimeout = SOCKET_TIMEOUT_MS
            client.use { socket ->
                val request = readRequest(socket.getInputStream())
                if (request == null) {
                    respond(socket, 400, "text/plain; charset=utf-8", "bad request")
                    return
                }
                route(socket, request)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "请求处理失败：${t.message}")
        }
    }

    private fun route(socket: Socket, request: Request) {
        val path = request.path

        if (path == "/" || path == "/index.html") {
            respond(socket, 200, "text/html; charset=utf-8", loadAsset("web/index.html", CONSOLE_FALLBACK))
            return
        }
        // 独立的文件管理页：家长在控制台点「浏览目录」会新开一个标签页打开它
        if (path == "/files" || path == "/files.html") {
            respond(socket, 200, "text/html; charset=utf-8", loadAsset("web/files.html", FILES_FALLBACK))
            return
        }
        if (path == "/favicon.ico") {
            respond(socket, 204, "text/plain", "")
            return
        }
        if (!path.startsWith("/api/")) {
            respond(socket, 404, "text/plain; charset=utf-8", "not found")
            return
        }

        // 访问码鉴权已移除：局域网内直接打开控制台即可访问全部 API

        when (path) {
            "/api/state" -> respondJson(socket, 200, buildState())
            "/api/config" -> respondJson(socket, 200, saveConfig(request.form))
            "/api/pin" -> respondJson(socket, 200, savePin(request.form))
            "/api/roots" -> respondJson(socket, 200, saveRoots(request.form))
            "/api/alist" -> respondJson(socket, 200, saveAlist(request.form))
            "/api/source" -> respondJson(socket, 200, saveAlist(request.form))
            "/api/alist/test" -> respondJson(socket, 200, testAlist(request.form))
            "/api/source/test" -> respondJson(socket, 200, testAlist(request.form))
            "/api/alist/browse" -> respondJson(socket, 200, browseAlist(request.query))
            "/api/source/browse" -> respondJson(socket, 200, browseAlist(request.query))
            "/api/live" -> respondJson(socket, 200, saveLive(request.form))
            "/api/live/test" -> respondJson(socket, 200, testLive(request.form))
            "/api/live/clear" -> respondJson(socket, 200, clearLive())
            "/api/live/import" -> {
                // 导入 m3u：网页端用 PUT 直传原始字节，几 MB 的列表不进内存也不走表单解析
                // （表单上限 64KB，聚合源的播放列表轻松超过这个数）
                socket.soTimeout = UPLOAD_TIMEOUT_MS
                respondJson(
                    socket,
                    200,
                    importLive(socket.getInputStream(), request.contentLength, request.query["name"])
                )
            }
            "/api/category" -> respondJson(socket, 200, saveCategory(request.form))
            "/api/file/roots" -> respondJson(socket, 200, files.rootsJson())
            "/api/file/list" -> respondJson(socket, 200, files.list(request.query["path"]))
            "/api/file/download" -> {
                // 大文件（几个 GB 的电影）走流式下载，客户端中断是常态，不要当异常刷日志
                socket.soTimeout = UPLOAD_TIMEOUT_MS
                respondFile(socket, files.downloadable(request.query["path"]), request.headers["range"])
            }
            "/api/file/mkdir" -> respondJson(socket, 200, files.mkdir(request.form["dir"], request.form["name"]))
            "/api/file/mkdirs" -> respondJson(socket, 200, files.mkdirs(request.form["dir"], request.form["rel"]))
            "/api/file/rename" -> respondJson(socket, 200, files.rename(request.form["path"], request.form["name"]))
            "/api/file/delete" -> respondJson(socket, 200, files.delete(request.form["path"]))
            "/api/file/move" -> respondJson(socket, 200, files.move(request.form["path"], request.form["to"]))
            "/api/file/upload" -> {
                // 请求体是文件原始字节，不是表单：上面 readRequest 见到超大 content-length
                // 就跳过解析，body 还留在 socket 里等这里边读边写
                socket.soTimeout = UPLOAD_TIMEOUT_MS
                respondJson(
                    socket,
                    200,
                    files.saveUpload(
                        request.query["dir"],
                        request.query["name"],
                        request.query["rel"],
                        socket.getInputStream(),
                        request.contentLength
                    )
                )
            }

            "/api/action" -> respondJson(socket, 200, runAction(request.form))
            else -> respondJson(socket, 404, JSONObject().put("error", "unknown api"))
        }
    }

    // ------------------------------------------------------------------
    // 接口实现
    // ------------------------------------------------------------------

    private fun buildState(): JSONObject = runBlocking {
        val config = settings.config()
        val counters = settings.counters()
        val scan = ServiceLocator.scanner.state.value
        val cover = ServiceLocator.coverGenerator.progress.value

        val scanJson = JSONObject()
            .put("state", scanName(scan))
            .put("found", (scan as? ScanState.Done)?.found ?: 0)
            .put("added", (scan as? ScanState.Done)?.added ?: 0)
            .put("skipped", (scan as? ScanState.Done)?.skipped ?: 0)
            .put("scanned", (scan as? ScanState.Scanning)?.scanned ?: 0)

        val coverJson = JSONObject()
            .put("running", cover.running)
            .put("done", cover.done)
            .put("total", cover.total)
            .put("current", cover.current)

        val collectionArray = JSONArray()
        val presentCategories = LinkedHashSet<String>()
        repository.collectionsWithCount().forEach { item ->
            item.collection.category?.takeIf { it.isNotBlank() }?.let { presentCategories.add(it) }
            collectionArray.put(
                JSONObject()
                    .put("id", item.collection.id)
                    .put("title", item.collection.title)
                    .put("count", item.itemCount)
                    .put("category", item.collection.category ?: "")
            )
        }

        val rootArray = JSONArray()
        settings.roots().forEach { rootArray.put(it) }

        val mountArray = JSONArray()
        runCatching { StorageLocator.findMountRoots() }
            .getOrDefault(emptyList())
            .forEach { mountArray.put(it.absolutePath) }

        // 实际生效的扫描根（配置根 /KidsTV + 自动并入的 U 盘根 /KidsTV），排障时看这个
        val scanRootArray = JSONArray()
        runCatching { StorageLocator.resolveScanRoots(settings.roots()) }
            .getOrDefault(emptyList())
            .forEach { scanRootArray.put(it.absolutePath) }

        val sourceState = buildSourceState()

        JSONObject()
            .put("deviceName", android.os.Build.MODEL ?: "Android TV")
            .put("ip", localIp())
            .put("port", port)
            .put(
                "config",
                JSONObject()
                    .put("sessionMinutes", config.sessionMinutes)
                    .put("cooldownSec", config.cooldownSec)
                    .put("difficulty", config.difficulty)
                    .put("dailyMinutes", config.dailyMinutes)
            )
            .put(
                "counters",
                JSONObject()
                    // 今日累计参与「每日上限」判定，本轮只决定单次休息
                    .put("dailyMin", counters.dailyTotalSec / 60)
                    .put("sessionMin", counters.accumulatedSec / 60)
                    .put("dayKey", counters.dayKey)
            )
            .put("scan", scanJson)
            .put("cover", coverJson)
            .put("roots", rootArray)
            .put("mounts", mountArray)
            .put("scanRoots", scanRootArray)
            // 下拉选项 = 固定分类 + 目录结构里出现的自定义分类
            .put(
                "categories",
                JSONArray(CategoryClassifier.order(CategoryClassifier.ALL.toSet() + presentCategories))
            )
            .put("collections", collectionArray)
            // 网盘节点：source 是新名字，alist 保留给老脚本（同一个对象，内容完全一致）
            .put("source", sourceState)
            .put("alist", sourceState)
            .put("live", buildLiveState())
    }

    /**
     * 直播节点。
     *
     * 只回「用哪种来路、地址、有没有导入文件、开没开」：分组不作为白名单，
     * 电视上会把源里的频道全部展示出来。
     */
    private suspend fun buildLiveState(): JSONObject {
        val live = settings.live()
        val store = ServiceLocator.liveStore
        val imported = JSONObject()
            .put("exists", store.exists())
            .put("size", store.size())
            .put("savedAt", store.savedAt())
            .put("name", store.origin())
            // 内置默认源：没导入文件时电视端直接读 assets 里那份 live.m3u
            .put("builtin", store.hasBuiltin())
            .put("builtinName", store.builtinName())
            .put("usingBuiltin", store.usingBuiltin())
        return JSONObject()
            .put("url", live.url)
            .put("mode", live.mode.key)
            .put("enabled", live.enabled)
            .put("autoStart", live.autoStart)
            .put("usable", live.usable)
            .put("imported", imported)
    }

    /**
     * 保存直播源。
     *
     * 改完立刻 [LiveRepository.invalidate]：家长在手机上点完保存，
     * 电视上直接进「直播」就该是新配置，不用等 5 分钟缓存过期。
     */
    private fun saveLive(form: Map<String, String>): JSONObject = runBlocking {
        if (form.isEmpty()) {
            return@runBlocking JSONObject().put("ok", false).put("error", "空请求")
        }
        val old = settings.live()
        // 表单里没带 mode 时沿用旧值：只改开关不该把来路悄悄切回「订阅地址」
        val mode = form["mode"]?.takeIf { it.isNotBlank() }
            ?.let { LiveMode.of(it) } ?: old.mode
        if (mode == LiveMode.FILE && !ServiceLocator.liveStore.exists()) {
            return@runBlocking JSONObject()
                .put("ok", false)
                .put("error", "还没导入 m3u 文件，先在上面选一个文件导入")
        }
        val config = LiveConfig(
            url = form["url"]?.trim() ?: old.url,
            mode = mode,
            enabled = form.boolOr("enabled", old.enabled),
            // 网页端每次都把勾选状态带上来，缺省沿用旧值（老页面没有这个字段）
            autoStart = form.boolOr("autoStart", old.autoStart)
        )
        settings.saveLive(config)
        ServiceLocator.live.invalidate()
        Log.i(
            TAG,
            "网页端更新直播源：mode=${config.mode.key} url=${config.url} " +
                "enabled=${config.enabled} autoStart=${config.autoStart}"
        )
        JSONObject().put("ok", true).put("live", buildLiveState())
    }

    /** 预览：拉一遍订阅或读一遍导入的文件，把频道数、镜像数、分组清单回给网页端 */
    private fun testLive(form: Map<String, String>): JSONObject = runBlocking {
        val saved = settings.live()
        val mode = form["mode"]?.takeIf { it.isNotBlank() }
            ?.let { LiveMode.of(it) } ?: saved.mode
        val url = form["url"]?.trim()?.ifBlank { saved.url } ?: saved.url
        if (mode == LiveMode.URL && url.isBlank()) {
            return@runBlocking JSONObject().put("ok", false).put("error", "还没填 M3U 订阅地址")
        }
        if (mode == LiveMode.FILE &&
            !ServiceLocator.liveStore.exists() && !ServiceLocator.liveStore.hasBuiltin()
        ) {
            return@runBlocking JSONObject().put("ok", false).put("error", "还没导入 m3u 文件")
        }
        runCatching { ServiceLocator.live.probe(mode, url) }.fold(
            { probe -> JSONObject().put("ok", true).mergeProbe(probe) },
            { error ->
                JSONObject().put("ok", false).put("error", error.message ?: "读取失败")
            }
        )
    }

    /**
     * 导入 m3u。
     *
     * 文件先落盘再解析：解析失败时上一份能用列表已经被覆盖了，这一点是故意的 ——
     * 家长刚上传的那份才是他现在想要的内容，宁可报错让他重传，
     * 也不要留着旧的、让他以为「导入成功了但台还是老的」。
     */
    private fun importLive(input: InputStream, length: Long, name: String?): JSONObject = runBlocking {
        val store = ServiceLocator.liveStore
        when (val saved = store.write(input, length, name)) {
            is LiveFileStore.Result.Failed ->
                JSONObject().put("ok", false).put("error", saved.message)

            is LiveFileStore.Result.Ok -> {
                ServiceLocator.live.invalidate()
                runCatching { ServiceLocator.live.probe(LiveMode.FILE, "") }.fold(
                    { probe ->
                        Log.i(TAG, "导入直播列表：${saved.bytes} 字节 → ${probe.total} 台/${probe.mirrors} 个源")
                        JSONObject()
                            .put("ok", true)
                            .put("bytes", saved.bytes)
                            .put("name", name.orEmpty())
                            .mergeProbe(probe)
                    },
                    { error ->
                        JSONObject()
                            .put("ok", false)
                            .put("bytes", saved.bytes)
                            .put(
                                "error",
                                "文件已保存，但解析失败：${error.message ?: "认不出这份列表"}"
                            )
                    }
                )
            }
        }
    }

    /** 丢掉导入的文件（换回订阅地址，或者这份列表选错了） */
    private fun clearLive(): JSONObject = runBlocking {
        ServiceLocator.liveStore.clear()
        ServiceLocator.live.invalidate()
        // 文件没了还挂在「文件模式」上，电视端会一直报「还没导入」——顺手切回订阅地址
        val old = settings.live()
        if (old.mode == LiveMode.FILE) settings.saveLive(old.copy(mode = LiveMode.URL))
        Log.i(TAG, "清空导入的直播列表")
        JSONObject().put("ok", true).put("live", buildLiveState())
    }

    /** 预览结果铺平成网页端要的字段 */
    private fun JSONObject.mergeProbe(probe: LiveProbe): JSONObject {
        val array = JSONArray()
        probe.groups.forEach { group ->
            array.put(JSONObject().put("name", group.name).put("count", group.count))
        }
        return put("total", probe.total).put("mirrors", probe.mirrors).put("groups", array)
    }

    /**
     * 网盘节点。密码只回 hasPassword，不回显明文 ——
     * 网页端任何设备都能连，明文等于把网盘密码挂在墙上。
     *
     * kind 是协议类型（alist / webdav）。sync 是同步的实时状态：
     * 手机上看一眼就知道跑到哪了，不用跑到电视跟前看家长设置页。
     */
    private suspend fun buildSourceState(): JSONObject {
        val source = settings.source()
        val sync = ServiceLocator.remoteScanner.state.value
        val syncJson = JSONObject()
            .put(
                "state",
                when (sync) {
                    is RemoteScanState.Idle -> "idle"
                    is RemoteScanState.Scanning -> "scanning"
                    is RemoteScanState.Done -> "done"
                    is RemoteScanState.Failed -> "failed"
                }
            )
            .put("dirs", (sync as? RemoteScanState.Scanning)?.dirs ?: 0)
            .put("files", (sync as? RemoteScanState.Scanning)?.files ?: 0)
            .put("found", (sync as? RemoteScanState.Done)?.found ?: 0)
            .put("added", (sync as? RemoteScanState.Done)?.added ?: 0)
            .put("error", (sync as? RemoteScanState.Failed)?.message.orEmpty())

        return JSONObject()
            .put("kind", source.kind.key)
            .put("baseUrl", source.baseUrl)
            .put("username", source.username)
            .put("hasPassword", source.password.isNotBlank())
            .put("rootPath", source.rootPath)
            .put("enabled", source.enabled)
            .put("usable", source.usable)
            .put("sync", syncJson)
    }

    private fun saveConfig(form: Map<String, String>): JSONObject = runBlocking {
        val old = settings.config()
        val updated = WatchConfig(
            sessionMinutes = form.intOr("sessionMinutes", old.sessionMinutes),
            cooldownSec = form.intOr("cooldownSec", old.cooldownSec),
            difficulty = form.intOr("difficulty", old.difficulty),
            dailyMinutes = form.intOr("dailyMinutes", old.dailyMinutes)
        )
        settings.saveConfig(updated)
        WatchController.applyConfig(settings.config(), settings.counters())
        Log.i(TAG, "网页端更新观看配置：$updated")
        JSONObject().put("ok", true)
    }

    /**
     * 保存网盘配置。
     *
     * 密码留空 = 不修改。网页端 4 秒轮询一次，如果每次提交都带密码，
     * 只改根目录时很容易把已存的密码覆盖成空串。
     */
    private fun saveAlist(form: Map<String, String>): JSONObject = runBlocking {
        if (form.isEmpty()) {
            return@runBlocking JSONObject().put("ok", false).put("error", "空请求")
        }
        val old = settings.source()
        val config = SourceConfig(
            kind = form["kind"]?.let { SourceKind.of(it) } ?: old.kind,
            baseUrl = form["baseUrl"]?.trim() ?: old.baseUrl,
            username = form["username"]?.trim() ?: old.username,
            password = form["password"]?.takeIf { it.isNotBlank() } ?: old.password,
            rootPath = form["rootPath"]?.trim()?.ifBlank { "/" } ?: old.rootPath,
            enabled = form.boolOr("enabled", old.enabled)
        )
        settings.saveSource(config)
        Log.i(
            TAG,
            "网页端更新网盘：${config.kind.key} ${config.baseUrl} root=${config.rootPath} enabled=${config.enabled}"
        )
        JSONObject().put("ok", true).put("source", buildSourceState())
    }

    /** 测试连接：用表单里填的（可能还没保存）配置连一次并列出根目录 */
    private fun testAlist(form: Map<String, String>): JSONObject = runBlocking {
        val old = settings.source()
        val config = SourceConfig(
            kind = form["kind"]?.let { SourceKind.of(it) } ?: old.kind,
            baseUrl = form["baseUrl"]?.trim()?.ifBlank { old.baseUrl } ?: old.baseUrl,
            username = form["username"]?.trim()?.ifBlank { old.username } ?: old.username,
            password = form["password"]?.takeIf { it.isNotBlank() } ?: old.password,
            rootPath = form["rootPath"]?.trim()?.ifBlank { old.rootPath } ?: old.rootPath,
            enabled = true
        )
        if (config.baseUrl.isBlank()) {
            return@runBlocking JSONObject().put("ok", false).put("error", "还没填网盘地址")
        }
        runCatching { ServiceLocator.source(config).verify() }.fold(
            { count ->
                JSONObject().put("ok", true)
                    .put("message", "${config.kind.label} 连接成功，根目录 $count 项")
            },
            { error ->
                JSONObject().put("ok", false).put("error", error.message ?: "连接失败")
            }
        )
    }

    /** 目录浏览器：家长在网页端可以先看清结构，再决定把根路径填到哪一层 */
    private fun browseAlist(query: Map<String, String>): JSONObject = runBlocking {
        val saved = settings.source()
        if (!saved.usable) {
            return@runBlocking JSONObject().put("ok", false).put("error", "还没启用网盘")
        }
        // 空字符串表示「回到配置里的根路径」，方便网页端返回上一层
        val path = query["path"]?.takeIf { it.isNotBlank() } ?: saved.normalizedRoot

        runCatching { ServiceLocator.source().list(path) }.fold(
            { entries ->
                val array = JSONArray()
                entries.filter { !it.name.startsWith(".") }.forEach { entry ->
                    array.put(
                        JSONObject()
                            .put("name", entry.name)
                            .put("path", entry.path)
                            .put("dir", entry.isDir)
                            .put("size", entry.size)
                            .put(
                                "video",
                                !entry.isDir && StorageSource.isUsableVideo(entry.name, entry.size)
                            )
                    )
                }
                JSONObject().put("ok", true).put("path", path).put("entries", array)
            },
            { error ->
                JSONObject().put("ok", false).put("error", error.message ?: "列目录失败")
            }
        )
    }

    private fun savePin(form: Map<String, String>): JSONObject = runBlocking {        val pin = form["pin"]?.trim().orEmpty()
        if (pin.length != 4 || pin.toIntOrNull() == null) {
            return@runBlocking JSONObject().put("ok", false).put("error", "PIN 必须是 4 位数字")
        }
        settings.setPin(pin)
        JSONObject().put("ok", true)
    }

    private fun saveRoots(form: Map<String, String>): JSONObject = runBlocking {
        val raw = form["roots"].orEmpty()
        val list = raw.split('\n', ',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        settings.setRoots(list)
        Log.i(TAG, "网页端更新媒体目录：$list")
        JSONObject().put("ok", true).put("count", list.size)
    }

    private fun saveCategory(form: Map<String, String>): JSONObject = runBlocking {
        val id = form["id"]?.toLongOrNull()
            ?: return@runBlocking JSONObject().put("ok", false).put("error", "缺少合集 id")
        val category = form["category"]?.trim().orEmpty()
        repository.setCategory(id, category.ifBlank { null })
        // 信息落盘：分类标签回写 tvshow.nfo，重装 / 换设备后重扫不丢
        val collection = repository.collection(id)
        val dir = collection?.dirPath?.takeIf { it.isNotBlank() && File(it).isDirectory }
        if (dir != null && !RemotePath.isRemote(dir)) {
            runCatching {
                NfoParser.writeCollectionNfo(
                    File(dir),
                    title = collection.title,
                    year = null,
                    overview = collection.overview,
                    genre = category.ifBlank { null }
                )
            }
        }
        JSONObject().put("ok", true)
    }

    private fun runAction(form: Map<String, String>): JSONObject = runBlocking {
        when (form["name"]) {
            "scan" -> {
                ServiceLocator.scanner.scanAsync()
                JSONObject().put("ok", true).put("message", "已开始扫描")
            }

            // 网盘同步已下线（只保留电视端「浏览网盘」）。老脚本可能还在调这两个名字，
            // 这里留一个明确回执，别让调用方以为成功了。
            "alistSync", "sourceSync" -> {
                JSONObject().put("ok", false)
                    .put("message", "网盘同步已停用，请在电视「家长设置 → 浏览网盘」里按需打开")
            }

            // 生成封面：目录里的 poster/-thumb 优先，没有的截帧兜底并回写文件夹
            "scrape", "cover" -> {
                ServiceLocator.coverGenerator.generateAsync()
                JSONObject().put("ok", true).put("message", "已开始生成封面")
            }

            "reclassify" -> {
                val changed = repository.classifyCollections(force = true)
                JSONObject().put("ok", true).put("message", "已重新分类 $changed 个合集")
            }

            /**
             * 清空网盘条目。
             *
             * 换协议（Alist ↔ WebDAV）、换账号、改起始目录之后，库里旧条目的路径
             * 可能全都不存在了；不清的话海报墙上会留一堆点开就报错的卡片，
             * 等下一次同步覆盖又要等半天。U 盘条目不受影响。
             */
            "purgeRemote" -> {
                repository.purgeRemoteMedia()
                JSONObject().put("ok", true).put("message", "已清空网盘条目，下次同步会重新建")
            }

            "resetToday" -> {
                val counters = settings.counters()
                settings.saveCounters(
                    counters.copy(
                        accumulatedSec = 0L,
                        dailyTotalSec = 0L,
                        dayKey = settings.todayKey()
                    )
                )
                WatchController.applyConfig(settings.config(), settings.counters())
                WatchController.clearRest()
                JSONObject().put("ok", true).put("message", "今日计时已重置")
            }

            "newCode" -> {
                val code = settings.regenerateLanCode()
                JSONObject().put("ok", true).put("code", code)
            }

            else -> JSONObject().put("ok", false).put("error", "未知操作")
        }
    }

    // ------------------------------------------------------------------
    // HTTP 基础设施
    // ------------------------------------------------------------------

    private fun loadAsset(name: String, fallback: String): String = runCatching {
        context.assets.open(name).bufferedReader().use { it.readText() }
    }.getOrElse { fallback }

    private fun scanName(state: ScanState): String = when (state) {
        is ScanState.Idle -> "idle"
        is ScanState.Scanning -> "scanning"
        is ScanState.Done -> "done"
        is ScanState.NoStorage -> "nostorage"
        is ScanState.Failed -> "failed"
    }

    private fun respondJson(socket: Socket, status: Int, body: JSONObject) =
        respond(socket, status, "application/json; charset=utf-8", body.toString())

    private fun respond(socket: Socket, status: Int, contentType: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 $status ${statusText(status)}\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }.toByteArray(Charsets.UTF_8)
        val out = socket.getOutputStream()
        out.write(header)
        out.write(bytes)
        out.flush()
    }

    /**
     * 流式下载：支持 `Range: bytes=start-end` / `bytes=-suffix`，方便浏览器断点续传。
     * 不把整个文件读进内存——这台电视只有 1.5GB，一部 4K 片子就够它 OOM。
     */
    private fun respondFile(socket: Socket, file: File?, rangeHeader: String?) {
        if (file == null) {
            respond(socket, 404, "text/plain; charset=utf-8", "文件不存在或不在允许范围内")
            return
        }
        val total = file.length()
        var start = 0L
        var end = total - 1L
        var status = 200
        val spec = rangeHeader?.takeIf { it.startsWith("bytes=", ignoreCase = true) }
            ?.substringAfter('=')?.trim()
        if (!spec.isNullOrBlank() && total > 0) {
            val parts = spec.split('-', limit = 2)
            val first = parts[0].toLongOrNull()
            val second = parts.getOrNull(1)?.toLongOrNull()
            if (first != null && first in 0 until total) {
                start = first
                end = second?.coerceAtMost(total - 1)?.coerceAtLeast(start) ?: (total - 1)
                status = 206
            } else if (first == null && second != null && second > 0) {
                start = maxOf(0L, total - second)
                status = 206
            }
        }
        if (start >= total) {
            respond(socket, 416, "text/plain; charset=utf-8", "invalid range")
            return
        }
        val length = end - start + 1

        // 中文文件名走 RFC 5987 filename*，ASCII 兜底给 filename，避免浏览器存成乱码
        val ascii = file.name.map { if (it.code in 32..126 && it != '"' && it != '\\') it else '_' }
            .joinToString("")
        val encoded = URLEncoder.encode(file.name, "UTF-8").replace("+", "%20")
        val header = buildString {
            append("HTTP/1.1 $status ${statusText(status)}\r\n")
            append("Content-Type: application/octet-stream\r\n")
            append("Content-Length: $length\r\n")
            append("Content-Disposition: attachment; filename=\"$ascii\"; filename*=UTF-8''$encoded\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n")
            if (status == 206) append("Content-Range: bytes $start-$end/$total\r\n")
            append("\r\n")
        }.toByteArray(Charsets.UTF_8)

        try {
            val out = socket.getOutputStream()
            out.write(header)
            file.inputStream().use { input ->
                var skipped = 0L
                while (skipped < start) {
                    val n = input.skip(start - skipped)
                    if (n > 0) skipped += n else if (input.read() == -1) break else skipped++
                }
                val buffer = ByteArray(DOWNLOAD_BUFFER_SIZE)
                var remaining = length
                while (remaining > 0) {
                    val want = minOf(buffer.size.toLong(), remaining).toInt()
                    val read = input.read(buffer, 0, want)
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                    remaining -= read
                }
                out.flush()
            }
        } catch (t: Throwable) {
            // 浏览器取消下载会直接断 socket，这里只记一行，不往上层抛
            Log.d(TAG, "下载中断 ${file.name}：${t.message}")
        }
    }

    private fun statusText(status: Int): String = when (status) {
        200 -> "OK"
        204 -> "No Content"
        206 -> "Partial Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        416 -> "Range Not Satisfiable"
        else -> "OK"
    }

    private class Request(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val form: Map<String, String>,
        /** 请求体字节数；上传接口靠它决定读多少，body 本身留在流里没被提前读走 */
        val contentLength: Long
    )

    private fun readRequest(input: InputStream): Request? {
        val requestLine = readAsciiLine(input) ?: return null
        val parts = requestLine.split(' ')
        if (parts.size < 2) return null
        val method = parts[0].uppercase()
        val target = parts[1]

        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = readAsciiLine(input) ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase()] =
                    line.substring(colon + 1).trim()
            }
        }

        val length = headers["content-length"]?.toLongOrNull() ?: 0L
        val path = target.substringBefore('?')

        // 只把表单量级的 body 读进内存；上传（几十上百 MB）留给调用方流式处理。
        // 注意：上传接口用 PUT，即使是几十 KB 的小封面也绝不能被当表单读走 ——
        // 一旦在这里消费掉 body，saveUpload 就只能读到 0 字节并报「传输中断」。
        val isUpload = method == "PUT" || path == "/api/file/upload"
        val form = if (!isUpload && length in 1L..MAX_BODY.toLong()) {
            val buffer = ByteArray(length.toInt())
            var read = 0
            while (read < buffer.size) {
                val count = input.read(buffer, read, buffer.size - read)
                if (count <= 0) break
                read += count
            }
            parseForm(String(buffer, 0, read, Charsets.UTF_8))
        } else {
            emptyMap()
        }

        val query = if (target.contains('?')) parseForm(target.substringAfter('?')) else emptyMap()
        return Request(method, path, query, headers, form, length)
    }

    /** 逐字节读到 CRLF，避免 BufferedReader 把后面的表单内容一起吞掉 */
    private fun readAsciiLine(input: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        while (true) {
            val current = input.read()
            if (current == -1) return if (buffer.size() == 0) null else buffer.toString("UTF-8")
            if (current == '\n'.code) {
                val bytes = buffer.toByteArray()
                val size = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) {
                    bytes.size - 1
                } else {
                    bytes.size
                }
                return String(bytes, 0, size, Charsets.UTF_8)
            }
            buffer.write(current)
            if (buffer.size() > MAX_LINE) return null
        }
    }

    private fun parseForm(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        raw.split('&').forEach { pair ->
            if (pair.isBlank()) return@forEach
            val key = pair.substringBefore('=')
            val value = if (pair.contains('=')) pair.substringAfter('=') else ""
            val decodedKey = runCatching { URLDecoder.decode(key, "UTF-8") }.getOrDefault(key)
            val decodedValue = runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
            result[decodedKey] = decodedValue
        }
        return result
    }

    private fun Map<String, String>.intOr(key: String, fallback: Int): Int =
        this[key]?.toIntOrNull() ?: fallback

    private fun Map<String, String>.boolOr(key: String, fallback: Boolean): Boolean =
        when (this[key]?.lowercase()) {
            "true", "1", "on", "yes" -> true
            "false", "0", "off", "no" -> false
            else -> fallback
        }

    companion object {
        private const val TAG = "KidsTV"
        private const val WORKER_COUNT = 3
        private const val SOCKET_TIMEOUT_MS = 15_000

        /** 上传大文件时读阻塞可能持续几分钟，单独放宽（still 有界，避免半死连接占着线程） */
        private const val UPLOAD_TIMEOUT_MS = 300_000
        private const val MAX_BODY = 64 * 1024
        private const val MAX_LINE = 8 * 1024
        private const val DOWNLOAD_BUFFER_SIZE = 256 * 1024
        private val PORT_RANGE = 8900..8906

        private const val CONSOLE_FALLBACK = "<!doctype html><meta charset=utf-8><h1>控制台资源缺失</h1>"
        private const val FILES_FALLBACK = "<!doctype html><meta charset=utf-8><h1>文件管理资源缺失</h1>"

        /** 电视的局域网 IPv4，给家长显示访问地址 */
        fun localIp(): String = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { it.isSiteLocalAddress }
                ?.hostAddress
                ?: "0.0.0.0"
        }.getOrDefault("0.0.0.0")

        @Volatile
        private var instance: LanServer? = null

        fun start(context: Context, settings: SettingsStore, repository: MediaRepository) {
            instance?.stop()
            instance = LanServer(context.applicationContext, settings, repository).also { it.start() }
        }

        fun current(): LanServer? = instance

        fun address(): String? {
            val server = instance ?: return null
            if (server.port == 0) return null
            return "http://${localIp()}:${server.port}"
        }
    }
}
