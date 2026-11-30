package com.personal.stealth

import kotlin.random.Random

/** Quản lý nhịp độ thực thi: random hóa, bỏ nhịp, backoff. */
class TimingControl(
    private val config: StealthConfig,
    private val random: Random = Random.Default
) {
    fun randBetween(min: Long, max: Long): Long =
        if (max <= min) min else min + (random.nextDouble() * (max - min + 1)).toLong()

    fun shouldSkipTick(): Boolean = random.nextDouble() < config.skipTickProbability

    fun nextTickGap(): Long {
        val base = randBetween(config.minTickMs, config.maxTickMs)
        return base + if (random.nextDouble() < config.occasionalExtraTickProbability) randBetween(200, 700) else 0L
    }

    fun nextClickGap(minMs: Long = 900, maxMs: Long = 1800): Long {
        val base = randBetween(minMs, maxMs)
        return base + if (random.nextDouble() < config.occasionalExtraClickProbability) randBetween(200, 800) else 0L
    }

    fun nextProcessGap(minMs: Long = 350, maxMs: Long = 800): Long {
        val base = randBetween(minMs, maxMs)
        return base + if (random.nextDouble() < 0.10) randBetween(300, 900) else 0L
    }

    fun nextTaskClaimGap(minMs: Long = 2000, maxMs: Long = 4000): Long {
        val base = randBetween(minMs, maxMs)
        return base + if (random.nextDouble() < config.occasionalTaskExtraProbability) randBetween(500, 1500) else 0L
    }

    fun nextClaimGap(minMs: Long = 3500, maxMs: Long = 6000): Long = randBetween(minMs, maxMs)
    fun nextBackGap(minMs: Long = 1300, maxMs: Long = 2600): Long = randBetween(minMs, maxMs)
    fun nextDenyGap(minMs: Long = 2200, maxMs: Long = 4300): Long = randBetween(minMs, maxMs)
    fun nextRestartGap(minMs: Long = 90_000, maxMs: Long = 115_000): Long = randBetween(minMs, maxMs)
    fun restartExtra(minMs: Long = 200, maxMs: Long = 800): Long = randBetween(minMs, maxMs)

    /** Trả về khoảng thời gian ngẫu nhiên nếu chance đạt, ngược lại 0. */
    fun randomExtra(min: Long, max: Long, chance: Double): Long =
        if (random.nextDouble() < chance) randBetween(min, max) else 0L

    fun reset() { /* stateless; giữ API cho tương lai */ }
}
