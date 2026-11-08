package com.kidstv.player.ui

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.kidstv.player.R
import com.kidstv.player.core.ServiceLocator
import com.kidstv.player.data.live.LiveChannel
import com.kidstv.player.databinding.ActivityLiveBinding
import com.kidstv.player.web.LanServer
import kotlinx.coroutines.launch

/**
 * 直播频道墙：左侧分组栏 + 右侧单列列表。
 *
 * 展示订阅里的**全部**频道，不做白名单过滤；准入控制放在进门之前
 * （首页点「直播」要先过家长 PIN，见 [MainActivity]），所以这里不再判一次。
 *
 * 交互刻意做成遥控器最省事的那一套：
 * - 左栏上下即切换分组（焦点落上去就换，不用按确认）
 * - 右键进频道列表、左键回分组栏
 * - 短按 OK 起播，长按 OK 收藏
 */
class LiveActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLiveBinding

    private val railAdapter = LiveGroupAdapter { pick(it) }
    private val listAdapter = LiveChannelAdapter(
        onPlay = { play(it) },
        onToggleFavorite = { toggleFavorite(it) }
    )

    private var allChannels: List<LiveChannel> = emptyList()

    /** 「分组/台名」→ 全局序号，用作列表里显示的频道号 */
    private var numbers: Map<String, Int> = emptyMap()

    private var favorites: Set<String> = emptySet()
    private var entries: List<LiveEntry> = emptyList()

    private var selectedKey: String = LiveEntry.KEY_ALL
    private var playingKey: String? = null

    private var loading = false

    /** 频道是否已经成功拉到过一次；没拉到时收藏变化不需要重画 */
    private var loaded = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLiveBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.rail.layoutManager = LinearLayoutManager(this)
        binding.rail.adapter = railAdapter
        binding.rail.itemAnimator = null

        binding.list.layoutManager = LinearLayoutManager(this)
        binding.list.adapter = listAdapter
        binding.list.itemAnimator = null

        observeFavorites()
        load(force = false)
    }

    /**
     * 收藏是个 Flow：长按收藏后 DataStore 立刻回推，这里跟着刷新心形。
     * 不回调的话，取消收藏后还得手动重进页面才看得到变化。
     */
    private fun observeFavorites() {
        lifecycleScope.launch {
            ServiceLocator.settings.liveFavoritesFlow.collect { set ->
                val changed = set != favorites
                favorites = set
                if (changed && loaded) render()
            }
        }
    }

    /**
     * 拉频道列表。
     *
     * [force] 为 true 时绕过 5 分钟内存缓存 —— 家长刚改了配置、在电视上按 MENU
     * 就能刷出来，不用等缓存过期，也不用重启应用。
     */
    private fun load(force: Boolean) {
        if (loading) return
        loading = true
        binding.title.setText(R.string.live_title)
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
            numbers = channels.mapIndexed { index, channel -> channel.key to index + 1 }.toMap()

            val error = ServiceLocator.live.lastError
            when {
                channels.isEmpty() && error != null -> showEmpty(getString(R.string.live_failed, error))

                channels.isEmpty() -> showEmpty(getString(R.string.live_empty))

                else -> {
                    loaded = true
                    binding.empty.isVisible = false
                    rebuildEntries()
                    select(selectedKey)
                    // 首次进来 / 焦点本来就不在列表上时，把焦点交给左栏；
                    // 按 MENU 刷新时如果人正停在某一台上，不抢焦点
                    if (!binding.rail.hasFocus() && !binding.list.hasFocus()) {
                        binding.rail.post { focusRail() }
                    }
                }
            }
        }
    }

    /**
     * 重建分组栏。
     *
     * 「全部」「我的收藏」是虚拟分组，固定排在最前，后面才是源里真实出现的分组 ——
     * 顺序按订阅里的出现顺序，不打乱（家长改分组时心里的顺序就是源里的顺序）。
     */
    private fun rebuildEntries() {
        val groups = allChannels.map { it.group }.distinct()
        val list = ArrayList<LiveEntry>(groups.size + 2)
        list += LiveEntry(LiveEntry.KEY_ALL, getString(R.string.live_group_all))
        list += LiveEntry(LiveEntry.KEY_FAVORITE, getString(R.string.live_favorite))
        groups.forEach { group ->
            list += LiveEntry(
                key = LiveEntry.ofGroup(group),
                label = group.ifBlank { getString(R.string.live_group_none) },
                group = group
            )
        }
        entries = list
        railAdapter.submitList(list) { railAdapter.setSelected(selectedKey) }
    }

    /** 切换分组。分组的 key 在新数据里不存在时回落到「全部」 */
    private fun select(key: String) {
        val entry = entries.firstOrNull { it.key == key } ?: entries.firstOrNull() ?: return
        selectedKey = entry.key
        railAdapter.setSelected(entry.key)
        binding.title.text = entry.label
        render()
    }

    /** 左栏焦点变化：焦点即选择，不再要求按一次确认 */
    private fun pick(entry: LiveEntry) {
        if (entry.key == selectedKey) return
        selectedKey = entry.key
        railAdapter.setSelected(entry.key)
        binding.title.text = entry.label
        render()
    }

    private fun render() {
        val entry = entries.firstOrNull { it.key == selectedKey } ?: return
        val base = when (entry.key) {
            LiveEntry.KEY_ALL -> allChannels
            LiveEntry.KEY_FAVORITE -> allChannels.filter { it.key in favorites }
            else -> allChannels.filter { it.group == entry.group }
        }

        val rows = base.map { channel ->
            LiveRow(channel, numbers[channel.key] ?: 0, channel.key in favorites)
        }
        listAdapter.playingKey = playingKey
        listAdapter.submitList(rows) {
            if (rows.isEmpty()) {
                binding.status.text = ""
                binding.empty.text = getString(
                    if (entry.key == LiveEntry.KEY_FAVORITE) R.string.live_favorite_empty
                    else R.string.live_empty
                )
                binding.empty.isVisible = true
            } else {
                binding.status.text = getString(R.string.live_count, rows.size)
                binding.empty.isVisible = false
            }
        }
    }

    // ---------- 焦点导航 ----------

    /**
     * 焦点交给左栏当前分组。
     *
     * 先 [LinearLayoutManager.scrollToPositionWithOffset] 再找 View：
     * 分组可能有二十来个，当前分组滚出屏幕时 findViewByPosition 会返回 null，
     * 不先滚一下就没法把焦点放上去。
     */
    private fun focusRail() {
        val manager = binding.rail.layoutManager as? LinearLayoutManager ?: return
        val position = railAdapter.currentList.indexOfFirst { it.key == selectedKey }
            .takeIf { it >= 0 } ?: 0
        manager.scrollToPositionWithOffset(position, 0)
        binding.rail.post { manager.findViewByPosition(position)?.requestFocus() }
    }

    /** 焦点交给频道列表的第一行（列表空时焦点留在原处，不往 RecyclerView 外壳上塞） */
    private fun focusList() {
        val manager = binding.list.layoutManager as? LinearLayoutManager ?: return
        val position = manager.findFirstVisibleItemPosition()
            .takeIf { it != RecyclerView.NO_POSITION } ?: 0
        manager.scrollToPositionWithOffset(position, 0)
        binding.list.post { manager.findViewByPosition(position)?.requestFocus() }
    }

    private fun toggleFavorite(channel: LiveChannel) {
        lifecycleScope.launch {
            val added = ServiceLocator.settings.toggleLiveFavorite(channel.key)
            Log.i(TAG, "收藏切换：${channel.name} → ${if (added) "已收藏" else "已取消"}")
        }
    }

    /** 起播。直播不带 mediaId，播放页会走 [PlayerActivity] 的直播分支 */
    private fun play(channel: LiveChannel) {
        playingKey = channel.key
        listAdapter.playingKey = playingKey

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
        loaded = false
        entries = emptyList()
        listAdapter.submitList(emptyList())
        railAdapter.submitList(emptyList())
        binding.title.setText(R.string.live_title)
        binding.status.text = ""
        binding.empty.text = message
        binding.empty.isVisible = true
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                // MENU 刷新：家长改完配置最顺手的动作
                KeyEvent.KEYCODE_MENU -> {
                    load(force = true)
                    return true
                }

                // 左栏 → 频道列表。RecyclerView 自己不知道该往哪走，这里替它决定
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (binding.rail.hasFocus() && !binding.list.hasFocus()) {
                        focusList()
                        return true
                    }
                }

                // 频道列表 → 左栏。列表行左边没有可聚焦的东西，
                // 不拦的话按键会一路甩给系统（有些固件上会直接推出应用）
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (binding.list.hasFocus()) {
                        focusRail()
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private companion object {
        const val TAG = "KidsTV"
    }
}
