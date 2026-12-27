package com.kidstv.player.ui

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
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
 *
 * 三种状态互斥（PS-06）：加载 / 空 / 失败。失败必须给得出重试出口 ——
 * 「按 OK 重试」是真按钮，遥控器 OK 与触摸都走同一条 [retry]；断网时不给假按钮，
 * 等系统广播连上网再自动重试一次。
 */
class RemoteBrowserActivity : BaseActivity() {

    private enum class State { LOADING, CONTENT, EMPTY, ERROR }

    private lateinit var binding: ActivityRemoteBrowserBinding
    private val adapter = RemoteEntryAdapter { onEntryClick(it) }

    /** 当前浏览栈，栈底是配置里的媒体根目录 */
    private val pathStack = ArrayDeque<String>()
    private var rootPath = "/"

    /** 当前目录展示的条目：点播时按这份顺序生成播放队列，保证「看到的顺序 = 播的顺序」 */
    private var currentEntries: List<RemoteEntry> = emptyList()

    /** 快速连按目录时，丢弃过期的响应 */
    private var loadToken = 0

    /** 点播取地址 + 写库要几百毫秒，期间再按 OK 不应重复开播放页 */
    private var opening = false

    private var state = State.LOADING

    /** 上一次加载失败的目录：重试按钮用它，而不是拿当前栈顶再猜一次 */
    private var failedPath: String? = null

    /** 失败原因是断网：连上网后自动重试一次 */
    private var offlineFailure = false

    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityRemoteBrowserBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // 列表样式：一行一个目录 / 视频，上下键连续翻，不用在文件夹网格里横跳
        binding.list.layoutManager = LinearLayoutManager(this)
        binding.list.adapter = adapter
        binding.list.itemAnimator = null

        binding.retry.setOnClickListener { retry() }
        setState(State.LOADING)

        lifecycleScope.launch {
            val config = ServiceLocator.settings.source()
            if (!config.usable) {
                showError(
                    title = getString(R.string.remote_title),
                    body = getString(
                        R.string.remote_not_configured,
                        LanServer.address() ?: "http://<电视IP>:8900"
                    ),
                    retryable = false
                )
                return@launch
            }
            rootPath = config.normalizedRoot
            pathStack.addLast(rootPath)
            load(rootPath)
        }

        registerNetworkWatcher()
    }

    override fun onDestroy() {
        unregisterNetworkWatcher()
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // 目录加载
    // ------------------------------------------------------------------

    private fun load(path: String) {
        val token = ++loadToken
        renderPath(path)
        setState(State.LOADING)
        failedPath = null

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

                currentEntries = entries
                adapter.submit(entries)
                binding.counter.text = getString(
                    R.string.remote_dir_count,
                    entries.count { it.isDir },
                    entries.count { !it.isDir }
                )
                if (entries.isEmpty()) {
                    showEmpty()
                } else {
                    setState(State.CONTENT)
                    focusAt(adapter.firstVideoPosition())
                }
            }.onFailure { error ->
                currentEntries = emptyList()
                adapter.submit(emptyList())
                binding.counter.text = ""
                offlineFailure = !networkAvailable()
                showError(
                    title = getString(R.string.remote_error_title),
                    body = error.message ?: getString(R.string.remote_failed, "未知错误"),
                    retryable = true
                )
            }
        }
    }

    /** 重试当前失败的那一层；栈被改动过就退回栈顶 */
    private fun retry() {
        val path = failedPath ?: pathStack.lastOrNull() ?: rootPath
        if (offlineFailure && !networkAvailable()) {
            // 没网重试也白试，直接把原因说清楚，别让按钮看起来坏了
            binding.stateBody.text = getString(R.string.remote_offline)
            return
        }
        // 不动浏览栈：失败的就是栈顶那一层，清栈会让「返回上一层」直接退出
        load(path)
        binding.retry.post { binding.retry.requestFocus() }
    }

    /** 首条聚焦：固件默认寻焦在列表刚换数据时会挑错位置，这里显式指定 */
    private fun focusAt(position: Int, attempt: Int = 0) {
        binding.list.post {
            binding.list.scrollToPosition(position)
            val holder = binding.list.findViewHolderForAdapterPosition(position)
            if (holder != null) {
                holder.itemView.requestFocus()
            } else if (attempt < 3) {
                focusAt(position, attempt + 1)
            }
        }
    }

    /** 面包屑：根记作「网盘」，后面按目录层级拼；路径从右往左截断 */
    private fun renderPath(path: String) {
        val root = rootPath.trimEnd('/')
        val current = path.trimEnd('/')
        val relative = current.removePrefix(root).trim('/')
        val parts = mutableListOf(getString(R.string.remote_breadcrumb_root))
        parts += relative.split('/').filter { it.isNotBlank() }
        binding.pathText.text = parts.joinToString("  /  ")
    }

    // ------------------------------------------------------------------
    // 三态呈现
    // ------------------------------------------------------------------

    private fun setState(next: State) {
        state = next
        val panel = next == State.EMPTY || next == State.ERROR
        binding.loading.isVisible = next == State.LOADING
        binding.statePanel.isVisible = panel
        binding.list.isVisible = next == State.CONTENT
        // 面板是居中浮层，会压住顶栏下面那行键位提示（真机上看到半截"返回键上一层："）。
        // 没有内容可操作时，这行提示本来也没意义，直接收起来。
        binding.hint.isVisible = !panel
    }

    private fun showEmpty() {
        failedPath = null
        offlineFailure = false
        binding.stateIcon.setImageResource(R.drawable.ic_folder)
        binding.stateTitle.setText(R.string.remote_empty)
        binding.stateBody.text = ""
        binding.stateBody.isVisible = false
        binding.retry.isVisible = false
        binding.stateFoot.isVisible = false
        setState(State.EMPTY)
    }

    private fun showError(title: String, body: String, retryable: Boolean) {
        failedPath = pathStack.lastOrNull()
        binding.stateIcon.setImageResource(if (retryable) R.drawable.ic_refresh else R.drawable.ic_cloud)
        binding.stateTitle.text = title
        binding.stateBody.text = body
        binding.stateBody.isVisible = true
        binding.retry.isVisible = retryable
        binding.stateFoot.isVisible = retryable
        setState(State.ERROR)

        if (retryable) {
            // 错误态的唯一焦点落在「按 OK 重试」上，免得用户按 OK 没反应
            binding.statePanel.post {
                if (state == State.ERROR && binding.retry.isVisible) binding.retry.requestFocus()
            }
        }
    }

    // ------------------------------------------------------------------
    // 网络状态
    // ------------------------------------------------------------------

    private fun networkAvailable(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /** 断网导致的失败：等网络回来自动重试一次，不用孩子自己找按钮 */
    private fun registerNetworkWatcher() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (!offlineFailure || state != State.ERROR) return
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    offlineFailure = false
                    retry()
                }
            }
        }
        networkCallback = callback
        runCatching { cm.registerDefaultNetworkCallback(callback) }
    }

    private fun unregisterNetworkWatcher() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        networkCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        networkCallback = null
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
     * 点播单个文件，并把当前目录里的全部视频按列表顺序一并交给播放器。
     *
     * 网盘点播不写媒体库：它是「临时挑一集」的入口，不同步、不记进度。
     * 但孩子看剧集时播完一集要能自动接下一集，所以带一份目录内播放队列过去；
     * 要上海报墙、要续播存档，用家长设置里的「同步网盘」把整个目录扫进库。
     */
    private fun openVideo(entry: RemoteEntry) {
        if (opening) return
        opening = true
        val playlist = ArrayList(currentEntries.filter { !it.isDir }.map { it.path })
        val startIndex = playlist.indexOf(entry.path).coerceAtLeast(0)
        startActivity(
            Intent(this, PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_REMOTE_PATH, entry.path)
                .putStringArrayListExtra(PlayerActivity.EXTRA_REMOTE_PLAYLIST, playlist)
                .putExtra(PlayerActivity.EXTRA_REMOTE_INDEX, startIndex)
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
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            when (event.keyCode) {
                // MENU 直接回根目录：目录扔得深了不用一路按返回
                KeyEvent.KEYCODE_MENU -> {
                    if (state == State.LOADING) return true
                    while (pathStack.size > 1) pathStack.removeLast()
                    load(pathStack.lastOrNull() ?: rootPath)
                    return true
                }

                // 错误态：OK 就是重试。按钮虽然拿得到焦点，但焦点也可能被固件挪走，
                // 这里再兜一层，保证「屏幕写着按 OK 重试」时按 OK 一定有用。
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER -> {
                    if (state == State.ERROR && binding.retry.isVisible) {
                        retry()
                        return true
                    }
                }

                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    // 空 / 错误态时列表不可见，把焦点推回面板，避免焦点漂到看不见的视图
                    if (state == State.EMPTY || state == State.ERROR) {
                        (if (binding.retry.isVisible) binding.retry else binding.statePanel)
                            .requestFocus()
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

}
