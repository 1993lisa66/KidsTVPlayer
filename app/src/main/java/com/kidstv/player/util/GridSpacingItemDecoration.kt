package com.kidstv.player.util

import android.graphics.Rect
import android.view.View
import androidx.recyclerview.widget.RecyclerView

/**
 * 网格间距（不含边缘），避免 item 用 margin 造成焦点裁剪。
 *
 * 边缘必须留 0：RecyclerView 自己已经有 safe_h 的 padding，这里再补一份，
 * 首列就比顶部标题／分类行向内缩 12dp —— 真机上肉眼能看出「卡片行没对齐」。
 *
 * 两种模式：
 *  1. 不给 [cardWidthPx]：间距均分到左右两半，卡片之间是完整的 spacingPx。
 *     适合卡片自己撑满格子的场景。
 *  2. 给了 [cardWidthPx]：GridLayoutManager 把内容等分成 spanCount 格，
 *     卡片定宽时每格会剩下余量，直接左右各给一半会让间距变成「间距 + 余量」。
 *     这里按「第 i 张卡左边 = i×(卡宽+间距)」反推每格的左右偏移，
 *     卡片之间才是精确的 spacingPx。
 *     例：1752 宽 6 格 = 292/格，卡 272 → 每格余 20；每列左移 4，
 *     相邻卡片之间正好 24，最后一列右偏移刚好是 0。
 */
class GridSpacingItemDecoration(
    private val spacingPx: Int,
    private val spanCount: Int = 4,
    private val cardWidthPx: Int = 0,
    /** 首行上方是否也留一个间距（贴着标题的列表要留，绝对定位的网格不要） */
    private val topGapOnFirstRow: Boolean = true
) : RecyclerView.ItemDecoration() {

    override fun getItemOffsets(
        outRect: Rect,
        view: View,
        parent: RecyclerView,
        state: RecyclerView.State
    ) {
        val position = parent.getChildAdapterPosition(view)
        if (position == RecyclerView.NO_POSITION) return

        val column = position % spanCount
        val totalWidth = parent.width - parent.paddingLeft - parent.paddingRight
        if (cardWidthPx > 0 && totalWidth > 0) {
            val cell = totalWidth / spanCount
            val left = column * (cardWidthPx + spacingPx - cell)
            outRect.left = left.coerceAtLeast(0)
            outRect.right = (cell - cardWidthPx - left).coerceAtLeast(0)
        } else {
            val half = spacingPx / 2
            outRect.left = if (column == 0) 0 else half
            outRect.right = if (column == spanCount - 1) 0 else half
        }
        outRect.top = if (topGapOnFirstRow && position < spanCount) spacingPx else 0
        outRect.bottom = spacingPx
    }
}
