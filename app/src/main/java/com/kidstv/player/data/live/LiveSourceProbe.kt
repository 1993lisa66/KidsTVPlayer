package com.kidstv.player.data.live

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * 起播前探一下哪些地址是活的。
 *
 * 聚合源里同一个台挂着十几路地址，其中一大半是不通的境外 IP，而源里的第一条
 * 往往正好是它们之一。原来的做法是「先播第一个，等看门狗 10 秒判死再换」——
 * 换一次台就要对着黑屏等十秒。
 *
 * 这里改成并发探测前几路（HEAD 就够，只关心服务器在不在），谁先回话就用谁：
 * 局域网 / 能直连的地址通常 100~300ms 就有结果，比等看门狗快一个数量级。
 * 全都不通时按原顺序播第一路 —— 探测只负责"提前挑"，不负责"拦着不让播"。
 */
object LiveSourceProbe {

    private val client = OkHttpClient.Builder()
        .connectTimeout(2_500, TimeUnit.MILLISECONDS)
        .readTimeout(2_500, TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .build()

    /**
     * 探测的总预算。
     *
     * 不能给太长：探测本身也是在等，给到 1.6 秒就等于每次换台无条件多等 1.6 秒
     * （很多 IPTV 服务端压根不回应探测）。900ms 足够让局域网/能直连的地址回话，
     * 还没结果就先播第一路，剩下的交给看门狗。
     */
    private const val BUDGET_MS = 900L

    /** 一次探几路：再多也只是并发浪费，能有结果的前四个就够了 */
    private const val PROBE_COUNT = 4

    suspend fun firstPlayable(sources: List<String>): String {
        val fallback = sources.firstOrNull().orEmpty()
        if (sources.size <= 1) return fallback

        // 取「排得最靠前的活地址」，不是「最先回话的地址」。
        // 原来谁先回就用谁，结果每次起播都可能落到一路 720P 的境外镜像上：
        // 它回话快，但清晰度排在 1080P 后面。sources 已经按清晰度排好序，
        // 这里只需要在活着的那几路里挑索引最小的。
        val candidates = sources.take(PROBE_COUNT)
        val index = withTimeoutOrNull(BUDGET_MS) {
            coroutineScope {
                val hits = Channel<Int>(Channel.UNLIMITED)
                candidates.forEachIndexed { i, url ->
                    launch(Dispatchers.IO) { if (alive(url)) hits.trySend(i) }
                }
                // 等齐这几路的结果再挑（总预算仍是 BUDGET_MS）：
                // 「谁先回话」是网络快慢，和清晰度无关，不能拿它当选择依据
                val seen = ArrayList<Int>(candidates.size)
                repeat(candidates.size) { seen += hits.receive() }
                seen.minOrNull() ?: -1
            }
        }
        return candidates.getOrNull(index ?: -1) ?: fallback
    }

    /**
     * 服务器是否活着。
     *
     * 405 / 403 也算活：不少 IPTV 服务端不接受 HEAD，或者对 HEAD 直接拒绝，
     * 但 GET 是好的。这里只想知道"这个 IP 通不通"，不是"这个请求成不成功"。
     */
    private suspend fun alive(url: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            // 用 GET + Range 而不是 HEAD：不少 IPTV 服务端不实现 HEAD，
            // 直接回 405/501，用它判断会把能播的地址全判成死地址
            val request = Request.Builder()
                .url(url)
                .header("Range", "bytes=0-2048")
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                response.isSuccessful || response.code == 206
            }
        }.getOrDefault(false)
    }
}
