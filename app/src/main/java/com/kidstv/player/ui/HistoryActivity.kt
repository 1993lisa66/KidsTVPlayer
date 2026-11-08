package com.kidstv.player.ui

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import com.kidstv.player.R
import com.kidstv.player.core.ServiceLocator
import com.kidstv.player.data.MediaRepository
import com.kidstv.player.data.db.ResumeItem
import com.kidstv.player.databinding.ActivityHistoryBinding
import com.kidstv.player.util.GridSpacingItemDecoration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * 播放历史：最近 7 天、最多 40 条，含已看完的。
 *
 * 以前只有首页那一张「继续观看」卡，等于只记得最近一部片子——孩子看了几集汪汪队
 * 再去看别的，之前那部的进度就再也找不回来了。这里把记录摊开成网格：
 * OK 继续播放、长按 OK 删除单条（只清记录，不删文件）。
 *
 * 布局与首页海报墙完全一致（4 列 / 200x112 封面 / 12dp 间距），只是每张卡多一条
 * 进度和播放时间——共用一个视觉语言，孩子不用重新学怎么找东西。
 *
 * 超过 [MediaRepository.HISTORY_RETENTION_DAYS] 天的记录会被清掉（每次冷启动一次，
 * 进这个页面再补一次），所以列表里的条目都是"这周看的"。
 */
class HistoryActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHistoryBinding
    private val adapter = HistoryAdapter(
        onOpen = { openPlayer(it) },
        onDelete = { confirmDelete(it) }
    )

    /** 只在首次拿到数据时定位焦点，之后数据库刷新不抢焦点 */
    private var initialFocusDone = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityHistoryBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // 与首页海报墙同一套网格参数（4 列 / 12dp 间距 / 40dp 边距）：
        // 历史页看起来就是"同一面墙换了个筛选条件"，而不是另一个 App。
        binding.list.layoutManager = GridLayoutManager(this, GRID_SPAN)
        binding.list.adapter = adapter
        // 与首页同理：列表频繁刷新时条目动画会让封面闪
        binding.list.itemAnimator = null
        binding.list.addItemDecoration(
            GridSpacingItemDecoration(
                resources.getDimensionPixelSize(R.dimen.card_spacing),
                GRID_SPAN
            )
        )

        // 冷启动已经清过一次，但电视盒子常年待机、进程可能好几天不退出，
        // 这里再清一次，保证「打开历史页看到的都是一周内的」。
        // 幂等且极快（一条 UPDATE），放在 observe 之前，避免先闪一下过期条目。
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { ServiceLocator.repository.expireHistory() }
        }

        observe()
    }

    private fun observe() {
        lifecycleScope.launch {
            ServiceLocator.repository.observeHistory().collect { list ->
                adapter.submitList(list)
                binding.count.text =
                    if (list.isEmpty()) "" else getString(
                        R.string.history_count,
                        MediaRepository.HISTORY_RETENTION_DAYS,
                        list.size
                    )
                binding.empty.isVisible = list.isEmpty()
                binding.list.isVisible = list.isNotEmpty()

                if (!initialFocusDone && list.isNotEmpty()) {
                    initialFocusDone = true
                    binding.list.post { binding.list.getChildAt(0)?.requestFocus() }
                }
            }
        }
    }

    private fun openPlayer(item: ResumeItem) {
        startActivity(
            Intent(this, PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_MEDIA_ID, item.media.id)
                .putExtra(PlayerActivity.EXTRA_COLLECTION_ID, item.media.collectionId ?: 0L)
        )
    }

    private fun confirmDelete(item: ResumeItem) {
        // 记下当前是第几张：删完这一格消失，焦点应该落到它原来的位置（也就是下一条），
        // 而不是一路弹回左上角
        val position = adapter.currentList.indexOfFirst { it.media.id == item.media.id }
        AlertDialog.Builder(this)
            .setTitle(R.string.history_delete_title)
            .setMessage(getString(R.string.history_delete_message, item.media.displayTitle))
            .setPositiveButton(R.string.history_delete_ok) { _, _ ->
                lifecycleScope.launch {
                    ServiceLocator.repository.clearHistory(item.media.id)
                    toast(getString(R.string.history_deleted))
                    restoreFocus(position)
                }
            }
            .setNegativeButton(R.string.common_cancel, null)
            .show()
    }

    /** 删掉一条后把焦点交还给同一格（列表变短了就落到最后一格） */
    private fun restoreFocus(position: Int) {
        binding.list.post {
            val count = adapter.itemCount
            if (count == 0) return@post
            val target = position.coerceIn(0, count - 1)
            binding.list.scrollToPosition(target)
            // submitList 的 diff 是异步的，等这一帧布局完再找那一格的 View
            binding.list.post {
                binding.list.findViewHolderForAdapterPosition(target)?.itemView?.requestFocus()
                    ?: binding.list.getChildAt(0)?.requestFocus()
            }
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        /** 与首页海报墙一致的列数：历史页和首页看起来要是同一面墙 */
        private const val GRID_SPAN = 4
    }
}
