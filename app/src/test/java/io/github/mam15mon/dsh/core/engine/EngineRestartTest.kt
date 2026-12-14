package io.github.mam15mon.dsh.core.engine

import android.app.Application
import android.content.Intent
import android.content.ServiceConnection
import androidx.test.core.app.ApplicationProvider
import dagger.hilt.android.internal.modules.ApplicationContextModule
import io.github.mam15mon.dsh.DaggerDshApp_HiltComponents_SingletonC
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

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
}
