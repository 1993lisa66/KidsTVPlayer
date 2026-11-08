package com.kidstv.player.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.kidstv.player.R
import com.kidstv.player.core.ServiceLocator
import com.kidstv.player.data.live.LiveChannel
import com.kidstv.player.databinding.ItemLiveChannelBinding

/**
 * 频道列表里的一行。
 *
 * [number] 是这份源里的序号（合并镜像之后的全局顺序），不是真实频道号 ——
 * 聚合 m3u 没有 chno 字段，但列表里有个数字，扫视时定位快得多。
 */
data class LiveRow(
    val channel: LiveChannel,
    val number: Int,
    val favorite: Boolean
)

/**
 * 频道列表：一行一个台。
 *
 * 台标位和频道号共用一列：有台标就显示台标，没有就把序号顶上去，
 * 不留一块空白，也不会出现「一列台标一列数字」的重复占位。
 *
 * 焦点变化会回调 [onPreview]：右边预览窗跟着换台，用户不用按 OK 就知道这个台是什么画面。
 */
class LiveChannelAdapter(
    private val onPlay: (LiveChannel) -> Unit,
    private val onToggleFavorite: (LiveChannel) -> Unit,
    private val onPreview: (LiveChannel) -> Unit
) : ListAdapter<LiveRow, LiveChannelAdapter.VH>(DIFF) {

    /** 上次起播 / 正在预览的台，那一行留个半透明底，方便知道刚才看的是哪个 */
    var playingKey: String? = null
        private set

    /**
     * 只刷选中态，不动图片。
     *
     * 换台时如果整表重绑（notifyDataSetChanged），焦点会掉一次 ——
     * 遥控器上表现为「按一下上下，高亮跳回列表顶部」。
     */
    fun setPlaying(key: String?) {
        if (playingKey == key) return
        val previous = playingKey
        playingKey = key
        indexOf(previous)?.let { notifyItemChanged(it, PAYLOAD_SELECTION) }
        indexOf(key)?.let { notifyItemChanged(it, PAYLOAD_SELECTION) }
    }

    private fun indexOf(key: String?): Int? {
        if (key == null) return null
        val position = currentList.indexOfFirst { it.channel.key == key }
        return position.takeIf { it >= 0 }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemLiveChannelBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding, onPlay, onToggleFavorite, onPreview)
    }

    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(getItem(position))

    override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty()) {
            holder.bind(getItem(position))
        } else {
            holder.applySelection(getItem(position))
        }
    }

    inner class VH(
        private val binding: ItemLiveChannelBinding,
        private val onPlay: (LiveChannel) -> Unit,
        private val onToggleFavorite: (LiveChannel) -> Unit,
        private val onPreview: (LiveChannel) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        private var row: LiveRow? = null

        fun bind(item: LiveRow) {
            row = item
            val channel = item.channel

            binding.name.text = channel.name
            bindLogo(channel, item.number)
            applySelection(item)

            binding.root.setOnClickListener { onPlay(channel) }
            // 遥控器没有「右键菜单」，收藏放到长按 OK 上：短按全屏，长按收/取消
            binding.root.setOnLongClickListener {
                onToggleFavorite(channel)
                true
            }
            binding.root.onFocusChangeListener = View.OnFocusChangeListener { _, hasFocus ->
                paintHeart(hasFocus)
                if (hasFocus) onPreview(channel)
            }
            paintHeart(binding.root.hasFocus())
        }

        fun applySelection(item: LiveRow) {
            row = item
            binding.root.isSelected = item.channel.key == playingKey
        }

        /**
         * 台标与频道号的二选一。
         *
         * 台标优先走本地缓存（[com.kidstv.player.data.live.LogoCache]）：
         * 没有缓存才发一次网络，同时把它排进下载队列，下次进来就是本地读盘。
         * 台标 404 / 超时给 [R.drawable.ic_live] 兜底，而不是退回数字 ——
         * 加载失败是「这一张图没拿到」，退回数字反而像在说「这个台没有台标」。
         */
        private fun bindLogo(channel: LiveChannel, number: Int) {
            val logo = channel.logo
            if (logo.isNullOrBlank()) {
                Glide.with(binding.logo).clear(binding.logo)
                binding.logo.setImageDrawable(null)
                binding.logo.visibility = View.INVISIBLE
                binding.number.visibility = View.VISIBLE
                binding.number.text = number.toString()
                return
            }

            val cache = ServiceLocator.logos
            val local = cache.cached(logo)
            // 没缓存就顺手排进下载队列：滚过一次的台，下次换分组就是秒出
            if (local == null) cache.prefetch(listOf(logo))

            binding.number.visibility = View.GONE
            binding.logo.visibility = View.VISIBLE
            binding.logo.imageAlpha = 255
            Glide.with(binding.logo)
                .load(local ?: logo)
                .fitCenter()
                // 64dp × 32dp 在电视上约 128×64 像素，按这个尺寸解码就够
                .override(160, 80)
                .dontAnimate()
                // Glide 自己的磁盘缓存也留着：本地缓存还没落盘时，
                // 同一张图短时间内重复出现（换分组来回切）不必再发请求
                .diskCacheStrategy(DiskCacheStrategy.ALL)
                .error(R.drawable.ic_live)
                .into(binding.logo)
        }

        /**
         * 心形的颜色要在焦点变化时自己刷 ——
         * 焦点行是琥珀实心底，实心琥珀心形会整个糊在一起，得转成深色。
         */
        private fun paintHeart(focused: Boolean) {
            val item = row ?: return
            val color = when {
                focused -> R.color.text_on_accent
                item.favorite -> R.color.accent
                else -> R.color.text_secondary
            }
            binding.favorite.setImageResource(
                if (item.favorite) R.drawable.ic_heart_filled else R.drawable.ic_heart_outline
            )
            binding.favorite.setColorFilter(
                ContextCompat.getColor(binding.favorite.context, color)
            )
        }
    }

    private companion object {
        /** 合并镜像后一个台固定占一行：用「分组 + 台名」做身份 */
        val DIFF = object : DiffUtil.ItemCallback<LiveRow>() {
            override fun areItemsTheSame(oldItem: LiveRow, newItem: LiveRow): Boolean =
                oldItem.channel.key == newItem.channel.key

            override fun areContentsTheSame(oldItem: LiveRow, newItem: LiveRow): Boolean =
                oldItem == newItem
        }

        const val PAYLOAD_SELECTION = "selection"
    }
}
