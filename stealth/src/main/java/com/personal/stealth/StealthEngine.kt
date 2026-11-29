package com.personal.stealth

import android.content.Context
import android.graphics.Rect
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import kotlin.math.max
import kotlin.math.min

/**
 * Stealth module độc lập với Ad Detection Engine.
 *
 * Module này KHÔNG biết ad SDK, package game, node text, resource id.
 * Nó chỉ cung cấp timing / interaction / behavioral / session / resource /
 * network policy. Service đọc facts từ AdDetector rồi hỏi Stealth "khi nào,
 * làm sao, có nên thực hiện không".
 */
enum class ActionKind { TICK, CLICK, CLAIM, BACK, RESTART, TASK_CLAIM, AD_CLOSE }
enum class TaskGroup { DAILY, AD_REWARD }

data class Budget(
    val skipTickChance: Double,
    val throttleFactor: Int,
    val lowPower: Boolean,
    val memoryTrim: Boolean
)

data class NetworkState(
    val online: Boolean,
    val metered: Boolean,
    val retryAfterMs: Long,
    val lastError: String?
)

data class TapSpec(
    val x: Int,
    val y: Int,
    val startDelayMs: Long,
    val durationMs: Long,
    val driftX: Int,
    val driftY: Int
)

class TimingController {
    fun randBetween(min: Long, max: Long): Long =
        if (max <= min) min else min + (Math.random() * (max - min + 1)).toLong()

    fun shouldSkipTick(): Boolean = Math.random() < 0.07

    fun nextTickDelay(): Long {
        val base = randBetween(600, 1000)
        return base + if (Math.random() < 0.12) randBetween(200, 700) else 0L
    }

    fun nextClickDelay(): Long {
        val base = randBetween(900, 1800)
        return base + if (Math.random() < 0.12) randBetween(200, 800) else 0L
    }

    fun nextClaimDelay(): Long = randBetween(3500, 6000)
    fun nextBackDelay(): Long = randBetween(1300, 2600)
    fun nextDenyDelay(): Long = randBetween(2200, 4300)
    fun nextRestartDelay(): Long = randBetween(90_000, 115_000)
    fun nextTaskClaimDelay(): Long = randBetween(2000, 4000) +
            if (Math.random() < 0.15) randBetween(500, 1500) else 0L
    fun nextProcessDelay(): Long = randBetween(350, 800) +
            if (Math.random() < 0.10) randBetween(300, 900) else 0L
    fun randomExtra(min: Long, max: Long, chance: Double): Long =
        if (Math.random() < chance) randBetween(min, max) else 0L
}

class InteractionController {
    private val timing = TimingController()

    fun randomPointInRect(r: Rect): Pair<Int, Int> {
        if (r.width() <= 4 || r.height() <= 4) return Pair(r.centerX(), r.centerY())
        val insetX = (r.width() * 0.22).toInt().coerceIn(0, r.width() / 2 - 1)
        val insetY = (r.height() * 0.22).toInt().coerceIn(0, r.height() / 2 - 1)
        val minX = r.left + insetX
        val maxX = (r.right - insetX - 1).coerceAtLeast(minX)
        val minY = r.top + insetY
        val maxY = (r.bottom - insetY - 1).coerceAtLeast(minY)
        val x = timing.randBetween(minX.toLong(), maxX.toLong()).toInt()
        val y = timing.randBetween(minY.toLong(), maxY.toLong()).toInt()
        return Pair(x, y)
    }

    fun shapeTap(x: Int, y: Int, bounds: Rect? = null): TapSpec {
        val jitterRadius = timing.randBetween(6, 9).toInt()
        var jx = x + (-jitterRadius..jitterRadius).random()
        var jy = y + (-jitterRadius..jitterRadius).random()
        val hasDrift = Math.random() < 0.30
        val dx = if (hasDrift) (-4..4).random() else 0
        val dy = if (hasDrift) (-4..4).random() else 0
        if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
            jx = clamp(jx, bounds.left, (bounds.right - 1).coerceAtLeast(bounds.left))
            jy = clamp(jy, bounds.top, (bounds.bottom - 1).coerceAtLeast(bounds.top))
        }
        var ex = jx + dx
        var ey = jy + dy
        if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
            ex = clamp(ex, bounds.left, (bounds.right - 1).coerceAtLeast(bounds.left))
            ey = clamp(ey, bounds.top, (bounds.bottom - 1).coerceAtLeast(bounds.top))
        }
        return TapSpec(
            x = jx,
            y = jy,
            startDelayMs = timing.randBetween(0, 60),
            durationMs = timing.randBetween(55, 115),
            driftX = if (hasDrift) ex - jx else 0,
            driftY = if (hasDrift) ey - jy else 0
        )
    }

    private fun clamp(v: Int, lo: Int, hi: Int): Int =
        if (v < lo) lo else if (v > hi) hi else v
}

class BehavioralController(private val session: SessionController) {
    fun nextTaskGroup(current: TaskGroup): TaskGroup =
        if (current == TaskGroup.DAILY) TaskGroup.AD_REWARD else TaskGroup.DAILY

    fun allowAction(now: Long, lastTime: Long, cooldownMs: Long): Boolean =
        now - lastTime >= cooldownMs

    fun roundRobinIndex(size: Int, current: Int): Int =
        if (size <= 0) 0 else (current + 1) % size
}

class SessionController {
    private var phaseActive = false
    private var dailyTaskActive = false
    private var previousScreenKind: String = "OTHER"
    private var nextTaskGroup: TaskGroup = TaskGroup.DAILY
    private var dailyRotationIndex = 0
    private var doubleClaimCount = 0
    private var maxDoubleClaims = 3

    fun setPhaseActive(active: Boolean) { phaseActive = active }
    fun isPhaseActive(): Boolean = phaseActive
    fun setDailyTaskActive(active: Boolean) { dailyTaskActive = active }
    fun isDailyTaskActive(): Boolean = dailyTaskActive
    fun previousScreenKind(): String = previousScreenKind
    fun setPreviousScreenKind(kind: String) { previousScreenKind = kind }
    fun nextTaskGroup(): TaskGroup = nextTaskGroup
    fun setNextTaskGroup(group: TaskGroup) { nextTaskGroup = group }
    fun dailyRotationIndex(): Int = dailyRotationIndex
    fun setDailyRotationIndex(index: Int) { dailyRotationIndex = index }
    fun doubleClaimCount(): Int = doubleClaimCount
    fun incrementDoubleClaimCount() { doubleClaimCount++ }
    fun resetDoubleClaimCount() { doubleClaimCount = 0 }
    fun maxDoubleClaims(): Int = maxDoubleClaims
    fun reset() {
        phaseActive = false
        dailyTaskActive = false
        previousScreenKind = "OTHER"
        nextTaskGroup = TaskGroup.DAILY
        dailyRotationIndex = 0
        doubleClaimCount = 0
    }
}

class ResourceController(private val context: Context) {
    data class ResourceSnapshot(
        val batteryPercent: Int = -1,
        val isCharging: Boolean = false,
        val isPowerSaveMode: Boolean = false,
        val lowMemory: Boolean = false,
        val foreground: Boolean = true
    )

    fun canRun(snapshot: ResourceSnapshot): Boolean {
        if (!snapshot.foreground) return false
        if (snapshot.lowMemory) return false
        if (snapshot.isPowerSaveMode && snapshot.batteryPercent in 1..15) return false
        if (snapshot.batteryPercent in 1..8 && !snapshot.isCharging) return false
        return true
    }

    fun shouldPause(): Boolean {
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (power?.isPowerSaveMode == true) return true
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val level = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 100
        return level in 0..10
    }

    fun throttleFactor(): Int {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val level = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 100
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        return when {
            power?.isPowerSaveMode == true -> 3
            level in 0..15 -> 2
            level in 16..30 -> 1
            else -> 1
        }
    }

    fun budget(): Budget {
        val lowPower = shouldPause()
        return Budget(
            skipTickChance = if (lowPower) 0.18 else 0.07,
            throttleFactor = throttleFactor(),
            lowPower = lowPower,
            memoryTrim = false
        )
    }
}

class NetworkController(private val context: Context) {
    fun isOnline(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    fun isMetered(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    fun retryDelayMs(): Long = if (isOnline()) 0L else 5_000L
}

class StealthEngine(
    val timing: TimingController,
    val interaction: InteractionController,
    val behavior: BehavioralController,
    val session: SessionController,
    val resource: ResourceController,
    val network: NetworkController
)

object StealthEngineFactory {
    fun create(context: Context): StealthEngine {
        val timing = TimingController()
        val session = SessionController()
        val behavior = BehavioralController(session)
        val interaction = InteractionController()
        val resource = ResourceController(context.applicationContext)
        val network = NetworkController(context.applicationContext)
        return StealthEngine(timing, interaction, behavior, session, resource, network)
    }
}

// Compatibility classes expected by FlickAdSkipperService.
typealias InteractionControl = InteractionController

class NetworkAwareness(private val context: Context) {
    private var lastAttemptMs = 0L
    private var lastFailureMs = 0L
    private val retryMs = 5_000L

    fun canAttempt(now: Long): Boolean {
        if (isOnline()) {
            lastFailureMs = 0L
            return true
        }
        if (lastFailureMs == 0L) lastFailureMs = now
        if (now - lastFailureMs < retryMs) return false
        lastFailureMs = now
        return true
    }

    fun unregister() {
        // No persistent callback in this lightweight implementation.
    }

    private fun isOnline(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}

class Stealth(private val context: Context) {
    val timing = TimingController()
    val resource = ResourceController(context.applicationContext)
    fun reset() {
        // Stateless reset hook for service lifecycle.
    }
}
