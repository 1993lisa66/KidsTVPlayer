package com.kidstv.player.ui

import android.graphics.Color
import android.os.Build
import android.view.View
import androidx.core.content.ContextCompat
import com.kidstv.player.R

/**
 * 焦点三重反馈的唯一实现（G-09）。
 *
 * 规格：**放大 1.04 + 2dp brand 描边 + 8dp brand 光晕 + ≤120ms**。
 * 描边由各控件的 `bg_*` selector（`strokeAlign=OUTSIDE`）负责，这里只做放大与光晕。
 *
 * 光晕以前用 `elevation = 16f` 硬抬，结果是灰色投影 —— 在深色底上根本看不出来。
 * API 28+ 给系统投影上色（`outlineAmbientShadowColor`），同一份 elevation 就变成暖金发光；
 * 低于 28 只能退回中性投影，但尺寸已经是规格里的 8dp，不再各写各的。
 *
 * 所有条目/按钮都走这一个函数，避免再出现 1.01 / 1.02 / 1.06 / 1.07 五种缩放并存。
 */
object FocusFx {

    const val SCALE = 1.04f
    const val DURATION_MS = 120L

    /**
     * @param scale 卡片可以略放大，整行列表项建议传 1f（缩放行会把相邻行挤变形）
     * @param onFocus 额外要处理的状态变化（改文字色、换图标等），在下发缩放之后调用
     */
    fun attach(view: View, scale: Float = SCALE, onFocus: ((Boolean) -> Unit)? = null) {
        view.onFocusChangeListener = View.OnFocusChangeListener { v, hasFocus ->
            apply(v, hasFocus, scale)
            onFocus?.invoke(hasFocus)
        }
        // 已经聚焦的控件在复用时补一次，避免 RecyclerView 回收后光环丢失
        if (view.hasFocus()) apply(view, true, scale)
    }

    private fun apply(view: View, hasFocus: Boolean, scale: Float) {
        val target = if (hasFocus) scale else 1f
        view.animate()
            .scaleX(target)
            .scaleY(target)
            .setDuration(DURATION_MS)
            .start()

        val glow = view.resources.getDimension(R.dimen.focus_glow)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val color = if (hasFocus) {
                ContextCompat.getColor(view.context, R.color.brand)
            } else {
                Color.BLACK
            }
            view.outlineAmbientShadowColor = color
            view.outlineSpotShadowColor = color
        }
        view.elevation = if (hasFocus) glow else 0f
    }
}
