package com.personal.stealth

import kotlin.random.Random

/** Hạn chế thao tác dư thừa + humanize gesture. */
class InteractionControl(
    private val config: StealthConfig,
    private val random: Random = Random.Default
) {
    data class TapBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
        val centerX: Int get() = left + width / 2
        val centerY: Int get() = top + height / 2
    }

    data class TapSpec(
        val x: Int, val y: Int,
        val endX: Int, val endY: Int,
        val startDelayMs: Long,
        val durationMs: Long,
        val hasDrift: Boolean
    )

    /** Không bấm luôn center; chọn điểm trong vùng trung tâm ~56%. */
    fun randomPointInRect(b: TapBounds): Pair<Int, Int> {
        if (b.width <= 4 || b.height <= 4) return Pair(b.centerX, b.centerY)
        val insetX = (b.width * 0.22).toInt().coerceIn(0, b.width / 2 - 1)
        val insetY = (b.height * 0.22).toInt().coerceIn(0, b.height / 2 - 1)
        val minX = b.left + insetX
        val maxX = (b.right - insetX - 1).coerceAtLeast(minX)
        val minY = b.top + insetY
        val maxY = (b.bottom - insetY - 1).coerceAtLeast(minY)
        return Pair(random.nextInt(minX, maxX + 1), random.nextInt(minY, maxY + 1))
    }

    fun shapeTap(x: Int, y: Int, bounds: TapBounds? = null, allowDrift: Boolean = true): TapSpec {
        val jitter = random.nextInt(config.jitterMinPx, config.jitterMaxPx + 1)
        var jx = x + random.nextInt(-jitter, jitter + 1)
        var jy = y + random.nextInt(-jitter, jitter + 1)
        val hasDrift = allowDrift && random.nextDouble() < config.driftProbability
        val dx = if (hasDrift) random.nextInt(-config.driftMaxPx, config.driftMaxPx + 1) else 0
        val dy = if (hasDrift) random.nextInt(-config.driftMaxPx, config.driftMaxPx + 1) else 0

        bounds?.let {
            if (it.width > 0 && it.height > 0) {
                jx = clamp(jx, it.left, (it.right - 1).coerceAtLeast(it.left))
                jy = clamp(jy, it.top, (it.bottom - 1).coerceAtLeast(it.top))
            }
        }
        var ex = jx + dx
        var ey = jy + dy
        bounds?.let {
            if (it.width > 0 && it.height > 0) {
                ex = clamp(ex, it.left, (it.right - 1).coerceAtLeast(it.left))
                ey = clamp(ey, it.top, (it.bottom - 1).coerceAtLeast(it.top))
            }
        }
        val start = random.nextLong(config.minStartDelayMs, config.maxStartDelayMs + 1)
        val duration = random.nextLong(config.minDurationMs, config.maxDurationMs + 1)
        return TapSpec(jx, jy, ex, ey, start, duration, hasDrift)
    }

    fun clamp(v: Int, lo: Int, hi: Int): Int = if (v < lo) lo else if (v > hi) hi else v

    /** Cooldown per-key cho hành động; chỉ cho qua nếu không lặp quá sớm. */
    fun tryAcquire(key: String, nowMs: Long, cooldownMs: Long, lastKey: String?, lastTime: Long): Boolean {
        if (key == lastKey && nowMs - lastTime < cooldownMs) return false
        return true
    }

    fun reset() { /* stateless */ }
}
