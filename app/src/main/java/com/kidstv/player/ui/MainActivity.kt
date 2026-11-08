package com.kidstv.player.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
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
import androidx.recyclerview.widget.RecyclerView
import com.kidstv.player.R
import com.kidstv.player.core.ServiceLocator
import com.kidstv.player.data.db.CollectionWithCount
import com.kidstv.player.data.db.ResumeItem
import com.kidstv.player.databinding.ActivityMainBinding
import com.kidstv.player.scan.ScanState
import com.kidstv.player.scrape.CategoryClassifier
import com.kidstv.player.util.GridSpacingItemDecoration
import com.kidstv.player.watch.RestReason
import com.kidstv.player.watch.WatchController
import kotlinx.coroutines.launch

/**
 * 海报墙：分类筛选 + 合集网格 + 扫描状态 + 家长设置入口。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val adapter = CollectionAdapter(
        onCollection = { openCollection(it) },
        onSeries = { openSeries(it) },
        onResume = { resumeLastPlayed(it) }
    )

    private var allCollections: List<CollectionWithCount> = emptyList()
    private var collectionCount = 0
    private var scanState: ScanState = ScanState.Idle
    private var scannedOnce = false
    private var initialFocusDone = false
    private var scrapeProgress = com.kidstv.player.scrape.ScrapeProgress()

    /** 首页「继续观看」当前指向的那一条；null 表示还没播过或已看完 */
    private var resumeItem: ResumeItem? = null

    /** 续播卡的数据指纹：只有进度/封面真的变了才重建这张卡 */
    private var resumeSignature = ""

    /** 当前列表里可见的条目数（含续播卡），空状态判断用 */
    private var visibleCount = 0

    /** null = 全部；[UNCATEGORIZED] = 还没打标的 */
    private var selectedCategory: String? = null
    private val chips = mutableListOf<TextView>()
    private var chipSignature = ""

    /** 用户是否已经用遥控器操作过。没有的话，数据一变化就重新把焦点校正到首卡 */
    private var userNavigated = false

    private val gridFocusObserver = object : RecyclerView.AdapterDataObserver() {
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

        binding.grid.layoutManager = GridLayoutManager(this, GRID_SPAN)
        binding.grid.adapter = adapter
        // 关掉条目动画：刮削时每写一次库就 submitList 一次，DefaultItemAnimator 的 change
        // 动画会让封面逐个淡出淡入，看起来像整面墙在闪。焦点/滚动我们本来就是自己接管。
        binding.grid.itemAnimator = null
        adapter.registerAdapterDataObserver(gridFocusObserver)
        binding.grid.isFocusable = false
        binding.grid.addItemDecoration(
            GridSpacingItemDecoration(resources.getDimensionPixelSize(R.dimen.card_spacing), GRID_SPAN)
        )

        // 五个功能入口（刷新/历史/网盘/直播/家长）收进右上角下拉菜单：
        // 顶栏只留一个「⋮」图标，分类再多也不挤
        binding.btnMenu.setOnClickListener { toggleMenuPanel() }
        binding.menuLive.setOnClickListener { runMenuAction { openLive() } }
        binding.menuHistory.setOnClickListener { runMenuAction { openHistory() } }
        binding.menuAlist.setOnClickListener { runMenuAction { openAlist() } }
        binding.menuRefresh.setOnClickListener {
            runMenuAction {
                scannedOnce = false
                ServiceLocator.scanner.scanAsync()
            }
        }
        binding.menuParent.setOnClickListener { runMenuAction { openParentSettings() } }
        binding.btnOpenAlist.setOnClickListener {
            startActivity(Intent(this, RemoteBrowserActivity::class.java))
        }

        ensurePermission()
        observeCollections()
        observeResume()
        observeScanState()
        observeScrapeProgress()
        checkLockOnLaunch()

        // 状态胶囊左侧的小圆点：让"正在扫描/刮削"一眼可辨
        binding.status.setCompoundDrawablesRelativeWithIntrinsicBounds(
            R.drawable.ic_dot, 0, 0, 0
        )
        binding.status.compoundDrawablePadding = dp(8)

        // 顶部栏高度随分类数量变化（可能换行），网格留白按实际高度来，避免第一行被压住。
        // 用 layout 监听而不是 post：post 可能跑在首次布局之前，拿到 height=0。
        binding.header.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop || binding.grid.paddingTop <= dp(8)) {
                syncGridTopPadding()
            }
        }
        syncGridTopPadding()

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

    private fun updateCategoryFade() {
        val maxScroll =
            (binding.categoryBar.width - binding.categoryScroll.width).coerceAtLeast(0)
        val scrollX = binding.categoryScroll.scrollX
        binding.categoryFadeLeft.isVisible = scrollX > 1
        binding.categoryFadeRight.isVisible = scrollX < maxScroll - 1
    }

    private fun syncGridTopPadding() {
        val headerHeight = binding.header.height
        if (headerHeight <= 0) return
        // 留出 14dp：聚焦卡片会放大 7%，贴着顶栏时上半截会被顶栏压住
        val top = headerHeight + dp(14)
        if (binding.grid.paddingTop == top) return
        binding.grid.setPadding(
            binding.grid.paddingLeft,
            top,
            binding.grid.paddingRight,
            binding.grid.paddingBottom
        )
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
        binding.grid.postDelayed({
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
        adapter.unregisterAdapterDataObserver(gridFocusObserver)
        super.onDestroy()
    }

    // ---------- 右上角下拉菜单 ----------

    /** 展开菜单：焦点直接落到第一项（直播），遥控器接着往下按就行 */
    private fun showMenuPanel() {
        binding.menuPanel.isVisible = true
        // 面板一开就视为用户在操作，停掉首屏焦点自愈，别跟面板抢焦点
        userNavigated = true
        binding.menuLive.requestFocus()
    }

    private fun hideMenuPanel(refocusEntry: Boolean = true) {
        binding.menuPanel.isVisible = false
        if (refocusEntry) binding.btnMenu.requestFocus()
    }

    private fun toggleMenuPanel() {
        if (binding.menuPanel.isVisible) hideMenuPanel() else showMenuPanel()
    }

    /** 菜单项统一出口：先收面板再执行动作，避免返回时面板还悬在海报上 */
    private fun runMenuAction(action: () -> Unit) {
        hideMenuPanel(refocusEntry = false)
        action()
    }

    private fun openParentSettings() {
        startActivity(Intent(this, ParentSettingsActivity::class.java))
    }

    /** 多视频播放历史：首页那张「继续观看」只记得最近一条，翻旧账得靠这一页 */
    private fun openHistory() {
        startActivity(Intent(this, HistoryActivity::class.java))
    }

    /** 不等着整库同步，直接进网盘挑一集看 */
    private fun openAlist() {
        startActivity(Intent(this, RemoteBrowserActivity::class.java))
    }

    /** 直播频道墙：订阅里的台会全部展示，所以进门前先要家长 PIN */
    private fun openLive() {
        lifecycleScope.launch {
            val changed = ServiceLocator.settings.pinChanged()
            val expected = ServiceLocator.settings.pin()
            PinDialog(
                activity = this@MainActivity,
                title = getString(R.string.live_pin_title),
                expected = expected,
                isDefaultPin = !changed,
                onSuccess = {
                    startActivity(Intent(this@MainActivity, LiveActivity::class.java))
                }
            ).show()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_MENU && event.isLongPress) {
            startActivity(Intent(this, ParentSettingsActivity::class.java))
            return true
        }

        // 菜单面板开着：BACK 只收面板，不退出应用
        if (binding.menuPanel.isVisible && event.action == KeyEvent.ACTION_DOWN &&
            event.keyCode == KeyEvent.KEYCODE_BACK
        ) {
            hideMenuPanel()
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
                    val focused = binding.grid.findFocus()
                    if (focused != null) {
                        val position = binding.grid.getChildAdapterPosition(focused)
                        if (position != RecyclerView.NO_POSITION && position < GRID_SPAN) {
                            // 先回到当前选中的分类，找不到就落到第一个
                            val target = chips.firstOrNull { it.isSelected } ?: chips.firstOrNull()
                            (target ?: binding.btnMenu).requestFocus()
                            return true
                        }
                    }
                    // 空状态里的主按钮按上：回到当前选中的分类
                    if (binding.btnOpenAlist.hasFocus()) {
                        val target = chips.firstOrNull { it.isSelected } ?: chips.firstOrNull()
                        (target ?: binding.btnMenu).requestFocus()
                        return true
                    }
                    // 顶栏已是最上沿：分类和菜单按钮同处一行，按上不再横向跳，避免焦点乱跑
                    if (chips.any { it.hasFocus() } || binding.btnMenu.hasFocus()) {
                        return true
                    }
                }

                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (chips.any { it.hasFocus() } || binding.btnMenu.hasFocus()) {
                        if (binding.empty.isVisible && binding.btnOpenAlist.isVisible) {
                            // 空库时没有卡片可去，落到空状态里的主按钮，别让焦点悬空
                            binding.btnOpenAlist.requestFocus()
                        } else {
                            focusFirstCard()
                        }
                        return true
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
        val focused = binding.grid.findFocus()
        if (focused != null && binding.grid.getChildAdapterPosition(focused) == 0) return
        binding.grid.postDelayed({ if (!userNavigated) focusFirstCard() }, 200)
    }

    /** 首页第一可操作项：列表 position 0（续播卡或第一张海报卡） */
    private fun focusFirstCard() {
        adapter.requestFocusOnFirstItem()
        binding.grid.post {
            binding.grid.scrollToPosition(0)
            binding.grid.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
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
     * 「继续观看」：最近播过、看过一点、没看完的那一条。
     * 它就是列表的第一张卡，所以数据一变直接重排列表即可。
     */
    private fun observeResume() {
        lifecycleScope.launch {
            ServiceLocator.repository.observeResume().collect { item ->
                val signature = item?.let {
                    "${it.media.id}|${it.media.positionMs / 5_000}|${it.media.posterPath}|${it.collectionPoster}"
                }.orEmpty()
                val changed = item?.media?.id != resumeItem?.media?.id
                resumeItem = item
                when {
                    changed -> {
                        resumeSignature = signature
                        applyFilter()
                    }
                    // 进度/封面变了才刷第一张卡。这里原来无条件 notifyItemChanged(0)，
                    // 而媒体表在刮削时几乎每秒都在写，等于让第一张卡不停重建、画面一直闪。
                    signature != resumeSignature -> {
                        resumeSignature = signature
                        if (selectedCategory == null && visibleCount > 0) adapter.notifyItemChanged(0)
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
        if (LAYOUT_TEST_MANY_CHIPS) {
            // 临时：模拟 9 个分类，验证"分类很多时不会挤掉右侧按钮"
            listOf("儿歌童谣", "动画卡通", "英语启蒙", "数学认知", "科普认知", "睡前故事", "其他", "未分类")
                .forEach { entries.add(it) }
        } else {
            // 分类来自目录结构（<根>/<分类>/<合集>），按固定顺序优先、自定义分类居后排列
            CategoryClassifier.order(present).forEach { entries.add(it) }
            if (hasUncategorized) entries.add(UNCATEGORIZED)
        }

        entries.forEach { category ->
            val chip = buildChip(category)
            binding.categoryBar.addView(chip)
            chips.add(chip)
        }

        focusedLabel?.let { label ->
            chips.firstOrNull { it.text.toString() == label }?.requestFocus()
        }
        // 分类数量变了，内容宽度也变了，重新判断两端渐隐
        binding.categoryScroll.post { updateCategoryFade() }
    }

    private fun buildChip(category: String?): TextView {
        val label = category ?: "全部"
        val chip = TextView(this).apply {
            text = label
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_chip)
            isFocusable = true
            isClickable = true
            isSelected = category == selectedCategory
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(12) }
        }
        paintChip(chip)
        chip.setOnClickListener { selectCategory(category) }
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
        chip.setTypeface(null, if (focused || chip.isSelected) Typeface.BOLD else Typeface.NORMAL)
    }

    private fun selectCategory(category: String?) {
        selectedCategory = category
        chips.forEach {
            it.isSelected = it.text.toString() == (category ?: "全部")
            paintChip(it)
        }
        applyFilter()
    }

    private fun applyFilter() {
        val filtered = when (val category = selectedCategory) {
            null -> allCollections
            UNCATEGORIZED -> allCollections.filter { it.collection.category.isNullOrBlank() }
            else -> allCollections.filter { it.collection.category == category }
        }
        // 续播卡排在列表最前面，只出现在「全部」下；切到具体分类时让位给海报墙
        val items = mutableListOf<HomeItem>()
        resumeItem?.takeIf { selectedCategory == null }?.let { items.add(HomeItem.Resume(it)) }

        /*
         * 分季剧折叠：汪汪队十季散在墙上就是十张几乎一样的卡，孩子要自己记住看到第几季。
         * 同系列的季合成一张，位置取该系列第一次出现的地方；只有一季的剧不折叠，
         * 免得「第1季」这个信息从卡名上消失。
         */
        val emitted = HashSet<String>()
        filtered.forEach { entry ->
            val series = entry.collection.seriesTitle?.takeIf { it.isNotBlank() }
            if (series == null) {
                items.add(HomeItem.Collection(entry))
                return@forEach
            }
            if (!emitted.add(series)) return@forEach
            val group = filtered
                .filter { it.collection.seriesTitle == series }
                .sortedBy { it.collection.season ?: Int.MAX_VALUE }
            if (group.size >= 2) {
                items.add(HomeItem.Series(series, group))
            } else {
                items.add(HomeItem.Collection(entry))
            }
        }

        visibleCount = items.size
        adapter.submitList(items)
        updateEmpty()
        refreshStatus()
    }

    private fun observeScanState() {
        lifecycleScope.launch {
            ServiceLocator.scanner.state.collect { state ->
                scanState = state
                updateEmpty()
                refreshStatus()
                if (state is ScanState.Done) {
                    scannedOnce = true
                    ServiceLocator.scraper.scrapeAsync()
                }
            }
        }
    }

    /** 刮削进度显示在首页状态栏，否则家长会以为"没在刮" */
    private fun observeScrapeProgress() {
        lifecycleScope.launch {
            ServiceLocator.scraper.progress.collect { progress ->
                scrapeProgress = progress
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
        binding.empty.isVisible = show
        // 列表里没有可选的卡片时，"方向键选择 · OK 进入合集"这句提示反而误导，先藏起来
        binding.hint.isVisible = visibleCount > 0
        if (!show) return
        when {
            state is ScanState.NoStorage -> {
                binding.emptyTitle.setText(R.string.empty_title_no_usb)
                binding.emptyNote.setText(R.string.empty_note_no_usb)
                binding.btnOpenAlist.isVisible = true
            }
            allCollections.isEmpty() -> {
                binding.emptyTitle.setText(R.string.empty_title)
                binding.emptyNote.setText(R.string.empty_note)
                binding.btnOpenAlist.isVisible = true
            }
            else -> {
                // 只是这个分类没内容，去网盘也帮不上忙，把按钮收起来
                binding.emptyTitle.setText(R.string.empty_title_filter)
                binding.emptyNote.setText(R.string.empty_note_filter)
                binding.btnOpenAlist.isVisible = false
            }
        }
    }

    private fun refreshStatus() {
        val scraping = scrapeProgress
        val state = scanState
        // 没插 U 盘时，中间的空状态已经说清楚了，底部状态条不再重复一遍
        binding.status.isVisible = !(state is ScanState.NoStorage && !scraping.running)
        binding.status.text = when {
            scraping.running -> {
                val suffix = if (scraping.source.isNotBlank()) " · ${scraping.source}" else ""
                "正在生成封面 ${scraping.done}/${scraping.total}（${scraping.current}）$suffix"
            }

            else -> when (state) {
                is ScanState.Scanning -> getString(R.string.status_scanning) + " (${state.scanned})"
                is ScanState.NoStorage -> getString(R.string.status_no_usb)
                is ScanState.Failed -> "扫描失败：${state.message}"
                is ScanState.Done -> buildString {
                    append("共 $collectionCount 个合集 / ${state.found} 个文件")
                    if (state.skipped > 0) append(" · 跳过 ${state.skipped} 个无法读取的文件")
                }
                ScanState.Idle -> "共 $collectionCount 个合集"
            }
        }
    }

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
        private const val GRID_SPAN = 4
        private const val UNCATEGORIZED = "未分类"

        /** 等休息状态算完再决定要不要直进直播 */
        private const val AUTO_START_DELAY_MS = 600L
        // 临时开关：模拟 9 个分类，验证顶栏按钮不被挤掉；验证完置回 false
        private const val LAYOUT_TEST_MANY_CHIPS = false
        @Volatile private var welcomed = false
    }
}
