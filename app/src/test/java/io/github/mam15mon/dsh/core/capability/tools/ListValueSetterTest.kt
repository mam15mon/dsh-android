package io.github.mam15mon.dsh.core.capability.tools

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ListValueSetterTest {
    private fun snapshot(vararg texts: String, selected: Int = 1) = ListValueSetter.Snapshot(
        texts.mapIndexed { i, text -> ListValueSetter.Item(text, i * 10, i * 10 + 9, i == selected) }, 15)

    @Test fun wrapDirectionsFollowShortestPath() {
        assertEquals(true, ListValueSetter.cyclicDirection(snapshot("22", "23", "00"), "23", "00"))
        assertEquals(false, ListValueSetter.cyclicDirection(snapshot("22", "23", "00"), "00", "23"))
        assertEquals(true, ListValueSetter.cyclicDirection(snapshot("58", "59", "00"), "59", "00"))
        assertEquals(false, ListValueSetter.cyclicDirection(snapshot("58", "59", "00"), "00", "59"))
        assertEquals(false, ListValueSetter.cyclicDirection(snapshot("09", "10", "11"), "10", "00", 24))
        assertEquals(true, ListValueSetter.cyclicDirection(snapshot("50", "51", "52"), "51", "00", 60))
        assertNull(ListValueSetter.cyclicDirection(snapshot("20", "21", "22"), "21", "00"))
    }

    private class Fake(var current: ListValueSetter.Snapshot) : ListValueSetter.Port {
        val reads = ArrayDeque<ListValueSetter.Snapshot>()
        val waits = mutableListOf<Long>()
        var clicks = 0
        val scrolls = mutableListOf<Boolean>()
        var afterClick: ListValueSetter.Snapshot? = null
        var onScroll: ((Boolean) -> Boolean)? = null
        override fun read(): ListValueSetter.Snapshot = if (reads.isEmpty()) current else reads.removeFirst().also { current = it }
        override fun click(item: ListValueSetter.Item): Boolean { clicks++; afterClick?.let { current = it }; return true }
        override fun scroll(forward: Boolean): Boolean { scrolls.add(forward); return onScroll?.invoke(forward) ?: false }
        override suspend fun waitForPoll(ms: Long) { waits.add(ms); yield() }
    }

    @Test fun waitsUntilSnapshotsStopChangingBeforeClicking() = runBlocking {
        val first = snapshot("a", "b", "c")
        val second = snapshot("b", "c", "d")
        val fake = Fake(first)
        fake.reads.addAll(listOf(first, second, second))
        fake.afterClick = snapshot("b", "c", "d", selected = 2)
        val out = ListValueSetter(fake).set("d")
        assertNull(out.code); assertEquals("d", out.actual); assertTrue(fake.waits.contains(300))
    }

    @Test fun centerIsNotSelectionAndClickRequiresMarkedReadback() = runBlocking {
        val fake = Fake(snapshot("a", "b", "c", selected = -1))
        val out = ListValueSetter(fake).set("b")
        assertEquals("list_selection_mismatch", out.code); assertNull(out.actual); assertEquals(1, fake.clicks)
    }

    @Test fun mismatchNeverReturnsSuccess() = runBlocking {
        val fake = Fake(snapshot("a", "b", "c"))
        val out = ListValueSetter(fake).set("c")
        assertEquals("list_selection_mismatch", out.code); assertEquals("b", out.actual); assertEquals(1, fake.clicks)
    }

    @Test fun exploresBothDirectionsWhenListDoesNotMove() = runBlocking {
        val fake = Fake(snapshot("a", "b", "c"))
        assertEquals("list_not_moving", ListValueSetter(fake).set("z").code)
        assertEquals(listOf(true, false), fake.scrolls)
    }

    @Test fun unstableListIsNotAccepted() = runBlocking {
        val fake = Fake(snapshot("a", "b", "c"))
        repeat(11) { fake.reads.add(snapshot("a", "b$it", "c")) }
        assertEquals("list_unreadable", ListValueSetter(fake).set("c").code)
        assertEquals(0, fake.clicks)
    }

    @Test fun multiStepCycleUsesShortDirectionAndStopsOnRepeat() = runBlocking {
        var n = 10
        fun window() = snapshot("%02d".format((n + 23) % 24), "%02d".format(n), "%02d".format((n + 1) % 24))
        val fake = Fake(window())
        fake.onScroll = { forward -> n = (n + if (forward) 1 else 23) % 24; fake.current = window(); true }
        fake.afterClick = snapshot("23", "00", "01")
        assertNull(ListValueSetter(fake, 24).set("00").code)
        assertEquals(9, fake.scrolls.size); assertTrue(fake.scrolls.all { !it }); assertTrue(fake.waits.count { it == 300L } >= 9)
        n = 0; fake.current = window(); fake.scrolls.clear(); fake.afterClick = null
        assertEquals("list_not_reached", ListValueSetter(fake, 24).set("99").code)
        assertEquals(24, fake.scrolls.size)
    }

    @Test fun cancellationAndBudgetStopWaiting() = runBlocking {
        val port = object : ListValueSetter.Port {
            override fun read() = snapshot("a", "b", "c")
            override fun click(item: ListValueSetter.Item) = true
            override fun scroll(forward: Boolean) = true
            override suspend fun waitForPoll(ms: Long) { delay(10_000) }
        }
        assertEquals("list_not_reached", ListValueSetter(port, budgetMs = 20).set("z").code)
        val job = launch { ListValueSetter(port).set("z") }
        yield(); job.cancelAndJoin(); assertTrue(job.isCancelled)
    }

    @Test fun resourceIdsUseExactComponents() {
        assertTrue(ScreenNodeId.matches(" #hour ", "pkg:id/hour"))
        assertFalse(ScreenNodeId.matches("hour", "pkg:id/wheel_hour"))
        assertTrue(ScreenNodeId.matches("#pkg:id/hour", "pkg:id/hour"))
        assertFalse(ScreenNodeId.matches("#other:id/hour", "pkg:id/hour"))
        assertTrue(ScreenNodeId.isText("t1"))
        assertThrows(IllegalArgumentException::class.java) { ScreenNodeId.matches("#", "pkg:id/a") }
    }
}
