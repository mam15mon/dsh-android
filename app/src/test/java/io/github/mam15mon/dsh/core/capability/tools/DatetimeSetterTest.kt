package io.github.mam15mon.dsh.core.capability.tools

import java.time.LocalDate
import java.time.YearMonth
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

class DatetimeSetterTest {
    private class Fake : DatetimeSetter.Port {
        var date = LocalDate.of(2026, 12, 10)
        var page = YearMonth.from(date)
        var hour = 8
        var minute = 35
        var dateMode = true
        var picker = true
        var duplicate = false
        var failReadback = false
        var pageOnDuplicate = false
        var afterConfirmUnreadable = false
        var keepFragment = false
        var pages = 0
        var confirmed = 0
        var dayClicks = 0
        override fun read() = DatetimeSetter.State(if (failReadback) null else date.toString(), "%02d:%02d".format(hour, minute), picker, if (dateMode) page.monthValue else null, 42, !dateMode, picker || !afterConfirmUnreadable, picker || keepFragment)
        override fun dateView(): Boolean { dateMode = true; return true }
        override fun timeView(): Boolean { dateMode = false; return true }
        override fun page(forward: Boolean): Boolean { pages++; page = page.plusMonths(if (forward) 1 else -1); return true }
        override fun clickDay(day: String, index: Int): Boolean {
            dayClicks++
            date = if (duplicate && index == 0) page.minusMonths(1).atDay(day.toInt()) else page.atDay(day.toInt())
            if (pageOnDuplicate && index == 0) page = YearMonth.from(date)
            return true
        }
        override fun wheel(hour: Boolean): ListValueSetter.Port = object : ListValueSetter.Port {
            override fun read(): ListValueSetter.Snapshot {
                val current = if (hour) this@Fake.hour else minute
                val size = if (hour) 24 else 60
                return ListValueSetter.Snapshot((-2..2).map { delta ->
                    val value = (current + delta + size) % size
                    ListValueSetter.Item("%02d".format(value), (delta + 2) * 10, (delta + 2) * 10 + 9, false)
                }, 25)
            }
            override fun click(item: ListValueSetter.Item): Boolean { if (hour) this@Fake.hour = item.text.toInt() else minute = item.text.toInt(); return true }
            override fun scroll(forward: Boolean): Boolean {
                if (hour) this@Fake.hour = (this@Fake.hour + if (forward) 1 else 23) % 24
                else minute = (minute + if (forward) 1 else 59) % 60
                return true
            }
            override suspend fun waitForPoll(ms: Long) {}
        }
        override fun confirm(): Boolean { confirmed++; picker = false; return true }
        override suspend fun waitForPoll(ms: Long) {}
    }
    @Test fun `strict parsing`() {
        for (value in listOf("2026-02-29 00:00", "2026-12-10 24:00", "2026-12-10 02:60", "2026-1-10 02:00", "2026-12-10 02:00:00")) assertNull(DatetimeSetter.parse(value))
        assertNotNull(DatetimeSetter.parse("2024-02-29T02:00"))
    }
    @Test fun `sets across month and retries duplicate day`() = runBlocking {
        val fake = Fake().apply { duplicate = true }
        val result = DatetimeSetter(fake).set("2027-01-09 22:00", false)
        assertNull(result.reason, result.code)
        assertEquals("2027-01-09 22:00", result.actual)
        assertEquals(2, fake.dayClicks)
        assertEquals(0, fake.confirmed)
    }
    @Test fun `sets across day and confirms picker only when requested`() = runBlocking {
        val fake = Fake()
        val result = DatetimeSetter(fake).set("2026-12-09T02:00", true)
        assertNull(result.reason, result.code)
        assertEquals(1, fake.confirmed)
    }
    @Test fun `rejects missing picker and unreadable value`() = runBlocking {
        assertEquals("datetime_picker_not_found", DatetimeSetter(Fake().apply { picker = false }).set("2026-12-10 08:35", false).code)
        assertEquals("datetime_readback_failed", DatetimeSetter(Fake().apply { failReadback = true }).set("2026-12-10 08:35", false).code)
    }
    @Test fun `mismatch is reported with expected and actual`() = runBlocking {
        val fake = Fake()
        val port = object : DatetimeSetter.Port by fake {
            override fun clickDay(day: String, index: Int) = false
        }
        val result = DatetimeSetter(port).set("2026-12-11 08:35", false)
        assertEquals("datetime_readback_mismatch", result.code)
        assertTrue(result.reason.contains("2026-12-11 08:35"))
        assertTrue(result.reason.contains("2026-12-10 08:35"))
        assertEquals(0, fake.confirmed)
    }
    @Test fun `duplicate date that changes page restores target before retry`() = runBlocking {
        val fake = Fake().apply { duplicate = true; pageOnDuplicate = true }
        val result = DatetimeSetter(fake).set("2027-01-09 08:35", false)
        assertNull(result.reason, result.code)
        assertEquals(YearMonth.of(2027, 1), fake.page)
        assertEquals(2, fake.pages)
        assertEquals(2, fake.dayClicks)
    }
    @Test fun `confirmation requires a readable tree and no picker fragments`() = runBlocking {
        for (fake in listOf(Fake().apply { afterConfirmUnreadable = true }, Fake().apply { keepFragment = true })) {
            val result = DatetimeSetter(fake).set("2026-12-10 08:35", true)
            assertEquals("datetime_readback_failed", result.code)
        }
    }
    @Test fun `expired budget prevents first action`() = runBlocking {
        val fake = Fake()
        var now = 0L
        val result = DatetimeSetter(fake, budgetMs = 10, clock = { now.also { now += 10 } }).set("2027-01-10 08:35", true)
        assertEquals("datetime_readback_failed", result.code)
        assertEquals(0, fake.pages)
        assertEquals(0, fake.confirmed)
    }
    @Test fun `cancellation before action prevents mutation`() = runBlocking {
        val fake = Fake()
        val job = Job()
        val port = object : DatetimeSetter.Port by fake {
            override fun read(): DatetimeSetter.State = fake.read().also { job.cancel() }
        }
        try { withContext(job) { DatetimeSetter(port).set("2027-01-10 08:35", true) }; fail("expected cancellation") }
        catch (_: CancellationException) { }
        assertEquals(0, fake.pages)
        assertEquals(0, fake.confirmed)
    }
    @Test fun `budget expiry during wheel read prevents wheel action and confirmation`() = runBlocking {
        val fake = Fake()
        var now = 0L
        var wheelActions = 0
        val port = object : DatetimeSetter.Port by fake {
            override fun wheel(hour: Boolean): ListValueSetter.Port {
                val base = fake.wheel(hour)
                return object : ListValueSetter.Port by base {
                    override fun read(): ListValueSetter.Snapshot? = base.read().also { now = 100 }
                    override fun click(item: ListValueSetter.Item): Boolean { wheelActions++; return base.click(item) }
                    override fun scroll(forward: Boolean): Boolean { wheelActions++; return base.scroll(forward) }
                }
            }
        }
        val result = DatetimeSetter(port, budgetMs = 50, clock = { now }).set("2026-12-10 09:35", true)
        assertEquals("datetime_readback_failed", result.code)
        assertEquals(0, wheelActions)
        assertEquals(0, fake.confirmed)
    }
    @Test fun `confirmation fails when a calendar day remains visible`() = runBlocking {
        val fake = Fake().apply { keepFragment = true }
        val result = DatetimeSetter(fake).set("2026-12-10 08:35", true)
        assertEquals(1, fake.confirmed)
        assertEquals("datetime_readback_failed", result.code)
        assertTrue(result.reason.contains("did not close"))
    }
}
