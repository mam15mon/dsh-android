package io.github.mam15mon.dsh.core.engine

import android.app.Application
import android.os.Bundle
import io.github.mam15mon.dsh.core.data.Settings
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@Suppress("DEPRECATION") @SQLiteMode(SQLiteMode.Mode.LEGACY)
class EngineRuntimeEnvTest {
    @Test fun `app and Root start with engine-only flags without changing child NODE_OPTIONS`() {
        val extra = Settings(engineCompat = true, engineNodeOptions = "--max-old-space-size=1024").engineExtraNodeOptions
        for (identity in listOf("app", "root")) {
            val env = Bundle().apply {
                putString("DSH_ENGINE_IDENTITY", identity)
                putString("NODE_OPTIONS", "--max-old-space-size=768")
                putString(EngineRuntimeEnv.EXTRA_OPTIONS_ENV, extra)
            }
            val child = EngineRuntimeEnv.childEnvironment(env)
            assertEquals(identity, child["DSH_ENGINE_IDENTITY"])
            assertEquals(false, EngineRuntimeEnv.EXTRA_OPTIONS_ENV in child)
            assertEquals("--max-old-space-size=768 --network-family-autoselection-attempt-timeout=1500", child["NODE_OPTIONS"])
            child.forEach { (key, value) -> env.putString(key, value) }
            val argv = EngineRuntimeEnv.nodeArgv(File("engine"), env)
            assertEquals(EngineRuntimeEnv.NODE_ARGV + "--max-old-space-size=1024" +
                EngineRuntimeEnv.RUNTIME_NODE_OPTIONS + EngineRuntimeEnv.COMPAT_OPTIONS, argv)
            assertEquals(child["NODE_OPTIONS"], env.getString("NODE_OPTIONS"))
        }
    }
}
