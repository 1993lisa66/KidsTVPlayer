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
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.kidstv.player.R
import com.kidstv.player.core.ServiceLocator
import com.kidstv.player.data.db.MediaItemEntity
import com.kidstv.player.databinding.ActivityPlayerBinding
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

/**
 * 播放页：Media3 播放 + 计时服务联动 + 进度记忆。
 * 休息时释放解码器（省内存），解锁后从原位置续播。
 */
class PlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlayerBinding
    private var player: ExoPlayer? = null
    private var item: MediaItemEntity? = null

    /**
     * Alist 网盘浏览点播的远端路径。
     *
     * 这条入口刻意不写库：Alist 内容只从「Alist 网盘」里挑着看，不同步进海报墙，
     * 所以没有 mediaId。观看计时 / 熄屏遮罩照常（它们挂在 WatchController 上），
     * 只有进度记忆是本会话内的，强退后不保留。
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

            if (isLocked(config.dailyEnabled, config.dailySec, counters.dailyTotalSec, counters.dailyBonusMinutes)) {
                launchRest(RestReason.DAILY_LIMIT)
                return@launch
            }

            startWatchService()
            playFrom(savedPosition)
            observeRestState()
            startProgressSaver()
        }
    }

    private fun isLocked(enabled: Boolean, dailySec: Long, usedSec: Long, bonusMinutes: Int): Boolean =
        enabled && usedSec >= dailySec + bonusMinutes * 60L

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
    private fun normalizePosition(exo: ExoPlayer?, rawPosition: Long): Long {
        if (exo != null && exo.playbackState == Player.STATE_ENDED) return 0L
        val position = rawPosition.coerceAtLeast(0L)
        val duration = exo?.duration?.takeIf { it > 0L } ?: item?.durationMs ?: 0L
        if (duration > 0L && position >= duration - TAIL_GUARD_MS) return 0L
        return position
    }

    private fun startWatchService() {
        WatchTimerService.start(this)
        WatchController.setPlaying(true)
    }

    /**
     * 起播。本地文件直接给 File；Alist 网盘点播必须先换带签名的直链，
     * 那是网络往返，不能放在主线程，所以远端分支走协程。
     */
    private fun playFrom(positionMs: Long) {
        remoteRetried = false
        releasePlayer()
        binding.error.isVisible = false

        if (directPath != null) {
            lifecycleScope.launch { playRemote(positionMs) }
            return
        }

        val media = item ?: return
        val file = File(media.filePath)
        if (!file.exists()) {
            showError("文件不存在，请检查 U 盘是否插好")
            return
        }
        startPlayer(Uri.fromFile(file), positionMs)
    }

    /**
     * 远端起播。
     *
     * 直链带 sign 且会过期，**每次起播都要现取**，不能缓存。
     * [relogin] 为 true 时强制重新登录，用于播放中途 403（Alist 重启 / token 失效）。
     */
    private suspend fun playRemote(positionMs: Long, relogin: Boolean = false) {
        val path = directPath ?: return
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
                val retryable = directPath != null && !remoteRetried &&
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
                showError(error.message ?: "播放失败，可能是格式不受支持")
            }
        })

        Log.i(TAG, "起播 uri=$uri from=${positionMs}ms")
        exo.setMediaItem(MediaItem.fromUri(uri), positionMs.coerceAtLeast(0L))
        exo.prepare()
        exo.setPlaybackSpeed(speed)
        exo.playWhenReady = true
        updateSpeedBadge()
    }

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
                if (player?.isPlaying == true) savePosition()
            }
        }
    }

    private fun savePosition() {
        val exo = player
        val ended = exo?.playbackState == Player.STATE_ENDED
        // 播到结尾时 currentPosition 就是 duration，原样存库会让下次起播直接落在片尾
        val position = normalizePosition(exo, exo?.currentPosition ?: savedPosition)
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
        list.drop(index + 1).firstOrNull { File(it.filePath).exists() }?.let { return it }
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
                ?.firstOrNull { File(it.filePath).exists() }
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
        binding.playerView.player = null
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
                player?.play()
                WatchController.setPlaying(true)
                return true
            }

            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                player?.pause()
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
                if (down) showOsd(getString(R.string.player_osd_help), currentTimeLabel(), 4000)
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun togglePlay() {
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

    /** 按住不放时逐步加长步长，避免 20 分钟的视频要按上百次 */
    private fun seekStep(repeatCount: Int): Long = when {
        repeatCount >= 8 -> 60_000L
        repeatCount >= 3 -> 30_000L
        else -> 10_000L
    }

    private fun seekBy(deltaMs: Long) {
        val exo = player ?: return
        val duration = exo.duration.takeIf { it > 0L } ?: Long.MAX_VALUE
        val target = (exo.currentPosition + deltaMs).coerceIn(0L, duration)
        exo.seekTo(target)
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
        val exo = player
        val position = exo?.currentPosition ?: savedPosition
        val duration = exo?.duration?.takeIf { it > 0L } ?: item?.durationMs ?: 0L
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
