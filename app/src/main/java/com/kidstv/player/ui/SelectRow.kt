package com.kidstv.player.ui

import android.content.Context
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.kidstv.player.R

/**
 * 只能"选"、不能"打字"的配置行。
 *
 * 电视遥控器没有数字键也没有软键盘，任何需要输入框的配置都填不进去。
 * 所以电视端只保留这类左右切换的选项行，精确数值交给局域网网页端。
 */
class SelectRow @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {

    private val labelView = TextView(context)
    private val valueView = TextView(context)
    private val hintView = TextView(context)

    private var labels: List<String> = emptyList()
    private var index = 0

    /** 值变化回调；[notify]=true 时才触发，代码里回填不会误触发写库 */
    var onValueChanged: ((Int) -> Unit)? = null

    val selectedIndex: Int get() = index

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isFocusable = true
        isFocusableInTouchMode = true
        background = ContextCompat.getDrawable(context, R.drawable.bg_row)
        val padH = dp(18)
        val padV = dp(14)
        setPadding(padH, padV, padH, padV)

        labelView.apply {
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        }
        valueView.apply {
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
            setTextColor(ContextCompat.getColor(context, R.color.accent))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setPadding(dp(12), 0, dp(12), 0)
        }
        hintView.apply {
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
            text = "◀ ▶"
            setTextColor(ContextCompat.getColor(context, R.color.text_dim))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }

        addView(labelView)
        addView(valueView)
        addView(hintView)

        setOnFocusChangeListener { _, hasFocus ->
            labelView.setTextColor(
                ContextCompat.getColor(
                    context,
                    if (hasFocus) R.color.text_primary else R.color.text_secondary
                )
            )
            animate().scaleX(if (hasFocus) 1.01f else 1f)
                .scaleY(if (hasFocus) 1.01f else 1f).setDuration(110).start()
        }
    }

    fun setLabel(text: String) {
        labelView.text = text
    }

    /** 回填配置用，不触发回调 */
    fun setSelection(labels: List<String>, selected: Int) {
        this.labels = labels
        this.index = selected.coerceIn(0, (labels.size - 1).coerceAtLeast(0))
        render()
    }

    /** 当前值被网页端改成了列表外的数字时，把它插进选项里，避免显示成别的档位 */
    fun optionsWithCurrent(base: List<Int>, current: Int): Pair<List<Int>, Int> {
        val all = (base + current).distinct().sorted()
        return all to all.indexOf(current).coerceAtLeast(0)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    step(-1)
                    return true
                }

                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    step(1)
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun step(delta: Int) {
        if (labels.size <= 1) return
        index = (index + delta + labels.size) % labels.size
        render()
        onValueChanged?.invoke(index)
    }

    private fun render() {
        valueView.text = labels.getOrElse(index) { "" }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
