package io.github.mam15mon.dsh.core.capability.tools

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Uses only explicitly marked selections; positions are used to detect motion, never selection. */
internal class ListValueSetter(private val port: Port, private val cycleSize: Int? = null, private val budgetMs: Long = 20_000, private val beforeAction: () -> Unit = {}) {
    data class Item(val text: String, val top: Int, val bottom: Int, val selected: Boolean = false)
    data class Snapshot(val items: List<Item>, val center: Int) {
        fun current(): String? = items.filter { it.selected }.singleOrNull()?.text
    }
    interface Port {
        fun read(): Snapshot?
        fun click(item: Item): Boolean
        fun scroll(forward: Boolean): Boolean
        suspend fun waitForPoll(ms: Long) { delay(ms) }
    }
    data class Result(val code: String?, val actual: String?, val reason: String)

    private suspend fun settled(afterAction: Boolean = false): Snapshot? {
        if (afterAction) port.waitForPoll(300)
        var previous = port.read() ?: return null
        repeat(10) {
            port.waitForPoll(200)
            val next = port.read() ?: return null
            if (next == previous) return next
            previous = next
        }
        return null
    }

    suspend fun set(target: String): Result {
        var actual: String? = null
        return withTimeoutOrNull(budgetMs) {
            var state = settled() ?: return@withTimeoutOrNull Result("list_unreadable", null, "List did not become readable and stable")
            if (state.items.isEmpty()) return@withTimeoutOrNull Result("list_unreadable", null, "List has no readable items")
            var direction = true
            var reversed = false
            var moved = false
            var knownCycle = cycleSize
            val seen = mutableSetOf<List<String>>()
            repeat(64) {
                actual = state.current()
                if (actual == target) return@withTimeoutOrNull Result(null, actual, "Selected value confirmed")
                val matches = state.items.filter { it.text == target }
                if (matches.size > 1) return@withTimeoutOrNull Result("list_unreadable", actual, "Target appears more than once")
                if (matches.size == 1) {
                    beforeAction()
                    if (!port.click(matches.single())) return@withTimeoutOrNull Result("list_selection_mismatch", actual, "Could not click target")
                    val after = settled(true) ?: return@withTimeoutOrNull Result("list_selection_mismatch", null, "Selection did not become stable or readable")
                    actual = after.current()
                    return@withTimeoutOrNull if (actual == target) Result(null, actual, "Selected value confirmed")
                        else Result("list_selection_mismatch", actual, "Selection not confirmed")
                }
                knownCycle = knownCycle ?: inferredCycle(state)
                if (!reversed && actual != null) direction = cyclicDirection(state, actual!!, target, knownCycle) ?: direction
                val signature = state.items.map { it.text }
                if (!seen.add(signature)) return@withTimeoutOrNull Result("list_not_reached", actual, "List returned to a previously seen window")
                val before = state
                beforeAction()
                val accepted = port.scroll(direction)
                val next = if (accepted) settled(true) ?: return@withTimeoutOrNull Result("list_unreadable", actual, "List did not become stable after scrolling") else before
                if (next == before) {
                    if (!reversed) { direction = !direction; reversed = true; seen.clear(); return@repeat }
                    return@withTimeoutOrNull Result(if (moved) "list_not_reached" else "list_not_moving", actual, "List stopped before reaching target")
                }
                moved = true
                state = next
            }
            Result("list_not_reached", actual, "Scroll limit reached")
        } ?: Result("list_not_reached", actual, "Time budget exceeded")
    }

    companion object {
        fun cycleHint(resourceId: String?): Int? = when {
            resourceId?.substringAfterLast(":id/")?.contains("hour", true) == true -> 24
            resourceId?.substringAfterLast(":id/")?.contains("minute", true) == true -> 60
            else -> null
        }
        fun inferredCycle(state: Snapshot): Int? {
            val nums = state.items.map { it.text.toIntOrNull() ?: return null }
            val pair = nums.zipWithNext().firstOrNull { (a, b) -> (a == 0 && b in listOf(23, 59)) || (b == 0 && a in listOf(23, 59)) } ?: return null
            return maxOf(pair.first, pair.second) + 1
        }
        fun cyclicDirection(state: Snapshot, current: String, target: String, cycle: Int? = inferredCycle(state)): Boolean? {
            val size = cycle ?: return null
            val nums = state.items.map { it.text.toIntOrNull() ?: return null }
            val pair = nums.zipWithNext().firstOrNull { (a, b) -> (b - a + size) % size == 1 || (a - b + size) % size == 1 } ?: return null
            val a = current.toIntOrNull() ?: return null
            val b = target.toIntOrNull() ?: return null
            if (a !in 0 until size || b !in 0 until size) return null
            val forward = (b - a + size) % size
            val ascending = (pair.second - pair.first + size) % size == 1
            return if (forward <= size - forward) ascending else !ascending
        }
    }
}
