package com.kidstv.player.scrape

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.Log
import java.io.File

/**
 * 封面工具：视频截帧、同目录图片查找、统一压缩落盘。
 *
 * 目标机 1.5GB 内存 + Mali-G31，所有封面统一压到 320 宽 JPEG 80，
 * 既是海报墙的显示上限，也避免大图解码 OOM。
 */
object CoverHelper {

    private const val TAG = "KidsTV"
    private const val TARGET_WIDTH = 320
    private const val JPEG_QUALITY = 80

    /** 单条超过这个耗时就打日志，方便定位是开容器慢还是解码慢 */
    private const val SLOW_FRAME_MS = 2000L

    /** 平均亮度低于该值视为片头黑场，需要换时间点重取 */
    private const val DARK_LUMA = 22

    /** 小于这个尺寸的 jpg 封面直接原样拷贝，不做重编码 */
    private const val DIRECT_COPY_MAX_WIDTH = 1600
    private const val DIRECT_COPY_MAX_BYTES = 600L * 1024L

    /** 常用取样点（时长百分比） */
    val SAMPLE_RATIOS = floatArrayOf(0f, 0.15f, 0.3f, 0.5f, 0.7f, 0.9f)

    /**
     * 截取指定时间点的画面并压到 320 宽写入 [dest]，返回该帧平均亮度（0~255），失败返回 null。
     * OPTION_CLOSEST_SYNC 只取关键帧，解码成本远低于精确帧。
     */
    private fun extractFrameWithLuma(video: File, atMs: Long, dest: File): Int? {
        if (!video.exists()) return null
        val retriever = MediaMetadataRetriever()
        return try {
            val t0 = System.currentTimeMillis()
            retriever.setDataSource(video.absolutePath)
            val t1 = System.currentTimeMillis()

            val frame = frameAt(retriever, atMs)
            if (frame == null) {
                Log.w(TAG, "截帧返回空 ${video.name.take(30)} at=${atMs}ms")
                return null
            }
            val t2 = System.currentTimeMillis()
            val luma = averageLuma(frame)
            val ok = writeScaled(frame, dest)
            frame.recycle()

            val cost = System.currentTimeMillis() - t0
            if (cost > SLOW_FRAME_MS) {
                Log.w(
                    TAG,
                    "截帧耗时 ${cost}ms（开容器 ${t1 - t0}ms / 取帧 ${t2 - t1}ms / 亮度 $luma）" +
                        video.name.take(30)
                )
            }
            if (ok) luma else null
        } catch (t: Throwable) {
            Log.w(TAG, "截帧失败 ${video.name.take(30)} at=${atMs}ms: ${t.message}")
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    fun extractFrame(video: File, atMs: Long, dest: File): Boolean =
        extractFrameWithLuma(video, atMs, dest) != null

    /** 采样若干点算平均亮度，用来判断是不是片头黑场。算不出来时按"不黑"处理 */
    private fun averageLuma(frame: Bitmap): Int = runCatching {
        var sum = 0L
        var count = 0
        val stepX = (frame.width / 16).coerceAtLeast(1)
        val stepY = (frame.height / 9).coerceAtLeast(1)
        var y = 0
        while (y < frame.height) {
            var x = 0
            while (x < frame.width) {
                val c = frame.getPixel(x, y)
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                sum += (r * 299 + g * 587 + b * 114) / 1000
                count++
                x += stepX
            }
            y += stepY
        }
        if (count == 0) 0 else (sum / count).toInt()
    }.getOrDefault(255)

    /**
     * 取帧。API 27+ 优先用 getScaledFrameAtTime 直接按目标尺寸解码：
     * 省掉整帧 1080p 的 Bitmap 分配和 createScaledBitmap 的一次拷贝，
     * 在 Mali-G31 + 1.5GB 的机器上既省内存也省时间。
     */
    private fun frameAt(retriever: MediaMetadataRetriever, atMs: Long): Bitmap? {
        val us = atMs.coerceAtLeast(0L) * 1000L
        val option = MediaMetadataRetriever.OPTION_CLOSEST_SYNC

        val vw = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            ?.toIntOrNull() ?: 0
        val vh = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            ?.toIntOrNull() ?: 0

        // 只对横屏做缩放解码：竖屏视频带 rotation 元数据，宽高会算错比例，退回原接口
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 && vw > vh && vw > TARGET_WIDTH) {
            val dstW = TARGET_WIDTH
            val dstH = (vh * TARGET_WIDTH / vw).coerceAtLeast(1)
            val scaled = runCatching { retriever.getScaledFrameAtTime(us, option, dstW, dstH) }
                .getOrNull()
            if (scaled != null) return scaled
        }
        return retriever.getFrameAtTime(us, option)
    }

    /**
     * 取最能代表内容的画面。
     *
     * 第一枪打 0 秒：只需读容器开头的一段数据，不必 seek 到文件中段。
     * 实测在这台机器 + U 盘（exfat 走 sdcardfs）上，0 秒取帧比 1/3 处快一个数量级。
     * 只有片头是黑场/纯色台标时才退到 1/3 处重取。
     */
    fun extractBestFrame(video: File, durationMs: Long, dest: File): Boolean {
        val quick = extractFrameWithLuma(video, 0L, dest)
        if (quick != null && quick >= DARK_LUMA) return true

        val at = if (durationMs > 0L) (durationMs / 3).coerceAtLeast(1000L) else 0L
        if (at <= 0L) return quick != null
        return extractFrameWithLuma(video, at, dest) != null
    }

    fun writeScaled(frame: Bitmap, dest: File): Boolean = runCatching {
        val scale = if (frame.width > TARGET_WIDTH) TARGET_WIDTH.toFloat() / frame.width else 1f
        val scaled = if (scale < 1f) {
            Bitmap.createScaledBitmap(
                frame,
                (frame.width * scale).toInt().coerceAtLeast(1),
                (frame.height * scale).toInt().coerceAtLeast(1),
                true
            )
        } else {
            frame
        }
        dest.parentFile?.mkdirs()
        dest.outputStream().use { out ->
            scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        }
        if (scaled !== frame) scaled.recycle()
        dest.length() > 0
    }.getOrDefault(false)

    /**
     * 导入「合集封面」：目录里家长放好的 poster.jpg。
     *
     * 这类图通常已经是 16:9 的成片封面（实测 768×432 / 60KB 左右），
     * 原样拷贝比「解码 → 缩放 → 重编码」又快又清晰，也省掉一次 Bitmap 分配；
     * 只有超大图才走压缩路径，避免 1.5GB 机型解码大图 OOM。
     */
    fun importCover(source: File, dest: File): Boolean {
        if (!source.exists() || source.length() == 0L) return false
        val small = runCatching {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(source.absolutePath, bounds)
            bounds.outWidth in 1..DIRECT_COPY_MAX_WIDTH &&
                source.length() <= DIRECT_COPY_MAX_BYTES &&
                source.extension.lowercase() in setOf("jpg", "jpeg")
        }.getOrDefault(false)

        if (!small) return importImage(source, dest)

        return runCatching {
            dest.parentFile?.mkdirs()
            source.copyTo(dest, overwrite = true)
            dest.length() > 0
        }.getOrDefault(false)
    }

    /** 复制并压缩本地图片（同目录 poster.jpg / 自定义图片）。用 BitmapFactory 抽样解码，避免大图 OOM */
    fun importImage(source: File, dest: File): Boolean {
        if (!source.exists()) return false
        return runCatching {
            val bounds = android.graphics.BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            android.graphics.BitmapFactory.decodeFile(source.absolutePath, bounds)
            if (bounds.outWidth <= 0) return@runCatching false

            var sample = 1
            while (bounds.outWidth / (sample * 2) >= TARGET_WIDTH) sample *= 2

            val opts = android.graphics.BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val bitmap = android.graphics.BitmapFactory.decodeFile(source.absolutePath, opts)
                ?: return@runCatching false
            val ok = writeScaled(bitmap, dest)
            bitmap.recycle()
            ok
        }.getOrDefault(false)
    }

    /** 目录下可当封面的图片（排除 macOS 的 ._ 垃圾文件） */
    fun localImages(dir: File?): List<File> {
        if (dir == null || !dir.isDirectory) return emptyList()
        return dir.listFiles()
            ?.filter { it.isFile && !it.name.startsWith("._") && isImage(it.name) }
            ?.sortedBy { it.name.lowercase() }
            .orEmpty()
    }

    fun isImage(name: String): Boolean {
        val lower = name.lowercase()
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
            lower.endsWith(".png") || lower.endsWith(".webp")
    }

    /** 同名 poster / folder / cover 优先级更高，排在最前 */
    fun preferredImage(files: List<File>): File? {
        val priority = listOf("poster", "folder", "cover", "fanart", "thumb")
        return files.firstOrNull { f ->
            priority.any { f.name.substringBeforeLast('.').lowercase().startsWith(it) }
        } ?: files.firstOrNull()
    }
}
