package com.kidstv.player.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.kidstv.player.R
import com.kidstv.player.core.ServiceLocator
import com.kidstv.player.data.db.CollectionWithCount
import com.kidstv.player.data.db.ResumeItem
import com.kidstv.player.databinding.ActivityMainBinding
import com.kidstv.player.scan.CoverProgress
import com.kidstv.player.scan.CategoryClassifier
import com.kidstv.player.scan.ScanState
import com.kidstv.player.watch.WatchController
import kotlinx.coroutines.launch

/**
 * 海报墙：分类筛选 + 合集网格 + 扫描状态 + 家长设置入口。
 */
class MainActivity : BaseActivity() {

    private lateinit var binding: ActivityMainBinding

    /** 上排：继续观看（16:9，最多 5 部） */
    private val continueAdapter = HomeContinueAdapter(onClick = { resumeLastPlayed(it) })

    /** 下排：为你推荐（2:3 海报） */
    private val posterAdapter = HomePosterAdapter(
        onCollection = { openCollection(it) },
        onSeries = { openSeries(it) },
        onAllFilms = { openAllFilms() }
    )

    private var allCollections: List<CollectionWithCount> = emptyList()

    /** 已收藏的合集 id：首页「为你推荐」只摆这些（详情页右上角收藏即入列） */
    private var favoriteIds: Set<Long> = emptySet()

    /** 收藏模式下点了「全部影片」：临时取消收藏过滤，返回键可退回收藏 */
    private var showAllFilms = false

    private var collectionCount = 0
    private var scanState: ScanState = ScanState.Idle
    private var scannedOnce = false
    private var initialFocusDone = false
    private var coverProgress = CoverProgress()

    /** 首页「继续观看」整排；空表示还没播过或都看完了 */
    private var resumeItems: List<ResumeItem> = emptyList()

    /** 续播区数据指纹：只有进度/封面真的变了才重建这一排 */
    private var resumeSignature = ""

    /** 当前列表里可见的条目数（含续播卡），空状态判断用 */
    private var visibleCount = 0
    /** 屏幕上真实的海报卡数量（已扣除续播卡、已折叠多季） */
    private var cardCount = 0

    /** null = 全部；[UNCATEGORIZED] = 还没打标的 */
    private var selectedCategory: String? = null
    private val chips = mutableListOf<TextView>()
    private var chipSignature = ""

    /** 用户是否已经用遥控器操作过。没有的话，数据一变化就重新把焦点校正到首卡 */
    private var userNavigated = false

    /** 推荐区当前是不是网格模式（分类页）。切换 LayoutManager 时用，避免重复重建 */
    private var gridMode = false

    /** 横滚轨道的间距装饰，换 LayoutManager 时要成对换掉 */
    private var railDecoration: RecyclerView.ItemDecoration? = null

    private val railFocusObserver = object : RecyclerView.AdapterDataObserver() {
        override fun onChanged() = restateInitialFocus()
        override fun onItemRangeChanged(positionStart: Int, itemCount: Int) = restateInitialFocus()
        override fun onItemRangeInserted(positionStart: Int, itemCount: Int) = restateInitialFocus()
        override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) = restateInitialFocus()
    }

    private val permissionLauncher =
        registerForActivityResult(
            androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
        ) { granted ->
            // 写权限被拒也不挡扫描：只是网页端文件管理会变成只读
            if (granted[Manifest.permission.READ_EXTERNAL_STORAGE] == true) scanIfEmpty()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // 两排都是横向列表：上排 16:9 续播，下排 2:3 海报（PS-01）
        binding.railContinue.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.railContinue.adapter = continueAdapter
        binding.railContinue.itemAnimator = null
        binding.railContinue.isFocusable = false
        binding.railContinue.addItemDecoration(
            RailSpacingDecoration(resources.getDimensionPixelSize(R.dimen.home_rail_gap))
        )

        binding.railPosters.itemAnimator = null
        binding.railPosters.isFocusable = false
        // 推荐区排版由 applyPosterLayout 统一管：全部页单行横滚，分类页 7 列网格
        applyPosterLayout(grid = false, force = true)

        continueAdapter.registerAdapterDataObserver(railFocusObserver)
        posterAdapter.registerAdapterDataObserver(railFocusObserver)

        // 分类页网格上下滚动时，顶部会留下上一行的卡片底边；滚动位置一过就盖上渐隐
        binding.railPosters.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) = updatePosterFade()
        })
        // 冷启动不滚动也要算一次：内容刚够两行时，第三行会从底部内边距冒头
        binding.railPosters.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updatePosterFade()
        }

        // 家长设置做成可见入口：遥控器长按 MENU 在部分小米固件上取不到长按事件。
        // 顶部不再放「刷新」：扫描入口收进家长中心（那里还能顺带重刮封面）。
        // 家长页仍走 PIN：里面是时长、冷却、扫描这类能改规则的东西。
        binding.btnParent.setOnClickListener { openWithPin(R.string.parent_pin_title) {
            startActivity(Intent(this@MainActivity, ParentSettingsActivity::class.java))
        } }
        // 网盘 / 直播已从家长页搬到首页顶栏：它们是「看什么」而不是「怎么管」，
        // 孩子自己能点，所以不进 PIN 门；家长页只留时长、冷却、扫描这类管控项。
        binding.btnLive.setOnClickListener {
            startActivity(Intent(this, LiveActivity::class.java))
        }
        binding.btnCloud.setOnClickListener {
            startActivity(Intent(this, RemoteBrowserActivity::class.java))
        }
        // 空状态里的按钮也走同一道 PIN，避免孩子直接进设置页。
        binding.btnEmptyParent.setOnClickListener { openWithPin(R.string.parent_pin_title) {
            startActivity(Intent(this@MainActivity, ParentSettingsActivity::class.java))
        } }
        // 多视频播放历史：首页那张「继续观看」只记得最近一条，翻旧账得靠这一页
        binding.btnHistory.setOnClickListener {
            startActivity(Intent(this, HistoryActivity::class.java))
        }

        ensurePermission()
        observeCollections()
        observeResume()
        observeFavorites()
        observeScanState()
        observeCoverProgress()
        checkLockOnLaunch()

        // 状态行左侧的小圆点：让"正在扫描/生成封面"一眼可辨
        binding.status.setCompoundDrawablesRelativeWithIntrinsicBounds(
            R.drawable.ic_dot, 0, 0, 0
        )
        binding.status.compoundDrawablePadding = dp(8)

        // 分类横滚时只在真正被截断的一侧显示渐隐，避免两端常驻把胶囊边缘弄脏
        binding.categoryScroll.setOnScrollChangeListener { _, _, _, _, _ -> updateCategoryFade() }
        binding.categoryBar.post { updateCategoryFade() }

        maybeAutoStartLive(savedInstanceState != null)
    }

    /**
     * 开机直接看直播。
     *
     * 只在家长于网页端勾了「打开应用直接看直播」时生效：把电视当直播盒子用时，
     * 「按一下直播、再输一次 PIN、再选一个台」这套动作每天都要重复一遍。
     * 默认关闭，点播场景完全不受影响。
     *
     * 延迟 [AUTO_START_DELAY_MS] 再判：休息状态是 [checkLockOnLaunch] 协程里算出来的，
     * 早于它判断会把正该被遮罩挡住的孩子送进直播。
     */
    /** 开机直接看直播：家长配置的免 PIN 通道，直接进直播页 */
    private fun maybeAutoStartLive(recreated: Boolean) {
        // 旋屏 / Activity 重建不重复跳，否则从直播页返回会被立刻弹回去
        if (recreated) return
        binding.root.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            if (WatchController.state.value.restReason != null) return@postDelayed
            lifecycleScope.launch {
                val live = ServiceLocator.settings.live()
                if (live.usable && live.autoStart) {
                    startActivity(Intent(this@MainActivity, LiveActivity::class.java))
                }
            }
        }, AUTO_START_DELAY_MS)
    }

    /** 过家长 PIN 后执行动作：只留「家长设置」这类管控入口，内容入口（直播 / 网盘）不走这里 */
    private fun openWithPin(titleRes: Int, onSuccess: () -> Unit) {
        lifecycleScope.launch {
            val changed = ServiceLocator.settings.pinChanged()
            val expected = ServiceLocator.settings.pin()
            // 面板是独立窗口，关掉之后焦点常常悬空：遥控器按什么都不动，
            // 用户只能再按返回退出应用。开面板前先记下谁拿着焦点，关掉后原样还回去。
            val previous = window.currentFocus
            PinDialog(
                activity = this@MainActivity,
                title = getString(titleRes),
                expected = expected,
                isDefaultPin = !changed,
                onSuccess = { onSuccess() },
                onDismiss = {
                    binding.root.post { previous?.requestFocus() }
                }
            ).show()
        }
    }

    /**
     * 推荐区排版切换。
     *
     * 「全部」页保持稿面的单行横滚（一屏 6 张、按右键翻页）；
     * 点进某个分类后改成 7 列网格、纵向滚动 —— 分类是第一层筛选，进来就是要「翻完这一类」，
     * 一行横着划二十下遥控器是没法用的，两行一屏上下按才顺手。
     *
     * 高度是连带改的：横滚时轨道固定 home_rail2_h（444），网格时改成 0dp + weight=1
     * 把标题行以下的剩余空间全部吃掉，否则两行卡片底部会空出半屏。
     */
    private fun applyPosterLayout(grid: Boolean, force: Boolean = false) {
        if (!force && grid == gridMode && binding.railPosters.adapter === posterAdapter) return
        gridMode = grid

        val lp = binding.posterWrap.layoutParams as LinearLayout.LayoutParams
        lp.height = if (grid) 0 else resources.getDimensionPixelSize(R.dimen.home_rail2_h)
        lp.weight = if (grid) 1f else 0f
        // 分类页没有分区标题了，网格直接顶着分类芯片：留 24 让两者断开，否则挤成一片
        lp.topMargin = resources.getDimensionPixelSize(
            if (grid) R.dimen.home_grid_top_gap else R.dimen.space_2
        )
        binding.posterWrap.layoutParams = lp
        // 横滚时不需要上下渐隐，切回去先收起来
        if (!grid) {
            binding.posterFadeTop.isVisible = false
            binding.posterFadeBottom.isVisible = false
        }

        railDecoration?.let { binding.railPosters.removeItemDecoration(it) }
        val decoration: RecyclerView.ItemDecoration
        if (grid) {
            binding.railPosters.layoutManager = GridLayoutManager(this, GRID_SPAN)
            decoration = GridSpacingDecoration(
                GRID_SPAN,
                resources.getDimensionPixelSize(R.dimen.home_grid_gap)
            )
        } else {
            binding.railPosters.layoutManager =
                LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
            decoration = RailSpacingDecoration(
                resources.getDimensionPixelSize(R.dimen.home_rail_gap)
            )
        }
        railDecoration = decoration
        binding.railPosters.addItemDecoration(decoration)

        /*
         * 网格的底部内边距要比横滚大：滚到最后一屏时卡片会压在屏幕最下沿，
         * 连底部安全区一起吃掉了。留 36 让它停在安全区上沿。
         */
        val padH = resources.getDimensionPixelSize(R.dimen.safe_h)
        val padTop = resources.getDimensionPixelSize(R.dimen.home_rail_pad_v)
        val padBottom = if (grid) {
            resources.getDimensionPixelSize(R.dimen.home_grid_pad_bottom)
        } else {
            padTop
        }
        binding.railPosters.setPadding(padH, padTop, padH, padBottom)

        /*
         * 卡片宽度写在 layoutParams 上（网格由 span 分配满宽、横滚固定 280），
         * 复用旧 ViewHolder 会带着旧尺寸，所以重设一次 adapter 强制重建。
         * 切换动作发生在点分类的那一刻，焦点在芯片上，不会丢。
         */
        posterAdapter.setGridMode(grid)
        binding.railPosters.adapter = null
        binding.railPosters.adapter = posterAdapter
        binding.railPosters.isFocusable = false
        // 从网格切回横滚时，滚动位置会沿用网格的偏移，第一张卡被裁掉半张
        if (!grid) binding.railPosters.scrollToPosition(0)
        binding.railPosters.post { updatePosterFade() }
    }

    /**
     * 网格滚动的上下渐隐，高度按"被裁掉的那一条"算。
     *
     * 固定高度的遮罩有两个毛病：滚动一点点就把整张卡的顶部吃掉；
     * 滚得多了又遮不住残片。这里直接量可见条目残留在视口外/内边距里的部分，
     * 只把那一截渐隐掉 —— 上下两行都完整可见时完全不显示。
     */
    private fun updatePosterFade() {
        if (!gridMode) {
            binding.posterFadeTop.isVisible = false
            binding.posterFadeBottom.isVisible = false
            return
        }
        val manager = binding.railPosters.layoutManager as? GridLayoutManager
        if (manager == null) {
            binding.posterFadeTop.isVisible = false
            binding.posterFadeBottom.isVisible = false
            return
        }

        // 顶部：第一个可见条目不在行首（上一行被裁剩一截）
        val first = manager.findFirstVisibleItemPosition()
        val firstChild = binding.railPosters.findViewHolderForAdapterPosition(first)?.itemView
        val topRemain = if (first == RecyclerView.NO_POSITION || first % GRID_SPAN == 0) {
            0
        } else {
            (firstChild?.bottom ?: 0).coerceIn(
                0, resources.getDimensionPixelSize(R.dimen.home_grid_card_h)
            )
        }
        applyFadeHeight(binding.posterFadeTop, topRemain)

        // 底部：最后一个可见条目伸进了底部内边距（下一行冒头）。
        // 只可能发生在内边距那一段里，所以高度封顶在 padding 上，
        // 否则最后一行整行都会被当成"溢出"盖掉。
        val padBottom = resources.getDimensionPixelSize(R.dimen.home_grid_pad_bottom)
        val viewportBottom = binding.railPosters.height
        val last = manager.findLastVisibleItemPosition()
        val lastChild = binding.railPosters.findViewHolderForAdapterPosition(last)?.itemView
        val overhang = ((lastChild?.bottom ?: 0).coerceAtMost(viewportBottom) -
            (viewportBottom - padBottom)).coerceIn(0, padBottom)
        applyFadeHeight(binding.posterFadeBottom, overhang)
    }

    /** 高度没变就不重设 layoutParams —— 避免「改高度 → 重新布局 → 再改高度」的死循环 */
    private fun applyFadeHeight(view: View, height: Int) {
        val shown = height > 0
        if (view.isVisible != shown) view.isVisible = shown
        if (!shown) return
        if (view.layoutParams.height == height) return
        view.layoutParams = view.layoutParams.apply { this.height = height }
    }

    private fun updateCategoryFade() {
        val maxScroll =
            (binding.categoryBar.width - binding.categoryScroll.width).coerceAtLeast(0)
        val scrollX = binding.categoryScroll.scrollX
        binding.categoryFadeLeft.isVisible = scrollX > 1
        binding.categoryFadeRight.isVisible = scrollX < maxScroll - 1
    }

    override fun onResume() {
        super.onResume()
        scanIfEmpty()

        // 冷启动 / 从后台回到海报墙时播一次欢迎语；进程内只播一次，避免反复进出活动时吵
        if (!welcomed) {
            welcomed = true
            com.kidstv.player.util.TtsController.play(R.raw.tts_welcome)
        }

        // 从播放页 / 设置页回到海报墙时，原来那张卡可能已经被回收，窗口里就没人拿焦点了，
        // 遥控器会短暂"失灵"。这里补一次，保证回到首页就能直接操作。
        binding.railContinue.postDelayed({
            if (window.currentFocus == null) focusFirstCard()
        }, 150)

        // 休息状态中返回海报墙：立刻把遮罩顶回去，避免儿童在列表页停留
        val rest = WatchController.state.value.restReason
        if (rest != null) {
            startActivity(
                Intent(this, RestOverlayActivity::class.java)
                    .putExtra(RestOverlayActivity.EXTRA_REASON, rest.name)
            )
        }
    }

    override fun onDestroy() {
        continueAdapter.unregisterAdapterDataObserver(railFocusObserver)
        posterAdapter.unregisterAdapterDataObserver(railFocusObserver)
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 「全部影片」是收藏页里的一层临时视图：返回键先退回收藏，而不是直接退出应用
        if (event.keyCode == KeyEvent.KEYCODE_BACK && showAllFilms &&
            selectedCategory == null
        ) {
            if (event.action == KeyEvent.ACTION_DOWN) closeAllFilms()
            return true
        }

        // 短按 MENU 进家长设置：小米电视固件把「长按 MENU」抢给系统快捷面板，
        // 长按事件到不了应用层，这里只能认短按。
        if (event.keyCode == KeyEvent.KEYCODE_MENU && event.action == KeyEvent.ACTION_DOWN) {
            openWithPin(R.string.parent_pin_title) {
                startActivity(Intent(this@MainActivity, ParentSettingsActivity::class.java))
            }
            return true
        }

        // 同 EpisodesActivity：固件的自动寻焦在 RecyclerView / 横向条边界上会丢按键，这里显式接管
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> userNavigated = true
            }
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    when {
                        // 海报墙 → 续播行：列号能对上就停在同列，避免「按上跑到第一张」
                        binding.railPosters.hasFocus() -> {
                            when {
                                // 全部页：仍旧回到续播那一条横轨。
                                // 必须同时判 itemCount —— 没播过任何片子时续播是空轨，
                                // 之前只判可见性，上键会落进一个没有任何卡片的轨道，焦点卡死。
                                binding.railContinue.isVisible && continueAdapter.itemCount > 0 ->
                                    focusRail(binding.railContinue, from = binding.railPosters)
                                // 分类页网格：先在网格内往上一行，到顶才回分类
                                gridMode && moveFocusUpOneRow() -> Unit
                                else -> (chips.firstOrNull { it.isSelected }
                                    ?: chips.lastOrNull())?.requestFocus()
                            }
                            return true
                        }
                        // 续播行 → 当前选中的分类
                        binding.railContinue.hasFocus() -> {
                            val target = chips.firstOrNull { it.isSelected } ?: chips.lastOrNull()
                            target?.requestFocus()
                            return true
                        }
                        // 空状态按上：回到当前选中的分类
                        binding.empty.hasFocus() || binding.btnEmptyParent.hasFocus() -> {
                            val target = chips.firstOrNull { it.isSelected } ?: chips.lastOrNull()
                            target?.requestFocus()
                            return true
                        }
                        // 分类在顶栏、入口按钮也在顶栏：按上说「不再横向跳」其实把
                        // 历史/家长两个入口锁死了 —— 真机上从海报墙一路按上来，
                        // 焦点只会停在分类上，家长根本进不去。这里改成上键落到入口行。
                        chips.any { it.hasFocus() } -> {
                            binding.btnHistory.requestFocus()
                            return true
                        }
                        binding.btnParent.hasFocus() || binding.btnHistory.hasFocus() -> {
                            // 入口行已经是最上沿，不再往上跑
                            return true
                        }
                    }
                }

                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    when {
                        binding.btnParent.hasFocus() || binding.btnHistory.hasFocus() -> {
                            // 从入口行下来先回到分类，别一步跳到卡片（分类是第一层筛选）
                            val target = chips.firstOrNull { it.isSelected } ?: chips.firstOrNull()
                            target?.requestFocus()
                            return true
                        }
                        chips.any { it.hasFocus() } -> {
                            if (binding.empty.isVisible) {
                                // 空库时没有卡片可去，焦点落到空状态里的主按钮
                                binding.btnEmptyParent.requestFocus()
                            } else {
                                focusFirstCard()
                            }
                            return true
                        }
                        binding.railContinue.hasFocus() -> {
                            focusRail(binding.railPosters, from = binding.railContinue)
                            return true
                        }
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /**
     * 首屏焦点自愈。
     *
     * 冷启动时列表是分批写进库的（扫描一路 insert，刮削一路写封面），每次 Room 重新 emit
     * 都会 DiffUtil 整表替换，已聚焦的那张卡 View 一旦被回收，系统就把焦点甩给顶栏按钮，
     * 列表也可能停在错误的滚动位置。在用户真正按键之前，这里每次都把焦点和滚动重新校正
     * 到第 0 条；一旦用户动过遥控器就彻底放手，绝不跟用户抢焦点。
     */
    private fun restateInitialFocus() {
        if (userNavigated) return
        val rail = when {
            binding.railContinue.hasFocus() -> binding.railContinue
            binding.railPosters.hasFocus() -> binding.railPosters
            else -> null
        }
        if (rail != null) {
            val focused = rail.findFocus()
            if (focused != null && rail.getChildAdapterPosition(focused) == 0) return
        }
        binding.railContinue.postDelayed({ if (!userNavigated) focusFirstCard() }, 200)
    }

    /** 首页第一可操作项：优先续播行第一张，没有续播再落到海报行 */
    private fun focusFirstCard() {
        if ((continueAdapter.itemCount) > 0) {
            focusRail(binding.railContinue)
        } else {
            focusRail(binding.railPosters)
        }
    }

    /**
     * 网格模式下把焦点往上挪一行。已经在第一行（或不在网格里）返回 false，
     * 由调用方决定是回分类芯片还是不动。
     *
     * 不用 focusSearch(FOCUS_UP)：RecyclerView 在行首找不到目标时会把搜索委托给父容器，
     * 实测从第二行按上直接跳到了顶栏的「历史」，跳过了第一行。
     */
    private fun moveFocusUpOneRow(): Boolean {
        val focused = binding.railPosters.findFocus() ?: return false
        val position = binding.railPosters.getChildAdapterPosition(focused)
        if (position == RecyclerView.NO_POSITION || position < GRID_SPAN) return false
        val target = binding.railPosters
            .findViewHolderForAdapterPosition(position - GRID_SPAN)?.itemView
            ?: return false
        return target.requestFocus()
    }

    /**
     * 把焦点搬到某一排的第 [index] 张（默认第 0 张）。
     *
     * 横向 RecyclerView 里换行时，固件自己的一维寻焦经常「原地不动」——尤其是目标排的
     * 第 0 张还没 attach 的时候。这里显式 scrollToPosition + 取 ViewHolder 再 request，
     * 取不到就退到已 attach 的第一个子 View，保证按键一定有反馈。
     */
    private fun focusRail(
        target: RecyclerView,
        from: RecyclerView? = null,
        index: Int = 0
    ) {
        val count = target.adapter?.itemCount ?: 0
        if (count == 0) return
        // 上下换排时尽量停在同列，5 张换到 7 张也不会跳回最左
        val wanted = if (from != null) {
            val focused = from.findFocus()
            val pos = if (focused != null) from.getChildAdapterPosition(focused) else 0
            pos.coerceIn(0, count - 1)
        } else {
            index.coerceIn(0, count - 1)
        }
        target.scrollToPosition(wanted)
        focusRailPosition(target, wanted)
    }

    /**
     * 把焦点落到轨道第 [position] 张卡上。
     *
     * [RecyclerView.Adapter.submitList] 的 diff 是异步的：分类刚切完、或者多季刚折叠完
     * 就 requestFocus，轨道里还没有子 View，`findViewHolderForAdapterPosition` 返回 null，
     * 焦点就留在原来那一行 —— 实机表现是「按上/下没反应」（续播行按 DOWN 下不到推荐行
     * 就是这个原因）。这里每 [FOCUS_RETRY_MS] 重试一次，直到卡片真的挂上。
     *
     * [anchor] 是发起这次落焦时的焦点：只有焦点还停在原处才允许落位。
     * 用「当前焦点是否还是它」判断，而不是「目标轨道是否已聚焦」——
     * 后者会把「从分类胶囊显式下移到卡片」这种正常转移误判成抢焦点而放弃。
     */
    private fun focusRailPosition(
        target: RecyclerView,
        position: Int,
        anchor: android.view.View? = currentFocus,
        retries: Int = 0
    ) {
        target.post {
            val view = target.findViewHolderForAdapterPosition(position)?.itemView
            when {
                view == null -> if (retries < FOCUS_RETRY_MAX) {
                    target.postDelayed(
                        { focusRailPosition(target, position, anchor, retries + 1) },
                        FOCUS_RETRY_MS
                    )
                }
                // 焦点已经被别处接手（用户又按回去了，或别的请求成功了）：不抢
                currentFocus !== anchor -> Unit
                else -> view.requestFocus()
            }
        }
    }

    private fun ensurePermission() {
        val needed = mutableListOf<String>()
        if (!hasPermission(Manifest.permission.READ_EXTERNAL_STORAGE)) {
            needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        // 网页端「文件管理」要往里写，只读权限不够。targetSdk 28 走 legacy storage，这个权限就够用
        if (!hasPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
            needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (needed.isNotEmpty()) permissionLauncher.launch(needed.toTypedArray())
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun observeCollections() {
        lifecycleScope.launch {
            ServiceLocator.repository.observeCollections().collect { list ->
                allCollections = list
                collectionCount = list.size
                rebuildChipsIfNeeded()
                applyFilter()

                if (list.isNotEmpty() && !initialFocusDone) {
                    initialFocusDone = true
                    focusFirstCard()
                }
            }
        }
    }

    /**
     * 收藏合集：首页「为你推荐」只摆家长收藏过的那几部。
     *
     * 这里只收 id 集合，不合集成本体 —— 合集内容、排序、封面都继续走
     * [observeCollections] 那一条流，两条流各自成序的话，同一部片在两个列表里
     * 的位置会不一样，孩子会以为收藏了一份「副本」。
     */
    private fun observeFavorites() {
        lifecycleScope.launch {
            ServiceLocator.repository.observeFavorites().collect { list ->
                val ids = list.map { it.id }.toSet()
                if (ids == favoriteIds) return@collect
                favoriteIds = ids
                applyFilter()
            }
        }
    }

    /**
     * 「继续观看」整排：每个合集只取最近看的那一集，最多 5 部（PS-01 上排）。
     * 与海报行分开做流：两排的数据源不同，落库频率也不同。
     */
    private fun observeResume() {
        lifecycleScope.launch {
            ServiceLocator.repository.observeResumeList().collect { list ->
                val signature = list.joinToString("|") {
                    "${it.media.id}:${it.media.positionMs / 5_000}:${it.media.posterPath}:${it.collectionPoster}"
                }
                val changed = list.map { it.media.id } != resumeItems.map { it.media.id }
                resumeItems = list
                when {
                    changed -> {
                        resumeSignature = signature
                        applyFilter()
                    }
                    // 进度变了只刷这一排，不重建海报行 —— 刮削时媒体表几乎每秒都在写，
                    // 整页 submitList 会让两排封面一起闪。
                    signature != resumeSignature -> {
                        resumeSignature = signature
                        if (selectedCategory == null) {
                            continueAdapter.notifyItemRangeChanged(0, continueAdapter.itemCount)
                        }
                    }
                }
            }
        }
    }

    /** 点续播卡 = 回到上次停下的位置（PlayerActivity 自己会读 positionMs 续播） */
    private fun resumeLastPlayed(item: ResumeItem) {
        startActivity(
            Intent(this, PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_MEDIA_ID, item.media.id)
                // 从首页续播同样要能连播下一集
                .putExtra(PlayerActivity.EXTRA_COLLECTION_ID, item.media.collectionId ?: 0L)
        )
    }

    /** 分类集合变化时才重建，否则刮削时每次写库都会把焦点抢走 */
    private fun rebuildChipsIfNeeded() {
        val present = allCollections
            .mapNotNull { it.collection.category?.takeIf { c -> c.isNotBlank() } }
            .toSet()
        val hasUncategorized = allCollections.any { it.collection.category.isNullOrBlank() }
        val signature = present.sorted().joinToString(",") + "|" + hasUncategorized
        if (signature == chipSignature) return
        chipSignature = signature

        val focusedLabel = chips.firstOrNull { it.hasFocus() }?.text?.toString()
        binding.categoryBar.removeAllViews()
        chips.clear()

        val entries = mutableListOf<String?>(null)
        // 分类来自目录结构（<根>/<分类>/<合集>），按固定顺序优先、自定义分类居后排列
        CategoryClassifier.order(present).forEach { entries.add(it) }
        if (hasUncategorized) entries.add(UNCATEGORIZED)

        entries.forEach { category ->
            val chip = buildChip(category)
            binding.categoryBar.addView(chip)
            chips.add(chip)
        }

        focusedLabel?.let { label ->
            chips.firstOrNull { it.text.toString() == label }?.requestFocus()
        }
        // 反过来：从顶部入口按下来也要落在第一个芯片上，不能掉到海报墙里跳过分类
        chips.firstOrNull()?.id?.let { firstChipId ->
            binding.btnLive.nextFocusDownId = firstChipId
            binding.btnCloud.nextFocusDownId = firstChipId
            binding.btnHistory.nextFocusDownId = firstChipId
            binding.btnParent.nextFocusDownId = firstChipId
        }
        // 芯片在左上、顶栏按钮在右上，两者水平方向不相交：框架按几何找「上方节点」
        // 会找不到，焦点直接掉到根布局 —— 之后遥控器按什么都不动。
        // 这里显式把每个芯片的上方接到顶栏第一个按钮上。
        chips.forEach { it.nextFocusUpId = binding.btnLive.id }
        // 分类数量变了，内容宽度也变了，重新判断两端渐隐
        binding.categoryScroll.post { updateCategoryFade() }
    }

    private fun buildChip(category: String?): TextView {
        val label = category ?: "全部"
        val chip = TextView(this).apply {
            text = label
            id = View.generateViewId()
            // 稿面 16sp 在 3 米外太小（遥控器停在哪个分类都看不清），按 +30% 放到 21sp
            textSize = 27f
            gravity = Gravity.CENTER
            setPadding(dp(40), 0, dp(40), 0)
            minHeight = resources.getDimensionPixelSize(R.dimen.home_chip_h)
            minWidth = 0
            includeFontPadding = false
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_chip)
            isFocusable = true
            isClickable = true
            isSelected = category == selectedCategory
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(16) }
            // 芯片在横向滚动容器里，框架自己的一维搜索出不去（上键会停在原地），
            // 顶部两个入口就成了「进得去回不来的死区」。这里把上下出口显式钉死。
            nextFocusUpId = R.id.btn_history
            nextFocusDownId = R.id.rail_continue
        }
        paintChip(chip)
        chip.setOnClickListener { selectCategory(category) }
        /*
         * 分类胶囊不放大（scale = 1f）。
         * 芯片是整数像素对齐的横向控件，放大 1.04 后上下两条 2px 描边会落在半个像素上，
         * 渲染成 1px 半透明线 —— 看起来就是「聚焦框被削掉一半」。
         * 焦点反馈由金描边 + 8dp 光晕 + 底色变化承担，已经够明显。
         */
        FocusFx.attach(chip, scale = 1f) { paintChip(chip) }
        return chip
    }

    private fun paintChip(chip: TextView) {
        val focused = chip.hasFocus()
        // 选中态是暖金实底，字必须转深色（稿面 .chip.on 用 text_on_brand）
        chip.setTextColor(
            ContextCompat.getColor(
                this,
                when {
                    chip.isSelected -> R.color.text_on_brand
                    focused -> R.color.text_1
                    else -> R.color.text_2
                }
            )
        )
        // 稿面芯片字重统一 400，选中靠底色区分，不再叠一层加粗
        chip.setTypeface(null, Typeface.NORMAL)
    }

    private fun selectCategory(category: String?) {
        selectedCategory = category
        // 切分类总是回到正常列表；「全部」分类重新以收藏优先
        showAllFilms = false
        chips.forEach {
            it.isSelected = it.text.toString() == (category ?: "全部")
            paintChip(it)
        }
        applyFilter()
    }

    /**
     * 收藏模式末尾的「全部影片」：临时取消收藏过滤，把完整片库铺回推荐行。
     * 返回键或再点一次「全部」分类可退回收藏视图。
     */
    private fun openAllFilms() {
        if (showAllFilms) return
        showAllFilms = true
        applyFilter()
        binding.railPosters.post {
            binding.railPosters.scrollToPosition(0)
            focusPosterAt(0)
        }
    }

    private fun closeAllFilms() {
        showAllFilms = false
        applyFilter()
        binding.railPosters.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            // 退回去时落在开头的「全部影片」卡上，正好是刚才按进来的位置
            binding.railPosters.scrollToPosition(0)
            focusPosterAt(0)
        }, FOCUS_RETRY_MS * 2)
    }

    /** 等 diff 把卡片挂上来再落焦；拿不到就重试，避免切列表后焦点悬空 */
    private fun focusPosterAt(position: Int, retries: Int = 0) {
        binding.railPosters.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            val view = binding.railPosters
                .findViewHolderForAdapterPosition(position)?.itemView
            when {
                view != null -> view.requestFocus()
                retries < FOCUS_RETRY_MAX -> focusPosterAt(position, retries + 1)
            }
        }, FOCUS_RETRY_MS)
    }

    private fun applyFilter() {
        val filtered = when (val category = selectedCategory) {
            null -> allCollections
            UNCATEGORIZED -> allCollections.filter { it.collection.category.isNullOrBlank() }
            else -> allCollections.filter { it.collection.category == category }
        }

        // 上排「继续观看」：只在「全部」下出现；切到具体分类时整排让位
        val showContinue = selectedCategory == null
        val continueList = if (showContinue) resumeItems else emptyList()
        continueAdapter.submitList(continueList)
        binding.secContinueMore.setTextOrGone(
            if (continueList.isEmpty()) {
                getString(R.string.home_section_continue_empty)
            } else {
                getString(R.string.home_section_continue_more, continueList.size)
            }
        )

        /*
         * 分类筛选后上排（标题 + 卡片行）与推荐标题行一起收起：
         * 分类页的定位是"翻完这一类"，标题行只剩右侧一行小字、左边全是空白，
         * 视觉上像塌了一块；干脆整行拿掉，把高度让给网格——卡片能做得更大。
         */
        binding.secContinue.isVisible = showContinue
        binding.railContinue.isVisible = showContinue
        binding.secRecommend.isVisible = showContinue
        binding.content.gravity = Gravity.TOP
        // 上排藏起来时，芯片按"下"不能再指向看不见的续播行，否则焦点会直接掉出屏幕
        val downRail = if (showContinue) R.id.rail_continue else R.id.rail_posters
        chips.forEach { it.nextFocusDownId = downRail }

        // 全部页 = 单行横滚；分类页 = 两行网格、纵向滚动
        applyPosterLayout(grid = !showContinue)

        /*
         * 下排「为你推荐」= 家长收藏的合集。
         *
         * 一部都没收藏时退回全部（而不是留一面空墙）：收藏是「挑过的书单」，
         * 还没挑的时候孩子仍需从整个库里选；一旦收了第一部，这一排就只留收藏，
         * 开头先放一张「全部影片」，想看完整片库不用逐个分类找，也不用先滑过整排收藏。
         * 点了「全部影片」后 showAllFilms 为 true，临时取消过滤；返回键退回收藏。
         */
        val favoritesOnly =
            selectedCategory == null && favoriteIds.isNotEmpty() && !showAllFilms
        val recommendSource = if (favoritesOnly) {
            filtered.filter { it.collection.id in favoriteIds }
        } else {
            filtered
        }

        val items = foldCollections(recommendSource)
        if (favoritesOnly) {
            // 入口卡排在最前：孩子一进首页先看到「全部影片」，不用先滑过整排收藏。
            // 它自己不是影片，所以不计入「N 部」。
            items.add(0, HomeItem.AllFilms(foldCollections(filtered).size))
        }
        posterAdapter.submitList(items)

        binding.secRecommendTitle.setText(
            if (showAllFilms) R.string.home_section_all_films
            else R.string.home_section_recommend
        )

        val filmCount = items.count { it !is HomeItem.AllFilms }
        // 右侧小字只在全部页显示：分类页标题行已整行收起
        binding.secRecommendMore.setTextOrGone(
            when {
                !showContinue -> null
                favoritesOnly -> getString(R.string.home_section_favorite_more, filmCount)
                showAllFilms -> getString(R.string.home_section_all_more, filmCount)
                else -> getString(R.string.home_section_recommend_more)
            }
        )

        visibleCount = continueList.size + items.size
        // 统计口径数「推荐区有几部」：同一部剧的多季折成一张后，
        // 再说「共 3 部」而墙上是 2 张，家长会以为丢了一部
        cardCount = filmCount
        updateEmpty()
        refreshStatus()
    }

    /** 分季剧折叠成一张（首页与「全部影片」入口计数共用同一套口径） */
    private fun foldCollections(source: List<CollectionWithCount>): MutableList<HomeItem> {
        /*
         * 汪汪队十季散在墙上就是十张几乎一样的卡，孩子要自己记住看到第几季。
         * 同系列的季合成一张，位置取该系列第一次出现的地方；只有一季的剧不折叠，
         * 免得「第1季」这个信息从卡名上消失。
         */
        val items = mutableListOf<HomeItem>()
        val emitted = HashSet<String>()
        source.forEach { entry ->
            val series = entry.collection.seriesTitle?.takeIf { it.isNotBlank() }
            if (series == null) {
                items.add(HomeItem.Collection(entry))
                return@forEach
            }
            if (!emitted.add(series)) return@forEach
            val group = source
                .filter { it.collection.seriesTitle == series }
                .sortedBy { it.collection.season ?: Int.MAX_VALUE }
            if (group.size >= 2) {
                items.add(HomeItem.Series(series, group))
            } else {
                items.add(HomeItem.Collection(entry))
            }
        }
        return items
    }

    private fun observeScanState() {
        lifecycleScope.launch {
            ServiceLocator.scanner.state.collect { state ->
                scanState = state
                updateEmpty()
                refreshStatus()
                if (state is ScanState.Done) {
                    scannedOnce = true
                }
            }
        }
    }

    /** 封面生成进度显示在首页状态栏，否则家长会以为"没在跑" */
    private fun observeCoverProgress() {
        lifecycleScope.launch {
            ServiceLocator.coverGenerator.progress.collect { progress ->
                coverProgress = progress
                refreshStatus()
            }
        }
    }

    /**
     * 空状态：库为空、未插 U 盘、当前分类无结果，分别给不同的引导文案，
     * 不再让首页中间一片空白。
     */
    private fun updateEmpty() {
        val state = scanState
        val show = visibleCount == 0 && state !is ScanState.Scanning
        val hadEmptyFocus = binding.btnEmptyParent.hasFocus()
        binding.empty.isVisible = show
        // 空状态消失时，焦点别留在已经 GONE 的按钮上
        if (!show && hadEmptyFocus) binding.railPosters.post { focusFirstCard() }
        // 列表里没有可选的卡片时，"方向键选择 · OK 进入合集"这句提示反而误导，先藏起来。
        // 分类页也藏：网格已经铺到底，底部再压一行字会盖住最后一排卡，
        // 操作提示改由推荐标题右侧的「N 部 · 上下键翻页」承担。
        binding.hint.isVisible = visibleCount > 0 && selectedCategory == null
        if (!show) return
        when {
            state is ScanState.NoStorage -> {
                binding.emptyTitle.setText(R.string.empty_title_no_usb)
                binding.emptyNote.setText(R.string.empty_note_no_usb)
            }
            allCollections.isEmpty() -> {
                binding.emptyTitle.setText(R.string.empty_title)
                binding.emptyNote.setText(R.string.empty_note)
            }
            else -> {
                binding.emptyTitle.setText(R.string.empty_title_filter)
                binding.emptyNote.setText(R.string.empty_note_filter)
            }
        }
    }

    private fun refreshStatus() {
        val covering = coverProgress
        val state = scanState
        /*
         * 设计稿（PS-01）底栏只有一行左侧提示，没有状态胶囊。
         * 扫描/封面生成这类"正在发生"的状态还是要说，但只在这时候出现：
         * 静置时整页与稿子一致，家长也只在真扫描时看到进度。
         * 扫描完成后的统计再留 4 秒给家长核对，然后自动退场。
         */
        val active = covering.running || state is ScanState.Scanning || state is ScanState.Failed
        when {
            active -> binding.status.isVisible = true
            state is ScanState.Done -> {
                // 刚扫完：留 4 秒给家长核对"共几部 / 几个文件"，然后自动退场。
                // 分类页不显示：那里已经用「N 部 · 上下键翻页」说清了数量，
                // 这一行会压在网格最后一排卡上。
                if (selectedCategory != null) {
                    binding.status.isVisible = false
                    return
                }
                binding.status.isVisible = true
                statusHideHandler.removeCallbacks(statusHide)
                statusHideHandler.postDelayed(statusHide, STATUS_LINGER_MS)
            }
            else -> {
                binding.status.isVisible = false
                return
            }
        }

        binding.status.text = when {
            covering.running -> {
                "正在生成封面 ${covering.done}/${covering.total}（${covering.current}）"
            }

            else -> when (state) {
                is ScanState.Scanning -> getString(R.string.status_scanning) + " (${state.scanned})"
                is ScanState.NoStorage -> getString(R.string.status_no_usb)
                is ScanState.Failed -> "扫描失败：${state.message}"
                is ScanState.Done -> buildString {
                    append("共 $cardCount 部 · ${state.found} 个文件")
                    if (state.skipped > 0) append(" · 跳过 ${state.skipped} 个无法读取的文件")
                }
                ScanState.Idle -> "共 $cardCount 部"
            }
        }
    }

    private val statusHide = Runnable { binding.status.isVisible = false }
    private val statusHideHandler = Handler(Looper.getMainLooper())

    private fun scanIfEmpty() {
        if (scannedOnce) return
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.READ_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return
        ServiceLocator.scanner.scanAsync()
    }

    /**
     * 回到首页时若仍处于休息状态，把遮罩顶回来。
     *
     * 以前这里还校验「每日上限」，现在只剩单次时长那一道闸门，冷启动已由
     * [com.kidstv.player.KidsTvApp] 把本轮清零，所以这里只负责"按 Home 逃不掉"。
     */
    private fun checkLockOnLaunch() {
        lifecycleScope.launch {
            val settings = ServiceLocator.settings
            val counters = settings.rolloverIfNeeded()
            WatchController.applyConfig(settings.config(), counters)

            WatchController.state.value.restReason?.let { reason ->
                startActivity(
                    Intent(this@MainActivity, RestOverlayActivity::class.java)
                        .putExtra(RestOverlayActivity.EXTRA_REASON, reason.name)
                )
            }
        }
    }

    private fun openCollection(item: CollectionWithCount) {
        startActivity(
            Intent(this, EpisodesActivity::class.java)
                .putExtra(EpisodesActivity.EXTRA_COLLECTION_ID, item.collection.id)
        )
    }

    /** 分季剧：先给一个季做入口，具体进哪一季由详情页按「最近看的季」决定 */
    private fun openSeries(item: HomeItem.Series) {
        startActivity(
            Intent(this, EpisodesActivity::class.java)
                .putExtra(EpisodesActivity.EXTRA_COLLECTION_ID, item.firstSeason.collection.id)
                .putExtra(EpisodesActivity.EXTRA_SERIES_TITLE, item.title)
        )
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val UNCATEGORIZED = "未分类"

        /**
         * 分类页网格的列数。
         * 7 × 240 + 6 × 24 = 1824，正好等于 1920 两侧各扣 48 安全区，
         * 不会出现第 8 列只剩半张卡的尴尬空当。
         */
        private const val GRID_SPAN = 7

        /** 等休息状态算完再决定要不要直进直播 */
        private const val AUTO_START_DELAY_MS = 600L

        /** 扫描完成后统计行在底部停留多久（之后整页与设计稿静帧一致） */
        private const val STATUS_LINGER_MS = 4_000L

        /** 轨道落焦重试：diff 提交与子 View 挂载之间有几十毫秒空窗 */
        private const val FOCUS_RETRY_MS = 60L
        private const val FOCUS_RETRY_MAX = 12

        @Volatile private var welcomed = false
    }
}
