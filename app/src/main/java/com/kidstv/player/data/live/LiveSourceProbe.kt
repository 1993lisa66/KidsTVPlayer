package com.kidstv.player.data.live

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicIntegerArray

/**
 * 起播前探一下哪些地址是活的、哪一路真的更清楚。
 *
 * 聚合源里同一个台挂着十几路地址，其中一大半是不通的境外 IP，而源里的第一条
 * 往往正好是它们之一。原来的做法是「先播第一个，等看门狗 10 秒判死再换」——
 * 换一次台就要对着黑屏等十秒。所以先并发探前几路（GET + Range，只关心服务器在不在）。
 *
 * 光判「活」还不够：活的几路之间画质能差出两档，而订阅里写的 1080P 只是名字里的
 * 宣传，实际主播放列表里可能只有一路 720P。所以探活顺手把 HLS 主列表里的
 * RESOLUTION 读出来，按实测高度挑，名字排序只作为同高度时的先后。
 *
 * 全都不通时按原顺序播第一路 —— 探测只负责"提前挑"，不负责"拦着不让播"。
 */
object LiveSourceProbe {

    /**
     * 挑出来的结果。
     *
     * [height] 是实测高度（读不到就是 0，能播但不知道几 P），调用方只用来打日志，
     * 界面上显示画质仍然以解码出的实际视频尺寸为准。
     */
    data class Pick(val url: String, val height: Int = 0)

    private val client = OkHttpClient.Builder()
        .connectTimeout(2_500, TimeUnit.MILLISECONDS)
        .readTimeout(2_500, TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .build()

    /**
     * 探测跑在这个作用域里，而不是调用方的作用域里。
     *
     * 换台时调用方的协程会随着页面/换台被取消，但 OkHttp 的阻塞调用并不会因此
     * 立刻返回；如果把它挂在调用方下面，取消要等连接超时（2.5 秒）才结束，
     * 用户看到的就是"按了没反应"。放在独立作用域里，调用方只按 [BUDGET_MS] 等结果，
     * 等不到就先播第一路，剩下的结果回来直接丢掉。
     */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 探测的总预算（调用方最多等这么久）。
     *
     * 不能给太长：探测本身也是在等，给到 1.6 秒就等于每次换台无条件多等 1.6 秒
     * （很多 IPTV 服务端压根不回应探测）。读主列表不是额外一步，就挂在这一跳后面，
     * 所以只从原来的 900ms 放到 1000ms：真有结果 100~400ms 就回来了，
     * 到点还没回话就先播第一路，剩下的交给看门狗。
     */
    private const val BUDGET_MS = 1_000L

    /** 一次探几路：再多也只是并发浪费，能有结果的前三个就够了 */
    private const val PROBE_COUNT = 3

    /** 还没回话 / 不通 */
    private const val DEAD = -1

    /** 活着，但没读到清晰度（非 HLS，或者列表里没有 RESOLUTION） */
    private const val UNKNOWN = 0

    /** 4K 在 1080 面板上没有意义，按 1080 封顶参与比较 */
    private const val HEIGHT_CAP = 1_080

    /** 第一跳只取头部：既判活，也足够认出这是不是 HLS 主列表 */
    private const val SNIFF_BYTES = 4_096L

    /** 认出来是主列表之后，把剩下的读进来再算最高档 */
    private const val PLAYLIST_BYTES = 96_000L

    private val resolution = Regex("RESOLUTION\\s*=\\s*(\\d{2,5})x(\\d{2,5})", RegexOption.IGNORE_CASE)

    suspend fun best(sources: List<String>): Pick {
        val fallback = Pick(sources.firstOrNull().orEmpty())
        if (sources.size <= 1) return fallback

        val candidates = sources.take(PROBE_COUNT)
        // 每一路的实测高度（DEAD / UNKNOWN / 具体像素），按下标写，谁先回来都不影响
        val heights = AtomicIntegerArray(candidates.size).apply {
            for (i in 0 until candidates.size) set(i, DEAD)
        }

        val hits = Channel<Pair<Int, Int>>(Channel.UNLIMITED)
        candidates.forEachIndexed { index, url ->
            scope.launch {
                // 探测自己出任何异常都不该影响起播：一律当成这一路不通
                val height = runCatching { probe(url) }.getOrDefault(DEAD)
                hits.trySend(index to height)
            }
        }

        // 等齐这几路的结果再挑（总预算仍是 BUDGET_MS）：
        // 「谁先回话」是网络快慢，和清晰度无关，不能拿它当选择依据
        var answered = 0
        withTimeoutOrNull(BUDGET_MS) {
            while (answered < candidates.size) {
                val (index, height) = hits.receive()
                heights.set(index, height)
                answered++
            }
        }

        return pick(candidates, heights) ?: fallback
    }

    /**
     * 在已经报回结果的几路里挑一路。
     *
     * 先比实测清晰度，同高度时取索引最小的（订阅里的顺序本身已经按名字画质排过，
     * 只是名字不可信，才需要这一步实测）。读不到清晰度的按 0 参与比较：
     * 一路 720P 仍然应该压过一路"不知道几 P"。
     */
    private fun pick(candidates: List<String>, heights: AtomicIntegerArray): Pick? {
        var bestIndex = -1
        var bestScore = -1
        for (i in candidates.indices) {
            val height = heights.get(i)
            if (height == DEAD) continue
            val score = if (height <= UNKNOWN) 0 else height.coerceAtMost(HEIGHT_CAP)
            if (score > bestScore) {
                bestScore = score
                bestIndex = i
            }
        }
        if (bestIndex < 0) return null
        return Pick(candidates[bestIndex], heights.get(bestIndex).coerceAtLeast(0))
    }

    /** 探测一路：返回实测高度，不通返回 [DEAD]，能播但读不到清晰度返回 [UNKNOWN] */
    private fun probe(url: String): Int {
        val head = fetch(url, SNIFF_BYTES)
        if (head == null || !head.ok) return DEAD
        if (!head.playlist) return UNKNOWN
        // 头部就够认出是主列表：可能是被 Range 截断的，缺了后半段就会漏掉最高档
        val full = if (head.truncated) {
            fetch(url, PLAYLIST_BYTES)?.takeIf { it.ok } ?: head
        } else {
            head
        }
        return maxHeight(full.text)
    }

    private class Fetch(
        val ok: Boolean,
        val text: String,
        val playlist: Boolean,
        val truncated: Boolean
    )

    /**
     * 取一段内容（最多 [limit] 字节）。
     *
     * 用 GET + Range 而不是 HEAD：不少 IPTV 服务端不实现 HEAD，直接回 405/501，
     * 用它判断会把能播的地址全判成死地址。Range 又有两个好处：视频流只拉一小段
     * 就断开，主列表则是一整个小文件，读一次就够。
     */
    private fun fetch(url: String, limit: Long): Fetch? = runCatching {
        val request = Request.Builder()
            .url(url)
            .header("Range", "bytes=0-${limit - 1}")
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful && response.code != 206) {
                return@use Fetch(false, "", false, false)
            }
            val buffer = Buffer()
            runCatching {
                // 一次 read 只保证返回"当前已经到的一段"，主列表分几次到达时
                // 截在半条 #EXT-X-STREAM-INF 上就会把最高档漏掉，所以要读到 limit 或 EOF
                val source = response.body?.source()
                if (source != null) {
                    var total = 0L
                    while (total < limit) {
                        val read = source.read(buffer, limit - total)
                        if (read <= 0L) break
                        total += read
                    }
                }
            }
            val bytes = buffer.size
            val text = buffer.readUtf8()
            val type = response.header("Content-Type").orEmpty().lowercase()
            Fetch(
                ok = true,
                text = text,
                playlist = isPlaylist(text, type, url),
                truncated = bytes >= limit
            )
        }
    }.getOrNull()

    /**
     * 是不是 HLS 主列表。
     *
     * 订阅里大量地址没有 `.m3u8` 后缀（`/live/123?token=xxx`、`/api.php?...`），
     * 只能靠内容认：`#EXTM3U` 开头就是。Content-Type 只做补充，不少服务端回
     * `text/plain` 甚至不回。
     */
    private fun isPlaylist(text: String, contentType: String, url: String): Boolean {
        if (text.trimStart().startsWith("#EXTM3U")) return true
        if (contentType.contains("mpegurl")) return true
        return url.substringBefore('?').lowercase().endsWith(".m3u8")
    }

    /** 主列表里最高的那一路；读不到 RESOLUTION 就是 0 */
    private fun maxHeight(text: String): Int =
        resolution.findAll(text)
            .map { it.groupValues[2].toIntOrNull() ?: 0 }
            .maxOrNull()
            ?.takeIf { it > 0 }
            ?: UNKNOWN
}
