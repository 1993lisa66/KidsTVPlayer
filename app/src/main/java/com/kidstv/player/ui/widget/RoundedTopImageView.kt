package com.kidstv.player.ui.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Path
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatImageView

/**
 * 只把上面两个角裁圆的海报 ImageView。
 *
 * 卡片背景（bg_card）是圆角的，但封面是子 View，会整块画在背景之上：
 * 图片的直角会把卡片的圆角盖掉，连焦点描边都被顶边那条 200dp 宽的图遮住，
 * 看起来就像"卡片上半部分被遮挡、没有边框"。
 *
 * 为什么不直接用 clipToOutline：它依赖背景 Drawable 的 outline，
 * 而卡片背景是 selector（StateListDrawable），返回的是空 outline，等于不裁；
 * Outline.setPath() 又要到 API 30 才公开，Android 9 上直接 NoSuchMethodError。
 * 所以这里在 onDraw 里 clipPath —— 上圆下直的矩形是凸的，硬件加速下可用。
 */
class RoundedTopImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatImageView(context, attrs, defStyleAttr) {

    private val clipPath = Path()

    /** 顶部两个角的半径（px）；<=0 表示不裁 */
    var topRadiusPx: Float = 0f

    init {
        // 默认 8dp，和 bg_card 的圆角一致
        topRadiusPx = 8f * resources.displayMetrics.density
    }

    override fun onDraw(canvas: Canvas) {
        val radius = topRadiusPx.coerceAtMost(height / 2f)
        if (radius <= 0f || width == 0 || height == 0) {
            super.onDraw(canvas)
            return
        }
        val save = canvas.save()
        clipPath.reset()
        clipPath.addRoundRect(
            0f, 0f, width.toFloat(), height.toFloat(),
            floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f),
            Path.Direction.CW
        )
        canvas.clipPath(clipPath)
        super.onDraw(canvas)
        canvas.restoreToCount(save)
    }
}
