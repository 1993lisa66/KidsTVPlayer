package com.kidstv.player.data.live

import com.kidstv.player.data.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 直播订阅的取数层。
 *
 * 两件事：拿到 m3u 文本、解析成频道。文本有两条来路 ——
 * 订阅地址（[LiveMode.URL]）和导入的文件（[LiveMode.FILE]），
 * 后面的解析、合并镜像、去重完全共用一套。
 *
 * 不做分组过滤：订阅里有多少台就展示多少台，
 * 准入控制交给进入频道墙之前那道 PIN（见 MainActivity）。
 */
class LiveRepository(
    private val settings: SettingsStore,
    private val store: LiveFileStore
) {

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            // 直播源列表可能有上千条、几百 KB，读超时给足
            .readTimeout(25, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    @Volatile
    private var cached: List<LiveChannel> = emptyList()

    @Volatile
    private var cachedAt = 0L

    /**
     * 上次缓存对应的「配置指纹」。
     *
     * 光看时间不够：家长刚导入了一份新文件、缓存还没过期，
     * 电视上就会继续展示上一份的台单。指纹里带上文件修改时间，
     * 换了地址或换了文件立刻失效。
     */
    @Volatile
    private var cacheKey: String = ""

    /** 上一次失败的原因，界面拿它拼提示 */
    @Volatile
    var lastError: String? = null
        private set

    /**
     * 取当前可见的频道。
     *
     * 缓存 5 分钟：家长刚改完配置回到电视上就能看到，但来回切分组/进出播放页
     * 不会每次都重拉一遍 —— 上千条的 m3u 在电视的弱网下要好几秒。
     */
    suspend fun channels(force: Boolean = false): List<LiveChannel> = withContext(Dispatchers.IO) {
        val config = settings.live()
        if (!config.usable) {
            lastError = null
            return@withContext emptyList()
        }
        val key = fingerprint(config)
        val fresh = System.currentTimeMillis() - cachedAt < CACHE_MS
        if (!force && fresh && cacheKey == key && cached.isNotEmpty()) return@withContext cached

        val all = runCatching { load(config) }
            .getOrElse { error ->
                lastError = friendlyError(error)
                // 拉不到就沿用上次的结果，总比白屏强
                return@withContext cached
            }
        lastError = null
        cached = all
        cachedAt = System.currentTimeMillis()
        cacheKey = key
        cached
    }

    /**
     * 网页端「预览」用：按给定来路解析一遍，不入缓存。
     *
     * 导入文件之后也用它：文件先落盘，再解析给家长看一眼有多少台，
     * 点「保存并启用」之前就知道这份源到底能不能用。
     */
    suspend fun probe(mode: LiveMode, url: String): LiveProbe = withContext(Dispatchers.IO) {
        val all = if (mode == LiveMode.FILE) {
            parseLocal()
        } else {
            val address = LiveConfig(url = url).normalizedUrl
            if (address.isBlank()) error("还没填 M3U 订阅地址")
            fetch(address)
        }
        toProbe(all)
    }

    /** 配置或文件改了之后作废缓存，下次进频道墙立刻按新内容取 */
    fun invalidate() {
        cachedAt = 0L
        cacheKey = ""
    }

    private fun toProbe(all: List<LiveChannel>): LiveProbe = LiveProbe(
        total = all.size,
        mirrors = all.sumOf { it.sources.size },
        groups = all.groupBy { it.group.ifBlank { "未分组" } }
            .map { (name, list) -> LiveGroup(name, list.size) }
            .sortedByDescending { it.count }
    )

    private fun load(config: LiveConfig): List<LiveChannel> =
        if (config.mode == LiveMode.FILE) parseLocal() else fetch(config.normalizedUrl)

    private fun parseLocal(): List<LiveChannel> {
        // store.read() 在没导入过文件时会回退到 assets 里的内置源，
        // 所以正常情况下这里一定有内容；读不到才是打包漏了 assets。
        val text = store.read() ?: error("没有可用的直播源（内置源缺失，请导入 m3u）")
        val list = M3uParser.parse(text)
        if (list.isEmpty()) error("文件里没有解析到频道，确认是 m3u/m3u8 播放列表")
        return list
    }

    private fun fetch(url: String): List<LiveChannel> {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .build()
        // 不缓存 HTTP 层：订阅内容随时会变，5 分钟的内存缓存已经够用
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("订阅地址返回 HTTP ${response.code}")
            // 用 bytes 而不是 string：不少源是 GBK 且不带 charset 头，
            // 交给 OkHttp 猜就是一片乱码台名
            val bytes = response.body?.bytes() ?: ByteArray(0)
            if (bytes.isEmpty()) error("订阅内容为空")
            val list = M3uParser.parse(M3uParser.decode(bytes))
            if (list.isEmpty()) error("订阅里没有解析到频道")
            return list
        }
    }

    private fun fingerprint(config: LiveConfig): String {
        // 用内置源时 savedAt() 恒为 0，换成内置标记，导入文件后指纹立刻变化
        val local = if (store.usingBuiltin()) "builtin" else store.savedAt().toString()
        return "${config.mode.key}|${config.normalizedUrl}|$local"
    }

    private fun friendlyError(error: Throwable): String = when (error) {
        is IOException -> "连不上订阅地址（${error.message ?: "网络超时"}）"
        else -> error.message ?: "订阅解析失败"
    }

    private companion object {
        private const val CACHE_MS = 5 * 60 * 1000L

        /** 一部分源会按 UA 拦请求，用桌面 UA 最保险 */
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
    }
}
