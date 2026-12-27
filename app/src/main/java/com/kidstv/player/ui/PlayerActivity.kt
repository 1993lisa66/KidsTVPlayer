package com.kidstv.player.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.kidstv.player.R
import com.kidstv.player.core.ServiceLocator
import com.kidstv.player.data.live.LiveChannel
import com.kidstv.player.data.live.LiveQueue
import com.kidstv.player.data.live.LiveSourceProbe
import com.kidstv.player.data.source.RemotePath
import com.kidstv.player.data.db.MediaItemEntity
import com.kidstv.player.databinding.ActivityPlayerBinding
import com.kidstv.player.player.VlcEngine
import com.kidstv.player.util.Formats
import com.kidstv.player.util.NaturalOrder
import com.kidstv.player.watch.RestReason
import com.kidstv.player.watch.WatchController
import com.kidstv.player.watch.WatchTimerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 播放页：Media3 播放 + 计时服务联动 + 进度记忆。
 * 休息时释放解码器（省内存），解锁后从原位置续播。
 */
class PlayerActivity : BaseActivity() {

    private lateinit var binding: ActivityPlayerBinding
    private var player: ExoPlayer? = null

    /**
     * 兜底内核。只在 ExoPlayer 报错后创建，之后这一集都用它播
     * （VLC 的软解器已经起来了，来回切内核只会重复失败）。
     */
    private var vlc: VlcEngine? = null

    /** 本集是否已经切到 VLC：切过就不再给 Exo 机会 */
    private var fellBack = false

    /** 当前正在播的地址：兜底重播要用同一个 uri */
    private var lastUri: Uri? = null

    /** VLC 侧是否已经播到结尾（它的 time 在 ENDED 后不可靠） */
    private var vlcEnded = false

    /** VLC 的暂停状态：它的 pause 是异步的，读 isPlaying 会拿到旧值 */
    private var vlcPaused = false

    private var item: MediaItemEntity? = null
    /** 所属合集名：顶栏大字用它，单集名降到副标题（稿面「星空小剧场 / 第 3 集 · 出发吧」） */
    private var collectionTitle: String? = null

    /**
     * 「网盘」浏览点播带进来的远端路径（没有媒体库记录的那种）。
     *
     * 媒体库里的网盘条目走另一条：`item.filePath` 带 `alist://` 前缀，由 [remotePathOf] 统一解析。
     * 两者的差别只有「有没有 id」——有 id 才能存播放进度、进历史；浏览点播仍在会话内记忆。
     */
    private var directPath: String? = null

    /**
     * 直播模式。
     *
     * 直播与点播的差别全在这一对字段上：有值就说明这次不是播文件，
     * 那么「续播位置 / 进度写库 / 自动连播 / 片尾判定」全部不适用 ——
     * 时长是无限的，看完就是断流。断流时按 [MAX_LIVE_RETRIES] 重连，
     * 单个源试完就换下一个镜像（[liveSources]），全都试过再交给 libVLC 兜底。
     */
    private var liveUrl: String? = null
    private var liveTitle: String? = null
    private var liveRetries = 0

    /**
     * 同一个频道的全部镜像地址，以及当前在试第几个。
     *
     * 聚合源里 CCTV1 这种台常挂着十几个地址，第一个多半是死的。
     * 有了这份列表，孩子点一次就能等到画面出来，而不是被弹回列表自己一个个试。
     */
    private var liveSources: List<String> = emptyList()
    private var liveIndex = 0

    /**
     * 首源可信：列表页的预览已经把它放出来了，进来可以直接 prepare。
     *
     * 只对「进来这一下」有效，后续换台照旧探测（换台时源变了，没有可信依据）。
     */
    private var liveTrusted = false

    /** 全屏时按 OK 呼出的频道浮层是否正在显示 */
    private var panelShown = false

    /** 每次换台自增：并发探测回来时用它判断这次结果是不是已经过期了 */
    private var switchToken = 0

    // ---------- 预加载（只在直播下用） ----------

    /**
     * 后台预加载的播放器。
     *
     * 换台慢的根子不在「换」，在「从零建一个播放器再等切片」：建实例、DNS、TLS、
     * 拉 m3u8、等第一个 ts，全都挤在按下键之后的那一两秒里。所以提前把「下一个台」
     * 在后台拉起来，用户真按下去时只是把画面从这个播放器交接到另一个。
     *
     * 预加载实例不出画面：视频轨显式禁用，只拉数据不抢硬解器（这台电视只有 1.5G 内存）。
     * 一旦预加载失败就记一次，连续失败说明这台机器扛不住双实例，[preloadOff] 兜底关掉，
     * 行为退回「按了再建」——慢一点，但不会因为预加载把正播的那个挤掉。
     */
    private var prePlayer: ExoPlayer? = null

    /** 预加载的是哪个台（[LiveChannel.key]），交接时靠它确认「你要的正是我备好的」 */
    private var preKey: String? = null
    private var preUrl: String? = null

    /** 预加载已到 STATE_READY：切片到位，可以交接 */
    private var preReady = false

    /** 探测还在路上：同一个台别重复发起 */
    private var preloading = false
    private var preloadFailures = 0
    private var preloadOff = false

    private val warmUpRunnable = Runnable { warmUpNeighbor() }

    private val panelAdapter = LiveChannelAdapter(
        onPlay = { channel ->
            hideChannelPanel()
            playFromPanel(channel)
        },
        onToggleFavorite = {},
        // 高亮扫过的台就顺手在后台备起来：停在哪一行按 OK，那个台往往已经就绪了
        onPreview = { channel -> warmUp(channel) }
    )

    /**
     * 自动连播所属的合集。0 表示不连播（Alist 浏览点播）。
     *
     * 播完一集接着播下一集是这个场景的默认期待：孩子看的是连续剧集，
     * 播完一集就被踢回列表、让他自己再找下一集，体验很差。
     */
    private var collectionId = 0L

    /**
     * 网盘浏览点播的顺序队列：当前目录内全部视频，按浏览页显示顺序排列。
     * 这条链路没有媒体库 / collectionId，靠这份队列实现播完自动接下一集。
     */
    private var remotePlaylist: List<String> = emptyList()
    private var remoteIndex = -1

    /** 网盘直连点播的片名（没有媒体库记录，顶栏与连播提示用它） */
    private var remoteTitle: String? = null

    /** 切换集数时防止 STATE_ENDED 重复触发（重建播放器期间还会再回调一次） */
    private var switching = false

    /** 连播提示：等画面出来（STATE_READY）再显示，起播阶段会被清掉 */
    private var pendingNextTitle: String? = null

    /**
     * 上面那句文案的模板。原来写死「下一集」，按上键切到上一集时也说「下一集」，
     * 孩子会以为按反了 —— 按方向传不同模板。
     */
    private var pendingNextLabelRes: Int = R.string.player_next_episode

    private var savedPosition = 0L
    private var progressJob: Job? = null
    private var wasResting = false

    /** 远端直链重试只做一次，避免 403 死循环反复 prepare */
    private var remoteRetried = false

    /**
     * 这一集要带给播放器的 HTTP 头。
     *
     * 本地文件是空 Map；Alist 的直链自带签名也不需要头；
     * WebDAV 必须带 `Authorization: Basic xxx`，否则 ExoPlayer 一 prepare 就 401。
     * VLC 走自己的网络层拿不到 header，凭证改由 [vlcUri] 带在 URL 里。
     */
    private var httpHeaders: Map<String, String> = emptyMap()

    /** libVLC 兜底用的地址：WebDAV 时 URL 里带 userinfo，本地文件时为空 */
    private var vlcUri: Uri? = null

    /** 播放速度档位：慢放 + 常速 + 加速 */
    private var speedIndex = DEFAULT_SPEED_INDEX
    private val speed: Float get() = SPEEDS[speedIndex]

    private val osdHandler = Handler(Looper.getMainLooper())
    private val hideOsd = Runnable {
        binding.osd.isVisible = false
        binding.speedBadge.isVisible = speed != 1f
    }

    // ---------- 顶部条状态（PS-04） ----------

    /** 顶部返回条 + 压暗层是否展开；两者永远同显同隐（底部控制条已删除） */
    private var controlsVisible = false

    /** 上一次收起的时刻。收起后 [CONTROLS_REST_MS] 内不自动弹出，避免和瞬时提示抢画面 */
    private var controlsHiddenAt = 0L

    private val clockFormat = SimpleDateFormat("HH:mm", Locale.getDefault())

    private val hideControlsRunnable = Runnable { collapseControls() }

    /** 顶部条展开期间每 500ms 刷一次时钟（进度条随控制条一起删了） */
    private val progressTick = object : Runnable {
        override fun run() {
            if (!controlsVisible) return
            binding.playerClock.text = clockFormat.format(Date())
            osdHandler.postDelayed(this, CLOCK_TICK_MS)
        }
    }

    /**
     * 直播起播看门狗。
     *
     * 免费源最常见的坏法不是报错，而是「连上了、一直转圈」：TCP 通了、切片永远不来。
     * 这种情况 ExoPlayer 不会回调 onPlayerError，孩子只能对着黑屏干等 ——
     * 所以起播后 [LIVE_START_TIMEOUT_MS] 还没出画面，就当作这个源不行，直接换源。
     */
    private val liveWatchdog = Runnable {
        if (isFinishing || isDestroyed || liveUrl == null) return@Runnable
        Log.w(TAG, "直播起播 ${LIVE_START_TIMEOUT_MS}ms 未出画面，放弃这个源")
        // 起播阶段不重试同一个源：它连切片都拿不到，再等一遍只是让孩子多盯一次黑屏
        if (switchToNextSource()) return@Runnable
        liveRetries = retryBudget()
        reconnectLive()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // 频道浮层：和直播页同一个 adapter，行样式一致
        binding.panelList.layoutManager = LinearLayoutManager(this)
        binding.panelList.adapter = panelAdapter
        binding.panelList.itemAnimator = null

        // 返回条：展开时按一下收起，再按才退出（触摸热区；遥控器走返回键）
        binding.btnBack.setOnClickListener { collapseControls() }

        val mediaId = intent.getLongExtra(EXTRA_MEDIA_ID, 0L)
        // Alist 浏览点播：没有 mediaId，直接给远端路径
        val remotePath = intent.getStringExtra(EXTRA_REMOTE_PATH)?.takeIf { it.isNotBlank() }
        // 直播：优先收整份镜像列表；老调用方只给单个地址时，就当成只有一个源
        liveSources = intent.getStringArrayListExtra(EXTRA_LIVE_SOURCES)
            ?.filter { it.isNotBlank() }
            .orEmpty()
            .ifEmpty {
                listOfNotNull(intent.getStringExtra(EXTRA_LIVE_URL)?.takeIf { it.isNotBlank() })
            }
        liveIndex = 0
        liveUrl = liveSources.firstOrNull()
        liveTitle = intent.getStringExtra(EXTRA_LIVE_TITLE)
        liveTrusted = intent.getBooleanExtra(EXTRA_LIVE_TRUSTED, false)
        if (mediaId == 0L && remotePath == null && liveUrl == null) {
            finish()
            return
        }

        lifecycleScope.launch {
            val settings = ServiceLocator.settings
            val counters = settings.rolloverIfNeeded()
            val config = settings.config()
            WatchController.applyConfig(config, counters)

            val media = if (mediaId != 0L) ServiceLocator.repository.media(mediaId) else null
            if (mediaId != 0L && media == null) {
                finish()
                return@launch
            }
            item = media
            collectionTitle = media?.collectionId?.let {
                // 分季剧取剧名：库里存的是季目录名（「第1季」），单看它认不出是哪部剧
                ServiceLocator.repository.collection(it)?.displayTitle
            }
            directPath = remotePath
            remoteTitle = remotePath?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            remotePlaylist = intent.getStringArrayListExtra(EXTRA_REMOTE_PLAYLIST).orEmpty()
            remoteIndex = intent.getIntExtra(EXTRA_REMOTE_INDEX, -1)
            savedPosition = resumePositionOf(media)

            // 直播：没有进度概念，休息判定与计时照旧（孩子的时长额度对直播一样管用）
            val live = liveUrl
            if (live != null) {
                val liveRest = WatchController.state.value.restReason
                if (liveRest != null) {
                    launchRest(liveRest)
                    return@launch
                }
                startWatchService()
                startLive(live)
                observeRestState()
                return@launch
            }
            // 合集页会显式带着 id 过来；从首页「继续观看」进来时没有，
            // 就回落到这一集自己所属的合集，两种入口都能连播。
            collectionId = intent.getLongExtra(EXTRA_COLLECTION_ID, 0L)
                .takeIf { it != 0L } ?: media?.collectionId ?: 0L

            // 已处于休息状态时不再起播，直接回到遮罩
            val activeRest = WatchController.state.value.restReason
            if (activeRest != null) {
                launchRest(activeRest)
                return@launch
            }

            startWatchService()
            playFrom(savedPosition)
            showKeysHintOnce()
            observeRestState()
            startProgressSaver()
        }
    }

    /**
     * 本次该从哪开始播。
     *
     * 库里的 positionMs 是上次退出时写进去的，可能正好是片尾：老版本在 STATE_ENDED 里
     * 直接把 `currentPosition` 存了库，而那一刻它等于 duration。拿这个位置去
     * `setMediaItem(mediaItem, startPosition)`，ExoPlayer 会直接落到结尾、立刻回调
     * STATE_ENDED，界面一闪就退回列表——表现就是「看过的视频再也打不开」。
     * 所以片尾位置一律折回开头。
     */
    private fun resumePositionOf(media: MediaItemEntity?): Long {
        val position = media?.positionMs ?: 0L
        if (position <= 0L) return 0L
        val duration = media?.durationMs ?: 0L
        if (duration > 0L && position >= duration - TAIL_GUARD_MS) return 0L
        return position
    }

    /**
     * 写库 / 续播前的位置归一：落在片尾（或已经结束）就记 0。
     * 只有「真的还能接着看」的位置才值得保存，否则下次起播又会撞上同一个问题。
     */
    private fun normalizePosition(rawPosition: Long): Long {
        if (isEndedNow()) return 0L
        val position = rawPosition.coerceAtLeast(0L)
        val duration = durationNow()
        if (duration > 0L && position >= duration - TAIL_GUARD_MS) return 0L
        return position
    }

    private fun startWatchService() {
        WatchTimerService.start(this)
        WatchController.setPlaying(true)
    }

    /**
     * 当前这一集在网盘里的路径；null 表示本地文件。
     *
     * 两个来源合并到这里：
     *   - 「网盘」浏览点播：没有媒体库记录，路径直接通过 Intent 带进来（[directPath]）；
     *   - 媒体库里的网盘条目：`filePath` 带 `alist://` 前缀，剥掉前缀就是服务端内路径。
     *
     * 两者后续流程完全一致：现取播放地址 → 交给 ExoPlayer / VLC。
     * 区别只在媒体库条目有 id，能存播放进度、能进历史。
     */
    private fun remotePathOf(): String? =
        directPath ?: item?.filePath
            ?.takeIf { RemotePath.isRemote(it) }
            ?.let { RemotePath.decode(it) }

    /**
     * 这一集还能不能播。本地看文件在不在，网盘条目在库里的 online 状态已经说明了，
     * 真取不到地址时播放页会自己报错，不必在这里逐个探一遍网络。
     */
    private fun available(media: MediaItemEntity): Boolean =
        RemotePath.isRemote(media.filePath) || File(media.filePath).exists()

    /**
     * 起播。本地文件直接给 File；网盘必须先换带签名的直链，
     * 那是网络往返，不能放在主线程，所以远端分支走协程。
     */
    private fun playFrom(positionMs: Long) {
        remoteRetried = false
        releasePlayer()
        binding.error.isVisible = false

        // 直播：休息解锁后回到这里，直播没法「续播」，重连当前这一路即可
        liveUrl?.let { url ->
            startLive(url)
            return
        }

        if (remotePathOf() != null) {
            lifecycleScope.launch { playRemote(positionMs) }
            return
        }

        // 本地文件：上一集若是网盘条目，残留的鉴权头会让某些服务端行为异常，
        // 这里显式清掉，保证「本地播放不带任何头」
        httpHeaders = emptyMap()
        vlcUri = null

        val media = item ?: return
        val file = File(media.filePath)
        if (!file.exists()) {
            showError("文件不存在，请检查 U 盘是否插好")
            return
        }

        val uri = Uri.fromFile(file)
        // 本集已经确认过 Exo 播不了，直接走 VLC，别再让它失败一次耽误十几秒
        if (fellBack) startVlc(uri, positionMs) else startPlayer(uri, positionMs)
    }

    /**
     * 远端起播。
     *
     * 地址可能是 Alist 的签名直链（带 sign、会过期），也可能是 WebDAV 的文件 URL
     * （本身不过期，但需要 Basic Auth 头）—— 差异全在 [StorageSource] 里，
     * 这里只管「现取地址 + 把该带的头带上」。
     *
     * [relogin] 为 true 时强制重新认证，用于播放中途 403（Alist 重启 / token 失效）。
     */
    private suspend fun playRemote(positionMs: Long, relogin: Boolean = false) {
        val path = remotePathOf() ?: return
        binding.error.isVisible = false
        showOsd(getString(R.string.player_connecting), Formats.clock(positionMs), 15_000)

        val url = runCatching {
            val source = ServiceLocator.source()
            if (relogin) source.relogin()
            // 鉴权信息随协议而变：Alist 为空，WebDAV 是 Basic Auth
            httpHeaders = source.authHeaders
            source.playUrl(path)
        }.getOrElse { error ->
            Log.e(TAG, "取播放地址失败「$path」：${error.message}", error)
            osdHandler.removeCallbacks(hideOsd)
            binding.osd.isVisible = false
            showError(error.message ?: "网盘连接失败")
            return
        }

        // 兜底内核要用带凭证的地址，只在这里算一次
        vlcUri = runCatching { Uri.parse(ServiceLocator.source().playerUrl(url)) }.getOrNull()

        Log.i(TAG, "远端起播「$path」url=${url.take(140)}")
        startPlayer(Uri.parse(url), positionMs)
    }

    /** 日志里的画质标签：探测读到的实测高度，读不到就是「未知」 */
    private fun qualityTag(height: Int): String = when {
        height <= 0 -> "未知"
        height >= 2000 -> "4K"
        height >= 1000 -> "1080P"
        height >= 700 -> "720P"
        height >= 400 -> "480P"
        else -> "${height}P"
    }

    /**
     * 直播起播。
     *
     * 不走 [playRemote]：直播地址是订阅里现成的完整 URL，不需要换签名直链，
     * 也没有任何进度要恢复。计时服务在调用方已经拉起，这里的责任只有「把画面放出来」。
     */
    private fun startLive(url: String) {
        binding.error.isVisible = false
        val sources = liveSources.ifEmpty { listOfNotNull(url.takeIf { it.isNotBlank() }) }
        if (sources.isEmpty()) return

        // 列表页的预览已经在放这一路了：直接 prepare。
        // 探测那一步最长 900ms，而用户此刻刚刚按了 OK，等的就是画面。
        if (liveTrusted && sources.firstOrNull() == url) {
            liveTrusted = false
            liveUrl = url
            liveIndex = 0
            Log.i(TAG, "直播间起播「${liveTitle ?: ""}」沿用预览源 url=${url.take(140)}")
            startPlayer(Uri.parse(url), 0L)
            return
        }
        liveTrusted = false

        // 首次起播也走一遍探测：订阅里的第一路常常是死的，
        // 直接 prepare 就要先等一个看门狗才肯换（10 秒黑屏）
        val token = ++switchToken
        lifecycleScope.launch {
            val pick = LiveSourceProbe.best(sources)
            if (token != switchToken || isFinishing || isDestroyed) return@launch
            liveUrl = pick.url
            liveIndex = sources.indexOf(pick.url).coerceAtLeast(0)
            Log.i(TAG, "直播间起播「${liveTitle ?: ""}」实测=${qualityTag(pick.height)} url=${pick.url.take(140)}")
            startPlayer(Uri.parse(pick.url), 0L)
        }
    }

    /**
     * 上下键换台。
     *
     * 频道清单来自 [LiveQueue]（直播页起播时把当前分组的整份列表写进去），
     * 播放器自己并不知道「还有哪些台」—— 重新读一遍 m3u 再解析几百行太贵，
     * 而且上下换台要的是立刻出画面，不能在这一步卡住。
     *
     * 换台是「换一个频道」，不是「换一路镜像」：镜像列表整份换掉，
     * 新台第一个源放不出来时仍会走 [switchToNextSource] 一路试下去。
     */
    private fun switchLiveChannel(delta: Int) {
        if (!LiveQueue.isActive()) {
            showOsd(getString(R.string.live_no_channel), getString(R.string.live_osd_live), 1_800)
            return
        }
        val next = LiveQueue.move(delta) ?: return
        applyChannel(next)
    }

    /**
     * 真正切到某个台。
     *
     * 先把 OSD 打出来再探测：换台这个动作要立刻有反馈，否则按下去像没反应。
     * 探测（[LiveSourceProbe]）只做一件事 —— 在源里的前几路地址中挑一个活的，
     * 免得每次都在死 IP 上先等满一个看门狗。
     */
    private fun applyChannel(channel: LiveChannel) {
        val sources = channel.sources
        if (sources.isEmpty()) return

        val token = ++switchToken
        liveTitle = channel.name
        liveSources = sources
        liveIndex = 0
        liveUrl = sources.first()
        liveRetries = 0
        // 上一个台可能已经切到 libVLC：换台重新给 Exo 一次机会，它更省电
        fellBack = false
        osdHandler.removeCallbacks(liveWatchdog)
        showOsd(
            channel.name,
            getString(R.string.live_switch_hint, LiveQueue.index + 1, LiveQueue.size),
            LIVE_SWITCH_OSD_MS
        )

        // 后台已经把这个台备好了：直接交接，不再探测、不再新建播放器
        if (promotePreloaded(channel)) {
            Log.i(TAG, "换台 → ${channel.name}（${LiveQueue.index + 1}/${LiveQueue.size}）命中预加载")
            return
        }

        Log.i(TAG, "换台 → ${channel.name}（${LiveQueue.index + 1}/${LiveQueue.size}）")
        // 备的是别的台（或者干脆没备成）：留着只会白占一份解码器和带宽
        resetPreload()
        lifecycleScope.launch {
            val pick = LiveSourceProbe.best(sources)
            // 连着换了好几个台：这次的结果已经过期，别把画面抢回来
            if (token != switchToken || isFinishing || isDestroyed) return@launch
            liveUrl = pick.url
            liveIndex = sources.indexOf(pick.url).coerceAtLeast(0)
            Log.i(TAG, "换台选中「${channel.name}」实测=${qualityTag(pick.height)} 第 ${liveIndex + 1}/${sources.size} 路")
            startPlayer(Uri.parse(pick.url), 0L)
            scheduleWarmUp()
        }
    }

    // ---------- 预加载 ----------

    /**
     * 备下一个台。
     *
     * 只在「已经稳定出画面」之后才排这一次：正在起播/重连时再开一个播放器，
     * 只会跟正播的抢带宽和 CPU，反而把当前这一台拖得更慢。
     */
    private fun scheduleWarmUp() {
        if (preloadOff) return
        osdHandler.removeCallbacks(warmUpRunnable)
        osdHandler.postDelayed(warmUpRunnable, WARM_UP_DELAY_MS)
    }

    private fun warmUpNeighbor() {
        // 习惯上是「往下按」：先备下一个台；下个台就是当前台（只有一个台）时备上一个
        val next = LiveQueue.peek(1) ?: return
        warmUp(next)
    }

    /**
     * 给某个台做预加载。
     *
     * 同一时刻只备一个：备两个就要两个额外解码器，这台电视（1.5G 内存）扛不住，
     * 而用户真正会按到的也只有「下一个」。
     */
    private fun warmUp(channel: LiveChannel) {
        if (preloadOff || isFinishing || isDestroyed) return
        if (liveUrl == null) return
        // 正在播的那个不用备
        if (channel.key == LiveQueue.current()?.key) return
        // 已经在备这个台（或它已经就绪）就不重复发起
        if (preKey == channel.key && (preloading || preReady || prePlayer != null)) return

        preKey = channel.key
        preReady = false
        preloading = true
        val sources = channel.sources
        if (sources.isEmpty()) {
            resetPreload()
            return
        }
        lifecycleScope.launch {
            // 列表里连按几下会扫过一串台：等一小会儿再探，只备最后停住的那个
            delay(PRELOAD_DEBOUNCE_MS)
            if (preKey != channel.key) return@launch
            val pick = LiveSourceProbe.best(sources)
            if (isFinishing || isDestroyed) return@launch
            // 这中间用户可能已经换到别的台：备好的东西没人要，直接丢掉
            if (preKey != channel.key) return@launch
            preparePreload(pick.url)
        }
    }

    /**
     * 真正把预加载播放器拉起来。
     *
     * 视频轨保持打开、画面渲染到垫在底下的 [binding.preloadView]：
     * 解码器全程是热的，交接时只要把输出表面换到主画面上。
     * 之前试过「禁用视频轨只拉数据」，结果交接时重新启用视频轨会触发
     * HLS 重新 prepare，等的时间和不预加载一样长——白备。
     *
     * 声音必须是 0：用户此刻还在听上一个台。
     */
    @OptIn(UnstableApi::class)
    private fun preparePreload(url: String) {
        releasePreload()
        val exo = createPlayer(Uri.parse(url))
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .setForceHighestSupportedBitrate(true)
            .setMaxVideoSize(1920, 1080)
            .build()
        exo.volume = 0f
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (prePlayer !== exo) return
                when (playbackState) {
                    Player.STATE_READY -> {
                        preReady = true
                        preloading = false
                        preloadFailures = 0
                        Log.i(TAG, "预加载就绪 ${url.take(110)}")
                    }

                    Player.STATE_ENDED -> resetPreload()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (prePlayer !== exo) return
                // 落到直播窗口后面是这类源的常态：拽回直播边缘继续备着，不算失败。
                // 不处理的话，备好的台会在用户按键之前就悄悄死掉，预加载等于白做
                if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                    Log.w(TAG, "预加载落到直播窗口后面，拽回边缘继续")
                    exo.seekToDefaultPosition()
                    exo.prepare()
                    return
                }
                preloadFailures++
                Log.w(TAG, "预加载失败($preloadFailures) ${error.errorCodeName}，退回按需建播放器")
                resetPreload()
                // 连着几次都备不起来，说明这台机器撑不住双实例：以后别再试了
                if (preloadFailures >= MAX_PRELOAD_FAILURES) preloadOff = true
            }
        })
        prePlayer = exo
        preUrl = url
        // 画面渲染到垫底的那块预览区：全程解码，交接时才把表面挪到主画面
        binding.preloadView.player = exo
        exo.setMediaItem(MediaItem.fromUri(url))
        exo.prepare()
        exo.playWhenReady = true
        Log.i(TAG, "预加载 ${url.take(110)}")
    }

    /**
     * 把备好的播放器交接成正在播的那个。
     *
     * 交接只做两件事：输出表面从垫底的预览区挪到主画面、音量打开。
     * 解码器和缓冲都是热的，画面几乎立刻接上——这是预加载能「零等待」的全部原因。
     *
     * @return true 表示这次换台不需要再探测/新建播放器了
     */
    @OptIn(UnstableApi::class)
    private fun promotePreloaded(channel: LiveChannel): Boolean {
        val exo = prePlayer ?: return false
        if (!preReady || preKey != channel.key) return false
        val url = preUrl ?: return false

        val old = player
        // 交接后这一段就归正播所有：清掉预加载的标记，避免被当成「还有备好的」
        prePlayer = null
        preKey = null
        preUrl = null
        preReady = false
        preloading = false

        player = exo
        liveUrl = url
        liveIndex = channel.sources.indexOf(url).coerceAtLeast(0)
        lastUri = Uri.parse(url)
        vlcEnded = false
        binding.error.isVisible = false
        // 先摘掉预览区的表面、再挂到主画面：顺序反了会被 PlayerView.setPlayer(null)
        // 把刚挂上的表面又清掉
        binding.preloadView.player = null
        binding.playerView.player = exo
        attachLiveListener(exo)
        exo.volume = 1f
        exo.setPlaybackSpeed(speed)
        // 备好的台可能已经落到了直播窗口后面（预加载会自愈，但可能刚好赶在交接前）：
        // 交接时拽回边缘，保证按下去立刻有画面
        if (exo.currentPosition < 0) {
            Log.w(TAG, "预加载的台落后于直播窗口，交接前先拽回边缘")
            exo.seekToDefaultPosition()
            exo.prepare()
        }
        exo.playWhenReady = true
        // 旧的这个台要立刻让出解码器，否则新画面会卡在「有声音没图像」
        old?.let {
            it.playWhenReady = false
            it.release()
        }
        osdHandler.removeCallbacks(liveWatchdog)
        osdHandler.postDelayed(liveWatchdog, LIVE_START_TIMEOUT_MS)
        scheduleWarmUp()
        return true
    }

    /**
     * 交接过来的播放器要补一份监听：预加载阶段它什么都不用管，
     * 一旦变成「正在播」，看门狗、重连、记住可用源这些就得照常生效。
     */
    private fun attachLiveListener(exo: ExoPlayer) {
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                Log.i(
                    TAG,
                    "播放状态=${stateName(playbackState)} isPlaying=${exo.isPlaying} " +
                        "pos=${exo.currentPosition} dur=${exo.duration}"
                )
                if (player !== exo) return
                when (playbackState) {
                    Player.STATE_READY -> {
                        osdHandler.removeCallbacks(liveWatchdog)
                        liveRetries = 0
                        val okUrl = liveUrl
                        val okTitle = liveTitle
                        if (okUrl != null && okTitle != null) {
                            ServiceLocator.appScope.launch(Dispatchers.IO) {
                                ServiceLocator.settings.rememberLiveSource(okTitle, okUrl)
                            }
                        }
                        showOsd(
                            liveTitle ?: getString(R.string.live_title),
                            getString(R.string.live_osd_live),
                            2_200
                        )
                        // 画面稳住了才开始备下一个台
                        scheduleWarmUp()
                    }

                    // 直播的 ENDED 是「这路流没了」
                    Player.STATE_ENDED -> reconnectLive()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (player !== exo) return
                Log.e(TAG, "播放错误 code=${error.errorCodeName} ${error.message}", error)
                if (recoverBehindLiveWindow(exo, error)) return
                reconnectLive()
            }
        })
    }

    /**
     * 直播「进度落到窗口后面」的快速恢复。
     *
     * 免费 IPTV 的 HLS 切片时间戳很乱，播一两分钟就会撞上这个错——
     * 走常规重连要等 2.5 秒再整个重建播放器，而 ExoPlayer 官方给的处理
     * 就是「拽回直播边缘重新 prepare」，几百毫秒内画面就回来了。
     */
    private fun recoverBehindLiveWindow(exo: ExoPlayer, error: PlaybackException): Boolean {
        if (error.errorCode != PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) return false
        Log.w(TAG, "直播进度落到窗口后面，拽回直播边缘")
        exo.seekToDefaultPosition()
        exo.prepare()
        return true
    }

    private fun releasePreload() {
        prePlayer?.let {
            it.playWhenReady = false
            it.release()
        }
        prePlayer = null
        binding.preloadView.player = null
        preReady = false
        preloading = false
    }

    /** 丢掉预加载状态但不清 [preKey]（用于「这个台备不出来」） */
    private fun resetPreload() {
        releasePreload()
        preKey = null
        preUrl = null
    }

    // ---------- 频道浮层 ----------

    /**
     * 呼出频道列表。
     *
     * 全屏看的时候不跳页面：列表从左边滑出来压在画面上，选完立刻接着看。
     * 数据来自 [LiveQueue]（直播页起播时写进去的当前分组），不重新读一遍 m3u。
     */
    private fun showChannelPanel() {
        if (panelShown) return
        if (!LiveQueue.isActive()) {
            showOsd(getString(R.string.live_no_channel), getString(R.string.live_osd_live), 1_800)
            return
        }

        val channels = LiveQueue.all()
        val rows = channels.mapIndexed { index, channel ->
            LiveRow(channel, index + 1, false)
        }
        binding.panelTitle.text = LiveQueue.groupName.ifBlank { getString(R.string.live_title) }
        binding.panelCount.text = getString(R.string.live_count, channels.size)
        binding.channelPanel.isVisible = true
        panelShown = true
        binding.osd.isVisible = false
        osdHandler.removeCallbacks(hideOsd)
        // 频道列表占了整条左边，顶部条让位，退出面板后再说
        collapseControls()
        panelAdapter.submitList(rows) {
            val position = LiveQueue.index.coerceIn(0, (rows.size - 1).coerceAtLeast(0))
            panelAdapter.setPlaying(LiveQueue.current()?.key)
            binding.panelList.scrollToPosition(position)
            binding.panelList.post {
                (binding.panelList.layoutManager as? LinearLayoutManager)
                    ?.findViewByPosition(position)?.requestFocus()
            }
        }
    }

    private fun hideChannelPanel() {
        if (!panelShown) return
        binding.channelPanel.isVisible = false
        panelShown = false
        binding.root.requestFocus()
    }

    private fun playFromPanel(channel: LiveChannel) {
        val position = LiveQueue.positionOf(channel.key)
        if (position >= 0) LiveQueue.set(LiveQueue.all(), position, LiveQueue.groupName)
        applyChannel(channel)
    }

    /**
     * 直播断流重连。
     *
     * 直播流被 CDN 掐断是常态（尤其免费源），不该像点播那样弹错误页让孩子干瞪眼。
     * 处理顺序是「重试当前源 → 换下一个镜像 → 切 libVLC」：
     *   - 同一个源先重试 [MAX_LIVE_RETRIES] 次（只给一个源时）或 1 次（还有备选时）；
     *   - 试完就换 [liveSources] 里的下一个地址 —— 聚合源里第一个镜像常常是死的，
     *     让孩子退回列表反复点同一张卡，是这里最不该有的体验；
     *   - 所有源都试过才交给 libVLC，它对来源杂乱、时间戳不规范的流宽容得多。
     */
    private fun reconnectLive() {
        if (isFinishing || isDestroyed) return
        val url = liveUrl ?: return

        // 已经在用 libVLC：再给两次机会，还断就认了
        if (fellBack) {
            if (liveRetries >= MAX_LIVE_RETRIES) {
                Log.e(TAG, "直播在 libVLC 上也放不出来，放弃")
                showError(getString(R.string.player_error_vlc))
                return
            }
            liveRetries++
            Log.w(TAG, "libVLC 侧断流，第 $liveRetries 次重连")
            startVlc(Uri.parse(url), 0L)
            return
        }

        if (liveRetries >= retryBudget()) {
            // 这个源试完了：还有镜像就换源，别急着一路重试到 libVLC
            if (switchToNextSource()) return
            Log.w(TAG, "直播重连 $liveRetries 次仍失败，切 libVLC 兜底")
            liveRetries = 0
            startVlc(Uri.parse(url), 0L, getString(R.string.player_fallback))
            return
        }

        liveRetries++
        Log.w(TAG, "直播断流，第 $liveRetries 次重连")
        showOsd(
            getString(R.string.live_reconnecting, liveRetries),
            getString(R.string.live_osd_live),
            2_400
        )
        osdHandler.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            liveUrl?.let { startPlayer(Uri.parse(it), 0L) }
        }, LIVE_RETRY_DELAY_MS)
    }

    /**
     * 换到下一个镜像。
     *
     * 换源和重连是两种语义：重连要等几秒（给源恢复的时间），
     * 换源应当立刻试 —— 手上这个地址已经证明放不出来，等下去只是让孩子多盯着黑屏。
     *
     * @return 还有下一个源并已经切过去了；false 表示这是最后一个
     */
    /**
     * 手动换线路（直播中按 ← / →）。
     *
     * 同一个台挂的镜像差别很大：一路 1080P、另一路 480P，或者某一路此刻转圈。
     * 以前左右键在直播里只弹一句「不能快进快退」，等于这两个键是废的；
     * 改成换线路之后，用户看到画面糊就能自己换一路，不必退回列表重选。
     */
    private fun switchLiveSource(delta: Int) {
        if (liveUrl == null) return
        if (liveSources.size <= 1) {
            showOsd(
                getString(R.string.live_osd_one_source),
                getString(R.string.live_osd_live),
                1_800
            )
            return
        }
        val size = liveSources.size
        liveIndex = ((liveIndex + delta) % size + size) % size
        val next = liveSources[liveIndex]
        liveUrl = next
        liveRetries = 0
        // 换线路是「新的一次机会」，libVLC 兜底状态跟着复位
        fellBack = false
        osdHandler.removeCallbacks(liveWatchdog)
        Log.i(TAG, "手动换线路 ${liveIndex + 1}/$size url=${next.take(120)}")
        showOsd(
            liveTitle ?: getString(R.string.live_title),
            getString(R.string.live_osd_source, liveIndex + 1, size),
            2_000
        )
        startPlayer(Uri.parse(next), 0L)
    }

    private fun switchToNextSource(): Boolean {
        if (liveIndex + 1 >= liveSources.size) return false
        // 一路试到头也不是办法：一份聚合源里同台能挂 20 个地址，大部分是不通的境外 IP，
        // 每个等 10 秒看门狗就是三分多钟。试够这么多个就认这个台放不出来。
        if (liveIndex + 1 >= MAX_SOURCE_TRIES) {
            Log.w(TAG, "已试 $MAX_SOURCE_TRIES 个源都没画面，放弃这个台")
            return false
        }
        liveIndex++
        val next = liveSources[liveIndex]
        liveUrl = next
        liveRetries = 0
        Log.w(TAG, "源 ${liveIndex}/${liveSources.size} 放不出来，换源 next=${next.take(120)}")
        showOsd(
            getString(R.string.live_switching_source, liveIndex + 1, liveSources.size),
            liveTitle ?: getString(R.string.live_title),
            2_600
        )
        osdHandler.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            liveUrl?.let { startPlayer(Uri.parse(it), 0L) }
        }, LIVE_SWITCH_DELAY_MS)
        return true
    }

    /**
     * 单个源允许重试几次。
     *
     * 有备选源时只重试 1 次：马上换源比在死地址上死磕更快出画面，
     * 十几个镜像挨个试也不会把家长等睡着。
     */
    private fun retryBudget(): Int = if (liveSources.size > 1) 1 else MAX_LIVE_RETRIES

    /**
     * 这个地址该按 HLS 还是普通媒体源处理。
     *
     * DefaultMediaSourceFactory 靠后缀猜类型，而直播地址经常没有 `.m3u8`
     * （`/live/123?token=xxx` 这种），猜错就是「无法解析的内容」。
     * 所以直播默认按 HLS，只有明确是 flv / mp4 的才交给渐进式解码。
     */
    private fun isHlsLive(uri: Uri): Boolean {
        val path = uri.path?.lowercase().orEmpty()
        return when {
            path.endsWith(".m3u8") || path.endsWith(".m3u") -> true
            liveUrl == null -> false
            path.endsWith(".flv") || path.endsWith(".mp4") -> false
            else -> true
        }
    }

    /**
     * 造一个播放器实例。
     *
     * 抽出来是给预加载用的：预加载和正播必须用同一套 DataSource 配置，
     * 否则「预加载能拉、切过去却 403」这种问题会很难查。两边共用一份配置就没有这种可能。
     */
    @OptIn(UnstableApi::class)
    private fun createPlayer(uri: Uri): ExoPlayer {
        // 一套 DataSource 同时服务 file:// 和 http(s)://：
        // DefaultDataSource 按 scheme 分发，底层 http 工厂统一带 UA —— 部分网盘（阿里云盘等）
        // 会校验 UA，不带直接 403；setAllowCrossProtocolRedirects 用于 http → https 的 CDN 跳转。
        // defaultRequestProperties 是 WebDAV 的 Basic Auth 落点：本地文件时是空 Map，无副作用。
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(USER_AGENT)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(20_000)
            .setAllowCrossProtocolRedirects(true)
            .setDefaultRequestProperties(httpHeaders)

        return ExoPlayer.Builder(this)
            .setMediaSourceFactory(
                // 直播源九成是 HLS，且地址常常没有 .m3u8 后缀，必须显式给 HLS 工厂
                if (isHlsLive(uri)) {
                    HlsMediaSource.Factory(DefaultDataSource.Factory(this, http))
                        .setAllowChunklessPreparation(true)
                } else {
                    DefaultMediaSourceFactory(DefaultDataSource.Factory(this, http))
                }
            )
            .build()
    }

    @OptIn(UnstableApi::class)
    private fun startPlayer(uri: Uri, positionMs: Long) {
        releasePlayer()
        lastUri = uri
        vlcEnded = false
        val exo = createPlayer(uri)
        player = exo
        binding.playerView.player = exo
        binding.error.isVisible = false

        /** 片尾兜底只做一次，避免正常播放到结尾时被反复拉回开头 */
        var tailChecked = positionMs <= 0L

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                Log.i(
                    TAG,
                    "播放状态=${stateName(playbackState)} isPlaying=${exo.isPlaying} " +
                        "pos=${exo.currentPosition} dur=${exo.duration} buffered=${exo.bufferedPosition}"
                )
                when (playbackState) {
                    Player.STATE_READY -> {
                        osdHandler.removeCallbacks(hideOsd)
                        binding.osd.isVisible = false
                        // 画面出来了先给一次顶部条：确认这一集是什么、从哪续上，4 秒后自己收。
                        // 直播不弹——换台本来就频繁，每条都弹一次太吵，只看标题提示就够。
                        if (liveUrl == null) expandControls(auto = true)
                        // 真的是画面出来了才清零重连计数：只在 BUFFERING 里打转不算
                        if (liveUrl != null) {
                            osdHandler.removeCallbacks(liveWatchdog)
                            liveRetries = 0
                            // 记住这一路：下次看这个台直接从它开始，不用再把死地址试一遍
                            val okUrl = liveUrl
                            val okTitle = liveTitle
                            if (okUrl != null && okTitle != null) {
                                ServiceLocator.appScope.launch(Dispatchers.IO) {
                                    ServiceLocator.settings.rememberLiveSource(okTitle, okUrl)
                                }
                            }
                            showOsd(
                                liveTitle ?: getString(R.string.live_title),
                                getString(R.string.live_osd_live),
                                2_200
                            )
                        }
                        // 画面稳住了才开始备下一个台：起播阶段抢带宽只会拖慢当前这一台
                        if (liveUrl != null) scheduleWarmUp()
                        val duration = exo.duration
                        // 老数据可能没探测过时长（durationMs = 0），resumePositionOf 判不出片尾。
                        // 拿到真实时长后补一道：起播位置距结尾不足 TAIL_GUARD_MS 就从头重放。
                        if (!tailChecked) {
                            tailChecked = true
                            if (duration > 0L && exo.currentPosition >= duration - TAIL_GUARD_MS) {
                                Log.w(
                                    TAG,
                                    "起播落在片尾 pos=${exo.currentPosition} dur=$duration，改为从头播放"
                                )
                                savedPosition = 0L
                                exo.seekTo(0L)
                            }
                        }
                        // 直连点播没有库记录，时长无处可写，也没必要写
                        val mediaId = item?.id
                        if (duration > 0 && mediaId != null) {
                            ServiceLocator.appScope.launch(Dispatchers.IO) {
                                ServiceLocator.repository.saveDuration(mediaId, duration)
                            }
                        }
                        // 自动连播：画面出来了才提示「下一集 · xxx」
                        pendingNextTitle?.let { title ->
                            pendingNextTitle = null
                            showOsd(
                                getString(pendingNextLabelRes, title),
                                currentTimeLabel(),
                                2_600
                            )
                        }
                    }

                    Player.STATE_ENDED -> {
                        // 直播的 ENDED 是「这路流没了」，不是「这集看完了」：
                        // 不能走 onEpisodeFinished（那会存进度并退出），要重连
                        if (liveUrl != null) {
                            reconnectLive()
                            return
                        }
                        // 播完了：savePosition 会把进度归一成 0（下次从头播），避免把片尾位置存进库
                        onEpisodeFinished()
                    }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                Log.i(TAG, "isPlaying=$isPlaying pos=${exo.currentPosition}")
                // 暂停时顶部条常驻（确认片名），播放中 4 秒后收
                if (controlsVisible) scheduleControlsHide()
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                Log.i(
                    TAG,
                    "视频尺寸=${videoSize.width}x${videoSize.height} " +
                        "codec=${exo.videoFormat?.codecs} sampleMime=${exo.videoFormat?.sampleMimeType}"
                )
                // 解码器已经吐出画面：起播看门狗的使命到此为止。
                // 不撤的话会出现「画面已经出来了，看门狗还把它当失败切到下一个源」——
                // 用户眼睁睁看着有了的台又被换掉。
                if (liveUrl != null && videoSize.width > 0 && videoSize.height > 0) {
                    osdHandler.removeCallbacks(liveWatchdog)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.e(TAG, "播放错误 code=${error.errorCodeName} ${error.message}", error)

                // 直播：任何错误都先当作断流处理，不弹错误页
                if (liveUrl != null) {
                    // 落到直播窗口后面不用重连：这类免费源的切片时间戳很乱，
                    // 播一会儿就会「进度比服务端窗口还旧」，把播放位置拽回直播边缘就好
                    if (recoverBehindLiveWindow(exo, error)) return
                    reconnectLive()
                    return
                }

                // 直链过期（Alist 重启 / token 失效）在长视频上很常见，
                // 表现为播放到一半 403。这里自动重登、重取直链并续播一次。
                val retryable = remotePathOf() != null && !remoteRetried &&
                    (error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ||
                        error.errorCode == PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE)
                if (retryable) {
                    remoteRetried = true
                    val resume = exo.currentPosition.takeIf { it > 0L } ?: savedPosition
                    savePosition()
                    Log.w(TAG, "直链可能已过期，重新取址续播 from=${resume}ms")
                    lifecycleScope.launch { playRemote(resume, relogin = true) }
                    return
                }
                osdHandler.removeCallbacks(hideOsd)
                binding.osd.isVisible = false

                // 硬解不支持（RMVB / WMV / HEVC 10bit）或容器解析失败：切 libVLC 同位置重播。
                // 文件真的不存在就不折腾了，换内核也找不到文件。
                val missing = error.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND
                if (!missing && !fellBack && lastUri != null) {
                    val resume = exo.currentPosition.takeIf { it > 0L } ?: savedPosition
                    savePosition()
                    Log.w(TAG, "硬解失败（${error.errorCodeName}），切换 libVLC 兜底 from=${resume}ms")
                    startVlc(vlcUri ?: lastUri!!, resume, getString(R.string.player_fallback))
                    return
                }
                showError(error.message ?: "播放失败，可能是格式不受支持")
            }
        })

        Log.i(TAG, "起播 uri=$uri from=${positionMs}ms")

        exo.setMediaItem(MediaItem.fromUri(uri), positionMs.coerceAtLeast(0L))
        // 字幕整体关闭：既不再挂外挂字幕，也把内嵌 TEXT 轨道整类禁用。
        // 之前的字幕字号/描边/位置在电视上实在难看，不如没有。
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            // 直播画质：不让播放器为了省带宽挑低码率变体。
            // HLS 多码率源在 Wi-Fi 抖一下就会降到 360p，而且常常再也不升回来 ——
            // 表现就是「看着看着变糊了」。1080p 是这台电视的输出上限，再高的变体没意义。
            .setForceHighestSupportedBitrate(liveUrl != null)
            .setMaxVideoSize(1920, 1080)
            .build()
        exo.prepare()
        exo.setPlaybackSpeed(speed)
        exo.playWhenReady = true
        updateSpeedBadge()

        // 直播：起播后就挂上看门狗，画面出来（READY）时才撤掉
        if (liveUrl != null) {
            osdHandler.removeCallbacks(liveWatchdog)
            osdHandler.postDelayed(liveWatchdog, LIVE_START_TIMEOUT_MS)
        }
    }

    // ---------- libVLC 兜底 ----------

    /**
     * 用 libVLC 起播。同一集内只会走到这里一次（[fellBack] 置位后不再回 Exo）。
     *
     * VLC 走软解，`--no-drop-late-frames` 这种选项已经在 [VlcEngine] 里设好；
     * 这里只负责把界面从 PlayerView 切到 vlc_host，并把事件接回现有的
     * 「进度保存 / 自动连播 / 休息联动」逻辑。
     */
    private fun startVlc(uri: Uri, positionMs: Long, notice: String? = null) {
        fellBack = true
        lastUri = uri
        vlcEnded = false
        releasePlayer()

        binding.playerView.isVisible = false
        binding.vlcHost.isVisible = true
        binding.error.isVisible = false

        val engine = VlcEngine(this, binding.vlcHost) { event -> runOnUiThread { onVlcEvent(event) } }
        vlc = engine
        vlcPaused = false
        Log.i(TAG, "libVLC 起播 uri=${safeUrl(uri)} from=${positionMs}ms")
        engine.play(uri, positionMs, speed)
        updateSpeedBadge()

        notice?.let { showOsd(it, Formats.clock(positionMs), 2_800) }
    }

    /**
     * 日志用的地址。
     *
     * WebDAV 的兜底地址把账号密码放在 userinfo 里，原样打印等于把密码写进 logcat
     * （家长排查问题时随手就截图发出去了），这里统一抹成 `***`。
     */
    private fun safeUrl(uri: Uri): String =
        uri.toString().replace(Regex("//[^/@]+@"), "//***@")

    private fun onVlcEvent(event: VlcEngine.Event) {        // VLC 在解码线程回调，runOnUiThread 排到主线程时页面可能已经退出了
        if (isFinishing || isDestroyed) return
        when (event) {
            VlcEngine.Event.Playing -> {
                osdHandler.removeCallbacks(hideOsd)
                binding.osd.isVisible = false
                if (liveUrl != null) liveRetries = 0

                val duration = vlc?.durationMs ?: 0L
                if (duration > 0L) {
                    item?.id?.let { mediaId ->
                        ServiceLocator.appScope.launch(Dispatchers.IO) {
                            ServiceLocator.repository.saveDuration(mediaId, duration)
                        }
                    }
                }
                pendingNextTitle?.let { title ->
                    pendingNextTitle = null
                    showOsd(getString(pendingNextLabelRes, title), currentTimeLabel(), 2_600)
                }
            }

            VlcEngine.Event.EndReached -> {
                vlcEnded = true
                // 直播的「播完」同样是流断了，重连而不是结束退出
                if (liveUrl != null) {
                    reconnectLive()
                    return
                }
                onEpisodeFinished()
            }

            VlcEngine.Event.Error -> {
                osdHandler.removeCallbacks(hideOsd)
                binding.osd.isVisible = false
                // 直播在 libVLC 上也报错时同样按断流走：还有镜像就换源，
                // 一路试完才认命弹错误页 —— 免费源的常态是「某个 IP 挂了」，
                // 而不是「这个台没有了」
                if (liveUrl != null) {
                    reconnectLive()
                    return
                }
                showError(getString(R.string.player_error_vlc))
            }
        }
    }

    // ---------- 双内核统一访问 ----------

    /** 当前该用哪个内核的时间轴读数 */
    private fun positionNow(): Long =
        vlc?.positionMs?.takeIf { it > 0L } ?: player?.currentPosition ?: savedPosition

    private fun durationNow(): Long =
        vlc?.durationMs?.takeIf { it > 0L }
            ?: player?.duration?.takeIf { it > 0L }
            ?: item?.durationMs ?: 0L

    private fun isPlayingNow(): Boolean = vlc?.isPlaying ?: (player?.isPlaying == true)

    private fun isEndedNow(): Boolean =
        vlcEnded || player?.playbackState == Player.STATE_ENDED

    private fun observeRestState() {
        lifecycleScope.launch {
            WatchController.state.collect { state ->
                val resting = state.restReason != null
                when {
                    resting && !wasResting -> {
                        wasResting = true
                        savePosition()
                        releasePlayer()
                        WatchController.setPlaying(false)
                    }

                    !resting && wasResting -> {
                        wasResting = false
                        startWatchService()
                        playFrom(savedPosition)
                    }
                }
            }
        }
    }

    private fun startProgressSaver() {
        progressJob?.cancel()
        progressJob = lifecycleScope.launch {
            while (isActive) {
                delay(10_000)
                if (isPlayingNow()) savePosition()
            }
        }
    }

    private fun savePosition() {
        val ended = isEndedNow()
        // 播到结尾时 currentPosition 就是 duration，原样存库会让下次起播直接落在片尾
        val position = normalizePosition(positionNow())
        savedPosition = position
        // 直连点播只记住本次会话的位置（答完题续播要用），不落库
        val mediaId = item?.id ?: return
        // 刚起播就退出（连播切过去一秒又返回、误点等）不写库：
        // 写个 0 进去会让这一集变成「已看完」，而孩子一秒钟都没看。
        if (!ended && position < MIN_PROGRESS_MS) return
        ServiceLocator.appScope.launch(Dispatchers.IO) {
            ServiceLocator.repository.saveProgress(mediaId, position)
        }
    }

    // ---------- 自动连播 ----------

    /**
     * 一集播完了。
     *
     * 有合集走媒体库顺序；网盘浏览点播走 [remotePlaylist] 的目录顺序。
     * 两条链路都自动接下一集，不再退回列表——孩子看的是连续剧集，
     * 每集结束都要自己再找一次下一集，体验很差。只有末尾 / 休息状态才退出。
     */
    private fun onEpisodeFinished() {
        if (switching) return
        // 先把这一集标记为「看完」（进度归一成 0），再谈下一集
        savePosition()

        if (WatchController.state.value.restReason != null) {
            finish()
            return
        }

        if (collectionId == 0L) {
            // 网盘浏览点播：按所在目录的显示顺序接着播
            remoteSibling(1)?.let { next ->
                switchToRemote(next, 1)
                return
            }
            finish()
            return
        }

        switching = true
        lifecycleScope.launch {
            val next = withContext(Dispatchers.IO) { nextEpisode() }
            if (next == null || isFinishing || isDestroyed) {
                switching = false
                finish()
                return@launch
            }
            Log.i(TAG, "自动连播「${next.displayTitle}」id=${next.id}")
            switchTo(next)
        }
    }

    /** 网盘队列里当前条目的前后邻居；delta +1 下一集、-1 上一集 */
    private fun remoteSibling(delta: Int): String? {
        if (remotePlaylist.isEmpty()) return null
        val current = remotePathOf() ?: return null
        val index = remotePlaylist.indexOf(current).let { if (it >= 0) it else remoteIndex }
        if (index < 0) return null
        return remotePlaylist.getOrNull(index + delta)
    }

    /** 切到网盘队列里的相邻一集：沿用媒体库切集的同一套提示与起播流程 */
    private fun switchToRemote(nextPath: String, delta: Int) {
        val name = nextPath.substringAfterLast('/').ifBlank { nextPath }
        Log.i(TAG, "网盘顺序连播「$name」")
        switching = true
        directPath = nextPath
        remoteTitle = name
        remoteIndex = remotePlaylist.indexOf(nextPath)
        savedPosition = 0L
        fellBack = false
        remoteRetried = false
        pendingNextTitle = name
        pendingNextLabelRes = if (delta > 0) R.string.player_next_episode else R.string.player_prev_episode
        playFrom(0L)
        switching = false
        if (controlsVisible) refreshControls()
    }

    /** 合集内的下一集：按列表顺序往下找第一个还在盘上的文件 */
    private suspend fun nextEpisode(): MediaItemEntity? {
        val current = item ?: return null
        val raw = runCatching { ServiceLocator.repository.collectionMedia(collectionId) }
            .getOrNull() ?: return null
        // 与合集页用同一个排序，保证「看到的顺序」就是「播的顺序」
        val list = raw.sortedWith(NaturalOrder.byFileName)
        val index = list.indexOfFirst { it.id == current.id }
        if (index < 0) return null
        // 中间某一集被删了（U 盘上文件没了）就跳过它，而不是停在错误页
        list.drop(index + 1).firstOrNull { available(it) }?.let { return it }
        // 本季播完：接着播下一季第一集，整部剧一口气看下去
        return nextSeasonFirstEpisode()
    }

    /**
     * 下一季的第一集。
     *
     * 分季剧每季集号都从 001 重新开始，本季末尾在三季里就是「没有下一集」，
     * 以前会直接退出播放回到列表——孩子得自己找到下一季再点进去。
     * 这里按季号顺序找下一个还有文件的季，并把 [collectionId] 一起切过去，
     * 否则下一集播完时又会回到旧季里找「下一集」。
     */
    private suspend fun nextSeasonFirstEpisode(): MediaItemEntity? {
        val current = ServiceLocator.repository.collection(collectionId) ?: return null
        val series = current.seriesTitle?.takeIf { it.isNotBlank() } ?: return null
        val season = current.season ?: return null

        val candidates = ServiceLocator.repository.seriesCollections(series)
            .filter { (it.season ?: 0) > season }
            .sortedBy { it.season }

        for (candidate in candidates) {
            val first = runCatching { ServiceLocator.repository.collectionMedia(candidate.id) }
                .getOrNull()
                ?.sortedWith(NaturalOrder.byFileName)
                ?.firstOrNull { available(it) }
                ?: continue
            Log.i(TAG, "本季播完，接下一季「${candidate.title}」")
            collectionId = candidate.id
            return first
        }
        return null
    }

    private fun switchTo(next: MediaItemEntity, labelRes: Int = R.string.player_next_episode) {
        item = next
        directPath = null
        savedPosition = resumePositionOf(next)
        // 换集重新给 ExoPlayer 一次机会：上一集播不了不代表这一集也不行
        fellBack = false
        // 起播时 OSD 会被 STATE_READY 清掉，标题留到画面出来那一刻再显示
        pendingNextTitle = next.displayTitle
        pendingNextLabelRes = labelRes
        playFrom(savedPosition)
        switching = false
        // 换集后顶部条上的片名 / 集号立刻换成新的，不等到画面出来
        if (controlsVisible) refreshControls()
    }

    private fun releasePlayer() {
        // 换源/切内核会重建播放器，旧看门狗必须撤掉，
        // 否则它会在新播放器上误判「还没出画面」再触发一次换源
        osdHandler.removeCallbacks(liveWatchdog)
        player?.let {
            it.playWhenReady = false
            it.release()
        }
        player = null
        // 兜底内核一起放掉：不释放会一直占着 Surface 和软解线程
        vlc?.release()
        vlc = null
        vlcPaused = false
        binding.playerView.player = null
        binding.vlcHost.isVisible = false
        binding.playerView.isVisible = true
    }

    private fun showError(message: String) {
        binding.error.text = getString(com.kidstv.player.R.string.player_error, message)
        binding.error.isVisible = true
    }

    /**
     * 首次播放给一次键位提示。
     *
     * 播放页没有常驻控制条：上下切集、MENU 倍速这些能力全在按键里，
     * 不提示的话孩子只会用 OK 暂停。每个进程只提示一次，不反复打扰。
     */
    private fun showKeysHintOnce() {
        if (keysHintShown) return
        keysHintShown = true
        osdHandler.postDelayed({
            if (isFinishing || isDestroyed || liveUrl != null) return@postDelayed
            // 用户已经自己按出别的 OSD 就不覆盖
            if (binding.osd.isVisible) return@postDelayed
            showOsd(
                getString(R.string.player_keys_hint),
                getString(R.string.player_keys_hint_sub),
                4_000
            )
        }, KEYS_HINT_DELAY_MS)
    }

    private fun launchRest(reason: RestReason) {
        startActivity(
            Intent(this, RestOverlayActivity::class.java)
                .putExtra(RestOverlayActivity.EXTRA_REASON, reason.name)
        )
        finish()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN

        // 浮层开着：方向键、OK 全部交给列表自己处理，只有返回键负责收起。
        // 不在这里放行的话，上下键会被下面的「换台」分支吃掉，列表根本动不了。
        if (panelShown) {
            if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (down) hideChannelPanel()
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        when (event.keyCode) {
            // 返回：顶部条开着就先收起（PS-04 的提示文案就是这么写的），再按才退出。
            // 收起时 **down 和 up 都要吃掉**：只吃 down 的话，同一次按键的 up 会落到
            // Activity 默认的返回逻辑上，播放页还是会被退掉 —— 直播页也会跟着一起退出
            KeyEvent.KEYCODE_BACK -> {
                if (controlsVisible) {
                    if (down) collapseControls()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }

            // 有的遥控器 OK 键发 ENTER 而不是 DPAD_CENTER，两个都得认
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                // 只在第一下响应：长按会连续补发 down（repeatCount 递增），
                // 否则按住 OK 会疯狂暂停/播放，画面一直在闪。
                if (down && event.repeatCount == 0) {
                    // 直播里 OK 是「叫出频道列表」：全屏看的时候随时能换台，
                    // 又不用退回列表页把画面扔掉
                    if (liveUrl != null) {
                        showChannelPanel()
                    } else {
                        togglePlay()
                        expandControls()
                    }
                }
                return true
            }

            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                if (vlc != null) {
                    vlcPaused = false
                    vlc?.play()
                } else {
                    player?.play()
                }
                WatchController.setPlaying(true)
                expandControls()
                return true
            }

            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (vlc != null) {
                    vlcPaused = true
                    vlc?.pause()
                } else {
                    player?.pause()
                }
                WatchController.setPlaying(false)
                expandControls()
                return true
            }

            // 快进 / 快退：单击 10 秒，连按加长到 30 秒、1 分钟
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                // 直播没有「快进」这回事：方向键改成换下一路镜像，
                // 媒体键仍给一句提示（有些遥控器把这两个键印成快进）
                if (liveUrl != null) {
                    if (down && event.repeatCount == 0) {
                        if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                            switchLiveSource(1)
                        } else {
                            showOsd(
                                getString(R.string.live_osd_no_seek),
                                getString(R.string.live_osd_live),
                                1_600
                            )
                        }
                    }
                    return true
                }
                if (down) {
                    expandControls()
                    seekBy(seekStep(event.repeatCount))
                }
                return true
            }

            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (liveUrl != null) {
                    if (down && event.repeatCount == 0) {
                        if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                            switchLiveSource(-1)
                        } else {
                            showOsd(
                                getString(R.string.live_osd_no_seek),
                                getString(R.string.live_osd_live),
                                1_600
                            )
                        }
                    }
                    return true
                }
                if (down) {
                    expandControls()
                    seekBy(-seekStep(event.repeatCount))
                }
                return true
            }

            // 上 / 下：直播是换台，点播是上一集 / 下一集（PS-04「遥控器一键切集」）
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (liveUrl != null) {
                    if (down && event.repeatCount == 0) switchLiveChannel(-1)
                    return true
                }
                if (down && event.repeatCount == 0) playPrevEpisode()
                return true
            }

            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (liveUrl != null) {
                    if (down && event.repeatCount == 0) switchLiveChannel(1)
                    return true
                }
                if (down && event.repeatCount == 0) playNextEpisode()
                return true
            }

            // 倍速从上下键挪到 MENU：上下键让位给切集，倍速毕竟不是高频操作
            KeyEvent.KEYCODE_MENU -> {
                if (down && event.repeatCount == 0) {
                    if (liveUrl != null) {
                        showOsd(
                            getString(R.string.live_osd_help),
                            getString(R.string.live_osd_live),
                            4_000
                        )
                    } else {
                        changeSpeed(1)
                        expandControls()
                    }
                }
                return true
            }

            // 音量键交给系统处理
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_VOLUME_MUTE -> {
                if (down) expandControls()
                return super.dispatchKeyEvent(event)
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /**
     * 暂停 / 继续。
     *
     * 控制条已经整条去掉，暂停这个动作就只剩画面定住——必须给一句瞬时提示，
     * 否则孩子按一下 OK，分不清是「暂停了」还是「卡住了」。
     */
    private fun togglePlay() {
        val engine = vlc
        if (engine != null) {
            // VLC 的 pause 是异步的，isPlaying 不会立刻翻转，自己记一份状态
            vlcPaused = !vlcPaused
            if (vlcPaused) engine.pause() else engine.play()
            WatchController.setPlaying(!vlcPaused)
            showPlayState(vlcPaused)
            return
        }

        val exo = player ?: return
        exo.playWhenReady = !exo.playWhenReady
        WatchController.setPlaying(exo.playWhenReady)
        showPlayState(!exo.playWhenReady)
    }

    private fun showPlayState(paused: Boolean) {
        showOsd(
            getString(if (paused) R.string.player_paused else R.string.player_resumed),
            currentTimeLabel(),
            1_000
        )
    }

    /** 按住不放时逐步加长步长，避免 20 分钟的视频要按上百次 */
    private fun seekStep(repeatCount: Int): Long = when {
        repeatCount >= 8 -> 60_000L
        repeatCount >= 3 -> 30_000L
        else -> 10_000L
    }

    private fun seekBy(deltaMs: Long) {
        val duration = durationNow().takeIf { it > 0L } ?: Long.MAX_VALUE
        val target = (positionNow() + deltaMs).coerceIn(0L, duration)
        val engine = vlc
        if (engine != null) engine.seekTo(target) else player?.seekTo(target)
        // 快进后立刻刷新进度，避免退出时存的是旧位置
        savedPosition = target
        val action = if (deltaMs >= 0) {
            getString(R.string.player_osd_forward, deltaMs / 1000)
        } else {
            getString(R.string.player_osd_backward, -deltaMs / 1000)
        }
        showOsd(action, currentTimeLabel(), 1600)
    }

    private fun changeSpeed(direction: Int) {
        // MENU 单键循环：到顶后回到最慢，不用再按反方向键
        speedIndex = (speedIndex + direction + SPEEDS.size) % SPEEDS.size
        player?.setPlaybackSpeed(speed)
        vlc?.speed = speed
        updateSpeedBadge()
        val action = if (speed < 1f) {
            getString(R.string.player_osd_slow, formatSpeed(speed))
        } else if (speed > 1f) {
            getString(R.string.player_osd_fast, formatSpeed(speed))
        } else {
            getString(R.string.player_osd_normal_speed)
        }
        showOsd(action, currentTimeLabel(), 1600)
    }

    private fun formatSpeed(value: Float): String {
        val text = if (value == value.toInt().toFloat()) {
            value.toInt().toString()
        } else {
            value.toString()
        }
        return "${text}x"
    }

    private fun currentTimeLabel(): String {
        // 直播没有时间轴，「00:12 / 45:00」这种标签毫无意义
        if (liveUrl != null) return getString(R.string.live_osd_live)
        val position = positionNow()
        val duration = durationNow()
        return if (duration > 0L) {
            "${Formats.clock(position)} / ${Formats.clock(duration)}"
        } else {
            Formats.clock(position)
        }
    }

    private fun updateSpeedBadge() {
        binding.speedBadge.isVisible = speed != 1f
        binding.speedBadge.text = formatSpeed(speed)
    }

    private fun showOsd(action: String, time: String, durationMs: Long) {
        binding.osdAction.text = action
        binding.osdTime.text = time
        binding.osd.isVisible = true
        osdHandler.removeCallbacks(hideOsd)
        osdHandler.postDelayed(hideOsd, durationMs)
    }

    // ---------- 顶部条（PS-04，底部控制条已删除） ----------

    /**
     * 展开顶部返回条 + 压暗层。
     *
     * [auto] = true 表示由画面事件（起播、切集）触发：若刚收起不到
     * [CONTROLS_REST_MS]，这次不弹，避免顶部条闪一下又没。
     * 按键触发则永远生效——用户按了就必须有反馈。
     */
    private fun expandControls(auto: Boolean = false) {
        if (isFinishing || isDestroyed) return
        if (auto && SystemClock.uptimeMillis() - controlsHiddenAt < CONTROLS_REST_MS) return
        if (!controlsVisible) {
            controlsVisible = true
            binding.playerShade.isVisible = true
            binding.playerTopbar.isVisible = true
            refreshControls()
            osdHandler.removeCallbacks(progressTick)
            osdHandler.post(progressTick)
        } else {
            refreshControls()
        }
        scheduleControlsHide()
    }

    private fun collapseControls() {
        if (!controlsVisible) return
        controlsVisible = false
        controlsHiddenAt = SystemClock.uptimeMillis()
        binding.playerShade.isVisible = false
        binding.playerTopbar.isVisible = false
        osdHandler.removeCallbacks(progressTick)
        osdHandler.removeCallbacks(hideControlsRunnable)
    }

    /** 播放中 4 秒后收起；暂停 / 缓冲时一直留着，否则刚暂停片名就没了 */
    private fun scheduleControlsHide() {
        osdHandler.removeCallbacks(hideControlsRunnable)
        if (!controlsVisible) return
        if (isPlayingNow() || liveUrl != null) {
            osdHandler.postDelayed(hideControlsRunnable, CONTROLS_HIDE_MS)
        }
    }

    /** 静态部分：片名、集号、时钟、直播差异 */
    private fun refreshControls() {
        if (!controlsVisible) return

        if (liveUrl != null) {
            binding.playerTitle.text = liveTitle ?: getString(R.string.live_title)
            binding.playerSub.text = ""
        } else {
            // 稿面顶栏是「合集名 + 第 N 集 · 单集名」：片名放合集，
            // 集号和单集名一起降到副标题，两者都缺时才退回文件名
            val collection = collectionTitle?.takeIf { it.isNotBlank() }
            if (collection != null) {
                binding.playerTitle.text = collection
                val episode = episodeLabel()
                val name = item?.displayTitle.orEmpty()
                binding.playerSub.text = when {
                    episode.isNotBlank() && name.isNotBlank() ->
                        getString(R.string.player_sub_join, episode, name)
                    episode.isNotBlank() -> episode
                    else -> name
                }
            } else {
                binding.playerTitle.text = item?.displayTitle ?: remoteTitle.orEmpty()
                binding.playerSub.text = episodeLabel()
            }
        }

        binding.playerClock.text = clockFormat.format(Date())
    }

    /** 集号后缀：单季不写季号，多季才写成「第 2 季 · 第 5 集」 */
    private fun episodeLabel(): String {
        val media = item ?: return ""
        val episode = media.episode ?: 0
        if (episode <= 0) return ""
        val season = media.season ?: 0
        return if (season > 1) {
            getString(R.string.player_episode_of_season, season, episode)
        } else {
            getString(R.string.player_episode_of, episode)
        }
    }

    // ---------- 上下集 ----------

    private fun playNextEpisode() {
        if (liveUrl != null || switching) return
        if (collectionId == 0L) {
            val next = remoteSibling(1)
            if (next == null) {
                showOsd(getString(R.string.player_no_next), "", 1_800)
                return
            }
            showOsd(getString(R.string.player_next_episode, next.substringAfterLast('/')), "", 2_000)
            switchToRemote(next, 1)
            expandControls()
            return
        }
        switching = true
        lifecycleScope.launch {
            val next = withContext(Dispatchers.IO) { nextEpisode() }
            if (next == null || isFinishing || isDestroyed) {
                switching = false
                showOsd(getString(R.string.player_no_next), "", 1_800)
                return@launch
            }
            showOsd(getString(R.string.player_next_episode, next.displayTitle), "", 2_000)
            switchTo(next)
        }
        expandControls()
    }

    private fun playPrevEpisode() {
        if (liveUrl != null || switching) return
        if (collectionId == 0L) {
            val prev = remoteSibling(-1)
            if (prev == null) {
                showOsd(getString(R.string.player_no_prev), "", 1_800)
                return
            }
            showOsd(getString(R.string.player_prev_episode, prev.substringAfterLast('/')), "", 2_000)
            switchToRemote(prev, -1)
            expandControls()
            return
        }
        switching = true
        lifecycleScope.launch {
            val prev = withContext(Dispatchers.IO) { prevEpisode() }
            if (prev == null || isFinishing || isDestroyed) {
                switching = false
                showOsd(getString(R.string.player_no_prev), "", 1_800)
                return@launch
            }
            showOsd(getString(R.string.player_prev_episode, prev.displayTitle), "", 2_000)
            switchTo(prev, R.string.player_prev_episode)
        }
        expandControls()
    }

    /** 合集内的上一集：与 [nextEpisode] 同一套排序，从当前往前走第一个还在盘上的 */
    private suspend fun prevEpisode(): MediaItemEntity? {
        val current = item ?: return null
        val raw = runCatching { ServiceLocator.repository.collectionMedia(collectionId) }
            .getOrNull() ?: return null
        val list = raw.sortedWith(NaturalOrder.byFileName)
        val index = list.indexOfFirst { it.id == current.id }
        if (index <= 0) return null
        return list.subList(0, index).lastOrNull { available(it) }
    }

    override fun onStop() {
        super.onStop()
        savePosition()
        collapseControls()
        if (!isChangingConfigurations) {
            osdHandler.removeCallbacks(warmUpRunnable)
            releasePreload()
            releasePlayer()
            WatchController.setPlaying(false)
            WatchTimerService.stopIfIdle(this)
        }
    }

    override fun onDestroy() {
        progressJob?.cancel()
        osdHandler.removeCallbacks(hideOsd)
        osdHandler.removeCallbacks(liveWatchdog)
        osdHandler.removeCallbacks(warmUpRunnable)
        osdHandler.removeCallbacks(progressTick)
        osdHandler.removeCallbacks(hideControlsRunnable)
        releasePreload()
        releasePlayer()
        super.onDestroy()
    }


    private fun stateName(state: Int): String = when (state) {
        Player.STATE_IDLE -> "IDLE"
        Player.STATE_BUFFERING -> "BUFFERING"
        Player.STATE_READY -> "READY"
        Player.STATE_ENDED -> "ENDED"
        else -> "UNKNOWN($state)"
    }

    companion object {
        const val TAG = "KidsTV"

        /** 顶部条自动收起延时（PS-04：不挡画面） */
        private const val CONTROLS_HIDE_MS = 4_000L

        /** 收起后静默期：这段时间内画面事件不再自动弹出顶部条 */
        private const val CONTROLS_REST_MS = 3_000L

        /** 顶部条展开期间的时钟刷新间隔 */
        private const val CLOCK_TICK_MS = 500L

        /** 起播后多久给键位提示：等画面先出来，别一进页就盖住 */
        private const val KEYS_HINT_DELAY_MS = 2_500L

        /** 键位提示每个进程只给一次 */
        @Volatile private var keysHintShown = false

        const val EXTRA_MEDIA_ID = "extra_media_id"

        /** 所属合集：有值则播完自动接着播下一集 */
        const val EXTRA_COLLECTION_ID = "extra_collection_id"

        /** Alist 网盘浏览点播：值是在 Alist 内的绝对路径，不经过媒体库 */
        const val EXTRA_REMOTE_PATH = "extra_remote_path"

        /** 网盘当前目录内按顺序排列的视频路径，播完自动接下一集 */
        const val EXTRA_REMOTE_PLAYLIST = "extra_remote_playlist"

        /** 当前点播文件在 [EXTRA_REMOTE_PLAYLIST] 中的位置 */
        const val EXTRA_REMOTE_INDEX = "extra_remote_index"

        /** 直播：直接给完整播放地址与频道名，不经过媒体库、不记进度 */
        const val EXTRA_LIVE_URL = "extra_live_url"
        const val EXTRA_LIVE_TITLE = "extra_live_title"

        /** 同一频道的全部镜像地址；带上它，一个源放不出来就自动换下一个 */
        const val EXTRA_LIVE_SOURCES = "extra_live_sources"

        /** 首源已在列表页预览里出过画面：播放页可以跳过探测直接起播 */
        const val EXTRA_LIVE_TRUSTED = "extra_live_trusted"

        /** 直播断流最多重连几次（按到 0 后换下一个镜像，镜像用尽才切 libVLC） */
        private const val MAX_LIVE_RETRIES = 3

        /** 重连前的等待：太短会在源恢复前把次数耗光 */
        private const val LIVE_RETRY_DELAY_MS = 2_500L

        /** 换源的等待：手上这个地址已经不行了，只留一点时间让 OSD 提示被看见 */
        private const val LIVE_SWITCH_DELAY_MS = 600L

        /** 换台后 OSD 停留多久：太长会挡住画面，太短看不清第几个台 */
        private const val LIVE_SWITCH_OSD_MS = 2_200L

        /** 起播看门狗：连上了却一直不吐切片，超过这个时间就当这个源不行 */
        private const val LIVE_START_TIMEOUT_MS = 10_000L

        /** 一个台最多试几路镜像：再多只是在死地址上耗时间 */
        private const val MAX_SOURCE_TRIES = 8

        /** 画面出来多久之后开始备下一个台：留一点缓冲，别和当前这台的起播抢带宽 */
        private const val WARM_UP_DELAY_MS = 1_500L

        /** 预加载连续失败几次就彻底关掉：说明这台电视撑不住两个播放器 */
        private const val MAX_PRELOAD_FAILURES = 3

        /** 预加载的防抖：列表里扫过一串台时，只留最后停住的那个 */
        private const val PRELOAD_DEBOUNCE_MS = 320L

        /** 慢放 → 常速 → 加速。索引 2 即 1.0x */
        private val SPEEDS = floatArrayOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        private const val DEFAULT_SPEED_INDEX = 2

        /**
         * 片尾保护窗口。距结尾不足 5 秒的位置不具备「续播」的意义：
         * 存下来只会让下次点开进去就结束，所以一律当作看完了，从头播。
         */
        private const val TAIL_GUARD_MS = 5_000L

        /** 不足这个时长就退出，不算「看过」，不写进库（否则会被标成已看完） */
        private const val MIN_PROGRESS_MS = 5_000L

        /**
         * 固定 UA。部分网盘（阿里云盘 / 夸克等）通过 302 跳到上游后会校验 UA，
         * 用播放器默认的 "ExoPlayerLib/x.x" 会被拒。
         */
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 9) AppleWebKit/537.36 (KHTML, like Gecko) KidsTV/1.4"
    }
}
