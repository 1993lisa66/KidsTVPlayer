package com.kidstv.player.ui

import android.text.TextUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.kidstv.player.R
import com.kidstv.player.data.db.CollectionWithCount
import com.kidstv.player.databinding.ItemCollectionBinding
import java.io.File

/**
 * 海报墙适配器。焦点放大 + 高亮边框，1.5GB 机型上刻意用固定解码尺寸。
 */
class CollectionAdapter(
    private val onClick: (CollectionWithCount) -> Unit
) : ListAdapter<CollectionWithCount, CollectionAdapter.VH>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemCollectionBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding, onClick)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(getItem(position))
    }

    /**
     * 首屏取焦点的兜底通道。
     *
     * DiffUtil 是异步的，MainActivity 在数据回来那一刻 post 出去找 position 0 的 ViewHolder
     * 经常还拿不到（列表还没 attach），重试几次就放弃了，随后系统默认寻焦会随手挑一张卡，
     * 并把列表滚过去。这里在 position 0 真正 attach 的瞬间接管一次，超时（3 秒）作废，
     * 避免后续用户自己移动焦点时又被抢回去。
     */
    private var focusFirstUntil = 0L

    fun requestFocusOnFirstItem(timeoutMs: Long = 3000L) {
        focusFirstUntil = System.currentTimeMillis() + timeoutMs
    }

    override fun onViewAttachedToWindow(holder: VH) {
        super.onViewAttachedToWindow(holder)
        if (System.currentTimeMillis() > focusFirstUntil) return
        if (holder.bindingAdapterPosition != 0) return
        focusFirstUntil = 0L
        holder.itemView.post {
            val current = holder.bindingAdapterPosition
            if (current == 0 && !holder.itemView.hasFocus()) holder.itemView.requestFocus()
        }
    }

    class VH(
        private val binding: ItemCollectionBinding,
        private val onClick: (CollectionWithCount) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: CollectionWithCount) {
            val context = binding.root.context
            binding.title.text = item.collection.title.ifBlank {
                context.getString(R.string.unknown_collection)
            }
            binding.subtitle.text = "${item.itemCount} 集"

            val posterPath = item.collection.posterPath
            if (!posterPath.isNullOrBlank() && File(posterPath).exists()) {
                Glide.with(binding.poster)
                    .load(File(posterPath))
                    .centerCrop()
                    .override(376, 212)
                    .placeholder(R.drawable.bg_poster)
                    .error(R.drawable.bg_poster)
                    .into(binding.poster)
            } else {
                Glide.with(binding.poster).clear(binding.poster)
                binding.poster.setImageResource(R.drawable.bg_poster)
            }

            binding.root.setOnClickListener { onClick(item) }

            binding.root.onFocusChangeListener = View.OnFocusChangeListener { view, hasFocus ->
                val scale = if (hasFocus) 1.06f else 1f
                view.animate().scaleX(scale).scaleY(scale).setDuration(120).start()
                view.elevation = if (hasFocus) 18f else 0f
                binding.title.ellipsize = TextUtils.TruncateAt.END
            }
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<CollectionWithCount>() {
            override fun areItemsTheSame(oldItem: CollectionWithCount, newItem: CollectionWithCount) =
                oldItem.collection.id == newItem.collection.id

            override fun areContentsTheSame(oldItem: CollectionWithCount, newItem: CollectionWithCount) =
                oldItem == newItem
        }
    }
}
