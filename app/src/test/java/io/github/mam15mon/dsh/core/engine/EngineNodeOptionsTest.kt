package io.github.mam15mon.dsh.core.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** #66: the user-supplied Node option channel. */
class EngineNodeOptionsTest {
    @Test fun `both retries read the saved settings only after exit collection finishes`() = runBlocking {
        for (manual in listOf(null, false)) {
            val gate = CompletableDeferred<Unit>()
            var settings = io.github.mam15mon.dsh.core.data.Settings(engineCompat = manual)
            val starts = List(2) {
                async(start = CoroutineStart.UNDISPATCHED) { settingsAfterExit(gate) { settings }.engineExtraNodeOptions }
            }
            assertEquals(true, starts.none { it.isCompleted })
            if (manual == null) settings = settings.copy(engineCompatAutoAt = 1)
            gate.complete(Unit)
            val expected = if (manual == null) EngineRuntimeEnv.COMPAT_OPTIONS.joinToString(" ") else ""
            starts.forEach { assertEquals(expected, it.await()) }
        }
    }

    @Test fun `two distinct crash records within ten minutes trigger compatibility mode`() {
        val now = 900_000L
        val times = EngineDiagnostics.mergeCrashTimes(listOf(300_000L), listOf(300_000L, now))
        assertEquals(true, EngineDiagnostics.repeatedNativeCrashes(times, now))
        assertEquals(false, EngineDiagnostics.repeatedNativeCrashes(times, now + 1))
        assertEquals(false, EngineDiagnostics.repeatedNativeCrashes(times, now - 1))
        assertEquals(false, EngineDiagnostics.repeatedNativeCrashes(EngineDiagnostics.mergeCrashTimes(times, times), now + 1))
    }

    @Test fun `only engine argv may receive extra flags and dangerous aliases are refused`() {
        assertEquals(true, EngineRuntimeEnv.EXTRA_OPTIONS_ENV.startsWith("engine_"))
        assertEquals(emptyList<String>(), EngineRuntimeEnv.parseExtraNodeOptions(
            "--no_expose_wasm --noexpose-wasm --experimental_config_file=x --env_file=x -rfoo -e1"))
        assertEquals(emptyList<String>(), EngineRuntimeEnv.RUNTIME_NODE_OPTIONS.intersect(EngineRuntimeEnv.COMPAT_OPTIONS.toSet()).toList())
    }

    @Test fun `a user option is merged after the app's own`() {
        val merged = EngineRuntimeEnv.mergeNodeOptions(
            "--max-old-space-size=768",
            EngineRuntimeEnv.RUNTIME_NODE_OPTIONS + EngineRuntimeEnv.parseExtraNodeOptions("  --no-maglev  "),
        )
        assertEquals("--max-old-space-size=768 --network-family-autoselection-attempt-timeout=1500 --no-maglev", merged)
    }

    @Test fun `no input adds nothing and keeps the app's own options`() {
        assertEquals(emptyList<String>(), EngineRuntimeEnv.parseExtraNodeOptions(null))
        assertEquals(emptyList<String>(), EngineRuntimeEnv.parseExtraNodeOptions("   \n\t "))
        assertEquals(
            "--max-old-space-size=768 --network-family-autoselection-attempt-timeout=1500",
            EngineRuntimeEnv.mergeNodeOptions("--max-old-space-size=768", EngineRuntimeEnv.RUNTIME_NODE_OPTIONS + EngineRuntimeEnv.parseExtraNodeOptions("")),
        )
    }

    @Test fun `code-loading flags and stray values are refused`() {
        assertEquals(
            listOf("--no-opt", "--stack-trace-limit=64"),
            EngineRuntimeEnv.parseExtraNodeOptions(
                "--require=/tmp/x.cjs -r /tmp/y.cjs --eval=1 -e 1 --print=1 -p 1 --import=data:1 --expose-internals --no-opt --stack-trace-limit=64",
            ),
        )
    }

    @Test fun `a user value for an app flag replaces it, duplicates collapse`() {
        assertEquals(
            "--max-old-space-size=1536",
            EngineRuntimeEnv.mergeNodeOptions("--max-old-space-size=768", EngineRuntimeEnv.parseExtraNodeOptions("--max-old-space-size=1536")),
        )
        assertEquals(listOf("--no-opt"), EngineRuntimeEnv.parseExtraNodeOptions("--no-opt --no-opt"))
    }

    @Test fun `malformed, debugger and exit-at-once flags are named for the settings field`() {
        assertEquals(listOf("--inspect=0.0.0.0:9229", "--version", "no-opt", "--x y"),
            EngineRuntimeEnv.rejectedNodeOptions("--no-opt --inspect=0.0.0.0:9229 --version no-opt --x\u00a0y").map { it.replace('\u00a0', ' ') })
        assertEquals(emptyList<String>(), EngineRuntimeEnv.rejectedNodeOptions("--max-old-space-size=1024 --stack-trace-limit=64"))
    }

    @Test fun `compatibility mode puts its flags before the user's options`() {
        val s = io.github.mam15mon.dsh.core.data.Settings()
        val compat = "--no-sparkplug --no-maglev --no-turbofan --regexp-interpret-all --liftoff-only"
        assertEquals("", s.engineExtraNodeOptions)
        assertEquals(compat, s.copy(engineCompatAutoAt = 1).engineExtraNodeOptions)
        assertEquals("--stack-trace-limit=64", s.copy(engineCompatAutoAt = 1, engineCompat = false, engineNodeOptions = "--stack-trace-limit=64").engineExtraNodeOptions)
        assertEquals("$compat --stack-trace-limit=64", s.copy(engineCompat = true, engineNodeOptions = "--stack-trace-limit=64").engineExtraNodeOptions)
    }

    @Test fun `compatibility mode keeps WebAssembly, which networking and images need`() {
        // --jitless removes WebAssembly: undici's HTTP/1 parser (every model request) and sharp fail.
        assertEquals(false, "--jitless" in EngineRuntimeEnv.COMPAT_OPTIONS)
        assertEquals(listOf("--jitless", "--no-expose-wasm"), EngineRuntimeEnv.rejectedNodeOptions("--jitless --no-expose-wasm --no-maglev"))
    }

    @Test fun `crash times from every import are kept sorted, once, and bounded`() {
        assertEquals(listOf(1L, 2L, 3L), EngineDiagnostics.mergeCrashTimes(listOf(3L, 1L), listOf(2L, 3L)))
        assertEquals((5L..20L).toList(), EngineDiagnostics.mergeCrashTimes((1L..10L).toList(), (11L..20L).toList()))
    }

    @Test fun `native crash signals, not kills, count toward compatibility mode`() {
        val signaled = android.app.ApplicationExitInfo.REASON_SIGNALED
        assertEquals(listOf(true, true, true, false, false), listOf(11, 7, 4, 9, 15).map { EngineDiagnostics.isNativeCrash(signaled, it) })
        assertEquals(true, EngineDiagnostics.isNativeCrash(android.app.ApplicationExitInfo.REASON_CRASH_NATIVE, 0))
    }
}
