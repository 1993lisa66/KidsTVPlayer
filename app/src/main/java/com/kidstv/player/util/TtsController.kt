package com.kidstv.player.util

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.util.Log

/**
 * 语音播报：电视端没有系统 TTS 引擎，改用打包进来的预录 mp3。
 *
 * - [init] 保存 application context；[play] 加载 res/raw 下的音频；
 * - 单 MediaPlayer 实例，新的播报会打断上一条（QUEUE_FLUSH 语义）；
 * - 播完自动 release，避免占用音频焦点。
 */
object TtsController {

    private const val TAG = "TtsController"
    private var mp: MediaPlayer? = null
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun play(resId: Int) {
        val ctx = appContext ?: return
        stopInternal()
        val m = MediaPlayer.create(ctx, resId) ?: run {
            Log.w(TAG, "无法加载音频 resId=$resId")
            return
        }
        m.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        m.setOnCompletionListener {
            runCatching { it.release() }
            if (mp === it) mp = null
        }
        m.setOnErrorListener { it, _, _ ->
            runCatching { it.release() }
            if (mp === it) mp = null
            true
        }
        m.start()
        mp = m
    }

    fun stop() {
        stopInternal()
    }

    private fun stopInternal() {
        val m = mp ?: return
        mp = null
        runCatching { if (m.isPlaying) m.stop() }
        runCatching { m.release() }
    }
}
