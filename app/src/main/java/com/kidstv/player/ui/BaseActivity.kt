package com.kidstv.player.ui

import android.content.Context
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatActivity

/**
 * 全屏页面的密度基准。
 *
 * 设计稿（design/boards）按 **1920×1080 画布、1dp = 1px** 出图，规格书里也写着
 * 「安全区左右 48dp、上下 32dp @1920×1080，1dp = 1px」。而真机 density = 320，
 * 也就是 1dp = 2px —— 布局里照设计稿抄的 48 会渲染成 96px，整屏元素因此比稿子大一倍
 * （真机走查：「页面元素整体较大」）。
 *
 * 这里按屏幕宽度把 density 折回设计稿基准：1920 宽时 1dp = 1px，4K 屏等比放大，
 * 1280 的盒子等比缩小。这样布局里写的数字就是设计稿上的像素数，逐个对齐才有意义，
 * 也不用把上千个 dp 值手工折半。
 *
 * 注意：只改 densityDpi，不动 fontScale —— 用户在系统里放大的字号仍然生效。
 */
open class BaseActivity : AppCompatActivity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(withDesignDensity(newBase))
    }

    companion object {
        /** 设计稿画布宽度（px），见 design/UI-SPEC.md 安全区说明 */
        private const val DESIGN_WIDTH_PX = 1920f

        fun withDesignDensity(base: Context): Context {
            val widthPx = base.resources.displayMetrics.widthPixels
            if (widthPx <= 0) return base
            val scale = widthPx / DESIGN_WIDTH_PX
            val config = Configuration(base.resources.configuration)
            config.densityDpi = (160 * scale).toInt().coerceAtLeast(72)
            return base.createConfigurationContext(config)
        }
    }
}
