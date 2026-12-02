package com.kidstv.player.data.live

import android.content.Context
import android.util.Log
import java.io.File
import java.io.InputStream

/**
 * 导入的 M3U 文件。
 *
 * 落在应用沙箱（`filesDir/live/imported.m3u`）而不是外部存储：
 * 外部存储要申请权限，而且家长手动拷进来的文件随时会被清理软件删掉，
 * 电视端只会表现成「昨天还能看的台今天全没了」。
 *
 * 写入走「临时文件 + 重命名」：上传中途断网不会把上一份可用的列表截断成半个文件。
 */
class LiveFileStore(context: Context) {

    private val appContext = context.applicationContext

    private val dir: File
        get() = File(appContext.filesDir, DIR_NAME)

    /** 实际存放的播放列表 */
    val file: File
        get() = File(dir, FILE_NAME)

    private val originFile: File
        get() = File(dir, ORIGIN_NAME)

    /** assets 里有没有内置源：只探一次，网页端每 3 秒轮询 state 时不该反复开 asset */
    private val builtinAvailable: Boolean by lazy {
        runCatching { appContext.assets.open(BUILTIN_ASSET).close() }.isSuccess
    }

    /** 有没有可用文件（空文件等于没有） */
    fun exists(): Boolean = file.isFile && file.length() > 0

    fun size(): Long = if (exists()) file.length() else 0L

    /** 最后导入时间，网页端用来显示「刚刚导入」还是「三天前导入」 */
    fun savedAt(): Long = if (exists()) file.lastModified() else 0L

    /** 导入时的原始文件名，仅用于展示 */
    fun origin(): String =
        runCatching { originFile.takeIf { it.isFile }?.readText(Charsets.UTF_8)?.trim().orEmpty() }
            .getOrDefault("")

    /**
     * 读全文；文件不存在或读取失败返回 null。
     *
     * 没导入过文件时回退读 **内置默认源**（`assets/live/live_lite.m3u`）：
     * 家长只要把「直播」开关打开就有台，不必先去网页端传一份 m3u 上来。
     */
    fun read(): String? {
        if (!exists()) return readBuiltin()
        return runCatching { M3uParser.decode(file.readBytes()) }
            .onFailure { Log.w(TAG, "读取导入的播放列表失败：${it.message}") }
            .getOrNull()
    }

    /** 有没有内置默认源（正常打包里恒为 true，测试包裁掉 assets 时才会没有） */
    fun hasBuiltin(): Boolean = builtinAvailable

    /** 当前用的是不是内置源（没导入过文件 + 内置存在） */
    fun usingBuiltin(): Boolean = !exists() && hasBuiltin()

    /** 内置源的展示名，网页端「当前来源」那行用 */
    fun builtinName(): String = BUILTIN_NAME

    private fun readBuiltin(): String? = runCatching {
        appContext.assets.open(BUILTIN_ASSET).use { M3uParser.decode(it.readBytes()) }
    }.onFailure { Log.w(TAG, "读取内置播放列表失败：${it.message}") }.getOrNull()

    /**
     * 把上传流落盘。
     *
     * 直接流式写，不整份读进内存 —— 聚合源的 m3u 常见 1~3MB，
     * 这台电视的可用内存只有 400MB 出头，能省一次就省一次。
     */
    fun write(input: InputStream, length: Long, origin: String?): Result {
        if (length > MAX_BYTES) return Result.Failed("文件超过 ${MAX_BYTES / 1024 / 1024}MB，换个小一点的")
        val target = dir
        if (!target.isDirectory && !target.mkdirs()) return Result.Failed("创建目录失败")

        val temp = File(target, "$FILE_NAME.tmp")
        var written = 0L
        try {
            temp.outputStream().use { out ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    // 有 Content-Length 就只读这么多：HTTP/1.1 的连接默认 keep-alive，
                    // 「读到流结束」会一直等到 soTimeout，客户端那边看到的就是导入卡死。
                    val want = if (length > 0) {
                        minOf(buffer.size.toLong(), length - written).toInt()
                    } else {
                        buffer.size
                    }
                    if (want <= 0) break
                    val count = input.read(buffer, 0, want)
                    if (count <= 0) break
                    written += count
                    if (written > MAX_BYTES) {
                        return Result.Failed("文件超过 ${MAX_BYTES / 1024 / 1024}MB，换个小一点的")
                    }
                    out.write(buffer, 0, count)
                }
            }
            if (written <= 0L) return Result.Failed("文件是空的")
            // content-length 对不上说明传输被截断，宁可报错也别落一份半个文件
            if (length > 0 && written != length) {
                return Result.Failed("传输不完整（$written/$length 字节），请重试")
            }
            if (!temp.renameTo(file)) {
                temp.copyTo(file, overwrite = true)
                temp.delete()
            }
            if (origin.isNullOrBlank()) originFile.delete()
            else originFile.writeText(origin, Charsets.UTF_8)
            return Result.Ok(written)
        } catch (t: Throwable) {
            Log.w(TAG, "保存导入的播放列表失败：${t.message}")
            temp.delete()
            return Result.Failed(t.message ?: "写入失败")
        }
    }

    fun clear() {
        runCatching { file.delete() }
        runCatching { originFile.delete() }
    }

    /** 导入结果：成功带字节数，失败带一句能直接显示给家长的话 */
    sealed class Result {
        data class Ok(val bytes: Long) : Result()
        data class Failed(val message: String) : Result()
    }

    private companion object {
        const val TAG = "KidsTV"
        const val DIR_NAME = "live"
        const val FILE_NAME = "imported.m3u"
        const val ORIGIN_NAME = "imported.name"

        /** 内置默认源：随包发布的 CCSH/IPTV 精简版，没导入文件时直接用它 */
        const val BUILTIN_ASSET = "live/live_lite.m3u"
        const val BUILTIN_NAME = "内置 live_lite.m3u"

        /** 上限 16MB：够放十几万条，再大就不是播放列表了 */
        const val MAX_BYTES = 16L * 1024 * 1024
        const val BUFFER_SIZE = 8 * 1024
    }
}
