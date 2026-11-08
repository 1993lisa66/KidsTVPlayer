package com.kidstv.player.ui

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import com.kidstv.player.R
import com.kidstv.player.core.ServiceLocator
import com.kidstv.player.data.live.LiveChannel
import com.kidstv.player.databinding.ActivityLiveBinding
import com.kidstv.player.util.GridSpacingItemDecoration
import com.kidstv.player.web.LanServer
import kotlinx.coroutines.launch

/**
 * 直播频道墙。
 *
 * 展示订阅里的**全部**频道，不做白名单过滤；分组胶囊只是方便在几百个台里翻找。
 * 准入控制放在进门之前：首页点「直播」要先过家长 PIN（见 MainActivity），
 * 所以这里不需要再判一次。
 *
 * 和海报墙刻意保持一致：同一套分类胶囊、同一套 6 列网格、同一套焦点放大。
 */
class LiveActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLiveBinding
    private val adapter = LiveChannelAdapter { play(it) }

    private var allChannels: List<LiveChannel> = emptyList()
    private val chips = mutableListOf<TextView>()

    /** null = 全部分组 */
    private var selectedGroup: String? = null

    private var loading = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLiveBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.grid.layoutManager = GridLayoutManager(this, SPAN)
        binding.grid.adapter = adapter
        binding.grid.itemAnimator = null
        binding.grid.addItemDecoration(
            GridSpacingItemDecoration(resources.getDimensionPixelSize(R.dimen.card_spacing), SPAN)
        )

        load(force = false)
    }

    /**
     * 拉订阅并渲染。
     *
     * [force] 为 true 时绕过 5 分钟缓存 —— 家长刚在网页端加了台、在电视上按 MENU 就能刷出来，
     * 不用等缓存过期，也不用重启应用。
     */
    private fun load(force: Boolean) {
        if (loading) return
        loading = true
        binding.status.setText(R.string.live_loading)
        binding.empty.isVisible = false

        lifecycleScope.launch {
            val config = ServiceLocator.settings.live()
            if (!config.usable) {
                loading = false
                showEmpty(
                    getString(
                        R.string.live_not_configured,
                        LanServer.address() ?: "http://<电视IP>:8900"
                    )
                )
                return@launch
            }

            val channels = ServiceLocator.live.channels(force)
            loading = false
            allChannels = channels

            val error = ServiceLocator.live.lastError
            when {
                channels.isEmpty() && error != null -> showEmpty(
                    getString(R.string.live_failed, error)
                )

                channels.isEmpty() -> showEmpty(getString(R.string.live_empty))

                else -> {
                    binding.empty.isVisible = false
                    rebuildChips()
                    render()
                }
            }
        }
    }

    /** 分组胶囊：只列当前可见频道里真实存在的分组，避免勾了却点开是空的 */
    private fun rebuildChips() {
        // 重建前记住焦点在哪一颗胶囊上，重排后还给它
        val focusedLabel = chips.firstOrNull { it.hasFocus() }?.text?.toString()
        binding.groupBar.removeAllViews()
        chips.clear()

        val groups = allChannels.map { it.group }.filter { it.isNotBlank() }.distinct()
        // 选中的分组如果在新数据里消失了（家长改了白名单），回落到「全部」
        if (selectedGroup != null && selectedGroup !in groups) selectedGroup = null

        val entries = mutableListOf<String?>(null)
        entries.addAll(groups)

        entries.forEach { group ->
            val chip = buildChip(group)
            binding.groupBar.addView(chip)
            chips.add(chip)
        }

        val target = chips.firstOrNull { it.text.toString() == focusedLabel }
            ?: chips.firstOrNull { it.isSelected }
        target?.requestFocus()
    }

    private fun render() {
        val list = selectedGroup?.let { group -> allChannels.filter { it.group == group } }
            ?: allChannels
        adapter.submitList(list) {
            binding.status.text = getString(R.string.live_count, list.size)
            // 列表刷新后把焦点放回第一张卡，遥控器不会「掉焦点」
            binding.grid.post {
                if (!binding.grid.hasFocus() && !anyChipFocused()) {
                    binding.grid.layoutManager?.findViewByPosition(0)?.requestFocus()
                }
            }
        }
    }

    private fun anyChipFocused(): Boolean = chips.any { it.hasFocus() }

    private fun buildChip(group: String?): TextView {
        val label = group ?: getString(R.string.live_group_all)
        val chip = TextView(this).apply {
            text = label
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = ContextCompat.getDrawable(this@LiveActivity, R.drawable.bg_chip)
            isFocusable = true
            isClickable = true
            isSelected = group == selectedGroup
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(12) }
        }
        paintChip(chip)
        chip.setOnClickListener { selectGroup(group) }
        chip.onFocusChangeListener = View.OnFocusChangeListener { view, hasFocus ->
            view.animate().scaleX(if (hasFocus) 1.06f else 1f)
                .scaleY(if (hasFocus) 1.06f else 1f).setDuration(110).start()
            paintChip(view as TextView)
        }
        return chip
    }

    private fun paintChip(chip: TextView) {
        val focused = chip.hasFocus()
        chip.setTextColor(
            ContextCompat.getColor(
                this,
                when {
                    focused -> R.color.text_primary
                    chip.isSelected -> R.color.accent
                    else -> R.color.text_secondary
                }
            )
        )
        chip.alpha = if (focused || chip.isSelected) 1f else 0.82f
    }

    private fun selectGroup(group: String?) {
        selectedGroup = group
        chips.forEach { chip ->
            chip.isSelected = chip.text.toString() ==
                (group ?: getString(R.string.live_group_all))
            paintChip(chip)
        }
        render()
        // 选完把焦点交给内容区，否则遥控器还停在胶囊上，得再按一下才能进列表
        binding.grid.post { binding.grid.layoutManager?.findViewByPosition(0)?.requestFocus() }
    }

    /** 起播。直播不带 mediaId，播放页会走 [PlayerActivity] 的直播分支 */
    private fun play(channel: LiveChannel) {
        val intent = Intent(this, PlayerActivity::class.java)
            .putExtra(PlayerActivity.EXTRA_LIVE_URL, channel.url)
            .putExtra(PlayerActivity.EXTRA_LIVE_TITLE, channel.name)
        // 同一个台的镜像一起带过去：一个源放不出来，播放页自己换下一个，
        // 不需要退回列表让孩子再点一次（聚合源里第一个镜像经常是死的）
        if (channel.mirrorCount > 1) {
            intent.putStringArrayListExtra(
                PlayerActivity.EXTRA_LIVE_SOURCES,
                ArrayList(channel.sources)
            )
        }
        startActivity(intent)
    }

    private fun showEmpty(message: String) {
        adapter.submitList(emptyList())
        binding.groupBar.removeAllViews()
        chips.clear()
        binding.empty.text = message
        binding.empty.isVisible = true
        binding.status.text = ""
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // MENU 刷新订阅：家长改完白名单最顺手的动作
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_MENU) {
            load(force = true)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        /** 台标卡比海报小一圈，6 列刚好铺满 1920 宽 */
        const val SPAN = 6
    }
}
