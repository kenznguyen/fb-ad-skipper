package com.personal.stealth

/** Kiểm soát chuỗi hành động; không nhận diện QC, không biết ID app. */
class BehavioralControl {
    /** Không nhiều hành động trong một chu kỳ (luân phiên, không đồng thời). */
    fun maxActionsPerCycle(config: StealthConfig): Int = config.maxActionsPerCycle

    /** Luân phiên (round-robin) giữa các mục khả dụng. */
    class RoundRobin<T> {
        var index: Int = 0
            private set

        /** Chọn phần tử kế tiếp, bỏ qua null; trả null nếu không có. */
        fun next(items: List<T>): T? {
            if (items.isEmpty()) return null
            val size = items.size
            val start = index.mod(size)
            val result = items[start]
            index = (start + 1).mod(size)
            return result
        }

        fun pick(items: List<T>, filter: (T) -> Boolean): T? {
            val eligible = items.filter(filter)
            return next(eligible)
        }

        fun reset() { index = 0 }
    }

    /** Nhóm luân phiên (ví dụ trong Stealth; app tự định nghĩa tên nhóm). */
    class GroupRoundRobin<G : Any> {
        var current: G? = null
            private set

        fun start(initial: G) { if (current == null) current = initial }
        fun advance(order: List<G>) {
            val cur = current ?: run { current = order.firstOrNull(); return }
            val i = order.indexOf(cur)
            current = if (i < 0) order.firstOrNull() else order[(i + 1).mod(order.size)]
        }
        fun reset() { current = null }
    }

    private val roundRobins = mutableMapOf<String, Any>()

    fun reset() { roundRobins.clear() }
}
