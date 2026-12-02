package com.kidstv.player.scan

/**
 * 合集分类。
 *
 * **首选是目录结构**：`<根>/<分类>/<合集>/` 的一级目录名就是分类，见
 * [LibraryLayout]。关键词打分只是「合集直接放在扫描根下」时的兜底，不联网：
 * 这份素材是 YouTube 导出的儿歌/动画，标题里本来就有大量中文（含繁体）与英文
 * 关键词，按命中词打分比查外部数据库更稳。
 *
 * 打分而不是"先匹配先得"：一个标题往往同时含「兒歌」和「數字」，
 * 按顺序取第一个会把整库都归到儿歌里，分类就失去意义了。
 */
object CategoryClassifier {

    const val OTHER = "其他"

    /** 兜底分类的展示顺序；目录里自定义的分类排在它们后面 */
    val ALL = listOf("儿歌童谣", "动画卡通", "英语启蒙", "数学认知", "科普认知", "睡前故事", OTHER)

    /**
     * 常见自定义分类的展示顺序。
     *
     * 目录里的分类名是家长自己起的，纯按名字排序会出现「儿歌 排在 动画 前面」这种
     * 看着别扭的顺序。设计稿的芯片行是 动画 / 电影 / 益智 / 儿歌 / 纪录片，
     * 这里就按这个常用顺序排；没列到的仍按名字排在后面，不会丢。
     */
    private val PREFERRED = listOf("动画", "电影", "益智", "儿歌", "纪录片")

    /**
     * 首页分类条的排列：先按固定顺序放已知分类，再把目录里的自定义分类排在后面。
     * 这样「其他」不会因为目录名排序跑到中间，自定义分类也不会被丢掉。
     */
    fun order(present: Collection<String>): List<String> {
        val known = ALL.filter { it in present }
        val extras = present
            .filter { it !in ALL }
            .sortedWith(
                compareBy(
                    { PREFERRED.indexOf(it).takeIf { i -> i >= 0 } ?: Int.MAX_VALUE },
                    { it }
                )
            )
        return known + extras
    }

    private val RULES: List<Pair<String, List<String>>> = listOf(
        "英语启蒙" to listOf(
            "英语", "英文", "english", "abc", "phonics", "字母", "启蒙英语",
            "sing along", "learn english", "bilingual"
        ),
        "数学认知" to listOf(
            "数学", "數字", "数字", "number", "numbers", "math", "counting",
            "加减", "加減", "算数", "算術", "形状", "形狀", "顏色", "颜色", "对比", "對比", "大小",
            "乘法", "九九", "除法", "乘數", "除數", "口訣"
        ),
        "科普认知" to listOf(
            "科学", "科學", "科普", "恐龙", "恐龍", "动物", "動物", "自然",
            "职业", "職業", "安全", "知识", "知識", "认知", "認知", "车车", "車車",
            "交通工具", "医生", "醫生", "警察", "消防"
        ),
        "睡前故事" to listOf(
            "睡前", "故事", "story", "stories", "绘本", "繪本", "bedtime", "童话", "童話"
        ),
        "动画卡通" to listOf(
            "动画", "動畫", "卡通", "cartoon", "anime", "动画片", "動畫片",
            "super", "英雄", "冒险", "冒險"
        ),
        "儿歌童谣" to listOf(
            "儿歌", "兒歌", "童谣", "童謠", "nursery", "rhyme", "rhymes",
            "song", "songs", "歌谣", "歌謠", "sing", "music"
        )
    )

    /** 标题权重 / 分集标题封顶次数 / 简介封顶次数 */
    private const val TITLE_WEIGHT = 3
    private const val SAMPLE_CAP = 4
    private const val OVERVIEW_CAP = 2

    /**
     * @param title 合集标题
     * @param samples 若干条目标题（最多取十几条即可）
     * @param overview 合集简介，没有就传空
     */
    fun classify(title: String, samples: List<String> = emptyList(), overview: String? = null): String {
        // 三路分开计分再加权：标题是作者给整季定的名字，最可信；分集标题常常只是同一句
        // 副歌重复十几遍，简介还可能整段跑偏，两者都必须封顶，
        // 否则一条错配的 "睡前故事" 简介就能把一个恐龙儿歌合集判成睡前故事。
        val head = title.lowercase()
        val body = samples.joinToString(" ") { it.lowercase() }
        val note = overview?.lowercase().orEmpty()

        var best = OTHER
        var bestScore = 0
        RULES.forEach { (category, keywords) ->
            var score = 0
            keywords.forEach { word ->
                score += countOccurrences(head, word) * TITLE_WEIGHT
                score += minOf(countOccurrences(body, word), SAMPLE_CAP)
                score += minOf(countOccurrences(note, word), OVERVIEW_CAP)
            }
            if (score > bestScore) {
                bestScore = score
                best = category
            }
        }
        return best
    }

    private fun countOccurrences(text: String, word: String): Int {
        if (word.isEmpty()) return 0
        var count = 0
        var index = text.indexOf(word)
        while (index >= 0) {
            count++
            index = text.indexOf(word, index + word.length)
        }
        return count
    }
}
