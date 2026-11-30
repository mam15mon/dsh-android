package io.github.mam15mon.dsh.core.capability

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentScreenReaperTest {
    @Test fun noDisplaysReturnWithoutWaitingForATick() = runBlocking {
        val displays = MutableStateFlow(emptyMap<String, Int>())
        assertFalse(withTimeout(1_000) { AgentScreen.awaitReaperTick(displays, AgentScreen.TICK_MS) })
    }

    @Test fun removingLastDisplayEndsTheWaitAndNewDisplayCanTick() = runBlocking {
        val displays = MutableStateFlow(mapOf("a" to 1))
        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            AgentScreen.awaitReaperTick(displays, AgentScreen.TICK_MS)
        }
        assertFalse(waiting.isCompleted)
        displays.value = emptyMap()
        assertFalse(withTimeout(1_000) { waiting.await() })

        displays.value = mapOf("b" to 2)
        assertTrue(AgentScreen.awaitReaperTick(displays, 10))
    }
}
