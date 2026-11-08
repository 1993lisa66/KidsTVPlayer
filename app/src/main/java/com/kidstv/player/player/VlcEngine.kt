package com.kidstv.player.player

import android.content.Context
import android.net.Uri
import android.util.Log
import android.view.ViewGroup
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout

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
     * 字幕整体关闭：不挂字幕 surface、不加载外挂、并把内嵌字幕轨置为不可用。
     * 之前接过字幕，实机效果（字号/描边/位置）不可接受，已整体移除。
     *
     * @param auth WebDAV 这类需要鉴权的地址：libVLC 不走 OkHttp，拿不到
     *             `Authorization` 头，只能用 `:http-user` / `:http-pwd` 两个 media option。
     */
    /**
     * 起播。
     *
     * 字幕整体关闭：不挂字幕 surface、不加载外挂、并把内嵌字幕轨置为不可用。
     * 之前接过字幕，实机效果（字号/描边/位置）不可接受，已整体移除。
     *
     * WebDAV 的鉴权**不在这个类里做**，而是由调用方把账号密码拼进 URL
     * （见 StorageSource.playerUrl）。libVLC 3.0.21 上试过两条路都不通：
     *   - `media.addOption(":http-user=…")`：不报错，但请求根本不带 Authorization；
     *   - `LibVLC(…, arrayListOf("--http-user=…"))`：直接 can't create LibVLC instance，
     *     这台机器的构建没注册这个配置项。
     * URL userinfo 是 VLC 自己解析的，不依赖配置项。
     */
    fun play(uri: Uri, startPositionMs: Long, speed: Float) {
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
        // 第三个参数是「要不要额外挂字幕 surface」，字幕已整体移除，这里传 false，
        // 只保留 libVLC 自己的画面层，少一层合成也少一处兼容问题。
        runCatching { mp.attachViews(view, null, false, false) }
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
        // 内嵌字幕轨一并关掉：容器里带的字幕会被 libVLC 默认渲染，
        // 效果同样不可控，直接在最前面禁掉
        runCatching { media.addOption(":no-spu") }
        playerMedia(mp, media)
        media.release()

        mp.rate = speed.coerceIn(0.25f, 4f)
        mp.play()
    }

    private fun playerMedia(mp: MediaPlayer, media: Media) {
        runCatching { mp.media = media }
            .onFailure { Log.e(TAG, "设置 media 失败：${it.message}", it) }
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

    /**
     * libVLC 全局参数。
     *
     * 只放这台机器上验证过能被接受的项：多传一个未注册的配置项，libvlc 会直接
     * 返回 null（表现为「can't create LibVLC instance」），所以别在这里加
     * `--http-user` 之类没确认过的参数。
     */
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
