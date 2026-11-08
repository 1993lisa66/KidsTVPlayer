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
 * 只做两件事：拉 m3u、解析。不做分组过滤 —— 订阅里有多少台就展示多少台，
 * 准入控制交给进入频道墙之前那道 PIN（见 MainActivity）。
 */
class LiveRepository(private val settings: SettingsStore) {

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

    /** 上次拉取的文件指纹，用于界面判断「要不要重新请求」 */
    @Volatile
    var lastError: String? = null
        private set

    /**
     * 取当前可见的频道。
     *
     * 缓存 5 分钟：家长刚改完分组回到电视上就能看到，但来回切分组/进出播放页
     * 不会每次都重拉一遍 —— 上千条的 m3u 在电视的弱网下要好几秒。
     */
    suspend fun channels(force: Boolean = false): List<LiveChannel> = withContext(Dispatchers.IO) {
        val config = settings.live()
        if (!config.usable) {
            lastError = null
            return@withContext emptyList()
        }
        val fresh = System.currentTimeMillis() - cachedAt < CACHE_MS
        if (!force && fresh && cached.isNotEmpty()) return@withContext cached

        val all = runCatching { fetch(config.normalizedUrl) }
            .getOrElse { error ->
                lastError = friendlyError(error, config.normalizedUrl)
                // 拉不到就沿用上次的结果，总比白屏强
                return@withContext cached
            }
        lastError = null
        cached = all
        cachedAt = System.currentTimeMillis()
        cached
    }

    /** 网页端「测试订阅」：返回总频道数和分组清单，让家长勾选 */
    suspend fun probe(url: String): LiveProbe = withContext(Dispatchers.IO) {
        val all = fetch(url)
        LiveProbe(
            total = all.size,
            groups = all.groupBy { it.group.ifBlank { "未分组" } }
                .map { (name, list) -> LiveGroup(name, list.size) }
                .sortedByDescending { it.count }
        )
    }

    /** 配置改了之后作废缓存，下次进频道墙立刻按新分组取 */
    fun invalidate() {
        cachedAt = 0L
    }

    private fun fetch(url: String): List<LiveChannel> {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .build()
        // 不缓存 HTTP 层：订阅内容随时会变，5 分钟的内存缓存已经够用
        val call = http.newCall(request)
        call.execute().use { response ->
            if (!response.isSuccessful) error("订阅地址返回 HTTP ${response.code}")
            val body = response.body?.string().orEmpty()
            if (body.isBlank()) error("订阅内容为空")
            val list = M3uParser.parse(body)
            if (list.isEmpty()) error("订阅里没有解析到频道")
            return list
        }
    }

    private fun friendlyError(error: Throwable, url: String): String = when {
        error is IOException -> "连不上 $url"
        else -> error.message ?: "订阅解析失败"
    }

    companion object {
        private const val CACHE_MS = 5 * 60 * 1000L

        /** 一部分源会按 UA 拦请求，用桌面 UA 最保险 */
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
    }
}
