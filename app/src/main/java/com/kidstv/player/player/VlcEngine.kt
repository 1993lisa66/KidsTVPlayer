package com.kidstv.player.player

import android.content.Context
import android.net.Uri
import android.util.Log
import android.view.ViewGroup
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.File

/**
 * libVLC 兜底内核。
 *
 * 只在 ExoPlayer 明确报错（硬解不支持 / 容器解析失败）时使用：
 *  - VLC 自带全套软解与容错，能吃掉 RMVB、WMV、VP6、HEVC 10bit、压制异常这几类
 *  - 代价是软解吃 CPU：1080p 通常够用，4K 会卡，所以它是「兜底」而不是主力
 *
 * 事件一律回调到主线程（VLC 在解码线程抛事件，直接碰 View 会崩）。
 */
class VlcEngine(
    context: Context,
    private val host: ViewGroup,
    private val onEvent: (Event) -> Unit
) {

    enum class Event { Playing, EndReached, Error }

    private val appContext = context
    private var libVlc: LibVLC? = null
    private var player: MediaPlayer? = null
    private var layout: VLCVideoLayout? = null

    /** 起播位置：VLC 在 Playing 之前 setTime 常被丢弃，等第一帧出来再 seek */
    private var pendingSeekMs = 0L

    /** 已经播放过一帧：用于区分「真正的 EndReached」和起播失败 */
    private var started = false

    /** 有没有可用字幕轨（内嵌 + 已加载的外挂） */
    val hasSubtitleTracks: Boolean
        get() = player?.spuTracks?.any { it.id >= 0 } == true

    val isPlaying: Boolean get() = player?.isPlaying == true

    val positionMs: Long
        get() = player?.time?.takeIf { it > 0L } ?: 0L

    val durationMs: Long
        get() = player?.length?.takeIf { it > 0L } ?: 0L

    var speed: Float
        get() = player?.rate ?: 1f
        set(value) {
            // VLC 的 rate 合法区间是 0.25x ~ 4x，越界会被静默截断
            player?.rate = value.coerceIn(0.25f, 4f)
        }

    /**
     * 起播。
     *
     * @param subtitle 外挂字幕文件；null 表示没有。内嵌字幕 VLC 自己会认。
     */
    fun play(uri: Uri, startPositionMs: Long, subtitle: File?, speed: Float) {
        release()
        started = false
        pendingSeekMs = startPositionMs.coerceAtLeast(0L)

        val vlc = runCatching { LibVLC(appContext, buildOptions()) }
            .onFailure { Log.e(TAG, "LibVLC 初始化失败：${it.message}", it) }
            .getOrNull() ?: run { onEvent(Event.Error); return }
        libVlc = vlc

        val mp = runCatching { MediaPlayer(vlc) }
            .onFailure { Log.e(TAG, "MediaPlayer 创建失败：${it.message}", it) }
            .getOrNull()
        if (mp == null) {
            release()
            onEvent(Event.Error)
            return
        }
        player = mp

        // VLC 必须挂在一个 VLCVideoLayout 上才有画面（内部自己管 Surface 与尺寸）
        val view = VLCVideoLayout(appContext)
        layout = view
        host.removeAllViews()
        host.addView(
            view,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        // subtitles=true：让 VLC 额外挂一层字幕 surface。
        // 传 false 时内嵌字幕只画在视频帧里，外挂 ASS 的定位/描边会失效，
        // 官方 demo 也是 true（ENABLE_SUBTITLES）。
        runCatching { mp.attachViews(view, null, true, false) }
            .onFailure { Log.e(TAG, "attachViews 失败：${it.message}", it) }

        mp.setEventListener { event ->
            when (event.type) {
                MediaPlayer.Event.Playing -> {
                    if (!started) {
                        started = true
                        if (pendingSeekMs > 0L) {
                            mp.time = pendingSeekMs
                            pendingSeekMs = 0L
                        }
                    }
                    onEvent(Event.Playing)
                }

                MediaPlayer.Event.EndReached -> onEvent(Event.EndReached)
                MediaPlayer.Event.EncounteredError -> {
                    Log.e(TAG, "VLC 播放失败 uri=$uri")
                    onEvent(Event.Error)
                }
            }
        }

        val media = runCatching { Media(vlc, uri) }.getOrNull()
        if (media == null) {
            release()
            onEvent(Event.Error)
            return
        }
        // 先试硬解（能硬解就省 CPU），VLC 内部失败会自动退回软解
        runCatching { media.setHWDecoderEnabled(true, false) }
        playerMedia(mp, media)
        media.release()

        mp.rate = speed.coerceIn(0.25f, 4f)
        mp.play()

        // 本地字幕：addSlave 比 media option 更可靠（远端 uri 的 path 不是本地路径）
        if (subtitle != null && subtitle.exists()) {
            runCatching {
                mp.addSlave(IMedia.Slave.Type.Subtitle, Uri.fromFile(subtitle), true)
            }.onFailure { Log.w(TAG, "加载字幕失败「${subtitle.name}」：${it.message}") }
        }
    }

    private fun playerMedia(mp: MediaPlayer, media: Media) {
        runCatching { mp.media = media }
            .onFailure { Log.e(TAG, "设置 media 失败：${it.message}", it) }
    }

    /** 字幕开关。返回切换后是否处于「开」 */
    fun toggleSubtitle(): Boolean {
        val mp = player ?: return false
        val tracks = runCatching { mp.spuTracks }.getOrNull().orEmpty()
        val usable = tracks.filter { it.id >= 0 }
        if (usable.isEmpty()) return false

        val off = mp.spuTrack < 0
        mp.spuTrack = if (off) usable.first().id.toInt() else -1
        return off
    }

    fun seekTo(positionMs: Long) {
        player?.time = positionMs.coerceAtLeast(0L)
    }

    fun play() {
        player?.play()
    }

    fun pause() {
        player?.pause()
    }

    fun release() {
        val mp = player
        player = null
        runCatching {
            mp?.setEventListener(null)
            mp?.stop()
            mp?.detachViews()
            mp?.release()
        }
        layout?.let { runCatching { it.removeAllViews() } }
        layout = null
        host.removeAllViews()
        runCatching { libVlc?.release() }
        libVlc = null
        started = false
        pendingSeekMs = 0L
    }

    private fun buildOptions(): ArrayList<String> = arrayListOf(
        // 软解时宁可掉帧也别跳时间轴，动画片跳帧会看起来一卡一卡的
        "--no-drop-late-frames",
        "--no-skip-frames",
        // 倍速不变调
        "--audio-time-stretch"
    )

    companion object {
        private const val TAG = "KidsTV"
    }
}
