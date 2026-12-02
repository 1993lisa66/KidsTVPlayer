package com.kidstv.player.ui

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.kidstv.player.R
import com.kidstv.player.core.ServiceLocator
import com.kidstv.player.data.MediaRepository
import com.kidstv.player.data.db.ResumeItem
import com.kidstv.player.databinding.ActivityHistoryBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * 播放历史（PS-07 · design/boards/screen-history.html）。
 *
 * 最近 [MediaRepository.HISTORY_RETENTION_DAYS] 天、最多 [MediaRepository.HISTORY_LIMIT] 条，
 * 含已看完的。按「今天 / 昨天 / 更早」分组，一行一条：封面 140×68 + 「合集 · 第 N 集」
 * + 看到哪 / 总时长 + 播放时间 + 删除键。
 *
 * 交互：
 *   - OK       继续播放（从头播还是接着播由播放器按进度决定）
 *   - 右键     落到本行删除键；左键回整行
 *   - 删除键   二次确认后只清这条的进度与播放时间，不动文件
 *   - 清空记录 二次确认后清全部进度
 *
 * 上一版是「首页海报墙换个筛选条件」的 4 列网格。问题不在美观，而在语义：
 * 历史页要回答的是「什么时候看的、看到哪」，时间是主索引；封面墙反而把时间藏进了
 * 卡片里的一行小字。所以这一版按稿面回到了带时间分组的整行列表。
 */
class HistoryActivity : BaseActivity() {

    private lateinit var binding: ActivityHistoryBinding
    private val adapter = HistoryAdapter(
        onOpen = { openPlayer(it) },
        onDelete = { confirmDelete(it) }
    )

    /** 只在首次拿到数据时定位焦点，之后数据库刷新不抢焦点 */
    private var initialFocusDone = false

    /**
     * 删掉一条后要把焦点交给「第 N 条」，但 submitList 的 diff 是异步的：
     * 这里记下记录序号（不含分组标题），等下一次列表下发后再落焦点。
     */
    private var pendingFocusOrdinal: Int? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityHistoryBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.list.layoutManager = LinearLayoutManager(this)
        binding.list.adapter = adapter
        // 列表频繁刷新时条目动画会让封面闪
        binding.list.itemAnimator = null

        // 冷启动已经清过一次，但电视盒子常年待机、进程可能好几天不退出，
        // 这里再清一次，保证「打开历史页看到的都是一周内的」。
        // 幂等且极快（一条 UPDATE），放在 observe 之前，避免先闪一下过期条目。
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { ServiceLocator.repository.expireHistory() }
        }

        binding.btnBack.setOnClickListener { finish() }
        binding.clearAll.setOnClickListener { confirmClearAll() }

        // 渐隐只在「确实还有内容被裁在外面」时出现，不然会平白压暗最后一行
        binding.list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) = updateFades()
        })

        observe()
    }

    /** 顶/底渐隐：第一项之前还有内容 / 最后一项之后还有内容时才显示 */
    private fun updateFades() {
        val lm = binding.list.layoutManager as? LinearLayoutManager ?: return
        val first = lm.findFirstVisibleItemPosition()
        val last = lm.findLastVisibleItemPosition()
        binding.fadeTop.isVisible = first > 0
        binding.fadeBottom.isVisible = last >= 0 && last < adapter.itemCount - 1
    }

    private fun observe() {
        lifecycleScope.launch {
            ServiceLocator.repository.observeHistory().collect { list ->
                adapter.submitList(buildRows(list))

                val empty = list.isEmpty()
                binding.empty.isVisible = empty
                binding.list.isVisible = !empty
                // 没有记录时「清空」不该出现在头上
                binding.clearAll.isVisible = !empty

                binding.list.post { updateFades() }
                focusAfterListChanged()
            }
        }
    }

    /** 焦点落点：首屏第一条 / 删完一条后的同序号 / 清空后回返回键 */
    private fun focusAfterListChanged() {
        if (adapter.entryCount == 0) {
            // 一条不剩（清空 / 删掉最后一条）时，焦点交给返回键，别让它凭空消失
            pendingFocusOrdinal = null
            initialFocusDone = false
            binding.btnBack.requestFocus()
            return
        }
        val pending = pendingFocusOrdinal
        if (pending != null) {
            pendingFocusOrdinal = null
            binding.list.post { focusEntryOrdinal(pending) }
            return
        }
        if (!initialFocusDone) {
            initialFocusDone = true
            binding.list.post { focusEntryOrdinal(0) }
        }
    }

    /** 把 list 按「今天 / 昨天 / 更早」切成「分组标题 + 记录」的平铺序列 */
    private fun buildRows(list: List<ResumeItem>): List<HistoryRow> {
        if (list.isEmpty()) return emptyList()
        val rows = ArrayList<HistoryRow>(list.size + 3)
        var lastBucket = -1
        for (item in list) {
            val bucket = bucketOf(item.media.lastPlayedAt)
            if (bucket != lastBucket) {
                rows.add(HistoryRow.Group(groupLabel(bucket)))
                lastBucket = bucket
            }
            rows.add(HistoryRow.Entry(item))
        }
        return rows
    }

    /** 0 今天 / 1 昨天 / 2 更早 */
    private fun bucketOf(at: Long): Int {
        if (at <= 0L) return 2
        return runCatching {
            val zone = ZoneId.systemDefault()
            val days = ChronoUnit.DAYS.between(
                Instant.ofEpochMilli(at).atZone(zone).toLocalDate(),
                LocalDate.now(zone)
            )
            when {
                days <= 0L -> 0
                days == 1L -> 1
                else -> 2
            }
        }.getOrDefault(2)
    }

    private fun groupLabel(bucket: Int): String = getString(
        when (bucket) {
            0 -> R.string.history_group_today
            1 -> R.string.history_group_yesterday
            else -> R.string.history_group_earlier
        }
    )

    /** 列表在滚动时可能把目标行回收掉，所以先 scrollToPosition 再等一帧找 View */
    private fun focusEntryOrdinal(ordinal: Int, attempt: Int = 0) {
        val position = entryPosition(ordinal)
        if (position < 0) return
        binding.list.scrollToPosition(position)
        binding.list.post {
            val vh = binding.list.findViewHolderForAdapterPosition(position)
            if (vh != null) {
                vh.itemView.requestFocus()
            } else if (attempt < 3) {
                // scrollToPosition 之后要等布局真的排完，ViewHolder 才拿得到
                focusEntryOrdinal(ordinal, attempt + 1)
            }
        }
    }

    /** 第 N 条记录在 adapter 里的绝对位置（分组标题也占位） */
    private fun entryPosition(ordinal: Int): Int {
        var seen = 0
        adapter.currentList.forEachIndexed { index, row ->
            if (row is HistoryRow.Entry) {
                if (seen == ordinal) return index
                seen++
            }
        }
        return -1
    }

    /** 当前焦点所在行的 adapter 位置（用于判断「是不是第一条」） */
    private fun focusedPosition(): Int {
        val focused = binding.list.findFocus() ?: return RecyclerView.NO_POSITION
        return binding.list.findContainingViewHolder(focused)?.bindingAdapterPosition
            ?: RecyclerView.NO_POSITION
    }

    /**
     * 焦点导航：顶栏 ↔ 第一条、整行 ↔ 本行删除键、行与行之间。
     *
     * 为什么整段接管而不是交给默认焦点搜索：
     *   1. RecyclerView 往上找不到同级可聚焦项时会把按键吃掉，「清空记录」永远聚焦不到；
     *   2. 行是整宽控件、删除键在最右，默认搜索按几何距离算，从删除键按上下会飘到
     *      顶栏或别的行，落到哪一格不确定 —— 遥控器上最怕这种「猜不到下一格」；
     *   3. 同一个 id 在每一行里都重复，`nextFocusRight` 会指到别的行去。
     * 这里按「记录序号」显式跳：行→上下行、删除键→上下行的删除键（保持在同一列），
     * 只在第一条与清空之间搭桥。
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> when {
                    isFocusedView(R.id.clear_all) -> return true
                    isFocusedView(R.id.btn_back) -> return true
                    isFirstEntryFocused() -> {
                        if (binding.clearAll.isVisible && binding.clearAll.isShown) {
                            binding.clearAll.requestFocus()
                            return true
                        }
                    }

                    else -> if (moveEntryFocus(-1)) return true
                }

                KeyEvent.KEYCODE_DPAD_DOWN -> when {
                    isFocusedView(R.id.clear_all) || isFocusedView(R.id.btn_back) -> {
                        if (adapter.entryCount > 0) {
                            focusEntryOrdinal(0)
                            return true
                        }
                    }

                    else -> if (moveEntryFocus(1)) return true
                }

                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    // 整行 → 本行删除键（清空在最右，左边是返回）
                    if (isFocusedView(R.id.clear_all)) return true
                    if (isFocusedView(R.id.btn_back) && binding.clearAll.isVisible) {
                        binding.clearAll.requestFocus()
                        return true
                    }
                    focusedEntryHolder()?.let { holder ->
                        if (binding.list.findFocus() === holder.itemView) {
                            holder.itemView.findViewById<View>(R.id.delete)?.requestFocus()
                            return true
                        }
                    }
                }

                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    // 删除键 → 本行整行；清空左边是返回；行内最左不再响应
                    if (isFocusedView(R.id.clear_all)) {
                        binding.btnBack.requestFocus()
                        return true
                    }
                    focusedEntryHolder()?.let { holder ->
                        val focused = binding.list.findFocus()
                        if (focused?.id == R.id.delete) {
                            holder.itemView.requestFocus()
                            return true
                        }
                        if (focused === holder.itemView) return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun isFocusedView(id: Int): Boolean = currentFocus?.id == id

    private fun focusedEntryHolder(): RecyclerView.ViewHolder? {
        val focused = binding.list.findFocus() ?: return null
        val holder = binding.list.findContainingViewHolder(focused) ?: return null
        val position = holder.bindingAdapterPosition
        if (position == RecyclerView.NO_POSITION) return null
        return holder.takeIf { adapter.currentList.getOrNull(position) is HistoryRow.Entry }
    }

    private fun isFirstEntryFocused(): Boolean {
        val first = adapter.firstEntryPosition()
        if (first < 0) return false
        return focusedPosition() == first
    }

    /**
     * 上/下移一格：行 → 上/下一行，删除键 → 上/下一行的删除键（同一列）。
     * 返回 false 表示已经到头，让系统按默认逻辑处理（通常是吃掉按键）。
     */
    private fun moveEntryFocus(delta: Int): Boolean {
        val holder = focusedEntryHolder() ?: return false
        val position = holder.bindingAdapterPosition
        val entries = (0 until adapter.itemCount).filter {
            adapter.currentList.getOrNull(it) is HistoryRow.Entry
        }
        val index = entries.indexOf(position)
        if (index < 0) return false
        val target = entries.getOrNull(index + delta) ?: return false
        val keepDelete = binding.list.findFocus()?.id == R.id.delete

        binding.list.scrollToPosition(target)
        binding.list.post {
            val vh = binding.list.findViewHolderForAdapterPosition(target) ?: return@post
            if (keepDelete) {
                vh.itemView.findViewById<View>(R.id.delete)?.requestFocus()
            } else {
                vh.itemView.requestFocus()
            }
        }
        return true
    }

    private fun openPlayer(item: ResumeItem) {
        startActivity(
            Intent(this, PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_MEDIA_ID, item.media.id)
                .putExtra(PlayerActivity.EXTRA_COLLECTION_ID, item.media.collectionId ?: 0L)
        )
    }

    private fun confirmDelete(item: ResumeItem) {
        // 删完这一格消失，焦点应该落到它原来的位置（也就是下一条），
        // 而不是一路弹回左上角
        val ordinal = entryOrdinalOf(item.media.id)
        ConfirmDialog.show(
            context = this,
            title = getString(R.string.history_delete_title),
            message = getString(R.string.history_delete_message, item.media.displayTitle),
            confirmText = getString(R.string.history_delete_ok)
        ) {
            lifecycleScope.launch {
                pendingFocusOrdinal = ordinal.coerceAtLeast(0)
                ServiceLocator.repository.clearHistory(item.media.id)
                toast(getString(R.string.history_deleted))
            }
        }
    }

    /**
     * 清空全部记录。
     *
     * 与单条删除同一套语义：只清进度与播放时间，不动条目、不动文件 ——
     * 海报墙不能因为「清了历史」就少几集。
     */
    private fun confirmClearAll() {
        val count = adapter.entryCount
        if (count == 0) return
        ConfirmDialog.show(
            context = this,
            title = getString(R.string.history_clear_title),
            message = getString(R.string.history_clear_message, count),
            confirmText = getString(R.string.history_clear_ok)
        ) {
            lifecycleScope.launch {
                val removed = ServiceLocator.repository.clearAllHistory()
                toast(getString(R.string.history_cleared, removed))
                initialFocusDone = false
            }
        }
    }

    /** 这条记录在「记录序号」里的位置（不含分组标题） */
    private fun entryOrdinalOf(mediaId: Long): Int {
        var seen = 0
        adapter.currentList.forEach { row ->
            if (row is HistoryRow.Entry) {
                if (row.item.media.id == mediaId) return seen
                seen++
            }
        }
        return 0
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
