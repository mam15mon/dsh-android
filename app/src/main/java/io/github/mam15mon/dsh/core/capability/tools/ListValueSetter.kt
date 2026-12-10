package io.github.mam15mon.dsh.core.capability.tools

/** The platform adapter supplies fresh snapshots and performs one action at a time. */
internal class ListValueSetter(private val port: Port) {
    data class Item(val text: String, val top: Int, val bottom: Int, val selected: Boolean = false)
    data class Snapshot(val items: List<Item>, val center: Int) {
        fun current(): String? {
            val marked = items.filter { it.selected }
            if (marked.size == 1) return marked.single().text
            if (marked.size > 1) return null
            return items.filter { it.top <= center && it.bottom >= center }.singleOrNull()?.text
        }
    }
    interface Port {
        fun read(): Snapshot?
        fun click(item: Item): Boolean
        fun scroll(forward: Boolean): Boolean
        fun waitForPoll()
    }
    data class Result(val code: String?, val actual: String?, val reason: String)

    private fun settled(): Snapshot? {
        var previous = port.read() ?: return null
        repeat(10) {
            port.waitForPoll()
            val next = port.read() ?: return null
            if (next == previous) return next
            previous = next
        }
        return null
    }

    fun set(target: String): Result {
        var state = settled() ?: return Result("list_unreadable", null, "List did not become readable and stable")
        var current = state.current() ?: return Result("list_unreadable", null, "Cannot determine selected item")
        var direction = true
        var reversed = false
        var moved = false
        repeat(120) {
            if (current == target) return Result(null, current, "Selected value confirmed")
            val item = state.items.firstOrNull { it.text == target }
            if (item != null) {
                if (!port.click(item)) return Result("list_selection_mismatch", current, "Could not click target")
                val after = settled() ?: return Result("list_selection_mismatch", null, "Selection did not become stable or readable")
                val actual = after.current()
                return if (actual == target) Result(null, actual, "Selected value confirmed")
                    else Result("list_selection_mismatch", actual, "Selection did not match target")
            }
            if (!reversed) direction = cyclicDirection(state, current, target) ?: direction
            val before = state
            val accepted = port.scroll(direction)
            val next = (if (accepted) settled() else before)
                ?: return Result("list_unreadable", current, "List did not become stable after scrolling")
            if (next == before) {
                if (!reversed) { direction = !direction; reversed = true; return@repeat }
                return Result(if (moved) "list_not_reached" else "list_not_moving", current, "List stopped before reaching target")
            }
            moved = true
            state = next
            current = state.current() ?: return Result("list_unreadable", null, "Cannot determine selected item after scrolling")
        }
        return Result("list_not_reached", current, "Scroll limit reached")
    }

    companion object {
        /** Infer a numeric cycle only from an observed wrap in adjacent items. */
        fun cyclicDirection(state: Snapshot, current: String, target: String): Boolean? {
            val nums = state.items.map { it.text.toIntOrNull() ?: return null }
            val pair = nums.zipWithNext().firstOrNull { (a, b) -> (a == 0 && b in listOf(23, 59)) || (b == 0 && a in listOf(23, 59)) } ?: return null
            val size = maxOf(pair.first, pair.second) + 1
            val a = current.toIntOrNull() ?: return null
            val b = target.toIntOrNull() ?: return null
            if (a !in 0 until size || b !in 0 until size) return null
            val forward = (b - a + size) % size
            val ascending = pair.first > pair.second
            return if (forward <= size - forward) ascending else !ascending
        }
    }
}
