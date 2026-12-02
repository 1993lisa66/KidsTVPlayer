package com.kidstv.player.scan

import java.io.File

/**
 * U 盘挂载点探测。
 * 目标机 Android 9，挂载点通常为 /storage/XXXX-XXXX。
 */
object StorageLocator {

    private val CANDIDATE_PARENTS = listOf(
        "/storage",
        "/mnt/media_rw",
        "/mnt/usb",
        "/mnt/usb_storage",
        "/mnt/udisk"
    )

    private val VOLUME_ID = Regex("""^[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}$""")

    private val IGNORED_NAMES = setOf("emulated", "self", "sdcard0", "secure", "asec")

    /** 所有可读的外部卷根目录 */
    fun findMountRoots(): List<File> {
        val result = LinkedHashSet<File>()
        CANDIDATE_PARENTS.forEach { parent ->
            val children = File(parent).listFiles() ?: return@forEach
            children.asSequence()
                .filter { it.isDirectory && it.canRead() }
                .filter { it.name !in IGNORED_NAMES }
                .filter { !it.name.startsWith("sdcard") }
                .forEach { result.add(it) }
        }
        return result.sortedBy { it.absolutePath }
    }

    /** 只按标准卷 ID 过滤的真正 U 盘（设置页"检测"按钮用这个） */
    fun findUsbRoots(): List<File> =
        findMountRoots().filter { VOLUME_ID.matches(it.name) }

    /** 媒体库子目录约定：不管内置存储还是 U 盘，视频都放在 `<存储根>/KidsTV/` 下 */
    const val LIBRARY_DIR = "KidsTV"

    /** 把「存储根」规范成「媒体库目录」；本身已经是 KidsTV 就原样返回（幂等） */
    fun libraryDir(root: File): File =
        if (root.name.equals(LIBRARY_DIR, ignoreCase = true)) root
        else File(root, LIBRARY_DIR)

    /**
     * 实际要扫描的媒体库目录 = **配置根 /KidsTV + 自动并入的 U 盘根 /KidsTV**。
     *
     * ```
     * 配置：/sdcard                  → /sdcard/KidsTV
     * 配置：/sdcard/KidsTV           → /sdcard/KidsTV（不重复拼）
     * 插入：/storage/6AE0-9899      → /storage/6AE0-9899/KidsTV（没配置也会扫）
     * ```
     *
     * 这样插上一只带 KidsTV 目录的 U 盘不用改任何设置；换 U 盘、卷号变了也一样。
     * 只保留真实存在且可读的目录，配置优先、U 盘按挂载路径稳定排序并去重。
     * 一个都没找到时退回内置存储的 KidsTV（存在才加），避免拔盘后误报 NoStorage。
     */
    fun resolveScanRoots(configured: List<String>): List<File> =
        resolveScanRoots(configured, findUsbRoots().ifEmpty { findMountRoots() })

    /**
     * 合并逻辑本体；[detectedMountRoots] 可注入，便于在没有真 U 盘时验证
     * 「配置根 + 自动并入的 U 盘根」是否按预期工作。生产调用走上面的单参入口。
     */
    fun resolveScanRoots(configured: List<String>, detectedMountRoots: List<File>): List<File> {
        val result = LinkedHashSet<File>()

        fun addLibraryUnder(root: File) {
            val dir = libraryDir(root)
            if (dir.isDirectory && dir.canRead()) result.add(dir)
        }

        // 1) 家长配置的存储根
        configured.map { it.trim().trimEnd('/') }
            .filter { it.isNotEmpty() }
            .map(::File)
            .forEach(::addLibraryUnder)

        // 2) 自动并入检测到的 U 盘根
        detectedMountRoots.forEach(::addLibraryUnder)

        // 3) 兜底：内置存储
        if (result.isEmpty()) {
            File("/sdcard", LIBRARY_DIR)
                .takeIf { it.isDirectory && it.canRead() }
                ?.let { result.add(it) }
        }
        return result.toList()
    }

    fun containsVideo(file: File): Boolean {
        val ext = file.extension.lowercase()
        return ext in VIDEO_EXTENSIONS
    }

    val VIDEO_EXTENSIONS = setOf(
        "mp4", "mkv", "avi", "ts", "m2ts", "mov", "wmv", "flv", "webm", "mpg", "mpeg", "rmvb"
    )
}
