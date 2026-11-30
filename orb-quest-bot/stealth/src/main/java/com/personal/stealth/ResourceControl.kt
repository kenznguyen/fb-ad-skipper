package com.personal.stealth

/** Kiểm soát CPU, RAM, pin. Không biết app; nhận snapshot từ service. */
class ResourceControl(private val config: StealthConfig) {

    data class ResourceSnapshot(
        val batteryPercent: Int = -1,        // -1 = không biết
        val isCharging: Boolean = false,
        val isPowerSaveMode: Boolean = false,
        val lowMemory: Boolean = false,
        val cpuTimeNanos: Long = -1L,
        val availableMemoryBytes: Long = -1L,
        val foreground: Boolean = true
    )

    /** Cho phép chạy vòng lặp không? */
    fun canRun(s: ResourceSnapshot): Boolean {
        if (!s.foreground) return false
        if (s.lowMemory) return false
        if (s.batteryPercent in 0 until config.pauseBatteryPercent && !s.isCharging) return false
        return true
    }

    /** Nhân thêm vào nhịp khi pin yếu / power-save / thiếu RAM, giảm CPU. */
    fun tickMultiplier(s: ResourceSnapshot): Double {
        var m = 1.0
        if (s.isPowerSaveMode) m *= config.idleOnPowerSaveMultiplier
        if (s.batteryPercent in 0 until config.lowBatteryPercent && !s.isCharging) m *= 1.5
        if (s.lowMemory) m *= 2.0
        return m
    }

    fun isLowBattery(s: ResourceSnapshot): Boolean =
        s.batteryPercent in 0 until config.lowBatteryPercent && !s.isCharging

    fun reset() { /* stateless */ }
}
