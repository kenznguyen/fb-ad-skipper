package com.personal.stealth

/**
 * Stealth: chống phát hiện automation. ĐỘC LẬP với Ad Detection Engine.
 * Không nhận diện quảng cáo, không biết resource-id game, không đọc node ad.
 * Không đảm bảo không bị phát hiện; chỉ tạo pattern ít nhịp cố định hơn,
 * backoff, budget và quản lý phiên.
 */
class Stealth(val config: StealthConfig = StealthConfig()) {
    val timing = TimingControl(config)
    val interaction = InteractionControl(config)
    val behavior = BehavioralControl()
    val resource = ResourceControl(config)
    val session = SessionManagement()

    fun reset() {
        timing.reset()
        interaction.reset()
        behavior.reset()
        session.reset()
    }
}

enum class TaskGroup { DAILY, AD_REWARD }

typealias TapSpec = InteractionControl.TapSpec

data class StealthConfig(
    val minTickMs: Long = 600,
    val maxTickMs: Long = 1000,
    val occasionalExtraTickProbability: Double = 0.12,
    val skipTickProbability: Double = 0.07,
    val occasionalExtraClickProbability: Double = 0.12,
    val occasionalTaskExtraProbability: Double = 0.15,
    val jitterMinPx: Int = 6,
    val jitterMaxPx: Int = 9,
    val driftMaxPx: Int = 4,
    val driftProbability: Double = 0.30,
    val minStartDelayMs: Long = 0,
    val maxStartDelayMs: Long = 60,
    val minDurationMs: Long = 55,
    val maxDurationMs: Long = 115,
    val maxActionsPerCycle: Int = 1,
    val lowBatteryPercent: Int = 15,
    val pauseBatteryPercent: Int = 5,
    val idleOnPowerSaveMultiplier: Double = 1.8
)
