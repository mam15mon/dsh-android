package io.github.mam15mon.dsh.core.capability.tools

import java.time.LocalDateTime
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

internal class DatetimeSetter(private val port: Port, private val budgetMs: Long = 45_000, private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    data class State(val date: String?, val time: String?, val picker: Boolean, val month: Int?, val days: Int, val timeView: Boolean, val treeReadable: Boolean = true, val pickerFragmentsPresent: Boolean = picker)
    interface Port {
        fun read(): State
        fun dateView(): Boolean
        fun timeView(): Boolean
        fun page(forward: Boolean): Boolean
        fun clickDay(day: String, index: Int): Boolean
        fun wheel(hour: Boolean): ListValueSetter.Port?
        fun confirm(): Boolean
        suspend fun waitForPoll(ms: Long) { delay(ms) }
    }
    private class BudgetExceeded : RuntimeException()
    data class Result(val code: String?, val expected: String, val actual: String?, val reason: String)
    companion object {
        private val format = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm").withResolverStyle(ResolverStyle.STRICT)
        fun parse(value: String): LocalDateTime? {
            if (!value.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}[ T][0-9]{2}:[0-9]{2}"))) return null
            return try { LocalDateTime.parse(value.replace('T', ' '), format) } catch (_: Exception) { null }
        }
        fun formatted(value: LocalDateTime): String = value.format(format)
    }
    suspend fun set(input: String, confirm: Boolean): Result {
        val target = parse(input) ?: return Result("invalid_datetime", input, null, "Invalid datetime")
        val expected = formatted(target)
        var last: State? = null
        fun actual() = last?.let { if (it.date != null && it.time != null) "${it.date} ${it.time}" else null }
        fun failure(code: String, reason: String) = Result(code, expected, actual(), "$reason; expected: $expected; actual: ${actual() ?: "unavailable"}")
        suspend fun read(): State {
            port.waitForPoll(350)
            var previous = port.read().also { last = it }
            repeat(10) {
                port.waitForPoll(200)
                val next = port.read().also { last = it }
                if (next == previous) return next
                previous = next
            }
            return previous.copy(date = null, time = null).also { last = it }
        }
        val started = clock()
        val context = currentCoroutineContext()
        fun checkAction() {
            context.ensureActive()
            if (clock() - started >= budgetMs) throw BudgetExceeded()
        }
        return try { withTimeoutOrNull(budgetMs) {
            var state = port.read().also { last = it }
            if (!state.picker) return@withTimeoutOrNull failure("datetime_picker_not_found", "Datetime picker not found")
            val current = parse("${state.date} ${state.time}") ?: return@withTimeoutOrNull failure("datetime_readback_failed", "Cannot read picker value")
            if (state.month == null) {
                checkAction()
                if (!port.dateView()) return@withTimeoutOrNull failure("datetime_readback_failed", "Cannot open date view")
                state = read()
            }
            val displayedMonth = state.month ?: return@withTimeoutOrNull failure("datetime_readback_failed", "Cannot read calendar month")
            val offset = listOf(-1, 0, 1).map { YearMonth.from(current).plusYears(it.toLong()).withMonth(displayedMonth) }
                .minByOrNull { kotlin.math.abs(java.time.temporal.ChronoUnit.MONTHS.between(YearMonth.from(current), it)) }!!
            var page = offset
            val targetMonth = YearMonth.from(target)
            val steps = java.time.temporal.ChronoUnit.MONTHS.between(page, targetMonth)
            if (kotlin.math.abs(steps) > 120) return@withTimeoutOrNull failure("datetime_readback_failed", "Calendar page limit exceeded")
            repeat(kotlin.math.abs(steps).toInt()) {
                val forward = steps > 0
                checkAction()
                if (!port.page(forward)) return@withTimeoutOrNull failure("datetime_readback_failed", "Cannot change calendar month")
                page = page.plusMonths(if (forward) 1 else -1)
                state = read()
                if (state.month != page.monthValue) return@withTimeoutOrNull failure("datetime_readback_failed", "Calendar month did not advance")
            }
            val wantedDate = expected.substring(0, 10)
            if (state.date != wantedDate) {
                val count = state.days
                for (i in 0 until count) {
                    checkAction()
                    if (!port.clickDay(target.dayOfMonth.toString(), i)) break
                    state = read()
                    if (state.date == wantedDate) break
                    val selected = state.date?.let { parse("$it ${state.time}") }
                    if (state.month != page.monthValue) {
                        val movedTo = selected?.let { YearMonth.from(it) }
                            ?: return@withTimeoutOrNull failure("datetime_readback_failed", "Cannot determine calendar month after selection")
                        if (state.month != movedTo.monthValue || kotlin.math.abs(java.time.temporal.ChronoUnit.MONTHS.between(page, movedTo)) != 1L)
                            return@withTimeoutOrNull failure("datetime_readback_failed", "Unexpected calendar page after selection")
                        checkAction()
                        if (!port.page(movedTo < page)) return@withTimeoutOrNull failure("datetime_readback_failed", "Cannot restore calendar month")
                        state = read()
                        if (state.month != page.monthValue) return@withTimeoutOrNull failure("datetime_readback_failed", "Cannot restore calendar month")
                    }
                }
                if (state.date != wantedDate) return@withTimeoutOrNull failure("datetime_readback_mismatch", "Date did not reach target")
            }
            checkAction()
            if (!port.timeView()) return@withTimeoutOrNull failure("datetime_readback_failed", "Cannot open time view")
            state = read()
            if (!state.timeView) return@withTimeoutOrNull failure("datetime_readback_failed", "Time wheels not found")
            for ((hour, value) in listOf(true to expected.substring(11, 13), false to expected.substring(14, 16))) {
                val wheel = port.wheel(hour) ?: return@withTimeoutOrNull failure("datetime_readback_failed", "Time wheel not found")
                checkAction()
                val result = ListValueSetter(wheel, if (hour) 24 else 60, budgetMs, ::checkAction).set(value)
                state = read()
                val shown = state.time?.let { if (hour) it.substringBefore(':') else it.substringAfter(':', "") }
                if (shown != value) return@withTimeoutOrNull failure(if (state.time == null) "datetime_readback_failed" else "datetime_readback_mismatch", "Time wheel failed: ${result.reason}")
            }
            state = read()
            if (actual() == null) return@withTimeoutOrNull failure("datetime_readback_failed", "Cannot read final value")
            if (actual() != expected) return@withTimeoutOrNull failure("datetime_readback_mismatch", "Final value differs")
            if (confirm) {
                checkAction()
                if (!port.confirm()) return@withTimeoutOrNull failure("datetime_readback_failed", "Picker confirmation failed")
                repeat(10) { if (read().let { it.treeReadable && !it.pickerFragmentsPresent }) return@withTimeoutOrNull Result(null, expected, expected, "Datetime confirmed") }
                return@withTimeoutOrNull failure("datetime_readback_failed", "Picker did not close")
            }
            Result(null, expected, actual(), "Datetime set")
        } ?: failure("datetime_readback_failed", "Time budget exceeded") } catch (_: BudgetExceeded) { failure("datetime_readback_failed", "Time budget exceeded") }
    }
}
