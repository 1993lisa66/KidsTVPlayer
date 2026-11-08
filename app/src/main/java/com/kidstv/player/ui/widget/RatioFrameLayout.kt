package com.kidstv.player.ui.widget

import android.content.Context
import android.util.AttributeSet
import android.widget.FrameLayout

/**
 * 固定宽高比的容器，只按宽度算高度。
 *
 * 直播预览窗要贴着画面走：PlayerView 自己会 letterbox，但边框如果套在「整块剩余区域」上，
 * 就会变成一个大黑框里浮着一个小画面。这里把容器压成 16:9，边框正好包住画面。
 */
class RatioFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    /** 宽 / 高。默认 16:9 */
    var ratio: Float = 16f / 9f
        set(value) {
            if (value <= 0f || value == field) return
            field = value
            requestLayout()
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val maxHeight = MeasureSpec.getSize(heightMeasureSpec)
        var height = (width / ratio).toInt()

        // 屏幕太矮时以高度为准反算宽度，避免画面被挤到屏幕外
        if (maxHeight > 0 && height > maxHeight && MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            height = maxHeight
        }

        super.onMeasure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY)
        )
    }
}
