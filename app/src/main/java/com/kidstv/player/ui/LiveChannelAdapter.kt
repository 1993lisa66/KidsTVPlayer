package com.kidstv.player.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.kidstv.player.R
import com.kidstv.player.data.live.LiveChannel
import com.kidstv.player.databinding.ItemLiveChannelBinding

/**
 * 频道墙的卡片。台标用 fitCenter + 固定解码尺寸：
 * 大多源给的是透明底 PNG，按 1920 宽去解码既浪费内存也会糊。
 */
class LiveChannelAdapter(
    private val onClick: (LiveChannel) -> Unit
) : ListAdapter<LiveChannel, LiveChannelAdapter.VH>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemLiveChannelBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding, onClick)
    }

    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(getItem(position))

    class VH(
        private val binding: ItemLiveChannelBinding,
        private val onClick: (LiveChannel) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(channel: LiveChannel) {
            binding.name.text = channel.name
            val logo = channel.logo
            if (logo.isNullOrBlank()) {
                // 没有台标：放一个淡化的电视图标。留纯白/纯黑格子在一片卡里显得像加载失败
                Glide.with(binding.logo).clear(binding.logo)
                binding.logo.setImageResource(R.drawable.ic_live)
                binding.logo.imageAlpha = 90
            } else {
                binding.logo.imageAlpha = 255
                Glide.with(binding.logo)
                    .load(logo)
                    .fitCenter()
                    .override(320, 200)
                    .dontAnimate()
                    // 台标 404 / 超时也要有东西兜住，否则卡片中间是一块空面
                    .error(R.drawable.ic_live)
                    .into(binding.logo)
            }
            binding.root.setOnClickListener { onClick(channel) }
            binding.root.onFocusChangeListener = View.OnFocusChangeListener { v, hasFocus ->
                val scale = if (hasFocus) 1.05f else 1f
                v.animate().scaleX(scale).scaleY(scale).setDuration(120).start()
                v.elevation = if (hasFocus) 14f else 0f
            }
        }
    }

    private companion object {
        /** 合并镜像后，一个台固定是一张卡：用「分组 + 台名」做身份，刷新时不会整屏重建 */
        val DIFF = object : DiffUtil.ItemCallback<LiveChannel>() {
            override fun areItemsTheSame(oldItem: LiveChannel, newItem: LiveChannel): Boolean =
                oldItem.key == newItem.key

            override fun areContentsTheSame(oldItem: LiveChannel, newItem: LiveChannel): Boolean =
                oldItem == newItem
        }
    }
}
