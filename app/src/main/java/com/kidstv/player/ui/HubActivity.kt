package com.kidstv.player.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.View
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.kidstv.player.R
import com.kidstv.player.core.ServiceLocator
import com.kidstv.player.data.live.LiveChannel
import com.kidstv.player.data.live.LiveQueue
import com.kidstv.player.data.source.RemoteEntry
import com.kidstv.player.data.source.StorageSource
import com.kidstv.player.databinding.ActivityHubBinding
import com.kidstv.player.databinding.ActivityLiveBinding
import com.kidstv.player.databinding.ActivityRemoteBrowserBinding
import com.kidstv.player.web.LanServer
import kotlinx.coroutines.launch

/**
 * 网盘 + 直播 合并页：顶部两个 tab，内容区整页切换。
 *
 * 两个功能收进同一道家长 PIN 门（首页两个入口都先验 PIN 再进来），
 * 进来之后左右键在 tab 间切换，不用退回首页重新选。
 *
 * - 网盘 tab：目录浏览（前进 / 后退 / 点播），原 RemoteBrowserActivity 逻辑；
 * - 直播 tab：全屏画面 + 悬浮分组/频道列表，原 LiveActivity 逻辑。
 *
 * 两个 tab 的界面都是原布局整页 include，各自的 Binding 独立 bind，
 * 互不认识对方的控件 —— 出问题永远是某一个 tab 的问题。
 */
@OptIn(UnstableApi::class)
class HubActivity : AppCompatActivity() {

    private lateinit var hub: ActivityHubBinding
    private lateinit var cloud: ActivityRemoteBrowserBinding
    private lateinit var live: ActivityLiveBinding

    companion object {
        const val EXTRA_TAB = "tab"
        const val TAB_CLOUD = 0
        const val TAB_LIVE = 1

        const val TAG = "KidsTV"

        /** 焦点停下多久才起播：上下键连按时不为一堆台反复 prepare */
        const val PREVIEW_DEBOUNCE_MS = 320L

        /** 预览起播看门狗：这个时间还没画面就换下一路源 */
        const val PREVIEW_TIMEOUT_MS = 9_000L

        /** 预览最多试几路镜像：再往下试只会让人以为页面卡住 */
        const val MAX_PREVIEW_TRIES = 6

        /** 和 SettingsStore 里一致的「台名 / 地址」分隔符 */
        const val GOOD_SOURCE_SEP = '\u0000'

        /** 和播放页保持一致的 UA：部分源会校验 */
        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 9) AppleWebKit/537.36 (KHTML, like Gecko) KidsTV/1.4"
    }

    // ---------- tab 状态 ----------

    private var currentTab = TAB_CLOUD

    /** 各 tab 是否已经初始化过：切过去才加载，省一份网络/解码器开销 */
    private var cloudInited = false
    private var liveInited = false

    // ============================================================
    // 网盘 tab（原 RemoteBrowserActivity）
    // ============================================================

    private val cloudAdapter = RemoteEntryAdapter { onCloudEntryClick(it) }

    /** 当前浏览栈，栈底是配置里的媒体根目录 */
    private val cloudPathStack = ArrayDeque<String>()
    private var cloudRootPath = "/"

    /** 快速连按目录时，丢弃过期的响应 */
    private var cloudLoadToken = 0

    /** 点播取地址 + 写库要几百毫秒，期间再按 OK 不应重复开播放页 */
    private var cloudOpening = false

    // ============================================================
    // 直播 tab（原 LiveActivity）
    // ============================================================

    private val railAdapter = LiveGroupAdapter { pick(it) }
    private val listAdapter = LiveChannelAdapter(
        onPlay = { play(it) },
        onToggleFavorite = { toggleFavorite(it) },
        onPreview = { previewLater(it) }
    )

    private var allChannels: List<LiveChannel> = emptyList()

    /** 当前分组里的行，换台、同步队列都从这里取 */
    private var rows: List<LiveRow> = emptyList()

    /** 「分组/台名」→ 全局序号，用作列表里显示的频道号 */
    private var numbers: Map<String, Int> = emptyMap()

    private var favorites: Set<String> = emptySet()

    /** 台名 → 上次真的出过画面的地址。起播时优先用它，省掉一个看门狗的干等 */
    private var goodSources: Map<String, String> = emptyMap()
    private var entries: List<LiveEntry> = emptyList()

    private var selectedKey: String = LiveEntry.KEY_ALL

    /** 焦点是否刚从全屏播放页回来：是的话把焦点挪到换过的那一行 */
    private var returningFromPlayback = false

    private var loading = false

    /** 频道是否已经成功拉到过一次；没拉到时收藏变化不需要重画 */
    private var loaded = false

    // ---------- 预览播放器 ----------

    private var preview: ExoPlayer? = null

    /** 正在预览的台；换分组、返回页面都靠它判断要不要重播 */
    private var previewKey: String? = null

    /** 这个台试到第几路镜像了 */
    private var previewSourceIndex = 0

    /** 画面真的出来了（READY），看门狗和占位台标都该收了 */
    private var previewReady = false

    private var pendingPreview: LiveChannel? = null
    private var pendingForce = false

    private val previewHandler = Handler(Looper.getMainLooper())

    private val httpFactory by lazy {
        DefaultHttpDataSource.Factory()
            .setUserAgent(USER_AGENT)
            .setConnectTimeoutMs(12_000)
            .setReadTimeoutMs(15_000)
            .setAllowCrossProtocolRedirects(true)
    }

    /** 焦点停下来才起播：一路按着上下键扫过去时，别为每个台都折腾一次解码器 */
    private val previewDebounce = Runnable {
        pendingPreview?.let { startPreview(it, pendingForce) }
    }

    /**
     * 预览看门狗。
     *
     * 免费源的坏法是「连上了、永远转圈」，ExoPlayer 不报错也不出画面 ——
     * 超过 [PREVIEW_TIMEOUT_MS] 就换下一路镜像，别让右边一直黑着。
     */
    private val previewWatchdog = Runnable {
        if (preview == null) return@Runnable
        Log.w(TAG, "预览 ${PREVIEW_TIMEOUT_MS}ms 没出画面，换下一路源")
        if (!advancePreviewSource()) showPreviewFailed()
    }

    private val previewListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_READY -> {
                    previewReady = true
                    previewHandler.removeCallbacks(previewWatchdog)
                    live.previewStatus.isVisible = false
                    live.previewLogo.isVisible = false
                }

                Player.STATE_BUFFERING -> if (!previewReady) {
                    live.previewStatus.isVisible = true
                    live.previewStatus.setText(R.string.live_preview_connecting)
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            previewHandler.removeCallbacks(previewWatchdog)
            Log.w(TAG, "预览出错（${error.errorCodeName}），换下一路源")
            if (!advancePreviewSource()) showPreviewFailed()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hub = ActivityHubBinding.inflate(layoutInflater)
        setContentView(hub.root)

        // include 带 id 时 ViewBinding 直接给出子布局的 Binding 实例，无需再 bind
        cloud = hub.cloudPage
        live = hub.livePage

        setupTabs()
        setupCloud()
        setupLive()

        // 入口 tab：首页「网盘」/「直播」进来落在各自的功能上
        val startTab = intent.getIntExtra(EXTRA_TAB, TAB_CLOUD)
        currentTab = if (startTab == TAB_LIVE) TAB_LIVE else TAB_CLOUD
        hub.cloudPage.root.isVisible = currentTab == TAB_CLOUD
        hub.livePage.root.isVisible = currentTab == TAB_LIVE
        hub.tabCloud.isSelected = currentTab == TAB_CLOUD
        hub.tabLive.isSelected = currentTab == TAB_LIVE

        initTab(currentTab)
    }

    // ============================================================
    // tab 管理
    // ============================================================

    private fun setupTabs() {
        val focusPaint: (View) -> Unit = { view ->
            view.animate().scaleX(if (view.hasFocus()) 1.06f else 1f)
                .scaleY(if (view.hasFocus()) 1.06f else 1f).setDuration(110).start()
        }
        listOf(hub.tabCloud, hub.tabLive).forEach { tab ->
            tab.onFocusChangeListener = View.OnFocusChangeListener { view, hasFocus ->
                focusPaint(view)
                // 焦点即选择：和直播分组栏同一个交互习惯
                if (hasFocus) {
                    switchTab(if (view.id == R.id.tab_cloud) TAB_CLOUD else TAB_LIVE)
                }
            }
        }
    }

    /**
     * 切换 tab。
     *
     * 离开直播 tab 时放掉预览解码器：这台电视可用内存只有 400MB 上下，
     * 网盘浏览用不到它，留着只会让网盘列表滚动变卡。
     */
    private fun switchTab(tab: Int) {
        if (tab == currentTab) return
        if (currentTab == TAB_LIVE) releasePreview()

        currentTab = tab
        hub.cloudPage.root.isVisible = tab == TAB_CLOUD
        hub.livePage.root.isVisible = tab == TAB_LIVE
        hub.tabCloud.isSelected = tab == TAB_CLOUD
        hub.tabLive.isSelected = tab == TAB_LIVE
        initTab(tab)
    }

    /** 首次落到某个 tab 时才加载它的内容 */
    private fun initTab(tab: Int) {
        if (tab == TAB_CLOUD && !cloudInited) {
            cloudInited = true
            initCloud()
        }
        if (tab == TAB_LIVE && !liveInited) {
            liveInited = true
            initLive()
        }
    }

    /** 把焦点送进当前 tab 的内容区（tab 上按「下」或 OK 时） */
    private fun enterCurrentTabContent() {
        if (currentTab == TAB_CLOUD) {
            cloudFocusFirst()
        } else {
            liveFocusCurrentRow()
        }
    }

    // ============================================================
    // 网盘 tab
    // ============================================================

    private fun setupCloud() {
        cloud.list.layoutManager = LinearLayoutManager(this)
        cloud.list.adapter = cloudAdapter
    }

    private fun initCloud() {
        lifecycleScope.launch {
            val config = ServiceLocator.settings.source()
            if (!config.usable) {
                showCloudFatal(
                    getString(
                        R.string.remote_not_configured,
                        LanServer.address() ?: "http://<电视IP>:8900"
                    )
                )
                return@launch
            }
            cloudRootPath = config.normalizedRoot
            cloudPathStack.addLast(cloudRootPath)
            cloudLoad(cloudRootPath)
        }
    }

    private fun cloudLoad(path: String) {
        val token = ++cloudLoadToken
        cloudRenderPath(path)
        cloud.empty.isVisible = false
        showCloudStatus(getString(R.string.remote_loading))

        lifecycleScope.launch {
            val result = runCatching { ServiceLocator.source().list(path) }
            if (token != cloudLoadToken || isFinishing || isDestroyed) return@launch

            result.onSuccess { raw ->
                val entries = raw.asSequence()
                    // 隐藏目录 / macOS 资源叉一律不显示，网盘里这类垃圾特别多
                    .filter { it.name.isNotBlank() && !it.name.startsWith(".") }
                    .filter { entry ->
                        if (entry.isDir) true else StorageSource.isUsableVideo(entry.name, entry.size)
                    }
                    .sortedWith(compareBy({ !it.isDir }, { it.name.lowercase() }))
                    .toList()

                cloudAdapter.submit(entries)
                cloud.counter.text = getString(
                    R.string.remote_dir_count,
                    entries.count { it.isDir },
                    entries.count { !it.isDir }
                )
                cloud.empty.text = getString(R.string.remote_empty)
                cloud.empty.isVisible = entries.isEmpty()
                hideCloudStatus()
                cloudFocusFirst()
            }.onFailure { error ->
                cloudAdapter.submit(emptyList())
                cloud.counter.text = ""
                cloud.empty.text = getString(R.string.remote_failed, error.message ?: "未知错误")
                cloud.empty.isVisible = true
                hideCloudStatus()
            }
        }
    }

    /** 首条聚焦：固件默认寻焦在列表刚换数据时会挑错位置，这里显式指定 */
    private fun cloudFocusFirst(attempt: Int = 0) {
        if (currentTab != TAB_CLOUD) return
        cloud.list.post {
            cloud.list.scrollToPosition(0)
            val holder = cloud.list.findViewHolderForAdapterPosition(0)
            if (holder != null) {
                holder.itemView.requestFocus()
            } else if (attempt < 3) {
                cloudFocusFirst(attempt + 1)
            }
        }
    }

    private fun cloudRenderPath(path: String) {
        cloud.pathText.text = path.ifBlank { "/" }
    }

    private fun onCloudEntryClick(entry: RemoteEntry) {
        if (entry.isDir) {
            cloudPathStack.addLast(entry.path)
            cloudLoad(entry.path)
            return
        }
        openCloudVideo(entry)
    }

    /**
     * 点播单个文件。
     *
     * 这条路刻意不写媒体库：它是「临时挑一集」的入口，不同步、不记进度。
     * 要上海报墙、要续播存档，用家长设置里的「重新扫描」把整个目录扫进库。
     */
    private fun openCloudVideo(entry: RemoteEntry) {
        if (cloudOpening) return
        cloudOpening = true
        startActivity(
            Intent(this, PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_REMOTE_PATH, entry.path)
        )
        // 播放页压在上面，回来时解除保护即可
        cloud.list.postDelayed({ cloudOpening = false }, 800)
    }

    /** 返回上一层；已经在根目录就让页面退出 */
    private fun cloudGoUp(): Boolean {
        if (cloudPathStack.size <= 1) return false
        cloudPathStack.removeLast()
        val parent = cloudPathStack.lastOrNull() ?: cloudRootPath
        cloudLoad(parent)
        return true
    }

    private fun showCloudStatus(text: String) {
        cloud.status.text = text
        cloud.status.isVisible = true
    }

    private fun hideCloudStatus() {
        cloud.status.isVisible = false
    }

    private fun showCloudFatal(text: String) {
        cloud.empty.text = text
        cloud.empty.isVisible = true
        hideCloudStatus()
    }

    // ============================================================
    // 直播 tab（原 LiveActivity 逻辑）
    // ============================================================

    private fun setupLive() {
        live.rail.layoutManager = LinearLayoutManager(this)
        live.rail.adapter = railAdapter
        live.rail.itemAnimator = null

        live.list.layoutManager = LinearLayoutManager(this)
        live.list.adapter = listAdapter
        live.list.itemAnimator = null

        // 预览窗不接受焦点：OK 键永远落在频道行上（否则会先"跳进"播放器）
        live.previewPlayer.isFocusable = false
        live.previewPlayer.isClickable = false
    }

    private fun initLive() {
        observeFavorites()
        liveLoad(force = false)
    }

    /**
     * 收藏是个 Flow：长按收藏后 DataStore 立刻回推，这里跟着刷新心形。
     * 不回调的话，取消收藏后还得手动重进页面才看得到变化。
     */
    private fun observeFavorites() {
        lifecycleScope.launch {
            ServiceLocator.settings.liveFavoritesFlow.collect { set ->
                val changed = set != favorites
                favorites = set
                if (changed && loaded) render()
            }
        }
    }

    /**
     * 拉频道列表。
     *
     * [force] 为 true 时绕过 5 分钟内存缓存 —— 家长刚改了配置、在电视上按 MENU
     * 就能刷出来，不用等缓存过期，也不用重启应用。
     */
    private fun liveLoad(force: Boolean) {
        if (loading) return
        loading = true
        live.empty.setText(R.string.live_loading)
        live.empty.isVisible = rows.isEmpty()

        lifecycleScope.launch {
            val config = ServiceLocator.settings.live()
            if (!config.usable) {
                loading = false
                showLiveEmpty(
                    getString(
                        R.string.live_not_configured,
                        LanServer.address() ?: "http://<电视IP>:8900"
                    )
                )
                return@launch
            }

            val channels = ServiceLocator.live.channels(force)
            goodSources = ServiceLocator.settings.liveGoodSources()
                .mapNotNull { entry ->
                    entry.split(GOOD_SOURCE_SEP, limit = 2)
                        .takeIf { it.size == 2 }
                        ?.let { it[0] to it[1] }
                }
                .toMap()
            loading = false
            allChannels = channels
            numbers = channels.mapIndexed { index, channel -> channel.key to index + 1 }.toMap()

            val error = ServiceLocator.live.lastError
            when {
                channels.isEmpty() && error != null -> showLiveEmpty(getString(R.string.live_failed, error))

                channels.isEmpty() -> showLiveEmpty(getString(R.string.live_empty))

                else -> {
                    loaded = true
                    live.empty.isVisible = false
                    rebuildEntries()
                    select(selectedKey)
                    // 进来就把焦点放在频道列表上：上下键直接换台，不用先按一下右键
                    live.list.post { liveFocusCurrentRow() }
                }
            }
        }
    }

    /**
     * 重建分组栏。
     *
     * 「全部」「我的收藏」是虚拟分组，固定排在最前，后面才是源里真实出现的分组 ——
     * 顺序按订阅里的出现顺序，不打乱（家长改分组时心里的顺序就是源里的顺序）。
     */
    private fun rebuildEntries() {
        val groups = allChannels.map { it.group }.distinct()
        val list = ArrayList<LiveEntry>(groups.size + 2)
        list += LiveEntry(LiveEntry.KEY_ALL, getString(R.string.live_group_all))
        list += LiveEntry(LiveEntry.KEY_FAVORITE, getString(R.string.live_favorite))
        groups.forEach { group ->
            list += LiveEntry(
                key = LiveEntry.ofGroup(group),
                label = group.ifBlank { getString(R.string.live_group_none) },
                group = group
            )
        }
        entries = list
        railAdapter.submitList(list) { railAdapter.setSelected(selectedKey) }
    }

    private fun select(key: String) {
        val entry = entries.firstOrNull { it.key == key } ?: entries.firstOrNull() ?: return
        selectedKey = entry.key
        railAdapter.setSelected(entry.key)
        render()
    }

    /**
     * 左栏焦点变化：焦点即选择，不再要求按一次确认。
     *
     * 切完分组**不**把焦点塞回列表：左栏的本职就是「连着按上下翻分组」，
     * 每换一组就抢一次焦点，等于每组都要多按一下右键才回得来。
     * 想进列表按 → 就行（见 [dispatchKeyEvent]）。
     */
    private fun pick(entry: LiveEntry) {
        if (entry.key == selectedKey) return
        selectedKey = entry.key
        railAdapter.setSelected(entry.key)
        render()
    }

    /**
     * 重画中间列表。
     *
     * 预览不在这里起播 —— 交给焦点回调，保证「焦点在哪一行，右边就是哪个台」。
     * 只有列表变了以后当前行可能不存在（换分组），才退回第一行。
     */
    private fun render() {
        val entry = entries.firstOrNull { it.key == selectedKey } ?: return
        val base = when (entry.key) {
            LiveEntry.KEY_ALL -> allChannels
            LiveEntry.KEY_FAVORITE -> allChannels.filter { it.key in favorites }
            else -> allChannels.filter { it.group == entry.group }
        }

        rows = base.map { channel ->
            LiveRow(channel, numbers[channel.key] ?: 0, channel.key in favorites)
        }
        // 换分组后，之前预览的台不在这批里了，让第一行顶上
        val target = rows.firstOrNull { it.channel.key == previewKey }?.channel
            ?: rows.firstOrNull()?.channel

        listAdapter.submitList(rows) {
            if (rows.isEmpty()) {
                live.empty.setText(
                    if (entry.key == LiveEntry.KEY_FAVORITE) R.string.live_favorite_empty
                    else R.string.live_empty
                )
                live.empty.isVisible = true
                clearPreview()
                // 右边空着会像"坏了"：给一句说明，画面区保持安静
                live.previewStatus.setText(R.string.live_preview_empty)
                live.previewStatus.isVisible = true
            } else {
                live.empty.isVisible = false
            }
            target?.let { listAdapter.setPlaying(it.key) }
        }

        // 只有换了台才重新起播：收藏变化也会走到这里，那种情况不该让画面闪一下
        if (target != null && target.key != previewKey) previewLater(target, force = true)
    }

    // ---------- 预览 ----------

    /** 焦点停下 [PREVIEW_DEBOUNCE_MS] 再起播；[force] 为 true 时立刻起播（刚进页面/换分组） */
    private fun previewLater(channel: LiveChannel, force: Boolean = false) {
        pendingPreview = channel
        pendingForce = force
        previewHandler.removeCallbacks(previewDebounce)
        previewHandler.postDelayed(previewDebounce, if (force) 0L else PREVIEW_DEBOUNCE_MS)
    }

    private fun startPreview(channel: LiveChannel, force: Boolean) {
        if (isFinishing || isDestroyed) return
        // 同一个台已经在放，不重来一遍（重来会黑一下）
        if (!force && channel.key == previewKey && preview != null && previewReady) return

        previewKey = channel.key
        previewSourceIndex = 0
        previewReady = false
        previewHandler.removeCallbacks(previewWatchdog)

        live.previewName.text = channel.name
        val number = numbers[channel.key] ?: 0
        live.previewIndex.text = getString(R.string.live_channel_position, number, allChannels.size)
        bindPreviewLogo(channel)

        // 台标一直在，画面出来才藏：起播这一两秒先给个看着像样的东西
        live.previewLogo.isVisible = true
        live.previewStatus.isVisible = true
        live.previewStatus.setText(R.string.live_preview_connecting)

        playPreviewSource()
    }

    private fun playPreviewSource() {
        val channel = currentPreviewChannel() ?: return
        val url = sourcesFor(channel).getOrNull(previewSourceIndex)
        if (url.isNullOrBlank()) {
            showPreviewFailed()
            return
        }

        val engine = ensurePreview()
        previewHandler.removeCallbacks(previewWatchdog)
        previewHandler.postDelayed(previewWatchdog, PREVIEW_TIMEOUT_MS)

        engine.setMediaSource(buildSource(url))
        engine.prepare()
        engine.playWhenReady = true
    }

    /**
     * 预览引擎只建一次，换台只换 mediaSource。
     *
     * 每次换台都新建 ExoPlayer 会反复申请解码器，几百个台扫一遍能把电视的内存
     * 撞到低水位（这台机器 MemAvailable 只有 400MB 左右）。
     */
    private fun ensurePreview(): ExoPlayer {
        preview?.let { return it }
        val engine = ExoPlayer.Builder(this).build()
        // 预览也按最高画质起：否则预览先选低码率，点进全屏时同一路流会沿用低清
        engine.trackSelectionParameters = engine.trackSelectionParameters.buildUpon()
            .setForceHighestSupportedBitrate(true)
            .setMaxVideoSize(1920, 1080)
            .build()
        engine.addListener(previewListener)
        live.previewPlayer.player = engine
        preview = engine
        return engine
    }

    /**
     * 直播统一按 HLS 处理：订阅里的地址大多没有 `.m3u8` 后缀
     * （`/live/123?token=xxx`、`/api.php?...`），靠后缀猜会「无法解析的内容」。
     */
    private fun buildSource(url: String): MediaSource {
        val uri = Uri.parse(url)
        val dataSource = DefaultDataSource.Factory(this, httpFactory)
        val hls = when {
            uri.path?.lowercase()?.let { it.endsWith(".m3u8") || it.endsWith(".m3u") } == true -> true
            uri.path?.lowercase()?.let { it.endsWith(".flv") || it.endsWith(".mp4") } == true -> false
            else -> true
        }
        return if (hls) {
            HlsMediaSource.Factory(dataSource)
                .setAllowChunklessPreparation(true)
                .createMediaSource(MediaItem.fromUri(uri))
        } else {
            ProgressiveMediaSource.Factory(dataSource).createMediaSource(MediaItem.fromUri(uri))
        }
    }

    /**
     * 这个台该按什么顺序试地址。
     *
     * 上次真的出过画面的那个提到最前，其余保持解析时的清晰度排序 ——
     * 聚合源里同一个台有十几路地址，大半是不通的，每次从第一个重新试
     * 都要先白等一个看门狗（10 秒）。
     */
    private fun sourcesFor(channel: LiveChannel): List<String> {
        val remembered = goodSources[channel.name]
        if (remembered == null || channel.sources.firstOrNull() == remembered) return channel.sources
        if (remembered !in channel.sources) return channel.sources
        return listOf(remembered) + channel.sources.filterNot { it == remembered }
    }

    /** 换下一路镜像；没有了返回 false */
    private fun advancePreviewSource(): Boolean {
        val channel = currentPreviewChannel() ?: return false
        if (previewSourceIndex + 1 >= sourcesFor(channel).size) return false
        // 同台能挂 20 个镜像，大部分是不通的境外地址；挨个等 9 秒看门狗会让人以为卡死了
        if (previewSourceIndex + 1 >= MAX_PREVIEW_TRIES) {
            Log.w(TAG, "预览试了 $MAX_PREVIEW_TRIES 路都没有画面，放弃「${channel.name}」")
            return false
        }
        previewSourceIndex++
        Log.w(TAG, "预览换源 ${previewSourceIndex + 1}/${channel.sources.size}「${channel.name}」")
        playPreviewSource()
        return true
    }

    private fun showPreviewFailed() {
        previewHandler.removeCallbacks(previewWatchdog)
        previewReady = false
        runCatching { preview?.stop() }
        live.previewLogo.isVisible = true
        live.previewStatus.isVisible = true
        live.previewStatus.setText(R.string.live_preview_failed)
    }

    private fun clearPreview() {
        releasePreview()
        previewKey = null
        live.previewName.text = ""
        live.previewIndex.text = ""
        live.previewStatus.isVisible = false
        live.previewLogo.isVisible = false
    }

    private fun releasePreview() {
        previewHandler.removeCallbacks(previewWatchdog)
        previewHandler.removeCallbacks(previewDebounce)
        preview?.let {
            it.stop()
            it.release()
        }
        preview = null
        previewReady = false
        live.previewPlayer.player = null
    }

    private fun currentPreviewChannel(): LiveChannel? =
        previewKey?.let { key -> allChannels.firstOrNull { it.key == key } }

    private fun bindPreviewLogo(channel: LiveChannel) {
        val logo = channel.logo
        if (logo.isNullOrBlank()) {
            Glide.with(live.previewLogo).clear(live.previewLogo)
            live.previewLogo.setImageResource(R.drawable.ic_live)
            return
        }
        val cache = ServiceLocator.logos
        val local = cache.cached(logo)
        if (local == null) cache.prefetch(listOf(logo))
        Glide.with(live.previewLogo)
            .load(local ?: logo)
            .fitCenter()
            .override(360, 360)
            .dontAnimate()
            .diskCacheStrategy(DiskCacheStrategy.ALL)
            .error(R.drawable.ic_live)
            .into(live.previewLogo)
    }

    // ---------- 焦点导航 ----------

    /** 把焦点放到当前预览行（没有预览时放第一行） */
    private fun liveFocusCurrentRow() {
        if (currentTab != TAB_LIVE) return
        // 列表空时不动焦点：这时候去 requestFocus 会落到 rail 的第一项上，
        // 反而把「我的收藏为空」的分组又切回「全部」
        if (rows.isEmpty()) return
        val manager = live.list.layoutManager as? LinearLayoutManager ?: return
        val position = rows.indexOfFirst { it.channel.key == previewKey }.takeIf { it >= 0 } ?: 0
        // 用 scrollToPosition 而不是 WithOffset：已在屏幕里的行不该被顶到最上面
        manager.scrollToPosition(position)
        live.list.post { manager.findViewByPosition(position)?.requestFocus() }
    }

    /** 把焦点放到指定频道行，并保证它可见 */
    private fun liveFocusRow(key: String) {
        val manager = live.list.layoutManager as? LinearLayoutManager ?: return
        val position = rows.indexOfFirst { it.channel.key == key }.takeIf { it >= 0 } ?: return
        manager.scrollToPosition(position)
        live.list.post { manager.findViewByPosition(position)?.requestFocus() }
    }

    /**
     * 焦点交给左栏当前分组。
     *
     * 先 [LinearLayoutManager.scrollToPositionWithOffset] 再找 View：
     * 分组可能有二十来个，当前分组滚出屏幕时 findViewByPosition 会返回 null，
     * 不先滚一下就没法把焦点放上去。
     */
    private fun liveFocusRail() {
        val manager = live.rail.layoutManager as? LinearLayoutManager ?: return
        val position = railAdapter.currentList.indexOfFirst { it.key == selectedKey }
            .takeIf { it >= 0 } ?: 0
        manager.scrollToPositionWithOffset(position, 0)
        live.rail.post { manager.findViewByPosition(position)?.requestFocus() }
    }

    private fun toggleFavorite(channel: LiveChannel) {
        lifecycleScope.launch {
            val added = ServiceLocator.settings.toggleLiveFavorite(channel.key)
            Log.i(TAG, "收藏切换：${channel.name} → ${if (added) "已收藏" else "已取消"}")
        }
    }

    /**
     * 全屏播放。
     *
     * 把当前分组整份交给 [LiveQueue]：播放页里按上下键就是在这份列表里换台，
     * 换完返回这里，列表和预览也会跟到同一个台。
     */
    private fun play(channel: LiveChannel) {
        val list = rows.map { row -> row.channel.copy(sources = sourcesFor(row.channel)) }
        val index = list.indexOfFirst { it.key == channel.key }.coerceAtLeast(0)
        if (list.isNotEmpty()) {
            // 分组名一起带过去：全屏浮层的标题要显示它是从哪个分组里挑的
            val group = entries.firstOrNull { it.key == selectedKey }?.label.orEmpty()
            LiveQueue.set(list, index, group)
        }
        returningFromPlayback = true

        listAdapter.setPlaying(channel.key)

        val intent = Intent(this, PlayerActivity::class.java)
            .putExtra(PlayerActivity.EXTRA_LIVE_URL, channel.url)
            .putExtra(PlayerActivity.EXTRA_LIVE_TITLE, channel.name)
        // 同一个台的镜像一起带过去：一个源放不出来，播放页自己换下一个，
        // 不需要退回列表让孩子再点一次（聚合源里第一个镜像经常是死的）
        if (channel.mirrorCount > 1) {
            intent.putStringArrayListExtra(
                PlayerActivity.EXTRA_LIVE_SOURCES,
                ArrayList(channel.sources)
            )
        }
        startActivity(intent)
    }

    private fun showLiveEmpty(message: String) {
        loaded = false
        entries = emptyList()
        rows = emptyList()
        listAdapter.submitList(emptyList())
        railAdapter.submitList(emptyList())
        live.empty.text = message
        live.empty.isVisible = true
        clearPreview()
    }

    private fun liveScrollToKey(key: String) {
        val position = rows.indexOfFirst { it.channel.key == key }
        if (position < 0) return
        (live.list.layoutManager as? LinearLayoutManager)?.scrollToPosition(position)
    }

    // ============================================================
    // 生命周期
    // ============================================================

    override fun onResume() {
        super.onResume()

        // 直播 tab：从全屏播放回来时对齐队列 / 焦点
        if (currentTab == TAB_LIVE && loaded && rows.isNotEmpty()) {
            // 从全屏播放回来：队列里的台可能已经被上下键换过了，跟上
            val current = LiveQueue.current()?.takeIf { c -> rows.any { it.channel.key == c.key } }
            val target = current ?: previewKey?.let { key -> rows.firstOrNull { it.channel.key == key }?.channel }
                ?: rows.firstOrNull()?.channel ?: return

            if (preview == null || target.key != previewKey) {
                listAdapter.setPlaying(target.key)
                previewLater(target, force = true)
                liveScrollToKey(target.key)
            } else {
                runCatching { preview?.play() }
            }

            // 在播放页里换过台：回来时焦点要落在新的那一行，否则高亮还在旧台上，
            // 和右边正在播的画面不是一个台
            if (returningFromPlayback) {
                returningFromPlayback = false
                live.list.post { liveFocusRow(target.key) }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        // 进全屏播放前先停声：两路声音叠在一起会听到重影
        runCatching { preview?.pause() }
    }

    override fun onStop() {
        super.onStop()
        // 页面不可见就放掉解码器：这台电视可用内存本来就只有 400MB 上下，
        // 预览和全屏播放同时占解码器，切换时会明显卡一下
        releasePreview()
    }

    override fun onDestroy() {
        previewHandler.removeCallbacksAndMessages(null)
        releasePreview()
        super.onDestroy()
    }

    // ============================================================
    // 按键分发：tab 导航 + 两个 tab 各自的边界处理
    // ============================================================

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                // 返回：网盘在子目录里先回上一层，到根目录（或在直播 tab）才退出页面
                KeyEvent.KEYCODE_BACK -> {
                    if (currentTab == TAB_CLOUD && cloudOpening) return true
                    if (currentTab == TAB_CLOUD && cloudGoUp()) return true
                    finish()
                    return true
                }

                // MENU：网盘回根目录，直播强制刷新频道列表
                KeyEvent.KEYCODE_MENU -> {
                    if (currentTab == TAB_CLOUD) {
                        while (cloudPathStack.size > 1) cloudPathStack.removeLast()
                        cloudLoad(cloudPathStack.lastOrNull() ?: cloudRootPath)
                    } else {
                        liveLoad(force = true)
                    }
                    return true
                }

                // tab 上左右键直接切换 tab
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (hub.tabCloud.hasFocus() || hub.tabLive.hasFocus()) {
                        switchTab(if (currentTab == TAB_CLOUD) TAB_LIVE else TAB_CLOUD)
                        // 切完把焦点留在新 tab 上：连着按左右可以来回翻
                        (if (currentTab == TAB_CLOUD) hub.tabCloud else hub.tabLive).requestFocus()
                        return true
                    }
                    // 直播 tab 内部的 左栏 ↔ 频道列表 接管
                    if (currentTab == TAB_LIVE) {
                        if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && live.rail.hasFocus()) {
                            liveFocusCurrentRow()
                            return true
                        }
                        if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT && !live.rail.hasFocus()) {
                            liveFocusRail()
                            return true
                        }
                    }
                }

                // 内容区按「上」回 tab 栏
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (currentTab == TAB_CLOUD && cloud.list.hasFocus()) {
                        hub.tabCloud.requestFocus()
                        return true
                    }
                    if (currentTab == TAB_LIVE) {
                        if (live.rail.hasFocus()) {
                            hub.tabLive.requestFocus()
                            return true
                        }
                        val rowFocus = live.list.findFocus()
                        val position = rowFocus?.let { live.list.getChildAdapterPosition(it) }
                            ?: RecyclerView.NO_POSITION
                        if (rowFocus != null && position == 0) {
                            hub.tabLive.requestFocus()
                            return true
                        }
                    }
                }

                // tab 上按「下」或 OK：进内容区
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (hub.tabCloud.hasFocus() || hub.tabLive.hasFocus()) {
                        enterCurrentTabContent()
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }
}
