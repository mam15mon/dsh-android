package io.github.mam15mon.dsh.core.capability.tools

import io.github.mam15mon.dsh.core.capability.tools.BrowserTools.Action
import io.github.mam15mon.dsh.core.capability.tools.BrowserTools.Nav
import io.github.mam15mon.dsh.core.capability.tools.BrowserTools.PageWait
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserToolsTest {
    @Test fun synchronousLoadingThenDelayedNavigationWaitsForTheDestinationToSettle() {
        for (action in listOf(Action.CLICK, Action.SUBMIT)) {
            val wait = PageWait("0|form", action)
            val n = Nav()
            assertFalse(wait.settled(n, "500|Loading", 0))
            assertFalse(wait.settled(n, "500|Loading", 800))
            assertFalse(wait.settled(n, "500|Loading", 1_499))
            n.start()
            assertFalse(wait.settled(n, "500|Loading", 1_500))
            n.finish("result", "result")
            assertFalse(wait.settled(n, "0|result", 1_600))
            assertFalse(wait.settled(n, "0|updated", 1_800))
            assertFalse(wait.settled(n, "0|updated", 2_099))
            assertTrue(wait.settled(n, "0|updated", 2_100))
        }
    }

    @Test fun unconfirmedClickAndSubmitKeepTheirWindowsWithOrWithoutContentChanges() {
        for ((action, window) in listOf(Action.CLICK to 4_000L, Action.SUBMIT to 6_000L)) {
            for (sample in listOf("500|page", "500|Loading")) {
                val wait = PageWait("0|page", action)
                val n = Nav()
                n.finish("old", "old")
                assertFalse(wait.settled(n, sample, 0))
                assertFalse(wait.settled(n, sample, window - 1))
                assertTrue(wait.settled(n, sample, window))
            }
        }
    }

    @Test fun navigationCompletedBetweenSamplesRestartsTheStablePeriod() {
        val wait = PageWait("0|old", Action.CLICK)
        val n = Nav()
        assertFalse(wait.settled(n, "0|page", 0))
        n.start()
        n.finish("page", "page")
        assertFalse(wait.settled(n, "0|page", 500))
        assertTrue(wait.settled(n, "0|page", 800))
    }

    @Test fun delayedNavigationMustFinishAndItsNewContentMustSettle() {
        val wait = PageWait("0|old", Action.CLICK)
        val n = Nav()
        assertFalse(wait.settled(n, "0|old", 0))
        assertFalse(wait.settled(n, "0|old", 3_500))
        n.start()
        n.start()
        n.finish("redirect", "destination")
        assertFalse(wait.settled(n, "0|new", 3_900))
        assertFalse(wait.settled(n, "0|new", 4_200))
        n.finish("destination", "destination")
        assertFalse(wait.settled(n, "null", 4_250))
        assertFalse(wait.settled(n, "0|new", 4_300))
        assertTrue(wait.settled(n, "0|new", 4_600))
    }

    @Test fun typingWaitsForResponsesAndASecondLoadReopensTheWait() {
        val wait = PageWait("0|old", Action.TYPE)
        val n = Nav()
        assertFalse(wait.settled(n, "0|old", 0))
        assertFalse(wait.settled(n, "0|old", 400))
        assertFalse(wait.settled(n, "0|suggestions", 500))
        assertFalse(wait.settled(n, "0|suggestions", 700))
        assertTrue(wait.settled(n, "0|suggestions", 800))
        n.start()
        n.finish("first", "first")
        n.start()
        assertFalse(wait.settled(n, "0|suggestions", 900))
    }

    @Test fun staticScrollFinishesWithinHalfASecondEvenIfOnlyThePositionChanged() {
        for (sample in listOf("0|page", "500|page")) {
            val wait = PageWait("0|page", Action.SCROLL)
            val n = Nav()
            assertFalse(wait.settled(n, sample, 0))
            assertFalse(wait.settled(n, sample, 299))
            assertTrue(wait.settled(n, sample, 400))
        }
    }

    @Test fun lazyContentExtendsScrollAndMoreChangesRestartSettling() {
        val wait = PageWait("0|page", Action.SCROLL)
        val n = Nav()
        assertFalse(wait.settled(n, "500|page", 0))
        assertFalse(wait.settled(n, "500|loading", 100))
        assertFalse(wait.settled(n, "500|loading", 600))
        assertFalse(wait.settled(n, "500|lazy", 700))
        assertFalse(wait.settled(n, "500|final", 900))
        assertFalse(wait.settled(n, "520|final", 1_100))
        assertTrue(wait.settled(n, "520|final", 1_400))
    }
}
