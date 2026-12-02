package com.kidstv.player.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.kidstv.player.data.live.LiveConfig
import com.kidstv.player.data.live.LiveMode
import com.kidstv.player.data.source.SourceConfig
import com.kidstv.player.data.source.SourceKind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.time.LocalDate
import java.time.format.DateTimeFormatter

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "kids_tv_settings")

/**
 * 家长可配的观看时长策略。
 *
 * 两道闸门：
 *  · 单次时长：到点出题，答对再给一轮；
 *  · 每日上限：按自然日累计，到量后答题也解不开，只能等跨天或家长重置。
 *    0 表示不限（保留老配置的默认行为）。
 */
data class WatchConfig(
    val sessionMinutes: Int = 30,
    val cooldownSec: Int = 0,
    /** 1 简单 / 2 中等 / 3 困难 */
    val difficulty: Int = 2,
    /** 每日累计上限（分钟），0 = 不限 */
    val dailyMinutes: Int = 0
) {
    val sessionSec: Long get() = sessionMinutes.coerceAtLeast(1) * 60L
    val dailyLimitSec: Long get() = dailyMinutes.coerceAtLeast(0) * 60L
}

/** 计时计数器。accumulated 是本轮已看，dailyTotal 只用于「今天看了多久」的统计。 */
data class Counters(
    val accumulatedSec: Long = 0L,
    val dailyTotalSec: Long = 0L,
    val dayKey: String = ""
)

/**
 * 熄屏 / 休息图池的游标（PS10-03 / PS10-04）。
 *
 * [last] 是上一张的索引，-1 表示还没出过；[remaining] 是「这一轮还没出过」的索引。
 * 洗完一整副牌才重洗，且新一轮第一张不允许等于 [last] —— 所以相邻两次绝不重复。
 */
data class SaverDeck(
    val last: Int = -1,
    val remaining: List<Int> = emptyList()
)

class SettingsStore(private val context: Context) {

    val configFlow: Flow<WatchConfig> = context.dataStore.data.map { p ->
        WatchConfig(
            sessionMinutes = p[SESSION_MIN] ?: 30,
            cooldownSec = p[COOLDOWN] ?: 0,
            difficulty = p[DIFFICULTY] ?: 2,
            dailyMinutes = p[DAILY_MIN] ?: 0
        )
    }

    val rootsFlow: Flow<List<String>> = context.dataStore.data.map { p ->
        (p[ROOTS] ?: emptySet()).sorted()
    }

    /** 合集内视图样式：0 列表 / 1 卡片 */
    // 默认卡片视图：稿面（PS-09）是 6 列卡片网格，列表只是给家长用的备选
    val episodeViewFlow: Flow<Int> = context.dataStore.data.map { p -> p[EP_VIEW] ?: 1 }

    val sourceFlow: Flow<SourceConfig> = context.dataStore.data.map { p -> p.toSource() }

    suspend fun source(): SourceConfig = sourceFlow.first()

    suspend fun saveSource(config: SourceConfig) {
        context.dataStore.edit { p ->
            // key 名保持 alist_* 不变：这里是电视上唯一一份配置，
            // 改成 source_* 会让已经配好的地址账号在升级后凭空消失。
            p[ALIST_BASE] = config.normalizedBase
            p[ALIST_USER] = config.username.trim()
            p[ALIST_PASS] = config.password
            p[ALIST_ROOT] = config.normalizedRoot
            p[ALIST_ENABLED] = config.enabled
            p[SOURCE_KIND] = config.kind.key
        }
    }

    /**
     * 上次网盘同步完成的时间戳。
     *
     * 冷启动会自动同步一次（孩子开机就该看到网盘内容），但节流到半小时一次：
     * 每次同步是几百个 HTTP 请求，家长拔了又插电源的场景不该反复跑。
     */
    suspend fun remoteLastSync(): Long =
        context.dataStore.data.map { it[ALIST_LAST_SYNC] ?: 0L }.first()

    // ---------- 直播订阅 ----------

    val liveFlow: Flow<LiveConfig> = context.dataStore.data.map { p -> p.toLive() }

    suspend fun live(): LiveConfig = liveFlow.first()

    suspend fun saveLive(config: LiveConfig) {
        context.dataStore.edit { p ->
            p[LIVE_URL] = config.normalizedUrl
            p[LIVE_MODE] = config.mode.key
            p[LIVE_ENABLED] = config.enabled
            p[LIVE_AUTO_START] = config.autoStart
        }
    }

    /**
     * 收藏的频道。
     *
     * 存的是 [LiveChannel.key]（「分组/台名」），不是播放地址 ——
     * 聚合源的镜像地址几天就换一批，存地址的话收藏过一次就再也对不上了。
     */
    val liveFavoritesFlow: Flow<Set<String>> = context.dataStore.data.map { p ->
        p[LIVE_FAVORITES] ?: emptySet()
    }

    /** 切换收藏，返回切换后是不是「已收藏」 */
    suspend fun toggleLiveFavorite(key: String): Boolean {
        if (key.isBlank()) return false
        var added = false
        context.dataStore.edit { p ->
            val current = p[LIVE_FAVORITES] ?: emptySet()
            added = key !in current
            p[LIVE_FAVORITES] = if (added) current + key else current - key
        }
        return added
    }

    /**
     * 记住「这个台哪个地址真的出过画面」。
     *
     * 聚合源里同一个台挂着十几二十个地址，大半是不通的境外 IP：每次起播都从
     * 第一个开始试，就要先等满一个看门狗（10 秒）才肯换 —— 天天看同一个台，
     * 天天白等。播放页在真的出画面（READY）时记一条，下次起播优先用它。
     *
     * 元素格式是 `台名\u0000地址`，一个台只留最后一条。
     */
    suspend fun liveGoodSources(): Set<String> =
        context.dataStore.data.map { it[LIVE_GOOD_SOURCES] ?: emptySet() }.first()

    suspend fun rememberLiveSource(channelName: String, url: String) {
        if (channelName.isBlank() || url.isBlank()) return
        context.dataStore.edit { p ->
            val current = p[LIVE_GOOD_SOURCES] ?: emptySet()
            val entry = channelName + GOOD_SOURCE_SEP + url
            if (entry in current) return@edit
            val kept = current.filterNot { it.substringBefore(GOOD_SOURCE_SEP) == channelName }
            p[LIVE_GOOD_SOURCES] = (kept + entry)
                .toList()
                .takeLast(MAX_GOOD_SOURCES)
                .toSet()
        }
    }

    private fun Preferences.toLive(): LiveConfig = LiveConfig(
        // 没填过地址时给一份等价的在线源（内置 live_lite.m3u 的完整版），
        // 家长切到「订阅地址」模式就能直接用，不必自己去仓库里找链接
        url = this[LIVE_URL] ?: LiveConfig.DEFAULT_URL,
        // 默认走内置文件：电视只有 2.4G Wi-Fi，本地读一份 860KB 的 m3u 比拉 1.2MB 稳得多。
        // key 不存在（老配置 / 首次安装）时按 FILE，用户显式选过 URL 的仍尊重原值
        mode = this[LIVE_MODE]?.let { LiveMode.of(it) } ?: LiveMode.FILE,
        // 内置源随包发布，默认就开着：家长点「进入直播」立刻有台，
        // 不必先去网页端传文件。autoStart 仍默认关，开机不会被拽进直播。
        enabled = this[LIVE_ENABLED] ?: true,
        autoStart = this[LIVE_AUTO_START] ?: false
    )

    suspend fun markRemoteSynced(at: Long = System.currentTimeMillis()) {
        context.dataStore.edit { it[ALIST_LAST_SYNC] = at }
    }

    private fun Preferences.toSource(): SourceConfig = SourceConfig(
        // 老配置里没有这个 key，[SourceKind.of] 会回落到 ALIST
        kind = SourceKind.of(this[SOURCE_KIND]),
        baseUrl = this[ALIST_BASE] ?: "",
        username = this[ALIST_USER] ?: "",
        password = this[ALIST_PASS] ?: "",
        rootPath = this[ALIST_ROOT] ?: "/",
        enabled = this[ALIST_ENABLED] ?: false
    )

    suspend fun episodeView(): Int = episodeViewFlow.first()

    suspend fun setEpisodeView(mode: Int) {
        context.dataStore.edit { p -> p[EP_VIEW] = mode.coerceIn(0, 1) }
    }

    suspend fun config(): WatchConfig = configFlow.first()

    suspend fun saveConfig(config: WatchConfig) {
        context.dataStore.edit { p ->
            p[SESSION_MIN] = config.sessionMinutes.coerceIn(1, 240)
            p[COOLDOWN] = config.cooldownSec.coerceIn(0, 600)
            p[DIFFICULTY] = config.difficulty.coerceIn(1, 3)
            p[DAILY_MIN] = config.dailyMinutes.coerceIn(0, 720)
        }
    }

    suspend fun roots(): List<String> = rootsFlow.first()

    suspend fun setRoots(roots: List<String>) {
        context.dataStore.edit { p ->
            p[ROOTS] = roots.map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }.toSet()
        }
    }

    suspend fun pin(): String = context.dataStore.data.first()[PIN] ?: DEFAULT_PIN

    suspend fun setPin(pin: String) {
        context.dataStore.edit { p ->
            p[PIN] = pin
            p[PIN_CHANGED] = true
        }
    }

    suspend fun pinChanged(): Boolean = context.dataStore.data.first()[PIN_CHANGED] ?: false

    /**
     * 局域网设置页的访问码：首次访问时生成 6 位数字并固定下来，
     * 电视端显示，家长在电脑/手机上输一次即可。孩子知道 PIN 也进不去。
     */
    suspend fun lanCode(): String {
        context.dataStore.data.first()[LAN_CODE]?.let { return it }
        val code = (100000..999999).random().toString()
        context.dataStore.edit { it[LAN_CODE] = code }
        return code
    }

    suspend fun regenerateLanCode(): String {
        val code = (100000..999999).random().toString()
        context.dataStore.edit { it[LAN_CODE] = code }
        return code
    }

    suspend fun lanEnabled(): Boolean = context.dataStore.data.first()[LAN_ENABLED] ?: true

    suspend fun counters(): Counters {
        val p = context.dataStore.data.first()
        return Counters(
            accumulatedSec = p[ACC_SEC] ?: 0L,
            dailyTotalSec = p[DAILY_SEC] ?: 0L,
            dayKey = p[DAY_KEY] ?: ""
        )
    }

    // ---------- 熄屏 / 休息图池游标 ----------

    suspend fun saverDeck(): SaverDeck {
        val p = context.dataStore.data.first()
        val remaining = p[SAVER_REMAINING]
            ?.split(',')
            ?.mapNotNull { it.trim().toIntOrNull() }
            .orEmpty()
        return SaverDeck(last = p[SAVER_LAST] ?: -1, remaining = remaining)
    }

    suspend fun saveSaverDeck(deck: SaverDeck) {
        context.dataStore.edit { p ->
            p[SAVER_LAST] = deck.last
            p[SAVER_REMAINING] = deck.remaining.joinToString(",")
        }
    }

    suspend fun saveCounters(counters: Counters) {
        context.dataStore.edit { p ->
            p[ACC_SEC] = counters.accumulatedSec
            p[DAILY_SEC] = counters.dailyTotalSec
            p[DAY_KEY] = counters.dayKey
        }
    }

    /** 跨天把今日统计清零（本轮累计不动，避免半夜零点凭空多一轮） */
    suspend fun rolloverIfNeeded(): Counters {
        val today = todayKey()
        val c = counters()
        if (c.dayKey != today) {
            val fixed = c.copy(dayKey = today, dailyTotalSec = 0L)
            saveCounters(fixed)
            return fixed
        }
        return c
    }

    /**
     * 冷启动重开一轮。
     *
     * 家长要的是「每次打开 App 都重新计时」：进程新建（点图标 / 开机后第一次打开）时
     * 把本轮累计清零；按 Home 回桌面再切回来不算（否则按一下 Home 就能重置）。
     */
    suspend fun resetSessionOnLaunch() {
        val c = counters()
        if (c.accumulatedSec != 0L) saveCounters(c.copy(accumulatedSec = 0L))
    }

    fun todayKey(): String = LocalDate.now().format(DAY_FORMAT)

    companion object {
        const val DEFAULT_PIN = "0000"
        private val DAY_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd")

        private val ROOTS = stringSetPreferencesKey("media_roots")
        private val SESSION_MIN = intPreferencesKey("session_minutes")
        private val COOLDOWN = intPreferencesKey("cooldown_sec")
        private val DIFFICULTY = intPreferencesKey("difficulty")
        /** 每日累计上限（分钟），0 = 不限。取代已废弃的 extra_minutes。 */
        private val DAILY_MIN = intPreferencesKey("daily_minutes")
        private val PIN = stringPreferencesKey("parent_pin")
        private val PIN_CHANGED = booleanPreferencesKey("pin_changed")
        private val EP_VIEW = intPreferencesKey("episode_view_mode")
        private val LAN_CODE = stringPreferencesKey("lan_code")
        private val LAN_ENABLED = booleanPreferencesKey("lan_enabled")
        private val ALIST_BASE = stringPreferencesKey("alist_base")
        private val ALIST_USER = stringPreferencesKey("alist_user")
        private val ALIST_PASS = stringPreferencesKey("alist_pass")
        private val ALIST_ROOT = stringPreferencesKey("alist_root")
        private val ALIST_ENABLED = booleanPreferencesKey("alist_enabled")
        private val ALIST_LAST_SYNC = longPreferencesKey("alist_last_sync")

        /** 协议类型。WebDAV 支持是后加的，单独一个 key，缺省回落到 Alist */
        private val SOURCE_KIND = stringPreferencesKey("source_kind")

        /** 直播订阅地址与开关。分组不作为白名单，只在频道墙里当浏览胶囊 */
        private val LIVE_URL = stringPreferencesKey("live_url")
        private val LIVE_ENABLED = booleanPreferencesKey("live_enabled")

        /** 直播源来路：url（订阅地址）/ file（网页端导入的 m3u）。缺省回落到 url */
        private val LIVE_MODE = stringPreferencesKey("live_mode")

        /** 打开应用直接进直播（家长在网页端自己开，默认关） */
        private val LIVE_AUTO_START = booleanPreferencesKey("live_auto_start")

        /** 收藏的频道，元素是「分组/台名」 */
        private val LIVE_FAVORITES = stringSetPreferencesKey("live_favorites")

        /** 每个台最近一次真的出过画面的地址，元素是「台名\u0000地址」 */
        private val LIVE_GOOD_SOURCES = stringSetPreferencesKey("live_good_sources")

        /** 台名和地址的分隔符：地址里不可能出现 NUL，用它拼起来最省事 */
        private const val GOOD_SOURCE_SEP = '\u0000'

        /** 最多记这么多个台，超出按写入顺序淘汰最老的 */
        private const val MAX_GOOD_SOURCES = 300
        private val ACC_SEC = longPreferencesKey("accumulated_sec")
        private val DAILY_SEC = longPreferencesKey("daily_total_sec")
        private val DAY_KEY = stringPreferencesKey("day_key")

        /** 熄屏图池：上一张索引 + 本轮剩余索引（逗号分隔） */
        private val SAVER_LAST = intPreferencesKey("saver_last_index")
        private val SAVER_REMAINING = stringPreferencesKey("saver_remaining")
    }
}
