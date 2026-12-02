package com.kidstv.player.web

import android.util.Log
import com.kidstv.player.data.SettingsStore
import com.kidstv.player.scan.StorageLocator
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream

/**
 * 网页端的本地文件管理（浏览 / 上传 / 新建 / 重命名 / 移动 / 删除）。
 *
 * 为什么不做内置 alist：alist 的价值是「聚合多个云盘 + WebDAV」，在电视上跑只有
 * 40~80MB 常驻内存和一堆子进程守护的代价，APK 还要胖 25MB 以上。而这台机器的
 * 真实需求只是「往媒体目录里塞新片子、整理一下目录名」，进程内几十行就够。
 *
 * 所有路径都过 [resolve] 的沙箱校验：只能落在「内部共享存储 + 家长配置的媒体目录
 * + 系统探测到的挂载点」之下。跳过校验的话，浏览器里一个 `../` 就能读写应用私有目录。
 *
 * 注意 Android 9 的实现限制：普通应用对 secondary volume（U 盘）只有读权限，
 * 想写需要 WRITE_MEDIA_STORAGE（系统签名）。所以这里不靠 [File.canWrite] 猜，
 * 而是真的在目录里建一个临时文件来探测，探测失败就在网页端把写操作禁掉。
 */
class FileManager(
    private val settings: SettingsStore
) {

    /** 一个可浏览的根目录 */
    private data class Root(val dir: File, val label: String, val writable: Boolean)

    // ------------------------------------------------------------------
    // 根目录
    // ------------------------------------------------------------------

    /**
     * 内部共享存储永远排在第一位：U 盘在 Android 9 上大概率只读，
     * 真正能上传文件的地方是这里（/storage/emulated/0）。
     */
    private fun roots(): List<Root> {
        val configured = runBlocking { settings.roots() }
            .mapNotNull { canonical(it.trim()) }
            .filter { it.isDirectory }

        val mounts = runCatching { StorageLocator.findMountRoots() }.getOrDefault(emptyList())
            .mapNotNull { canonical(it.absolutePath) }
            .filter { it.isDirectory }

        val ordered = LinkedHashSet<File>()
        canonical(INTERNAL)?.takeIf { it.isDirectory }?.let { ordered.add(it) }
        configured.forEach { ordered.add(it) }
        mounts.forEach { ordered.add(it) }

        return ordered.map { dir ->
            Root(dir, labelOf(dir), canWrite(dir))
        }
    }

    private fun labelOf(dir: File): String = when {
        dir.path == INTERNAL -> "内部存储"
        VOLUME_ID.matches(dir.name) -> "U 盘 ${dir.name}"
        else -> dir.name.ifBlank { dir.path }
    }

    fun rootsJson(): JSONObject {
        val array = JSONArray()
        roots().forEach { root ->
            array.put(
                JSONObject()
                    .put("path", root.dir.path)
                    .put("label", root.label)
                    .put("writable", root.writable)
            )
        }
        return JSONObject().put("ok", true).put("roots", array)
    }

    // ------------------------------------------------------------------
    // 沙箱
    // ------------------------------------------------------------------

    /** 规范化为绝对路径；符号链接（/sdcard → /storage/self/primary）会被解开 */
    private fun canonical(path: String): File? =
        runCatching { File(path).canonicalFile }.getOrNull()

    private fun File.isInside(root: File): Boolean {
        val base = root.path.trimEnd('/')
        return path == base || path.startsWith("$base/")
    }

    /**
     * 空路径 = 第一个根。
     * @return 校验通过的目录；越界或不存在的路径返回 null
     */
    fun resolve(path: String?): File? {
        val list = roots()
        if (path.isNullOrBlank()) return list.firstOrNull()?.dir
        val target = canonical(path) ?: return null
        return if (list.any { target.isInside(it.dir) }) target else null
    }

    /** 真写一次探针，别信 canWrite（scoped storage 下它经常骗人） */
    private fun canWrite(dir: File): Boolean {
        if (!dir.isDirectory || !dir.canWrite()) return false
        return runCatching {
            val probe = File(dir, ".wm_probe_${System.nanoTime()}")
            val created = probe.createNewFile()
            if (created) probe.delete()
            created
        }.getOrDefault(false)
    }

    /** 文件名只接受单段，杜绝 `../../xx` 和路径穿越 */
    private fun sanitizeName(raw: String?): String? {
        val name = raw?.trim().orEmpty()
        if (name.isEmpty() || name.length > 180) return null
        if (name.contains('/') || name.contains('\\')) return null
        if (name == "." || name == ".." || name.startsWith(".")) return null
        return name
    }

    // ------------------------------------------------------------------
    // 读
    // ------------------------------------------------------------------

    fun list(path: String?): JSONObject {
        val dir = resolve(path) ?: return err("目录不在允许范围内")
        if (!dir.isDirectory) return err("不是目录")
        if (!dir.canRead()) return err("目录不可读")

        val roots = roots()
        val parent = dir.parentFile?.let { up ->
            if (roots.any { up.isInside(it.dir) }) up.path else null
        }

        val entries = dir.listFiles().orEmpty()
            .filter { !it.name.startsWith(".") }
            .sortedWith(
                compareBy<File> { if (it.isDirectory) 0 else 1 }
                    .thenComparator { a, b -> naturalCompare(a.name, b.name) }
            )

        val array = JSONArray()
        entries.forEach { file ->
            val isDir = file.isDirectory
            array.put(
                JSONObject()
                    .put("name", file.name)
                    .put("path", file.path)
                    .put("dir", isDir)
                    .put("size", if (isDir) 0L else file.length())
                    .put("mtime", file.lastModified())
                    .put("video", !isDir && StorageLocator.containsVideo(file))
                    .put("image", !isDir && file.extension.lowercase() in IMAGE_EXTENSIONS)
            )
        }

        return JSONObject()
            .put("ok", true)
            .put("path", dir.path)
            .put("parent", parent ?: JSONObject.NULL)
            .put("writable", canWrite(dir))
            .put("entries", array)
    }

    /**
     * 下载入口：和浏览共用同一套沙箱校验，只允许读普通文件。
     * 目录 / 越界路径 / 不可读文件一律拒绝，避免浏览器直接拉走应用私有数据。
     */
    fun downloadable(path: String?): File? {
        val file = resolve(path) ?: return null
        return if (file.isFile && file.canRead()) file else null
    }

    // ------------------------------------------------------------------
    // 写
    // ------------------------------------------------------------------

    fun mkdir(dirPath: String?, rawName: String?): JSONObject {
        val parent = resolve(dirPath) ?: return err("目录不在允许范围内")
        if (!parent.isDirectory) return err("不是目录")
        if (!canWrite(parent)) return err(READ_ONLY)
        val name = sanitizeName(rawName) ?: return err("文件夹名不合法")

        val target = File(parent, name)
        if (target.exists()) return err("「$name」已存在")
        if (!target.mkdir()) return err("创建失败，可能是存储空间不足或权限不够")
        return JSONObject().put("ok", true).put("path", target.path)
    }

    /**
     * 在已校验的目录下按相对路径逐级建目录（幂等）。网页端「上传文件夹」用。
     *
     * 只接受沙箱内的相对路径：每一段都过 [sanitizeName]，`../`、绝对路径、
     * 隐藏文件之类会在第一段就被挡掉，不会逃出 [dirPath]。
     */
    fun mkdirs(dirPath: String?, relPath: String?): JSONObject {
        val base = resolve(dirPath) ?: return err("目录不在允许范围内")
        if (!base.isDirectory) return err("不是目录")
        if (!canWrite(base)) return err(READ_ONLY)
        val dir = ensureSubDir(base, relPath) ?: return err("文件夹名不合法")
        return JSONObject().put("ok", true).put("path", dir.path)
    }

    fun rename(path: String?, rawName: String?): JSONObject {
        val source = resolve(path) ?: return err("文件不在允许范围内")
        val parent = source.parentFile ?: return err("不能重命名根目录")
        if (!source.exists()) return err("文件已不存在")
        if (!canWrite(parent)) return err(READ_ONLY)
        val name = sanitizeName(rawName) ?: return err("名称不合法")
        if (name == source.name) return JSONObject().put("ok", true).put("path", source.path)

        val target = File(parent, name)
        if (target.exists()) return err("「$name」已存在")
        if (!source.renameTo(target)) return err("重命名失败（跨分区或权限不足）")
        return JSONObject().put("ok", true).put("path", target.path).put("name", target.name)
    }

    fun delete(path: String?): JSONObject {
        val target = resolve(path) ?: return err("文件不在允许范围内")
        if (roots().any { it.dir == target }) return err("不能删除根目录")
        if (!target.exists()) return err("已不存在")
        val parent = target.parentFile ?: return err("不能删除根目录")
        if (!canWrite(parent)) return err(READ_ONLY)

        val count = if (target.isDirectory) target.walkTopDown().count() else 1
        val ok = target.deleteRecursively()
        Log.i(TAG, "网页端删除 ${target.path}（$count 项）：$ok")
        return if (ok) {
            JSONObject().put("ok", true).put("count", count)
        } else {
            // deleteRecursively 只要有一个文件删不掉就整体返回 false，但已删掉的部分不会回滚
            err("删除未完成，可能有文件被占用")
        }
    }

    fun move(path: String?, targetDirPath: String?): JSONObject {
        val source = resolve(path) ?: return err("文件不在允许范围内")
        if (!source.exists()) return err("文件已不存在")
        if (roots().any { it.dir == source }) return err("不能移动根目录")

        val destDir = resolve(targetDirPath) ?: return err("目标目录不在允许范围内")
        if (!destDir.isDirectory) return err("目标路径不是目录")
        if (!canWrite(destDir)) return err(READ_ONLY)
        if (destDir == source.parentFile) return JSONObject().put("ok", true).put("path", source.path)
        // 不允许把目录移动到它自己里面（/a → /a/b 会把整棵树搬没）
        if (source.isDirectory && destDir.isInside(source)) return err("不能移动到自己的子目录")

        val target = File(destDir, source.name)
        if (target.exists()) return err("目标目录里已有同名项")

        if (source.renameTo(target)) {
            return JSONObject().put("ok", true).put("path", target.path)
        }
        // 跨文件系统（例如内部存储 → U 盘）renameTo 会失败，退化成复制后删除。
        // 目录不做这件事：递归复制几千个文件中途失败会留下一个残缺目录，比失败更糟。
        if (source.isDirectory) return err("跨分区移动文件夹不支持，请先复制到目标分区")
        val copied = runCatching {
            target.outputStream().use { out -> source.inputStream().use { it.copyTo(out, BUFFER_SIZE) } }
            target.length() == source.length()
        }.getOrDefault(false)
        if (!copied) {
            target.delete()
            return err("移动失败（目标分区空间不足或权限不足）")
        }
        Log.i(TAG, "跨分区移动 ${source.path} → ${target.path}（已复制，待删源）")
        return JSONObject().put("ok", true).put("path", target.path).put("copied", true)
    }

    /**
     * 上传：请求体就是文件原始字节（PUT），不做 multipart 解析。
     *
     * 浏览器 fetch/XHR 直接 `send(file)` 时会把 Content-Length 一起带上，
     * 服务端按这个长度边读边写，几百 MB 也不会进内存。
     *
     * @param relDir 文件夹上传时的相对目录（`剧名/第1季`），逐级创建；单文件上传传 null
     */
    fun saveUpload(
        dirPath: String?,
        rawName: String?,
        relDir: String?,
        input: InputStream,
        length: Long
    ): JSONObject {
        val base = resolve(dirPath) ?: return err("目录不在允许范围内")
        if (!base.isDirectory) return err("不是目录")
        if (!canWrite(base)) return err(READ_ONLY)
        // 文件夹上传：file 的父目录就是相对路径，缺哪级补哪级
        val dir = ensureSubDir(base, relDir) ?: return err("文件夹路径不合法")
        if (!dir.isDirectory) return err("文件夹创建失败")
        val name = sanitizeName(rawName) ?: return err("文件名不合法")
        if (length < 0L) return err("未携带 Content-Length")

        val target = uniqueTarget(dir, name)
        var written = 0L
        try {
            FileOutputStream(target).use { out ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (written < length) {
                    val want = minOf(buffer.size.toLong(), length - written).toInt()
                    val read = input.read(buffer, 0, want)
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                    written += read
                }
                out.flush()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "上传失败 ${target.path}：${t.message}")
            target.delete()
            return err("写入失败：${t.message ?: "未知错误"}")
        }

        if (written != length) {
            target.delete()
            return err("传输中断（$written/$length 字节）")
        }
        Log.i(TAG, "网页端上传 ${target.path}（${written / 1024} KB）")
        return JSONObject()
            .put("ok", true)
            .put("name", target.name)
            .put("path", target.path)
            .put("size", written)
    }

    /**
     * 逐段创建 `base` 下的相对目录，返回最深一层的 File。
     *
     * @param relPath 形如 `汪汪队立大功/第1季`，用 `/` 或 `\` 分隔；空表示就用 base
     * @return 建好的目录；某一段名字不合法（含 `..`、以点开头、含分隔符）或
     *         同名文件挡路时返回 null
     */
    private fun ensureSubDir(base: File, relPath: String?): File? {
        val rel = relPath?.trim().orEmpty()
        if (rel.isEmpty()) return base
        var current = base
        for (raw in rel.split('/', '\\')) {
            if (raw.isBlank()) continue
            val name = sanitizeName(raw) ?: return null
            val next = File(current, name)
            if (next.exists()) {
                if (!next.isDirectory) return null
            } else if (!next.mkdir() && !next.isDirectory) {
                return null
            }
            current = next
        }
        return current
    }

    /** 同名不覆盖：追加 (1)(2)…，避免一口气传两个同名分集把前一个冲掉 */
    private fun uniqueTarget(dir: File, name: String): File {
        val first = File(dir, name)
        if (!first.exists()) return first
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var index = 1
        while (index < 1000) {
            val candidate = File(dir, "$base ($index)$ext")
            if (!candidate.exists()) return candidate
            index++
        }
        return File(dir, "$base-${System.currentTimeMillis()}$ext")
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private fun err(message: String): JSONObject = JSONObject().put("ok", false).put("error", message)

    /** 目录在前、同类按「自然序」排：第2集排在第10集前面 */
    private fun naturalCompare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]
            val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                var si = i
                while (si < a.length && a[si].isDigit()) si++
                var sj = j
                while (sj < b.length && b[sj].isDigit()) sj++
                val na = a.substring(i, si).trimStart('0').ifEmpty { "0" }
                val nb = b.substring(j, sj).trimStart('0').ifEmpty { "0" }
                val cmp = if (na.length != nb.length) na.length - nb.length else na.compareTo(nb)
                if (cmp != 0) return cmp
                i = si
                j = sj
            } else {
                val cmp = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (cmp != 0) return cmp
                i++
                j++
            }
        }
        return (a.length - i) - (b.length - j)
    }

    companion object {
        private const val TAG = "KidsTV"
        private const val BUFFER_SIZE = 256 * 1024
        private const val INTERNAL = "/storage/emulated/0"
        private const val READ_ONLY = "该目录只读：Android 9 对 U 盘只给读权限，请把文件放到「内部存储」"

        private val VOLUME_ID = Regex("""^[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}$""")
        private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "bmp")
    }
}
