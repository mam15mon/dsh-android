package io.github.mam15mon.dsh.core.diagnostics

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.FutureTask
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
class ScreenTraceLogTest {
    private val trace = ScreenTraceLog()

    @Test fun formatsStepsAndSwitchesAndWritesTheSameLinesToLogcat() {
        ShadowLog.clear()
        trace.recordStep("page_load", 300)
        trace.recordStep("screenshot", 14, "1080x2400")
        trace.recordStep("ocr", 87, "6 lines")
        trace.recordAppSwitch(null, "com.alibaba.android.rimet", toLabel = "钉钉", source = "accessibility")
        trace.recordAppSwitch("com.alibaba.android.rimet", "com.hihonor.search", "钉钉", "荣耀搜索", source = "screen_read")
        val lines = trace.recentLines()
        val timestamp = Regex("^\\d{2}:\\d{2}:\\d{2}\\.\\d{3} ")
        assertTrue(lines.all { timestamp.containsMatchIn(it) })
        assertEquals(listOf(
            "page_load 300ms",
            "screenshot 14ms · 1080x2400",
            "ocr 87ms · 6 lines",
            "app_switch unknown → 钉钉 (com.alibaba.android.rimet) · source=accessibility",
            "app_switch 钉钉 (com.alibaba.android.rimet) → 荣耀搜索 (com.hihonor.search) · source=screen_read",
        ), lines.map { timestamp.replace(it, "") })
        assertEquals(lines, ShadowLog.getLogsForTag("ScreenTrace").map { it.msg })
    }

    @Test fun evictsOldestAndReturnsOnlyTheRequestedTail() {
        repeat(125) { trace.recordStep("page_load", it.toLong()) }
        val all = trace.recentLines(Int.MAX_VALUE)
        assertEquals((5..124).map { "page_load ${it}ms" }, all.map { it.substringAfter(' ') })
        assertEquals(all.takeLast(40), trace.recentLines())
        assertEquals(all.takeLast(2), trace.recentLines(2))
        assertTrue(trace.recentLines(0).isEmpty())
    }

    @Test fun concurrentWritersKeepTheBufferBounded() {
        val writers = List(4) { index ->
            FutureTask {
                repeat(80) {
                    trace.recordStep("ocr", (index * 80 + it).toLong())
                    assertTrue(trace.recentLines(120).size <= 120)
                }
            }.also { thread { it.run() } }
        }
        writers.forEach { it.get() }
        val lines = trace.recentLines(120).map { it.substringAfter(' ') }
        assertEquals(120, lines.size)
        assertEquals(120, lines.toSet().size)
    }
}
