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

    /**
     * 实际要扫描的根目录：
     * 1. 家长配置过的目录优先；
     * 2. 没配置时退回 U 盘根目录。
     */
    fun resolveScanRoots(configured: List<String>): List<File> {
        val configuredDirs = configured
            .map { it.trim().trimEnd('/') }
            .filter { it.isNotEmpty() }
            .map { File(it) }
            .filter { it.isDirectory && it.canRead() }
        if (configuredDirs.isNotEmpty()) return configuredDirs

        val usb = findUsbRoots()
        return if (usb.isNotEmpty()) usb else findMountRoots()
    }

    fun containsVideo(file: File): Boolean {
        val ext = file.extension.lowercase()
        return ext in VIDEO_EXTENSIONS
    }

    val VIDEO_EXTENSIONS = setOf(
        "mp4", "mkv", "avi", "ts", "m2ts", "mov", "wmv", "flv", "webm", "mpg", "mpeg", "rmvb"
    )
}
