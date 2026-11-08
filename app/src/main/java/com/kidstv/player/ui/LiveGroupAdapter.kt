package com.kidstv.player.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.kidstv.player.databinding.ItemLiveGroupBinding

/**
 * 左侧分组栏的一项。
 *
 * [key] 是身份（[KEY_ALL] / [KEY_FAVORITE] / `g:分组名`），[label] 是给眼睛看的。
 * 分成两个字段是因为「全部」「我的收藏」这两个虚拟分组也要有自己的身份，
 * 而剩下的分组名可能是空串（源里没写 group-title），不能拿它当标识。
 */
data class LiveEntry(
    val key: String,
    val label: String,
    /** 真实的 group-title；虚拟分组为 null */
    val group: String? = null
) {
    companion object {
        const val KEY_ALL = "\u0000all"
        const val KEY_FAVORITE = "\u0000favorite"

        /** 真实分组的 key 前缀，避免和上面两个撞 */
        fun ofGroup(group: String): String = "g:$group"
    }
}

/**
 * 分组栏。
 *
 * 焦点落上去就切换右侧列表（[onPicked]），不需要再按一次确认 ——
 * 遥控器上「移过去」本身就该是选择动作，参考图里左侧也是这种即时预览的用法。
 */
class LiveGroupAdapter(
    private val onPicked: (LiveEntry) -> Unit
) : ListAdapter<LiveEntry, LiveGroupAdapter.VH>(DIFF) {

    private var selectedKey: String? = null

    /**
     * 只刷发生变化的两项，而且走 payload —— 只改高亮，不重新走一遍 bind。
     *
     * 整表 [notifyDataSetChanged] 也不会错，但焦点正落在这张列表上时，
     * 全表重绑可能把焦点弄丢；只刷两行、且不动监听器，就没有这个风险。
     */
    fun setSelected(key: String?) {
        if (selectedKey == key) return
        val previous = selectedKey
        selectedKey = key
        indexOf(previous)?.let { notifyItemChanged(it, PAYLOAD_SELECTION) }
        indexOf(key)?.let { notifyItemChanged(it, PAYLOAD_SELECTION) }
    }

    private fun indexOf(key: String?): Int? {
        if (key == null) return null
        val index = currentList.indexOfFirst { it.key == key }
        return if (index >= 0) index else null
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemLiveGroupBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding, onPicked)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(getItem(position), getItem(position).key == selectedKey)
    }

    override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty()) {
            onBindViewHolder(holder, position)
        } else {
            holder.applySelection(getItem(position).key == selectedKey)
        }
    }

    class VH(
        private val binding: ItemLiveGroupBinding,
        private val onPicked: (LiveEntry) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(entry: LiveEntry, selected: Boolean) {
            binding.label.text = entry.label
            applySelection(selected)

            binding.root.setOnClickListener { onPicked(entry) }
            binding.root.onFocusChangeListener = View.OnFocusChangeListener { _, hasFocus ->
                if (hasFocus) onPicked(entry)
            }
        }

        /** 背景和文字色都靠 state_selected：label 是 duplicateParentState，状态写在根上 */
        fun applySelection(selected: Boolean) {
            binding.root.isSelected = selected
            binding.bar.visibility = if (selected) View.VISIBLE else View.INVISIBLE
        }
    }

    private companion object {
        val PAYLOAD_SELECTION = Any()

        val DIFF = object : DiffUtil.ItemCallback<LiveEntry>() {
            override fun areItemsTheSame(oldItem: LiveEntry, newItem: LiveEntry): Boolean =
                oldItem.key == newItem.key

            override fun areContentsTheSame(oldItem: LiveEntry, newItem: LiveEntry): Boolean =
                oldItem == newItem
        }
    }
}
