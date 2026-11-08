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
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.kidstv.player.R
import com.kidstv.player.core.ServiceLocator
import com.kidstv.player.data.alist.AlistPath
import com.kidstv.player.data.db.MediaItemEntity
import com.kidstv.player.databinding.ActivityPlayerBinding
import com.kidstv.player.player.VlcEngine
import com.kidstv.player.util.Formats
import com.kidstv.player.util.NaturalOrder
import com.kidstv.player.util.SubtitleFinder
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

/**
 * 播放页：Media3 播放 + 计时服务联动 + 进度记忆。
 * 休息时释放解码器（省内存），解锁后从原位置续播。
 */
class PlayerActivity : AppCompatActivity() {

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

    /** 同名字幕（本地才有）；Exo 与 VLC 各用各的方式挂载 */
    private var subtitleFile: File? = null

    /** 字幕开关，长按 MENU 切换 */
    private var subtitleOn = true

    /** VLC 侧是否已经播到结尾（它的 time 在 ENDED 后不可靠） */
    private var vlcEnded = false

    /** VLC 的暂停状态：它的 pause 是异步的，读 isPlaying 会拿到旧值 */
    private var vlcPaused = false

    private var item: MediaItemEntity? = null

    /**
     * 「网盘」浏览点播带进来的远端路径（没有媒体库记录的那种）。
     *
     * 媒体库里的网盘条目走另一条：`item.filePath` 带 `alist://` 前缀，由 [remotePathOf] 统一解析。
     * 两者的差别只有「有没有 id」——有 id 才能存播放进度、进历史；浏览点播仍在会话内记忆。
     */
    private var directPath: String? = null

    /**
     * 自动连播所属的合集。0 表示不连播（Alist 浏览点播）。
     *
     * 播完一集接着播下一集是这个场景的默认期待：孩子看的是连续剧集，
     * 播完一集就被踢回列表、让他自己再找下一集，体验很差。
     */
    private var collectionId = 0L

    /** 切换集数时防止 STATE_ENDED 重复触发（重建播放器期间还会再回调一次） */
    private var switching = false

    /** 连播提示：等画面出来（STATE_READY）再显示，起播阶段会被清掉 */
    private var pendingNextTitle: String? = null

    private var savedPosition = 0L
    private var progressJob: Job? = null
    private var wasResting = false

    /** 远端直链重试只做一次，避免 403 死循环反复 prepare */
    private var remoteRetried = false

    /** 播放速度档位：慢放 + 常速 + 加速 */
    private var speedIndex = DEFAULT_SPEED_INDEX
    private val speed: Float get() = SPEEDS[speedIndex]

    private val osdHandler = Handler(Looper.getMainLooper())
    private val hideOsd = Runnable {
        binding.osd.isVisible = false
        binding.speedBadge.isVisible = speed != 1f
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val mediaId = intent.getLongExtra(EXTRA_MEDIA_ID, 0L)
        // Alist 浏览点播：没有 mediaId，直接给远端路径
        val remotePath = intent.getStringExtra(EXTRA_REMOTE_PATH)?.takeIf { it.isNotBlank() }
        if (mediaId == 0L && remotePath == null) {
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
            directPath = remotePath
            savedPosition = resumePositionOf(media)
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
     * 当前这一集在 Alist 里的路径；null 表示本地文件。
     *
     * 两个来源合并到这里：
     *   - 「网盘」浏览点播：没有媒体库记录，路径直接通过 Intent 带进来（[directPath]）；
     *   - 媒体库里的网盘条目：`filePath` 带 `alist://` 前缀，剥掉前缀就是 Alist 路径。
     *
     * 两者后续流程完全一致：现取带 sign 的直链 → 交给 ExoPlayer / VLC。
     * 区别只在媒体库条目有 id，能存播放进度、能进历史。
     */
    private fun remotePathOf(): String? =
        directPath ?: item?.filePath
            ?.takeIf { AlistPath.isRemote(it) }
            ?.let { AlistPath.decode(it) }

    /**
     * 这一集还能不能播。本地看文件在不在，网盘条目在库里的 online 状态已经说明了，
     * 真取不到直链时播放页会自己报错，不必在这里逐个探一遍网络。
     */
    private fun available(media: MediaItemEntity): Boolean =
        AlistPath.isRemote(media.filePath) || File(media.filePath).exists()

    /**
     * 起播。本地文件直接给 File；网盘必须先换带签名的直链，
     * 那是网络往返，不能放在主线程，所以远端分支走协程。
     */
    private fun playFrom(positionMs: Long) {
        remoteRetried = false
        releasePlayer()
        binding.error.isVisible = false
        subtitleOn = true

        if (remotePathOf() != null) {
            // 远端没有本地目录可探测，字幕只能靠内嵌轨（两个内核都会自己认）
            subtitleFile = null
            lifecycleScope.launch { playRemote(positionMs) }
            return
        }

        val media = item ?: return
        val file = File(media.filePath)
        if (!file.exists()) {
            showError("文件不存在，请检查 U 盘是否插好")
            return
        }
        // 同名字幕先探测好：ExoPlayer 要显式挂 SubtitleConfiguration，VLC 要 addSlave，
        // 两者都不会自己去找「001_第001集.srt」这种旁边的文件。
        subtitleFile = SubtitleFinder.find(file)
        subtitleFile?.let { Log.i(TAG, "发现字幕「${it.name}」") }

        val uri = Uri.fromFile(file)
        // 本集已经确认过 Exo 播不了，直接走 VLC，别再让它失败一次耽误十几秒
        if (fellBack) startVlc(uri, positionMs) else startPlayer(uri, positionMs)
    }

    /**
     * 远端起播。
     *
     * 直链带 sign 且会过期，**每次起播都要现取**，不能缓存。
     * [relogin] 为 true 时强制重新登录，用于播放中途 403（Alist 重启 / token 失效）。
     */
    private suspend fun playRemote(positionMs: Long, relogin: Boolean = false) {
        val path = remotePathOf() ?: return
        binding.error.isVisible = false
        showOsd(getString(R.string.player_connecting), Formats.clock(positionMs), 15_000)

        val url = runCatching {
            val client = ServiceLocator.alistClient()
            if (relogin) client.relogin()
            client.rawUrl(path)
        }.getOrElse { error ->
            Log.e(TAG, "取直链失败「$path」：${error.message}", error)
            osdHandler.removeCallbacks(hideOsd)
            binding.osd.isVisible = false
            showError(error.message ?: "Alist 连接失败")
            return
        }

        Log.i(TAG, "远端起播「$path」url=${url.take(140)}")
        startPlayer(Uri.parse(url), positionMs)
    }

    @OptIn(UnstableApi::class)
    private fun startPlayer(uri: Uri, positionMs: Long) {
        releasePlayer()
        lastUri = uri
        vlcEnded = false

        // 一套 DataSource 同时服务 file:// 和 http(s)://：
        // DefaultDataSource 按 scheme 分发，底层 http 工厂统一带 UA —— 部分网盘（阿里云盘等）
        // 会校验 UA，不带直接 403；setAllowCrossProtocolRedirects 用于 http → https 的 CDN 跳转。
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(USER_AGENT)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(20_000)
            .setAllowCrossProtocolRedirects(true)

        val exo = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(this, http)))
            .build()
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
                                getString(R.string.player_next_episode, title),
                                currentTimeLabel(),
                                2_600
                            )
                        }
                    }

                    Player.STATE_ENDED -> {
                        // 播完了：savePosition 会把进度归一成 0（下次从头播），避免把片尾位置存进库
                        onEpisodeFinished()
                    }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                Log.i(TAG, "isPlaying=$isPlaying pos=${exo.currentPosition}")
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                Log.i(
                    TAG,
                    "视频尺寸=${videoSize.width}x${videoSize.height} " +
                        "codec=${exo.videoFormat?.codecs} sampleMime=${exo.videoFormat?.sampleMimeType}"
                )
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.e(TAG, "播放错误 code=${error.errorCodeName} ${error.message}", error)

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
                    startVlc(lastUri!!, resume, getString(R.string.player_fallback))
                    return
                }
                showError(error.message ?: "播放失败，可能是格式不受支持")
            }
        })

        Log.i(TAG, "起播 uri=$uri from=${positionMs}ms")

        // 外挂字幕显式挂上去；内嵌字幕靠下面的 preferredTextLanguage 自动选中
        val builder = MediaItem.Builder().setUri(uri)
        val subtitle = subtitleFile
        if (subtitle != null && subtitle.exists()) {
            builder.setSubtitleConfigurations(
                listOf(
                    MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(subtitle))
                        .setMimeType(SubtitleFinder.mimeOf(subtitle))
                        .setLanguage("zh")
                        .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                        .build()
                )
            )
        }

        exo.setMediaItem(builder.build(), positionMs.coerceAtLeast(0L))
        // 默认选中中文文本轨（内嵌字幕大多标 chi/zh）；关字幕时整类禁用
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setPreferredTextLanguage("zh")
            .setSelectUndeterminedTextLanguage(true)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !subtitleOn)
            .build()
        exo.prepare()
        exo.setPlaybackSpeed(speed)
        exo.playWhenReady = true
        updateSpeedBadge()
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
        Log.i(TAG, "libVLC 起播 uri=$uri from=${positionMs}ms")
        engine.play(uri, positionMs, subtitleFile, speed)
        updateSpeedBadge()

        notice?.let { showOsd(it, Formats.clock(positionMs), 2_800) }
    }

    private fun onVlcEvent(event: VlcEngine.Event) {
        // VLC 在解码线程回调，runOnUiThread 排到主线程时页面可能已经退出了
        if (isFinishing || isDestroyed) return
        when (event) {
            VlcEngine.Event.Playing -> {
                osdHandler.removeCallbacks(hideOsd)
                binding.osd.isVisible = false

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
                    showOsd(getString(R.string.player_next_episode, title), currentTimeLabel(), 2_600)
                }
            }

            VlcEngine.Event.EndReached -> {
                vlcEnded = true
                onEpisodeFinished()
            }

            VlcEngine.Event.Error -> {
                osdHandler.removeCallbacks(hideOsd)
                binding.osd.isVisible = false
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
     * 合集里还有下一集就接着播，不再退回列表——孩子看的是连续剧集，
     * 每集结束都要自己再找一次下一集，体验很差。末尾 / 单集 / Alist 点播维持原行为（退出）。
     */
    private fun onEpisodeFinished() {
        if (switching) return
        // 先把这一集标记为「看完」（进度归一成 0），再谈下一集
        savePosition()

        if (collectionId == 0L || WatchController.state.value.restReason != null) {
            // 没有合集（Alist 点播）或者正处在休息状态：不接力，直接退出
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

    private fun switchTo(next: MediaItemEntity) {
        item = next
        directPath = null
        savedPosition = resumePositionOf(next)
        // 换集重新给 ExoPlayer 一次机会：上一集播不了不代表这一集也不行
        fellBack = false
        // 起播时 OSD 会被 STATE_READY 清掉，标题留到画面出来那一刻再显示
        pendingNextTitle = next.displayTitle
        playFrom(savedPosition)
        switching = false
    }

    private fun releasePlayer() {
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

    private fun launchRest(reason: RestReason) {
        startActivity(
            Intent(this, RestOverlayActivity::class.java)
                .putExtra(RestOverlayActivity.EXTRA_REASON, reason.name)
        )
        finish()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                // 只在第一下响应：长按会连续补发 down（repeatCount 递增），
                // 否则按住 OK 会疯狂暂停/播放，画面一直在闪。
                if (down && event.repeatCount == 0) togglePlay()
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
                return true
            }

            // 快进 / 快退：单击 10 秒，连按加长到 30 秒、1 分钟
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (down) seekBy(seekStep(event.repeatCount))
                return true
            }

            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (down) seekBy(-seekStep(event.repeatCount))
                return true
            }

            // 上 / 下切换播放速度
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (down) changeSpeed(1)
                return true
            }

            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (down) changeSpeed(-1)
                return true
            }

            KeyEvent.KEYCODE_MENU -> {
                if (down && event.repeatCount == 0) {
                    // 短按看按键说明，长按切字幕开关
                    if (event.isLongPress) {
                        toggleSubtitle()
                    } else {
                        showOsd(getString(R.string.player_osd_help), currentTimeLabel(), 4000)
                    }
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun togglePlay() {
        val engine = vlc
        if (engine != null) {
            // VLC 的 pause 是异步的，isPlaying 不会立刻翻转，自己记一份状态
            vlcPaused = !vlcPaused
            if (vlcPaused) engine.pause() else engine.play()
            WatchController.setPlaying(!vlcPaused)
            showOsd(
                if (vlcPaused) getString(R.string.player_osd_pause)
                else getString(R.string.player_osd_play),
                currentTimeLabel(),
                1500
            )
            return
        }

        val exo = player ?: return
        exo.playWhenReady = !exo.playWhenReady
        WatchController.setPlaying(exo.playWhenReady)
        showOsd(
            if (exo.playWhenReady) getString(R.string.player_osd_play)
            else getString(R.string.player_osd_pause),
            currentTimeLabel(),
            1500
        )
    }

    /**
     * 字幕开关。
     *
     * Exo：禁用/启用整类 TEXT 轨道（外挂与内嵌一起生效）。
     * VLC：spuTrack 置 -1 为关，恢复时选第一条可用轨。
     * 片源本来就没有字幕轨时给一句提示，别让孩子以为坏了。
     */
    private fun toggleSubtitle() {
        val engine = vlc
        if (engine != null) {
            if (!engine.hasSubtitleTracks) {
                showOsd(getString(R.string.player_subtitle_none), currentTimeLabel(), 1800)
                return
            }
            val on = engine.toggleSubtitle()
            subtitleOn = on
            showOsd(
                if (on) getString(R.string.player_subtitle_on) else getString(R.string.player_subtitle_off),
                currentTimeLabel(),
                1800
            )
            return
        }

        val exo = player ?: return
        val hasText = exo.currentTracks.groups.any { it.type == C.TRACK_TYPE_TEXT }
        if (!hasText && subtitleFile == null) {
            showOsd(getString(R.string.player_subtitle_none), currentTimeLabel(), 1800)
            return
        }
        subtitleOn = !subtitleOn
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !subtitleOn)
            .build()
        showOsd(
            if (subtitleOn) getString(R.string.player_subtitle_on)
            else getString(R.string.player_subtitle_off),
            currentTimeLabel(),
            1800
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
        speedIndex = (speedIndex + direction).coerceIn(0, SPEEDS.size - 1)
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

    override fun onStop() {
        super.onStop()
        savePosition()
        if (!isChangingConfigurations) {
            releasePlayer()
            WatchController.setPlaying(false)
            WatchTimerService.stopIfIdle(this)
        }
    }

    override fun onDestroy() {
        progressJob?.cancel()
        osdHandler.removeCallbacks(hideOsd)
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
        const val EXTRA_MEDIA_ID = "extra_media_id"

        /** 所属合集：有值则播完自动接着播下一集 */
        const val EXTRA_COLLECTION_ID = "extra_collection_id"

        /** Alist 网盘浏览点播：值是在 Alist 内的绝对路径，不经过媒体库 */
        const val EXTRA_REMOTE_PATH = "extra_remote_path"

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
