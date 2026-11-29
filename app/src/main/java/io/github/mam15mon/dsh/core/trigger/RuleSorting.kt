package io.github.mam15mon.dsh.core.trigger

enum class RuleSortMode(val prefKey: String) {
    Smart("smart"),
    Manual("manual"),
    Recent("recent"),
    Name("name"),
    ;

    companion object {
        fun fromPref(raw: String?): RuleSortMode =
            entries.firstOrNull { it.prefKey == raw } ?: Smart
    }
}

/**
 * Returns the smallest positive integer ID not currently occupied by [usedIds].
 * Callers pass IDs across active rules, run logs, and queued/historical rule sessions so deleting
 * a rule lets clean IDs be reused without colliding with stale background sessions.
 */
fun allocateNextRuleId(usedIds: Set<Long>): Long {
    var candidate = 1L
    while (candidate in usedIds) {
        candidate++
    }
    return candidate
}

/**
 * Sorts automation rows consistently across modes:
 * - Pinned rules always come first.
 * - Except in [RuleSortMode.Manual] (where user order rules), active (enabled or manual) rules sit
 *   above disabled rules.
 */
fun <T> sortRuleItems(
    items: List<T>,
    mode: RuleSortMode,
    enabledOf: (T) -> Boolean,
    pinnedOf: (T) -> Boolean,
    manualOf: (T) -> Boolean,
    sortOrderOf: (T) -> Int?,
    lastFiredOf: (T) -> Long?,
    createdAtOf: (T) -> Long,
    nameOf: (T) -> String,
    idOf: (T) -> Long,
): List<T> {
    fun isActive(item: T): Boolean = enabledOf(item) || manualOf(item)
    val base = when (mode) {
        RuleSortMode.Smart -> compareByDescending<T> { pinnedOf(it) }
            .thenByDescending { isActive(it) }
            .thenBy { sortOrderOf(it) ?: Int.MAX_VALUE }
            .thenByDescending { lastFiredOf(it) ?: 0L }
            .thenByDescending { createdAtOf(it) }
            .thenBy { idOf(it) }

        RuleSortMode.Manual -> compareByDescending<T> { pinnedOf(it) }
            .thenBy { sortOrderOf(it) ?: Int.MAX_VALUE }
            .thenByDescending { createdAtOf(it) }
            .thenBy { idOf(it) }

        RuleSortMode.Recent -> compareByDescending<T> { pinnedOf(it) }
            .thenByDescending { isActive(it) }
            .thenByDescending { lastFiredOf(it) ?: 0L }
            .thenByDescending { createdAtOf(it) }
            .thenBy { idOf(it) }

        RuleSortMode.Name -> compareByDescending<T> { pinnedOf(it) }
            .thenByDescending { isActive(it) }
            .thenBy { nameOf(it).lowercase() }
            .thenBy { idOf(it) }
    }
    return items.sortedWith(base)
}
