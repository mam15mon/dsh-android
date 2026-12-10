package io.github.mam15mon.dsh.core.capability.tools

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
        assertNull(ListValueSetter.cyclicDirection(snapshot("20", "21", "22"), "21", "00"))
    }

    private class Fake(var current: ListValueSetter.Snapshot) : ListValueSetter.Port {
        val reads = ArrayDeque<ListValueSetter.Snapshot>()
        var polls = 0
        var clicks = 0
        var scrolls = mutableListOf<Boolean>()
        var afterClick: ListValueSetter.Snapshot? = null
        override fun read(): ListValueSetter.Snapshot = if (reads.isEmpty()) current else reads.removeFirst().also { current = it }
        override fun click(item: ListValueSetter.Item): Boolean { clicks++; afterClick?.let { current = it }; return true }
        override fun scroll(forward: Boolean): Boolean { scrolls.add(forward); return false }
        override fun waitForPoll() { polls++ }
    }

    @Test fun waitsUntilSnapshotsStopChangingBeforeClicking() {
        val first = snapshot("a", "b", "c")
        val second = snapshot("b", "c", "d")
        val fake = Fake(first)
        fake.reads.addAll(listOf(first, second, second))
        fake.afterClick = snapshot("b", "c", "d", selected = 2)
        val out = ListValueSetter(fake).set("d")
        assertNull(out.code)
        assertEquals("d", out.actual)
        assertTrue(fake.polls >= 3)
    }

    @Test fun mismatchNeverReturnsSuccess() {
        val fake = Fake(snapshot("a", "b", "c"))
        val out = ListValueSetter(fake).set("c")
        assertEquals("list_selection_mismatch", out.code)
        assertEquals("b", out.actual)
        assertEquals(1, fake.clicks)
    }

    @Test fun exploresBothDirectionsWhenListDoesNotMove() {
        val fake = Fake(snapshot("a", "b", "c"))
        val out = ListValueSetter(fake).set("z")
        assertEquals("list_not_moving", out.code)
        assertEquals(listOf(true, false), fake.scrolls)
    }

    @Test fun unstableListIsNotAccepted() {
        val fake = Fake(snapshot("a", "b", "c"))
        repeat(11) { fake.reads.add(snapshot("a", "b$it", "c")) }
        assertEquals("list_unreadable", ListValueSetter(fake).set("c").code)
        assertEquals(0, fake.clicks)
    }
}
