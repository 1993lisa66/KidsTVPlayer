package com.kidstv.player.watch

import kotlin.random.Random

data class MathChallenge(val question: String, val answer: Int)

/**
 * 算术题生成器。难度 1 简单 / 2 中等 / 3 困难。
 * 所有结果保证为非负整数，除法保证整除，避免出现争议答案。
 */
object MathChallengeGenerator {

    fun generate(difficulty: Int): MathChallenge = when (difficulty.coerceIn(1, 3)) {
        1 -> easy()
        2 -> medium()
        else -> hard()
    }

    private fun easy(): MathChallenge {
        val a = Random.nextInt(1, 10)
        val b = Random.nextInt(1, 10)
        return if (Random.nextBoolean()) {
            MathChallenge("$a + $b = ?", a + b)
        } else {
            val big = maxOf(a, b)
            val small = minOf(a, b)
            MathChallenge("$big − $small = ?", big - small)
        }
    }

    private fun medium(): MathChallenge = when (Random.nextInt(3)) {
        0 -> {
            val a = Random.nextInt(11, 100)
            val b = Random.nextInt(11, 100)
            val big = maxOf(a, b)
            val small = minOf(a, b)
            MathChallenge("$big − $small = ?", big - small)
        }

        1 -> {
            val a = Random.nextInt(2, 10)
            val b = Random.nextInt(2, 10)
            MathChallenge("$a × $b = ?", a * b)
        }

        else -> {
            val a = Random.nextInt(11, 90)
            val b = Random.nextInt(11, 90)
            MathChallenge("$a + $b = ?", a + b)
        }
    }

    private fun hard(): MathChallenge = when (Random.nextInt(3)) {
        0 -> {
            val a = Random.nextInt(21, 99)
            val b = Random.nextInt(11, 99)
            val big = maxOf(a, b)
            val small = minOf(a, b)
            MathChallenge("$big − $small = ?", big - small)
        }

        1 -> {
            val a = Random.nextInt(6, 20)
            val b = Random.nextInt(3, 10)
            MathChallenge("$a × $b = ?", a * b)
        }

        else -> {
            val b = Random.nextInt(2, 10)
            val quotient = Random.nextInt(2, 13)
            MathChallenge("${b * quotient} ÷ $b = ?", quotient)
        }
    }
}
