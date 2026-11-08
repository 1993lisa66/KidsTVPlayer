package com.kidstv.player.data.live

/**
 * 直播会话：当前这一屏频道清单 + 正在播第几个。
 *
 * 用进程内单例而不是往 Intent 里塞整份列表：一份聚合源有几百个台、每个台十几路镜像，
 * 序列化过 Binder 很容易撞上 TransactionTooLargeException（1MB 上限）。
 * 直播页和播放页本来就在同一个进程、同一个任务栈，共享这块状态最省事。
 *
 * 上下键换台就是在这里 [move] —— 播放页换完台，直播页返回时读 [index] 就知道
 * 该把选中行落在哪，不必再传一次结果。
 */
object LiveQueue {

    /** 当前屏（某个分组）里的频道，顺序和用户在列表里看到的一致 */
    @Volatile
    private var channels: List<LiveChannel> = emptyList()

    /** 正在播的下标 */
    @Volatile
    var index: Int = 0
        private set

    /** 这一屏来自哪个分组（「全部」也算一个分组名），浮层标题要用 */
    @Volatile
    var groupName: String = ""
        private set

    val size: Int get() = channels.size

    fun isActive(): Boolean = channels.isNotEmpty()

    fun all(): List<LiveChannel> = channels

    fun current(): LiveChannel? = channels.getOrNull(index)

    fun positionOf(key: String): Int = channels.indexOfFirst { it.key == key }

    /**
     * 往前/往后数第 delta 个台，但不移动 [index]。
     *
     * 预加载要的就是「下一个看哪个」——光看不动，用户真按下去才用 [move]。
     */
    fun peek(delta: Int): LiveChannel? {
        if (channels.isEmpty()) return null
        return channels[Math.floorMod(index + delta, channels.size)]
    }

    fun set(list: List<LiveChannel>, at: Int, group: String = "") {
        channels = list
        groupName = group
        index = at.coerceIn(0, (list.size - 1).coerceAtLeast(0))
    }

    /**
     * 上下换台。到头就绕回去（循环）：
     * 遥控器只有一个方向键，几百个台翻到底再想回第一个要按几百下，
     * 循环比「到底停住」省事得多。
     */
    fun move(delta: Int): LiveChannel? {
        if (channels.isEmpty()) return null
        index = Math.floorMod(index + delta, channels.size)
        return channels[index]
    }
}
