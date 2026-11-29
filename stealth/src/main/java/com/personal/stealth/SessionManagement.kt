package com.personal.stealth

/** Quản lý trạng thái phiên. Không biết logic QC/nhiệm vụ của app. */
class SessionManagement {

    data class SessionState(
        val sessionId: Long = 0L,
        val active: Boolean = false,
        val phase: String = "IDLE",     // app tự đặt; Stealth không định nghĩa
        val startedAtMs: Long = 0L,
        val lastEventAtMs: Long = 0L,
        val actionsThisCycle: Int = 0
    )

    @Volatile
    var state: SessionState = SessionState()
        private set

    private var nextId = 1L

    fun start(nowMs: Long, phase: String = "SESSION_ACTIVE") {
        state = SessionState(nextId++, true, phase, nowMs, nowMs, 0)
    }

    fun setPhase(phase: String, nowMs: Long) {
        state = state.copy(phase = phase, lastEventAtMs = nowMs)
    }

    fun beginCycle() { state = state.copy(actionsThisCycle = 0) }
    fun recordAction(nowMs: Long) { state = state.copy(lastEventAtMs = nowMs, actionsThisCycle = state.actionsThisCycle + 1) }
    fun canAct(maxActionsPerCycle: Int): Boolean = state.actionsThisCycle < maxActionsPerCycle

    fun end(reason: String) { state = SessionState(state.sessionId, false, "IDLE", 0L, 0L, 0) }

    fun reset() { state = SessionState() }
}
