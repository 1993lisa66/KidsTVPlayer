package com.kidstv.player.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.core.view.doOnLayout
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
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
import com.kidstv.player.data.live.LiveSourceProbe
import com.kidstv.player.data.live.M3uParser
import com.kidstv.player.databinding.ActivityLiveBinding
import com.kidstv.player.web.LanServer
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 直播页：左「分组」 / 中「频道列表」 / 右「预览画面」。
 *
 * 三条使用路径都压到最少的按键：
 * - 进来就有画面：上次看的台（[LiveQueue]）或当前分组第一个台直接起播，不用先按 OK；
 * - 上下键换台：焦点在中间列表上，挪一行右边就跟着换台，选中即预览；
 * - 按 OK 全屏：想正经看的时候才进播放页，进去之后上下键继续换台。
 *
 * 展示订阅里的**全部**频道，不做白名单过滤；准入控制放在进门之前
 * （首页点「直播」要先过家长 PIN，见 [MainActivity]），所以这里不再判一次。
 */
@OptIn(UnstableApi::class)
class LiveActivity : BaseActivity() {

    private lateinit var binding: ActivityLiveBinding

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

    /**
     * 从播放页回来时要落到的台。
     *
     * 只在窗口真正拿回焦点时才处理：Activity 恢复时框架会把焦点还原到
     * 进播放页之前那一行，早于 onResume 里的 requestFocus 生效，
     * 结果就是「画面已经是新台，高亮还停在旧台」。
     */
    private var pendingFocusKey: String? = null

    /** 这个时刻之前收到的 BACK up 属于「播放页那次按键」，直接吞掉 */
    private var swallowBackUpAt = 0L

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

    /** 左侧频道浮层是否已经淡出（PS05-08）：淡出后第一下按键只负责唤醒 */
    private var panelDimmed = false

    /** 8 秒不动就把浮层收掉，让画面占满左半边 */
    private val panelIdle = Runnable { dimPanel() }

    /** 顶栏右上角时钟（稿面 20 → 26sp）：分钟级刷新，格式与播放页一致 */
    private val clockFormat = SimpleDateFormat("HH:mm", Locale.getDefault())

    private val clockTick = object : Runnable {
        override fun run() {
            binding.liveClock.text = clockFormat.format(Date())
            previewHandler.postDelayed(this, CLOCK_TICK_MS)
        }
    }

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

    /** 当前预览流实测画质（1080P / 720P …），没有结果时为 null */
    private var previewQuality: String? = null

    /**
     * 预览当前真的在播的那一路地址。
     *
     * 进全屏时把它当首选源交出去：这一路已经在本地跑通过，播放页不必再探一遍。
     */
    private var previewUrl: String? = null

    /**
     * 本台实测过「哪一路最清楚」。
     *
     * 订阅里的 1080P 只是名字，实际主播放列表里可能只有 720P；探一次把实测最高的
     * 那一路记下来，这一台下次再被选中就直接从它开始，不用又从订阅第一条试。
     */
    private val bestSources = HashMap<String, String>()

    /** 正在为哪一台探最好的一路：连按扫台时别为每个台都发一轮探测 */
    private var probingKey: String? = null

    /** 数字键跳台：边按边攒，停手 1.2 秒再跳 */
    private var jumpInput = ""

    /**
     * 当前画面是上一台的最后一帧（换台途中保留着）。
     *
     * 有旧帧时不再往画面中央盖台标和「正在连接」：本来就没黑，再叠一层字
     * 反而像卡住了。台名在右下信息卡上已经写着。
     */
    private var staleFrame = false

    private val previewListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_READY -> {
                    previewReady = true
                    staleFrame = false
                    previewHandler.removeCallbacks(previewWatchdog)
                    binding.previewStatus.isVisible = false
                    binding.previewLogo.isVisible = false
                }

                Player.STATE_BUFFERING -> if (!previewReady && !staleFrame) {
                    binding.previewStatus.isVisible = true
                    binding.previewStatus.setText(R.string.live_preview_connecting)
                }
            }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            setPreviewQuality(qualityLabel(videoSize.width, videoSize.height))
        }

        override fun onPlayerError(error: PlaybackException) {
            previewHandler.removeCallbacks(previewWatchdog)
            Log.w(TAG, "预览出错（${error.errorCodeName}），换下一路源")
            if (!advancePreviewSource()) showPreviewFailed()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLiveBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // 分组是**一行横向胶囊**（稿面 .lv-grouprow），不是竖栏：横向滚动，焦点左右移动
        binding.rail.layoutManager =
            LinearLayoutManager(this, RecyclerView.HORIZONTAL, false)
        binding.rail.adapter = railAdapter
        binding.rail.itemAnimator = null
        binding.rail.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                syncRailFades()
            }
        })
        // 首帧就要算一次：列表不滚也有「能不能继续滚」这回事，
        // 光靠 scroll 回调要等用户先按一下才亮起渐隐
        binding.rail.doOnLayout { syncRailFades() }
        // 数据到达后 rail 会重新布局一次，这一次才是测量成型的时机。
        // 只挂 doOnLayout 时，冷启动偶尔会赶在子项插入前算完，渐隐就一直不亮。
        binding.rail.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncRailFades() }

        binding.list.layoutManager = LinearLayoutManager(this)
        binding.list.adapter = listAdapter
        binding.list.itemAnimator = null

        // 预览窗不接受焦点：OK 键永远落在频道行上（否则会先"跳进"播放器）
        binding.previewPlayer.isFocusable = false
        binding.previewPlayer.isClickable = false

        // 稿面顶栏有返回键：点它退出本页（返回键仍然可用，两条路都通）
        binding.btnBack.setOnClickListener { finish() }
        FocusFx.attach(binding.btnBack, scale = 1f)

        observeFavorites()
        load(force = false)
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
    private fun load(force: Boolean) {
        if (loading) return
        loading = true
        binding.empty.setText(R.string.live_loading)
        setEmptyVisible(rows.isEmpty())

        lifecycleScope.launch {
            val config = ServiceLocator.settings.live()
            if (!config.usable) {
                loading = false
                showEmpty(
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
            // 顶栏副标题：「我的订阅 · 共 N 个频道」
            binding.liveSub.text = getString(R.string.live_sub, channels.size)

            val error = ServiceLocator.live.lastError
            when {
                channels.isEmpty() && error != null -> showEmpty(getString(R.string.live_failed, error))

                channels.isEmpty() -> showEmpty(getString(R.string.live_empty))

                else -> {
                    loaded = true
                    binding.empty.isVisible = false
                    rebuildEntries()
                    select(selectedKey)
                    // 进来就把焦点放在频道列表上：上下键直接换台，不用先按一下右键
                    binding.list.post { focusCurrentRow() }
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
        railAdapter.submitList(list) {
            railAdapter.setSelected(selectedKey)
            // 列表换完之后才知道能不能滚，渐隐必须在这时候再算一次
            syncRailFadesSoon()
        }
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

    /** 当前分组名，填信息卡第二行；虚拟分组（全部 / 我的收藏）也照实报出来 */
    private fun currentGroupLabel(): String =
        entries.firstOrNull { it.key == selectedKey }?.label
            ?: getString(R.string.live_group_all)

    /** 焦点是否已经落在最后一枚分组胶囊上（用来决定右键是「下一个分组」还是「进列表」） */
    private fun isOnLastGroup(): Boolean {
        val focused = binding.rail.findFocus() ?: return true
        val position = binding.rail.getChildAdapterPosition(focused)
        return position < 0 || position >= railAdapter.itemCount - 1
    }

    /**
     * 分组行的两端渐隐。
     *
     * 只在「还能继续滚」的那一侧亮起：这样分组少（一屏排得下）时什么也不显示，
     * 分组多时右侧会渐隐出一条暗示，末位胶囊不再被硬切半个字。
     */
    private fun syncRailFades(retries: Int = 0) {
        val rail = binding.rail
        // 首帧（以及 submitList 刚交付那一帧）子项还没测量，range/extent 都是 0，
        // canScrollHorizontally 一律 false。这时候**什么都不改**：重试耗尽后若继续往下走，
        // 就会拿这个假的 false 把之前算对的渐隐重新关掉 —— 冷启动时渐隐不亮正是这么来的。
        if (rail.computeHorizontalScrollRange() == 0) {
            if (retries < FADE_RETRY_MAX) {
                rail.postDelayed({ syncRailFades(retries + 1) }, FADE_RETRY_MS)
            }
            return
        }
        binding.railFadeLeft.isInvisible = !rail.canScrollHorizontally(-1)
        binding.railFadeRight.isInvisible = !rail.canScrollHorizontally(1)
    }

    /**
     * 延后一帧再算渐隐。
     *
     * `submitList` 的回调里子项还没测量完，这时问 `canScrollHorizontally` 一律是 false，
     * 渐隐就永远不亮。等一帧让 RecyclerView 布完，再补一次（300ms 那次是兜底，
     * 因为首帧里 adapter 数据量还可能被 DiffUtil 分批交付）。
     */
    private fun syncRailFadesSoon() {
        binding.rail.postOnAnimation {
            syncRailFades()
            binding.rail.postOnAnimationDelayed({ syncRailFades() }, 300L)
        }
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
            // 列表换了内容，浮层的 8 秒倒计时重新开始
            armPanelIdle()
            if (rows.isEmpty()) {
                binding.empty.setText(
                    if (entry.key == LiveEntry.KEY_FAVORITE) R.string.live_favorite_empty
                    else R.string.live_empty
                )
                setEmptyVisible(true)
                clearPreview()
                // 右边空着会像"坏了"：给一句说明，画面区保持安静
                binding.previewStatus.setText(R.string.live_preview_empty)
                binding.previewStatus.isVisible = true
                // 列表被藏起来后如果焦点跟着没了，交给分组栏 —— 否则遥控器就失灵了
                if (binding.rail.findFocus() == null) {
                    binding.rail.post { if (binding.rail.findFocus() == null) focusRail() }
                }
            } else {
                setEmptyVisible(false)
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

    /** 信息卡副行：第 N / M 台 · 分组（+ 实测画质） */
    private fun renderInfoMeta(channel: LiveChannel) {
        val meta = getString(
            R.string.live_info_meta,
            numbers[channel.key] ?: 0,
            allChannels.size,
            currentGroupLabel()
        )
        binding.previewIndex.text = previewQuality?.let { "$meta\u3000·\u3000$it" } ?: meta
    }

    /**
     * 画质标签。
     *
     * 只用于「让人知道自己看到的是几 P」：IPTV 源的清晰度差得很远，
     * 一路 480P 的镜像是糊的，但界面上原来没有任何线索说明这是源的问题。
     */
    private fun qualityLabel(width: Int, height: Int): String? {
        if (width <= 0 || height <= 0) return null
        return when {
            height >= 2000 -> "4K"
            height >= 1000 -> "1080P"
            height >= 700 -> "720P"
            height >= 400 -> "480P"
            else -> "${height}P"
        }
    }

    private fun setPreviewQuality(label: String?) {
        if (previewQuality == label) return
        previewQuality = label
        val channel = currentPreviewChannel() ?: return
        renderInfoMeta(channel)
    }

    private fun startPreview(channel: LiveChannel, force: Boolean) {
        if (isFinishing || isDestroyed) return
        // 同一个台已经在放，不重来一遍（重来会黑一下）
        if (!force && channel.key == previewKey && preview != null && previewReady) return

        val hadFrame = previewReady
        previewKey = channel.key
        previewSourceIndex = 0
        // 这一台之前实测过哪一路最清楚：直接从它开始，别每次又退回订阅第一条
        bestSources[channel.key]?.let { remembered ->
            val index = sourcesFor(channel).indexOf(remembered)
            if (index > 0) previewSourceIndex = index
        }
        previewReady = false
        staleFrame = hadFrame
        previewHandler.removeCallbacks(previewWatchdog)

        // 信息卡：台名 + 「第 N / M 台 · 分组」。稿面这一格是 EPG 时段与简介，
        // 没接 EPG 之前先填我们确实知道的内容，不编造节目表
        binding.previewName.text = channel.name
        previewQuality = null
        renderInfoMeta(channel)
        binding.infoCard.isVisible = true
        bindPreviewLogo(channel)

        // 冷起播（还没有任何画面）才给台标占位；换台时旧帧还在，
        // 这时候盖台标 + “正在连接” 等于在画面中间贴两块补丁
        binding.previewLogo.isVisible = !hadFrame
        binding.previewStatus.isVisible = !hadFrame
        if (!hadFrame) binding.previewStatus.setText(R.string.live_preview_connecting)

        playPreviewSource()
        probeBest(channel)
    }

    /**
     * 悄悄探一下这一台哪一路最清楚。
     *
     * 不参与起播：预览永远先按订阅顺序直接开，画面该多快就多快。探到更好的那一路时，
     * - 画面还没出来：直接换，用户看不到任何多余动作；
     * - 画面已经出来：只有确实能升一档（≥1080P 且当前不是 1080P）才重连，
     *   其余情况只把结果记下来，下次再选到这一台时直接用。
     * 用户已经手动按 ←/→ 换了镜像就不介入 —— 那是明确的选择。
     */
    private fun probeBest(channel: LiveChannel) {
        val sources = sourcesFor(channel)
        if (sources.size <= 1) return
        if (bestSources.containsKey(channel.key)) return
        if (probingKey == channel.key) return
        probingKey = channel.key
        lifecycleScope.launch {
            try {
                val pick = runCatching { LiveSourceProbe.best(sources) }.getOrNull()
                if (pick == null || pick.url.isBlank()) return@launch
                if (isFinishing || isDestroyed) return@launch
                if (pick.url in sources) bestSources[channel.key] = pick.url

                if (previewKey != channel.key) return@launch
                if (previewSourceIndex != 0) return@launch
                if (pick.url == previewUrl) return@launch
                val index = sources.indexOf(pick.url)
                if (index <= 0) return@launch

                // 已经有画面了：只有能实打实升一档才值得黑一下
                if (previewReady && !(pick.height >= 1_080 && previewQuality != "1080P" && previewQuality != "4K")) {
                    return@launch
                }
                Log.i(
                    TAG,
                    "预览源升级「${channel.name}」第 ${index + 1} 路 实测 ${pick.height}P（原 ${previewQuality ?: "未出画"}）"
                )
                previewSourceIndex = index
                // 旧帧留着盖住重连过程，别再叠一层台标和「正在连接」
                staleFrame = previewReady
                previewReady = false
                playPreviewSource()
            } finally {
                if (probingKey == channel.key) probingKey = null
            }
        }
    }

    private fun playPreviewSource() {
        val channel = currentPreviewChannel() ?: return
        val url = sourcesFor(channel).getOrNull(previewSourceIndex)
        if (url.isNullOrBlank()) {
            showPreviewFailed()
            return
        }
        previewUrl = url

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
        binding.previewPlayer.player = engine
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
        // 记住的源只在「不比别的最好的差」时才提到最前。
        // 否则一路早先碰巧能播的 480P 会永远压着 1080P，换台越多越糊。
        val best = channel.sources.maxOf { M3uParser.qualityOf(it) }
        if (M3uParser.qualityOf(remembered) < best) return channel.sources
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
        binding.previewLogo.isVisible = true
        binding.previewStatus.isVisible = true
        binding.previewStatus.setText(R.string.live_preview_failed)
    }

    private fun clearPreview() {
        releasePreview()
        previewKey = null
        binding.previewName.text = ""
        binding.previewIndex.text = ""
        // 没有台在播时信息卡整块收掉：留一个空框比没有更让人以为界面坏了
        binding.infoCard.isVisible = false
        binding.previewStatus.isVisible = false
        binding.previewLogo.isVisible = false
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
        binding.previewPlayer.player = null
    }

    private fun currentPreviewChannel(): LiveChannel? =
        previewKey?.let { key -> allChannels.firstOrNull { it.key == key } }

    private fun bindPreviewLogo(channel: LiveChannel) {
        val logo = channel.logo
        if (logo.isNullOrBlank()) {
            Glide.with(binding.previewLogo).clear(binding.previewLogo)
            binding.previewLogo.setImageResource(R.drawable.ic_live)
            return
        }
        val cache = ServiceLocator.logos
        val local = cache.cached(logo)
        if (local == null) cache.prefetch(listOf(logo))
        Glide.with(binding.previewLogo)
            .load(local ?: logo)
            .fitCenter()
            .override(360, 360)
            .dontAnimate()
            .diskCacheStrategy(DiskCacheStrategy.ALL)
            .error(R.drawable.ic_live)
            .into(binding.previewLogo)
    }

    // ---------- 焦点导航 ----------

    /** 把焦点放到当前预览行（没有预览时放第一行） */
    private fun focusCurrentRow(retries: Int = 0, force: Boolean = false) {
        // 列表空时不动焦点：这时候去 requestFocus 会落到 rail 的第一项上，
        // 反而把「我的收藏为空」的分组又切回「全部」
        if (rows.isEmpty()) return
        val position = rows.indexOfFirst { it.channel.key == previewKey }.takeIf { it >= 0 } ?: 0
        focusListPosition(position, retries, force)
    }

    /** 把焦点放到指定频道行，并保证它可见 */
    private fun focusRow(key: String, retries: Int = 0, force: Boolean = false) {
        val position = rows.indexOfFirst { it.channel.key == key }.takeIf { it >= 0 } ?: return
        focusListPosition(position, retries, force)
    }

    /**
     * 把焦点放到列表第 [position] 行。
     *
     * [ListAdapter.submitList] 的 diff 是异步的：刚拉完频道就 requestFocus 时，
     * 列表里还没有子 View，`findViewByPosition` 返回 null，焦点会悬空 ——
     * 遥控器上表现为「方向键、OK 全都没反应」，只能退出重进。
     * 这里每 [FOCUS_RETRY_MS] 重试一次，直到行视图真的挂上或者超时。
     *
     * [force] 用于「从播放页回来」：这时框架刚把焦点还原到旧行，
     * 必须盖掉它，否则高亮和正在播的台对不上。
     */
    private fun focusListPosition(position: Int, retries: Int, force: Boolean) {
        val manager = binding.list.layoutManager as? LinearLayoutManager ?: return
        // 用 scrollToPosition 而不是 WithOffset：已在屏幕里的行不该被顶到最上面
        manager.scrollToPosition(position)
        binding.list.post {
            val view = manager.findViewByPosition(position)
            when {
                view == null -> if (retries < FOCUS_RETRY_MAX) {
                    binding.list.postDelayed(
                        { focusListPosition(position, retries + 1, force) },
                        FOCUS_RETRY_MS
                    )
                }
                // 焦点已经被用户放到别处（比如左栏各分组）就别抢回来
                !force && (binding.list.findFocus() != null || binding.rail.findFocus() != null) -> Unit
                else -> view.requestFocus()
            }
        }
    }

    /**
     * 焦点交给左栏当前分组。
     *
     * 先 [LinearLayoutManager.scrollToPositionWithOffset] 再找 View：
     * 分组可能有二十来个，当前分组滚出屏幕时 findViewByPosition 会返回 null，
     * 不先滚一下就没法把焦点放上去。
     */
    private fun focusRail() {
        val manager = binding.rail.layoutManager as? LinearLayoutManager ?: return
        val position = railAdapter.currentList.indexOfFirst { it.key == selectedKey }
            .takeIf { it >= 0 } ?: 0
        manager.scrollToPositionWithOffset(position, 0)
        binding.rail.post { manager.findViewByPosition(position)?.requestFocus() }
    }

    // ---------- 数字键跳台 ----------

    private val jumpCommit = Runnable { commitJump() }

    /**
     * 数字键跳台。
     *
     * 用的是列表里显示的全局序号（合并镜像后的顺序）：几百个台靠上下键滚过去，
     * 想回第 12 台就要按几十下，数字直达是遥控器上最省事的一条路。
     */
    private fun pushJumpDigit(digit: Int) {
        // 台号从 1 开始，头一位 0 没有意义；满三位再按就从这一位重新开始
        if (jumpInput.isEmpty() && digit == 0) return
        if (jumpInput.length >= 3) jumpInput = ""
        jumpInput += digit.toString()

        previewHandler.removeCallbacks(jumpCommit)
        binding.previewStatus.isVisible = true
        binding.previewStatus.text = getString(R.string.live_jump_input, jumpInput)
        previewHandler.postDelayed(jumpCommit, JUMP_IDLE_MS)
    }

    private fun commitJump() {
        val raw = jumpInput
        jumpInput = ""
        val number = raw.toIntOrNull() ?: return
        val channel = allChannels.getOrNull(number - 1)
        if (channel == null) {
            Toast.makeText(this, getString(R.string.live_jump_none, raw), Toast.LENGTH_SHORT).show()
            if (!previewReady) binding.previewStatus.isVisible = false
            return
        }
        // 当前分组里没有这个台就切回「全部」，否则列表里根本找不到它
        if (rows.none { it.channel.key == channel.key } && selectedKey != LiveEntry.KEY_ALL) {
            select(LiveEntry.KEY_ALL)
        }
        focusRow(channel.key, force = true)
        previewLater(channel, force = true)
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
        // 预览已经把这一路跑通了：提到最前交给播放页，省掉再一次探测。
        // 那一次探测最长 900ms，按 OK 之后就是这段时间的黑屏等待。
        val playing = previewUrl?.takeIf {
            channel.key == previewKey && previewReady && it in channel.sources
        }
        val ordered = if (playing != null) {
            listOf(playing) + sourcesFor(channel).filterNot { it == playing }
        } else {
            sourcesFor(channel)
        }
        val list = rows.map { row ->
            row.channel.copy(
                sources = if (row.channel.key == channel.key) ordered else sourcesFor(row.channel)
            )
        }
        val index = list.indexOfFirst { it.key == channel.key }.coerceAtLeast(0)
        if (list.isNotEmpty()) {
            // 分组名一起带过去：全屏浮层的标题要显示它是从哪个分组里挑的
            val group = entries.firstOrNull { it.key == selectedKey }?.label.orEmpty()
            LiveQueue.set(list, index, group)
        }
        returningFromPlayback = true

        listAdapter.setPlaying(channel.key)

        val intent = Intent(this, PlayerActivity::class.java)
            .putExtra(PlayerActivity.EXTRA_LIVE_URL, ordered.firstOrNull() ?: channel.url)
            .putExtra(PlayerActivity.EXTRA_LIVE_TITLE, channel.name)
            // 首源已在预览里出过画面：播放页可以直接 prepare，不必再探一遍
            .putExtra(PlayerActivity.EXTRA_LIVE_TRUSTED, playing != null)
        // 同一个台的镜像一起带过去：一个源放不出来，播放页自己换下一个，
        // 不需要退回列表让孩子再点一次（聚合源里第一个镜像经常是死的）
        if (ordered.size > 1) {
            intent.putStringArrayListExtra(
                PlayerActivity.EXTRA_LIVE_SOURCES,
                ArrayList(ordered)
            )
        }
        startActivity(intent)
    }

    /**
     * 空态与左栏互斥。
     *
     * 没有频道时左栏（360 宽的面板）还在，就是一条空着的深色浮层；
     * 空文案还只能挤在这一列里，像布局没加载完。空的时候整块收起来。
     */
    /**
     * 空态。
     *
     * 分两种情形：
     * - 整份源都没有频道（[entries] 为空，没配置/解析失败）：浮层一起收掉，整屏给文案；
     * - 只是当前分组没有台（比如收藏夹空着）：**分组栏必须留着** ——
     *   否则浮层一藏，焦点跟着列表一起没了，用户被卡在空分组里，
     *   除了退出页面没有别的路可走。
     */
    private fun setEmptyVisible(show: Boolean) {
        binding.empty.isVisible = show
        binding.panel.isVisible = !show || entries.isNotEmpty()
        // 面板是一整块，列表单独收：分组胶囊要留着给空分组当出口
        binding.list.isVisible = !show
        binding.infoCard.isVisible = !show
        // 空分组要留着分组栏，那它必须是看得见、能按键的：把淡出状态一起复位
        if (show && entries.isNotEmpty()) {
            previewHandler.removeCallbacks(panelIdle)
            binding.panel.animate().cancel()
            binding.panel.alpha = 1f
            panelDimmed = false
        }
    }

    private fun showEmpty(message: String) {
        loaded = false
        entries = emptyList()
        rows = emptyList()
        listAdapter.submitList(emptyList())
        railAdapter.submitList(emptyList())
        binding.empty.text = message
        setEmptyVisible(true)
        clearPreview()
    }

    // ---------- 生命周期 ----------

    override fun onResume() {
        super.onResume()

        // 回到页面时浮层必须可见：从播放页回来时它可能还是淡出状态，
        // 焦点还在里面，看不见就成"遥控器失灵"了
        binding.panel.animate().cancel()
        binding.panel.alpha = 1f
        binding.infoCard.animate().cancel()
        binding.infoCard.alpha = 1f
        panelDimmed = false

        // 顶栏时钟：进页面立刻显示当前时间，之后每分钟刷一次
        previewHandler.removeCallbacks(clockTick)
        clockTick.run()

        if (!loaded || rows.isEmpty()) return

        // 从全屏播放回来：队列里的台可能已经被上下键换过了，跟上
        val current = LiveQueue.current()?.takeIf { c -> rows.any { it.channel.key == c.key } }
        val target = current ?: previewKey?.let { key -> rows.firstOrNull { it.channel.key == key }?.channel }
            ?: rows.firstOrNull()?.channel ?: return

        if (preview == null || target.key != previewKey) {
            listAdapter.setPlaying(target.key)
            previewLater(target, force = true)
            scrollToKey(target.key)
        } else {
            runCatching { preview?.play() }
        }

        // 在播放页里换过台：回来时焦点要落在新的那一行，否则高亮还在旧台上，
        // 和右边正在播的画面不是一个台
        if (returningFromPlayback) {
            returningFromPlayback = false
            pendingFocusKey = target.key
            swallowBackUpAt = SystemClock.uptimeMillis() + 800
            // 窗口已经在前台时不会再收到 onWindowFocusChanged，先试一次；
            // 被框架还原的旧焦点盖掉的话，由 onWindowFocusChanged 补上
            binding.list.post { focusRow(target.key, force = true) }
            binding.list.postDelayed({ pendingFocusKey = null }, 800)
        }

        // 重新开始 8 秒倒计时
        armPanelIdle()
    }

    override fun onPause() {
        super.onPause()
        // 进全屏播放前先停声：两路声音叠在一起会听到重影
        runCatching { preview?.pause() }
        previewHandler.removeCallbacks(panelIdle)
        previewHandler.removeCallbacks(clockTick)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        // 窗口真正拿回焦点后，框架已经把手里的焦点还给旧行（进入播放页之前的那一行），
        // 这时才能把它稳稳地挪到新台那一行
        val key = pendingFocusKey ?: return
        pendingFocusKey = null
        focusRow(key, force = true)
    }

    override fun onStop() {
        super.onStop()
        // 页面不可见就放掉解码器：这台电视可用内存本来就只有 400MB 上下，
        // 预览和全屏播放同时占解码器，切换时会明显卡一下
        releasePreview()
    }

    private fun scrollToKey(key: String) {
        val position = rows.indexOfFirst { it.channel.key == key }
        if (position < 0) return
        (binding.list.layoutManager as? LinearLayoutManager)?.scrollToPosition(position)
    }

    // ---------- 浮层自动淡出（PS05-08） ----------

    /**
     * 静置 8 秒后把左侧浮层淡出。
     *
     * 只改 alpha，不改 visibility：浮层里那一行还拿着焦点，一旦 INVISIBLE，
     * 框架会把焦点清掉，之后连"按一下唤醒"都接不到。alpha=0 时焦点还在，
     * 但第一下按键被 [dispatchKeyEvent] 截住只做唤醒，不会顺手换台。
     */
    private fun armPanelIdle() {
        previewHandler.removeCallbacks(panelIdle)
        if (rows.isNotEmpty()) previewHandler.postDelayed(panelIdle, PANEL_IDLE_MS)
    }

    private fun dimPanel() {
        if (panelDimmed || isFinishing) return
        panelDimmed = true
        binding.panel.animate().cancel()
        binding.panel.animate().alpha(0f).setDuration(PANEL_FADE_OUT_MS).start()
        // 信息卡也是浮层：一起收，画面才干净。它不拿焦点，藏起来不会影响按键
        binding.infoCard.animate().cancel()
        binding.infoCard.animate().alpha(0f).setDuration(PANEL_FADE_OUT_MS).start()
    }

    private fun wakePanel() {
        previewHandler.removeCallbacks(panelIdle)
        if (panelDimmed) {
            panelDimmed = false
            binding.panel.animate().cancel()
            binding.panel.animate().alpha(1f).setDuration(PANEL_FADE_IN_MS).start()
            binding.infoCard.animate().cancel()
            binding.infoCard.animate().alpha(1f).setDuration(PANEL_FADE_IN_MS).start()
        }
        armPanelIdle()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 播放页是「down 就退出」的：那次按键的 up 会落到刚恢复的这里，
        // 不挡掉的话直播页会跟着一起退出，用户直接从直播摔回首页
        if (event.keyCode == KeyEvent.KEYCODE_BACK &&
            event.action == KeyEvent.ACTION_UP &&
            SystemClock.uptimeMillis() < swallowBackUpAt
        ) {
            swallowBackUpAt = 0L
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN) {
            // 浮层淡出后，唤醒和动作一起做：以前第一下只负责叫醒浮层，
            // 想换台得先按一下「空键」再按一下——淡出本来是为了画面干净，
            // 不该让每次回来都多一次按键。
            if (panelDimmed) wakePanel() else armPanelIdle()

            // 数字键直达台号：几百个台靠上下滚太慢，这是遥控器上最省事的跳转
            if (event.keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
                if (event.repeatCount == 0) pushJumpDigit(event.keyCode - KeyEvent.KEYCODE_0)
                return true
            }

            when (event.keyCode) {
                // MENU 刷新：家长改完配置最顺手的动作
                KeyEvent.KEYCODE_MENU -> {
                    load(force = true)
                    return true
                }

                // 分组栏上按 OK = 直接进列表。以前只有「→ 走到最后一枚胶囊」才能进，
                // 14 个分组意味着最多要按 14 次右键，这条路径是整页最烦的地方
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (binding.rail.hasFocus()) {
                        focusCurrentRow(force = true)
                        return true
                    }
                }

                // 分组是一行横向胶囊：右键先在胶囊之间走，走到最后一枚才跳进列表。
                // （以前分组是竖栏，右键一律转列表；改横排后那样会把相邻分组挡住）
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (binding.rail.hasFocus() && isOnLastGroup()) {
                        // 显式转移：这时候分组栏还拿着焦点，必须强制落焦，
                        // 否则会被「别抢用户焦点」的保护逻辑挡掉
                        focusCurrentRow(force = true)
                        return true
                    }
                }

                // 分组 → 列表：分组栏下面紧挨着频道列表，但横向 RecyclerView
                // 自己的 focusSearch(DOWN) 找不到下方的兄弟节点，这里替它转一次
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (binding.rail.hasFocus()) {
                        focusCurrentRow(force = true)
                        return true
                    }
                }

                // 频道列表 → 左栏。列表行左边没有可聚焦的东西，
                // 不拦的话按键会一路甩给系统（有些固件上会直接推出应用）
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (!binding.rail.hasFocus()) {
                        focusRail()
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        previewHandler.removeCallbacksAndMessages(null)
        releasePreview()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "KidsTV"

        /** 焦点停下多久才起播：上下键连按时不为一堆台反复 prepare */
        const val PREVIEW_DEBOUNCE_MS = 320L

        /** 数字键跳台：停手这么久才认为输入结束（再久就成了等，再短会切断两位数） */
        const val JUMP_IDLE_MS = 1_200L

        /** 左侧浮层静置多久淡出（PS05-08） */
        const val PANEL_IDLE_MS = 8_000L
        const val PANEL_FADE_OUT_MS = 400L
        const val PANEL_FADE_IN_MS = 160L

        /** 顶栏时钟刷新间隔：只显示到分钟，20 秒一次足够，也不会错过整分 */
        const val CLOCK_TICK_MS = 20_000L

        /** 分组渐隐：测量没成型时重试的上限与间隔（5 × 120ms 足够等 diff 交付） */
        const val FADE_RETRY_MAX = 5
        const val FADE_RETRY_MS = 120L

        /** 预览起播看门狗：这个时间还没画面就换下一路源 */
        const val PREVIEW_TIMEOUT_MS = 9_000L

        /** 预览最多试几路镜像：再往下试只会让人以为页面卡住 */
        const val MAX_PREVIEW_TRIES = 6

        /** 列表行还没挂上时，焦点请求的重试间隔与次数（约 2.4 秒封顶） */
        const val FOCUS_RETRY_MS = 60L
        const val FOCUS_RETRY_MAX = 40

        /** 和 SettingsStore 里一致的「台名 / 地址」分隔符 */
        const val GOOD_SOURCE_SEP = '\u0000'

        /** 和播放页保持一致的 UA：部分源会校验 */
        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 9) AppleWebKit/537.36 (KHTML, like Gecko) KidsTV/1.4"
    }
}
