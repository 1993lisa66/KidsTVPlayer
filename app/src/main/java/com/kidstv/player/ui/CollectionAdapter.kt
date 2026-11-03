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
                    .override(376, 564)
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
