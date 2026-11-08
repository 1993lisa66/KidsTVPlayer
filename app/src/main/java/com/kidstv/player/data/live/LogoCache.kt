package com.kidstv.player.data.live

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 台标本地缓存。
 *
 * 聚合源里的台标全是外链（大多挂在 raw.githubusercontent 一类连不稳的地址上），
 * 474 个台每次进频道墙都重新拉一遍，在 2.4G 的电视上就是「台名都出来了、
 * 台标一片空白地慢慢填」。落到本地之后，同一个台标只在第一次花一次网络，
 * 之后进页面、换分组、重启应用都是本地读盘。
 *
 * 几个刻意的取舍：
 * - 文件名用 URL 的 SHA-1，不用原始文件名：源里的台标名带中文和空格，
 *   直接当文件名在部分固件上会写失败；哈希名一律是安全的十六进制。
 * - 并发压到 3：电视的内存和 Wi-Fi 都经不起几十个连接同时排队。
 * - 同一个主机连续连不上 3 次就整段跳过：一份源里的台标常挂在同一个域名上，
 *   域名不通时没必要把剩下几百个都超时一遍（那会让列表卡上十几分钟）。
 * - 404 不算「主机坏了」，只记这个 URL 不再重试，不影响同域名下的其他台标。
 */
class LogoCache(context: Context) {

    private val dir = File(context.filesDir, "logos")

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            // 台标是「有就有、没有就算了」的东西，失败重试只会拖慢整批
            .retryOnConnectionFailure(false)
            .build()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Semaphore(MAX_CONCURRENT)

    /** 正在下载的 URL，避免同一张图被 bind 多次后重复排队 */
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    /** 已经有结论的 URL（成功落盘或确定拿不到），本次进程内不再尝试 */
    private val settled = ConcurrentHashMap.newKeySet<String>()

    /** 各主机连续失败次数，用来熔断整个域名 */
    private val hostFailures = ConcurrentHashMap<String, Int>()

    private val writes = AtomicInteger(0)

    init {
        // 目录在构造时建好，cached() 会被 UI 线程逐行调用，别在那儿碰文件系统
        if (!dir.exists()) dir.mkdirs()
    }

    /** 已经缓存在本地的台标文件；没有缓存返回 null */
    fun cached(url: String?): File? {
        val key = url?.trim().orEmpty()
        if (key.isEmpty()) return null
        val file = fileOf(key)
        return if (file.isFile && file.length() > 0L) file else null
    }

    /**
     * 把一批台标补到本地。
     *
     * 只排队没下过的：已缓存、正在下、下过但失败的都直接跳过，
     * 所以在 [com.kidstv.player.ui.LiveChannelAdapter] 的 bind 里逐行调用也不会重复发请求。
     */
    fun prefetch(urls: Collection<String?>) {
        urls.forEach { raw ->
            val url = raw?.trim().orEmpty()
            if (url.isEmpty()) return@forEach
            if (settled.contains(url) || cached(url) != null) return@forEach
            if (!inFlight.add(url)) return@forEach
            scope.launch {
                try {
                    gate.withPermit { download(url) }
                } finally {
                    inFlight.remove(url)
                }
            }
        }
    }

    private fun download(url: String) {
        val host = url.toHttpUrlOrNull()?.host
        if (host != null && (hostFailures[host] ?: 0) >= MAX_HOST_FAILURES) {
            settled.add(url)
            return
        }

        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .build()

        try {
            http.newCall(request).execute().use { response ->
                // 404 / 403 是「这张图没了」，不是「这个站连不上」，不计入熔断
                if (!response.isSuccessful) {
                    settled.add(url)
                    Log.d(TAG, "台标 HTTP ${response.code}，跳过：$url")
                    return
                }
                val body = response.body ?: run {
                    settled.add(url)
                    return
                }
                if (body.contentLength() > MAX_BYTES) {
                    settled.add(url)
                    Log.d(TAG, "台标超过 ${MAX_BYTES / 1024}KB，跳过：$url")
                    return
                }

                val target = fileOf(url)
                val temp = File(dir, target.name + ".tmp")
                var written = 0L
                body.byteStream().use { input ->
                    temp.outputStream().use { out ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        while (true) {
                            val count = input.read(buffer)
                            if (count <= 0) break
                            written += count
                            if (written > MAX_BYTES) break
                            out.write(buffer, 0, count)
                        }
                    }
                }

                if (written <= 0L || written > MAX_BYTES) {
                    temp.delete()
                    settled.add(url)
                    return
                }
                if (target.exists()) target.delete()
                if (!temp.renameTo(target)) {
                    temp.delete()
                    settled.add(url)
                    return
                }
                settled.add(url)
                if (host != null) hostFailures.remove(host)
                // 每写若干个清一次：换过源的电视上，旧台标会一直堆着
                val count = writes.incrementAndGet()
                if (count % TRIM_EVERY == 0) trim()
                if (count == 1 || count % 25 == 0) {
                    Log.i(TAG, "台标已缓存 $count 个")
                }
            }
        } catch (error: IOException) {
            // 连不上 / 超时：这一张放弃，但先给这个主机记一笔
            settled.add(url)
            if (host != null) {
                val count = (hostFailures[host] ?: 0) + 1
                hostFailures[host] = count
                if (count == MAX_HOST_FAILURES) {
                    Log.w(TAG, "台标主机 $host 连续 $count 次连不上，本次运行不再尝试")
                }
            }
            Log.d(TAG, "台标下载失败：${error.message} — $url")
        } catch (error: Exception) {
            // URL 本身不合法之类的，记下来别再排队
            settled.add(url)
            Log.d(TAG, "台标地址无法解析：${error.message} — $url")
        }
    }

    /** 超出上限就按写入时间删最旧的一批 */
    private fun trim() {
        val files = dir.listFiles { file -> file.isFile && file.extension == "img" } ?: return
        if (files.size <= MAX_FILES) return
        files.sortedBy { it.lastModified() }
            .take(files.size - MAX_FILES)
            .forEach { it.delete() }
        Log.i(TAG, "台标缓存清理到 $MAX_FILES 个上限")
    }

    fun clear() {
        dir.listFiles()?.forEach { it.delete() }
        settled.clear()
        hostFailures.clear()
    }

    private fun fileOf(url: String): File = File(dir, hashOf(url) + ".img")

    private fun hashOf(url: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(url.toByteArray())
        val out = StringBuilder(digest.size * 2)
        digest.forEach { byte -> out.append("%02x".format(byte.toInt() and 0xff)) }
        return out.toString()
    }

    private companion object {
        const val TAG = "KidsTV"

        /** 3 个并发：再多就把电视那点带宽和内存全占住了 */
        const val MAX_CONCURRENT = 3

        /** 台标是 40×20 一张的小图，512KB 已经非常宽松 */
        const val MAX_BYTES = 512L * 1024

        /** 缓存文件数上限。474 个台的源大概占 10~20MB */
        const val MAX_FILES = 900

        const val TRIM_EVERY = 40
        const val BUFFER_SIZE = 8 * 1024
        const val MAX_HOST_FAILURES = 3

        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
    }
}
