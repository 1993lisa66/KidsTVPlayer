package com.kidstv.player.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import com.kidstv.player.R
import com.kidstv.player.core.ServiceLocator
import com.kidstv.player.data.db.MediaItemEntity
import com.kidstv.player.databinding.ActivityPlayerBinding
import com.kidstv.player.util.Formats
import com.kidstv.player.watch.RestReason
import com.kidstv.player.watch.WatchController
import com.kidstv.player.watch.WatchTimerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/**
 * 播放页：Media3 播放 + 计时服务联动 + 进度记忆。
 * 休息时释放解码器（省内存），解锁后从原位置续播。
 */
class PlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlayerBinding
    private var player: ExoPlayer? = null
    private var item: MediaItemEntity? = null
    private var savedPosition = 0L
    private var progressJob: Job? = null
    private var wasResting = false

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
        if (mediaId == 0L) {
            finish()
            return
        }

        lifecycleScope.launch {
            val settings = ServiceLocator.settings
            val counters = settings.rolloverIfNeeded()
            val config = settings.config()
            WatchController.applyConfig(config, counters)

            val media = ServiceLocator.repository.media(mediaId)
            if (media == null) {
                finish()
                return@launch
            }
            item = media
            savedPosition = media.positionMs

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

    private fun startWatchService() {
        WatchTimerService.start(this)
        WatchController.setPlaying(true)
    }

    private fun playFrom(positionMs: Long) {
        val media = item ?: return
        val file = File(media.filePath)
        if (!file.exists()) {
            showError("文件不存在，请检查 U 盘是否插好")
            return
        }

        releasePlayer()

        val exo = ExoPlayer.Builder(this).build()
        player = exo
        binding.playerView.player = exo
        binding.error.isVisible = false

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                Log.i(
                    TAG,
                    "播放状态=${stateName(playbackState)} isPlaying=${exo.isPlaying} " +
                        "pos=${exo.currentPosition} dur=${exo.duration} buffered=${exo.bufferedPosition}"
                )
                when (playbackState) {
                    Player.STATE_READY -> {
                        val duration = exo.duration
                        if (duration > 0) {
                            ServiceLocator.appScope.launch(Dispatchers.IO) {
                                ServiceLocator.repository.saveDuration(media.id, duration)
                            }
                        }
                    }

                    Player.STATE_ENDED -> {
                        savePosition()
                        finish()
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
                showError(error.message ?: "播放失败，可能是格式不受支持")
            }
        })

        Log.i(TAG, "起播 ${file.absolutePath} from=${positionMs}ms size=${file.length()}")

        exo.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)), positionMs.coerceAtLeast(0L))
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
        val media = item ?: return
        val position = player?.currentPosition ?: savedPosition
        savedPosition = position
        ServiceLocator.appScope.launch(Dispatchers.IO) {
            ServiceLocator.repository.saveProgress(media.id, position)
        }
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
                if (down) togglePlay()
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

        /** 慢放 → 常速 → 加速。索引 2 即 1.0x */
        private val SPEEDS = floatArrayOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        private const val DEFAULT_SPEED_INDEX = 2
    }
}
