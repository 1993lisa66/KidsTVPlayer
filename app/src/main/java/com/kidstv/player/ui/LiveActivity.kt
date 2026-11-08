package com.kidstv.player.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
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
import com.kidstv.player.databinding.ActivityLiveBinding
import com.kidstv.player.web.LanServer
import kotlinx.coroutines.launch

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
class LiveActivity : AppCompatActivity() {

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
                    binding.previewStatus.isVisible = false
                    binding.previewLogo.isVisible = false
                }

                Player.STATE_BUFFERING -> if (!previewReady) {
                    binding.previewStatus.isVisible = true
                    binding.previewStatus.setText(R.string.live_preview_connecting)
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
        binding = ActivityLiveBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.rail.layoutManager = LinearLayoutManager(this)
        binding.rail.adapter = railAdapter
        binding.rail.itemAnimator = null

        binding.list.layoutManager = LinearLayoutManager(this)
        binding.list.adapter = listAdapter
        binding.list.itemAnimator = null

        // 预览窗不接受焦点：OK 键永远落在频道行上（否则会先"跳进"播放器）
        binding.previewPlayer.isFocusable = false
        binding.previewPlayer.isClickable = false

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
        binding.empty.isVisible = rows.isEmpty()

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
                binding.empty.setText(
                    if (entry.key == LiveEntry.KEY_FAVORITE) R.string.live_favorite_empty
                    else R.string.live_empty
                )
                binding.empty.isVisible = true
                clearPreview()
                // 右边空着会像"坏了"：给一句说明，画面区保持安静
                binding.previewStatus.setText(R.string.live_preview_empty)
                binding.previewStatus.isVisible = true
            } else {
                binding.empty.isVisible = false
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

        binding.previewName.text = channel.name
        val number = numbers[channel.key] ?: 0
        binding.previewIndex.text = getString(R.string.live_channel_position, number, allChannels.size)
        bindPreviewLogo(channel)

        // 台标一直在，画面出来才藏：起播这一两秒先给个看着像样的东西
        binding.previewLogo.isVisible = true
        binding.previewStatus.isVisible = true
        binding.previewStatus.setText(R.string.live_preview_connecting)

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
    private fun focusCurrentRow() {
        // 列表空时不动焦点：这时候去 requestFocus 会落到 rail 的第一项上，
        // 反而把「我的收藏为空」的分组又切回「全部」
        if (rows.isEmpty()) return
        val manager = binding.list.layoutManager as? LinearLayoutManager ?: return
        val position = rows.indexOfFirst { it.channel.key == previewKey }.takeIf { it >= 0 } ?: 0
        // 用 scrollToPosition 而不是 WithOffset：已在屏幕里的行不该被顶到最上面
        manager.scrollToPosition(position)
        binding.list.post { manager.findViewByPosition(position)?.requestFocus() }
    }

    /** 把焦点放到指定频道行，并保证它可见 */
    private fun focusRow(key: String) {
        val manager = binding.list.layoutManager as? LinearLayoutManager ?: return
        val position = rows.indexOfFirst { it.channel.key == key }.takeIf { it >= 0 } ?: return
        manager.scrollToPosition(position)
        binding.list.post { manager.findViewByPosition(position)?.requestFocus() }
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

    private fun showEmpty(message: String) {
        loaded = false
        entries = emptyList()
        rows = emptyList()
        listAdapter.submitList(emptyList())
        railAdapter.submitList(emptyList())
        binding.empty.text = message
        binding.empty.isVisible = true
        clearPreview()
    }

    // ---------- 生命周期 ----------

    override fun onResume() {
        super.onResume()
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
            binding.list.post { focusRow(target.key) }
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

    private fun scrollToKey(key: String) {
        val position = rows.indexOfFirst { it.channel.key == key }
        if (position < 0) return
        (binding.list.layoutManager as? LinearLayoutManager)?.scrollToPosition(position)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                // MENU 刷新：家长改完配置最顺手的动作
                KeyEvent.KEYCODE_MENU -> {
                    load(force = true)
                    return true
                }

                // 左栏 → 频道列表。RecyclerView 自己不知道该往哪走，这里替它决定
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (binding.rail.hasFocus()) {
                        focusCurrentRow()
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
}
