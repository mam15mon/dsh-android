package io.github.mam15mon.dsh.core.engine

import android.app.Application
import android.content.Intent
import android.content.ServiceConnection
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dagger.hilt.android.internal.modules.ApplicationContextModule
import io.github.mam15mon.dsh.DaggerDshApp_HiltComponents_SingletonC
import io.github.mam15mon.dsh.R
import io.github.mam15mon.dsh.core.data.SecretStore
import io.github.mam15mon.dsh.core.data.Settings
import io.github.mam15mon.dsh.core.remote.RemoteEngine
import io.github.mam15mon.dsh.core.remote.RemoteHostStore
import io.github.mam15mon.dsh.core.session.TurnError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.io.ByteArrayOutputStream
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(application = EngineRestartTest.App::class, sdk = [36])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@Suppress("DEPRECATION") @SQLiteMode(SQLiteMode.Mode.LEGACY)
class EngineRestartTest {
    class App : Application() {
        val events = mutableListOf<String>()
        var onStop: () -> Unit = {}
        var onBind: () -> Boolean = { false } // fail the start before Node runs

        override fun stopService(name: Intent): Boolean {
            if (name.component?.className == EngineService::class.java.name) {
                events += "stop"
                onStop()
            }
            return true
        }

        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            events += "bind"
            return onBind()
        }
    }

    private val app = ApplicationProvider.getApplicationContext<App>()
    private val deps = DaggerDshApp_HiltComponents_SingletonC.builder().applicationContextModule(ApplicationContextModule(app)).build()
    private val sessions = deps.sessions()
    private val engine = deps.engine()

    @After fun resetKeepAlive() { runBlocking { deps.settings().setEngineKeepAlive(false) } }

    @Test fun ordinaryStopAndConfigChangesDoNotBypassTheBreaker() = runBlocking {
        deps.settings().setEngineKeepAlive(true)
        repeat(3) { engine.restarts.recordFailure() }
        sessions.stop()
        sessions.restartEngine()
        assertEquals(listOf("stop", "stop"), app.events)
        assertEquals(EngineState.Stopped, engine.state.value)
        assertTrue(engine.restarts.open)
    }

    @Test fun doctorStartsOnDemand() = checkTrial(keepAlive = false, open = false)
    @Test fun doctorStartsOnDemandWhileOpen() = checkTrial(keepAlive = false, open = true)
    @Test fun doctorAwaitsStartWithKeepAliveOn() = checkTrial(keepAlive = true, open = false)
    @Test fun doctorStartsWithKeepAliveOnWhileOpen() = checkTrial(keepAlive = true, open = true)

    private fun checkTrial(keepAlive: Boolean, open: Boolean) = runBlocking {
        deps.settings().setEngineKeepAlive(keepAlive)
        if (open) repeat(3) { engine.restarts.recordFailure() }
        sessions.restartEngineFromDoctor()
        assertEquals(listOf("stop", "bind", "stop"), app.events)
        assertTrue(engine.state.value is EngineState.Failed)
        assertEquals(open, engine.restarts.open)
        assertEquals(if (open) 3 else 1, engine.restarts.recentFailures)
    }

    @Test fun failedStopPreventsTheTrial() = runBlocking {
        app.onStop = { error("stop failed") }
        sessions.restartEngineFromDoctor()
        assertEquals(listOf("stop"), app.events)
        assertEquals(EngineState.Failed("stop failed"), engine.state.value)
    }

    @Test fun cancellationDuringShutdownPreventsTheTrial() = runBlocking {
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            app.onStop = { cancel() }
            sessions.restartEngineFromDoctor()
            error("cancellation was swallowed")
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(listOf("stop"), app.events)
        assertEquals(0, engine.restarts.recentFailures)
    }

    @Test fun cancellationDuringStartIsNotACrash() = runBlocking {
        val job = launch {
            app.onBind = { cancel(); true }
            sessions.restartEngineFromDoctor()
            error("cancellation was swallowed")
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(listOf("stop", "bind", "stop"), app.events)
        assertEquals(EngineState.Stopped, engine.state.value)
        assertEquals(0, engine.restarts.recentFailures)
    }

    private fun CoroutineScope.readyPeer(output: ByteArrayOutputStream = ByteArrayOutputStream()): JsonRpcPeer {
        val peer = JsonRpcPeer("trial", byteArrayOf().inputStream(), output, this,
            onRequest = { _, _ -> JsonNull }, onNotification = { _, _ -> }, onClosed = {})
        ReflectionHelpers.setField(engine, "sdk", peer)
        ReflectionHelpers.getField<MutableStateFlow<EngineState>>(engine, "_state").value = EngineState.Ready
        return peer
    }

    @Test fun readyTrialBlocksAutomationUntilTheSameGenerationHasRunForOneMinute() = runBlocking {
        repeat(3) { engine.restarts.recordFailure() }
        val peer = readyPeer()
        // An active turn makes sdk() reuse the peer without checking the test process's profile.
        val running = buildJsonObject { put("sessionId", "recovery"); put("status", "running") }
        sessions.onNotification("session.status", running, 1)
        val route = EngineRoute("plugin", "model", "")
        val clock = shadowOf(Looper.getMainLooper())
        launch(Dispatchers.Main.immediate) { engine.confirmStable(0, peer) }
        clock.idleFor(Duration.ofSeconds(1))
        ReflectionHelpers.setField(engine, "generation", 1)
        launch(Dispatchers.Main.immediate) { engine.confirmStable(1, peer) }
        clock.idleFor(Duration.ofSeconds(59))
        assertTrue(engine.restarts.open)
        assertSame(peer, engine.sdk(route))
        val blocked = app.getString(R.string.err_engine_crash_loop)
        assertEquals(blocked, runCatching { engine.sdk(route, unattended = true) }.exceptionOrNull()?.message)
        sessions.prompt("auto_1_rule", "rule", ruleId = 1L)
        // A recovery already given a backoff before the breaker opened must check it again.
        sessions.onEngineLost(1, retryInMs = 1L)
        withTimeout(5_000) { sessions.state("recovery").first { !it.running } }
        for (id in listOf("auto_1_rule", "recovery")) {
            val live = sessions.state(id).value
            assertFalse(live.running)
            assertEquals(blocked, live.events.last().data["message"]?.jsonPrimitive?.content)
        }
        clock.idleFor(Duration.ofSeconds(1))
        sessions.onNotification("session.status", running, 1)
        assertSame(peer, engine.sdk(route, unattended = true))
        assertFalse(engine.restarts.open)
        peer.cancelRequests(EngineCallCancelled("test finished"))
    }

    @Test fun manualActionsOnRuleHistoryStillStartTrials() = runBlocking {
        repeat(3) { engine.restarts.recordFailure() }
        val id = "auto_1_history"
        sessions.prompt(id, "rule", ruleId = 1L)
        assertTrue(app.events.isEmpty())
        sessions.send(id, "manual")
        sessions.continueTask(id)
        sessions.retry(id, TurnError("engine", "failed", null, "retry"))
        assertEquals(3, app.events.count { it == "bind" })
        assertFalse(sessions.state(id).value.running)
        assertTrue(engine.restarts.open)
    }

    @Test fun waitingForBindDoesNotSwallowNewFailuresOrRemoteLoss() = runBlocking {
        repeat(3) { engine.restarts.recordFailure() }
        val bound = CompletableDeferred<Unit>()
        app.onBind = { bound.complete(Unit); true }
        val trial = launch { sessions.restartEngineFromDoctor() }
        try {
            withTimeout(5_000) { bound.await() }
            val id = "auto_2_new"
            sessions.prompt(id, "rule", ruleId = 2L)
            assertFalse(sessions.state(id).value.running)
            assertEquals(false, sessions.observeSession(id).first()?.running)
            assertEquals("app/error", sessions.state(id).value.events.last().type)

            val remote = RemoteEngine("host", app, RemoteHostStore(app, SecretStore(app)), { sessions }, this) {}
            sessions.setHost("remote", remote.hostId)
            sessions.onNotification("session.status", buildJsonObject { put("sessionId", "remote"); put("status", "running") }, 1, remote)
            assertTrue(sessions.state("remote").value.running)
            sessions.onEngineLost(1, null, remote)
            assertFalse(sessions.state("remote").value.running)
            assertEquals("app/error", sessions.state("remote").value.events.last().type)
            withTimeout(5_000) { sessions.stop(); trial.join() }
            assertTrue(trial.isCancelled)
        } finally { trial.cancelAndJoin() }
    }

    @Test fun bindDeadlinePublishesFailureAndEndsThePrompt() = runBlocking {
        app.onBind = { true }
        val clock = shadowOf(Looper.getMainLooper())
        val prompt = launch(Dispatchers.Main.immediate) { sessions.send("timeout", "test") }
        withTimeout(5_000) {
            while ("bind" !in app.events) { clock.idle(); delay(1) }
            clock.idleFor(Duration.ofSeconds(20))
            while (!prompt.isCompleted) { clock.idle(); delay(1) }
        }
        assertFalse(prompt.isCancelled)
        assertTrue((engine.state.value as EngineState.Failed).message.contains("bind timed out"))
        assertEquals(1, engine.restarts.recentFailures)
        assertEquals(listOf("bind", "stop"), app.events)
        assertFalse(sessions.state("timeout").value.running)
        assertEquals("app/error", sessions.state("timeout").value.events.last().type)
    }

    @Test fun initializeDeadlineRetiresThePeerWithoutAnotherStart() = runBlocking {
        val output = ByteArrayOutputStream()
        val peer = readyPeer(output)
        val fingerprint = ReflectionHelpers.callInstanceMethod<String>(engine, "profileFingerprint",
            ClassParameter.from(Settings::class.java, deps.settings().current()), ClassParameter.from(Boolean::class.javaPrimitiveType, false))
        ReflectionHelpers.setField(engine, "activeFingerprint", fingerprint)
        val clock = shadowOf(Looper.getMainLooper())
        val prompt = launch(Dispatchers.Main.immediate) { sessions.send("init", "test") }
        try {
            withTimeout(5_000) {
                while (output.size() == 0) { clock.idle(); delay(1) }
                assertTrue(output.toString().contains("initialize"))
                clock.idleFor(Duration.ofSeconds(90))
                while (!prompt.isCompleted) { clock.idle(); delay(1) }
            }
            assertFalse(prompt.isCancelled)
            assertTrue((engine.state.value as EngineState.Failed).message.contains("initialize timed out"))
            assertEquals(listOf("stop"), app.events)
            assertEquals(1, engine.restarts.recentFailures)
            assertFalse(sessions.state("init").value.running)
        } finally { peer.cancelRequests(EngineCallCancelled("test finished")) }
    }

    @Test fun callerDeadlineDuringBindRemainsCancellation() = runBlocking {
        app.onBind = { true }
        assertNull(withTimeoutOrNull(1_000) { sessions.restartEngineFromDoctor() })
        assertEquals(listOf("stop", "bind", "stop"), app.events)
        assertEquals(EngineState.Stopped, engine.state.value)
        assertEquals(0, engine.restarts.recentFailures)
    }
}
