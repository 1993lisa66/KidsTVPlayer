package com.kidstv.player.util

import android.graphics.Rect
import android.view.View
import androidx.recyclerview.widget.RecyclerView

/** 网格间距（不含边缘），避免 item 用 margin 造成焦点裁剪 */
class GridSpacingItemDecoration(
    private val spacingPx: Int,
    private val spanCount: Int = 4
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
        outRect.left = spacingPx - column * spacingPx / spanCount
        outRect.right = (column + 1) * spacingPx / spanCount
        outRect.top = if (position < spanCount) spacingPx else 0
        outRect.bottom = spacingPx
    }
}
