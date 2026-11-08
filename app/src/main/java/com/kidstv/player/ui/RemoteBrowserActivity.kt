package com.kidstv.player.ui

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.kidstv.player.R
import com.kidstv.player.core.ServiceLocator
import com.kidstv.player.data.source.RemoteEntry
import com.kidstv.player.data.source.StorageSource
import com.kidstv.player.databinding.ActivityRemoteBrowserBinding
import com.kidstv.player.web.LanServer
import kotlinx.coroutines.launch

/**
 * 网盘目录浏览：进目录 → 选视频 → 直接播放。
 *
 * 定位是「不想等整库同步时，先把一集看起来」的临时入口，所以只做三件事：
 * 列目录、按目录层级前进/后退、点播单个文件。
 *
 * 不关心底下是 Alist 还是 WebDAV —— [ServiceLocator.source] 按配置给出实现，
 * 这里只调 `list()`。以后新增协议（SMB 之类）也不用动这个页面。
 *
 * 这里点播**不写媒体库**，也就不记进度。想让网盘内容上海报墙、能续播、能进历史，
 * 走家长设置里的「同步网盘」——那条链路会把目录递归扫进库（见 RemoteScanner），
 * 之后网盘内容和 U 盘内容在首页完全一样对待。
 *
 * 观看计时与熄屏遮罩两个入口都生效（挂在 WatchController 上）。
 */
class RemoteBrowserActivity : AppCompatActivity() {

    private lateinit var binding: ActivityRemoteBrowserBinding
    private val adapter = RemoteEntryAdapter { onEntryClick(it) }

    /** 当前浏览栈，栈底是配置里的媒体根目录 */
    private val pathStack = ArrayDeque<String>()
    private var rootPath = "/"

    /** 快速连按目录时，丢弃过期的响应 */
    private var loadToken = 0

    /** 点播取地址 + 写库要几百毫秒，期间再按 OK 不应重复开播放页 */
    private var opening = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityRemoteBrowserBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.list.layoutManager = LinearLayoutManager(this)
        binding.list.adapter = adapter

        lifecycleScope.launch {
            val config = ServiceLocator.settings.source()
            if (!config.usable) {
                showFatal(
                    getString(
                        R.string.remote_not_configured,
                        LanServer.address() ?: "http://<电视IP>:8900"
                    )
                )
                return@launch
            }
            rootPath = config.normalizedRoot
            pathStack.addLast(rootPath)
            load(rootPath)
        }
    }

    // ------------------------------------------------------------------
    // 目录加载
    // ------------------------------------------------------------------

    private fun load(path: String) {
        val token = ++loadToken
        renderPath(path)
        binding.empty.isVisible = false
        showStatus(getString(R.string.remote_loading))

        lifecycleScope.launch {
            val result = runCatching { ServiceLocator.source().list(path) }
            if (token != loadToken || isFinishing || isDestroyed) return@launch

            result.onSuccess { raw ->
                val entries = raw.asSequence()
                    // 隐藏目录 / macOS 资源叉一律不显示，网盘里这类垃圾特别多
                    .filter { it.name.isNotBlank() && !it.name.startsWith(".") }
                    .filter { entry ->
                        if (entry.isDir) true else StorageSource.isUsableVideo(entry.name, entry.size)
                    }
                    .sortedWith(compareBy({ !it.isDir }, { it.name.lowercase() }))
                    .toList()

                adapter.submit(entries)
                binding.counter.text = getString(
                    R.string.remote_dir_count,
                    entries.count { it.isDir },
                    entries.count { !it.isDir }
                )
                binding.empty.text = getString(R.string.remote_empty)
                binding.empty.isVisible = entries.isEmpty()
                hideStatus()
                focusFirst()
            }.onFailure { error ->
                adapter.submit(emptyList())
                binding.counter.text = ""
                binding.empty.text = getString(R.string.remote_failed, error.message ?: "未知错误")
                binding.empty.isVisible = true
                hideStatus()
            }
        }
    }

    /** 首条聚焦：固件默认寻焦在列表刚换数据时会挑错位置，这里显式指定 */
    private fun focusFirst(attempt: Int = 0) {
        binding.list.post {
            binding.list.scrollToPosition(0)
            val holder = binding.list.findViewHolderForAdapterPosition(0)
            if (holder != null) {
                holder.itemView.requestFocus()
            } else if (attempt < 3) {
                focusFirst(attempt + 1)
            }
        }
    }

    private fun renderPath(path: String) {
        binding.pathText.text = path.ifBlank { "/" }
    }

    // ------------------------------------------------------------------
    // 交互
    // ------------------------------------------------------------------

    private fun onEntryClick(entry: RemoteEntry) {
        if (entry.isDir) {
            pathStack.addLast(entry.path)
            load(entry.path)
            return
        }
        openVideo(entry)
    }

    /**
     * 点播单个文件。
     *
     * 这条路刻意不写媒体库：它是「临时挑一集」的入口，不同步、不记进度。
     * 要上海报墙、要续播存档，用家长设置里的「同步网盘」把整个目录扫进库。
     */
    private fun openVideo(entry: RemoteEntry) {
        if (opening) return
        opening = true
        startActivity(
            Intent(this, PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_REMOTE_PATH, entry.path)
        )
        // 播放页压在上面，回来时解除保护即可
        binding.list.postDelayed({ opening = false }, 800)
    }

    /** 返回上一层；已经在根目录就直接退出 */
    private fun goUp() {
        if (pathStack.size <= 1) {
            finish()
            return
        }
        pathStack.removeLast()
        val parent = pathStack.lastOrNull() ?: rootPath
        load(parent)
    }

    @Deprecated("AppCompat 的返回分发走这里，SDK 28 上足够")
    override fun onBackPressed() {
        if (opening) return
        goUp()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                // MENU 直接回根目录：目录扔得深了不用一路按返回
                KeyEvent.KEYCODE_MENU -> {
                    while (pathStack.size > 1) pathStack.removeLast()
                    load(pathStack.lastOrNull() ?: rootPath)
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    // ------------------------------------------------------------------
    // 状态文案
    // ------------------------------------------------------------------

    private fun showStatus(text: String) {
        binding.status.text = text
        binding.status.isVisible = true
    }

    private fun hideStatus() {
        binding.status.isVisible = false
    }

    private fun showFatal(text: String) {
        binding.empty.text = text
        binding.empty.isVisible = true
        hideStatus()
    }
}
