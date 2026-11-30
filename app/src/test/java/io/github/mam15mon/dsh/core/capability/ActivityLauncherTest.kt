package io.github.mam15mon.dsh.core.capability

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class ActivityLauncherTest {

    @Test fun `buildShellCommand uses explicit flags for package launcher intent`() {
        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            setPackage("com.alibaba.android.rimet")
            component = ComponentName("com.alibaba.android.rimet", "com.alibaba.android.rimet.biz.LaunchHomeActivity")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val cmd = ActivityLauncher.buildShellCommand(intent, displayId = 2)
        assertEquals(
            "am start -W --display 2 -a 'android.intent.action.MAIN' -c 'android.intent.category.LAUNCHER' -f 0x10000000 -n 'com.alibaba.android.rimet/com.alibaba.android.rimet.biz.LaunchHomeActivity'",
            cmd,
        )
        assertFalse(cmd.contains("intent:#Intent"))
    }

    @Test fun `buildShellCommand uses explicit -n for activity-only intent without display`() {
        val intent = Intent().apply {
            component = ComponentName("com.alibaba.android.rimet", "com.alibaba.android.rimet.biz.LaunchHomeActivity")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val cmd = ActivityLauncher.buildShellCommand(intent, displayId = null)
        assertEquals(
            "am start -W -f 0x10000000 -n 'com.alibaba.android.rimet/com.alibaba.android.rimet.biz.LaunchHomeActivity'",
            cmd,
        )
    }

    @Test fun `buildShellCommand keeps intent URI and --eial for data or extras intents`() {
        val link = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val linkCmd = ActivityLauncher.buildShellCommand(link, displayId = 3)
        assertTrue(linkCmd.startsWith("am start -W --display 3 'intent://example.com#Intent;"))

        val alarm = Intent("android.intent.action.SET_ALARM").apply {
            putExtra("android.intent.extra.alarm.HOUR", 8)
            putIntegerArrayListExtra("android.intent.extra.alarm.DAYS", arrayListOf(2, 3, 4))
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val alarmCmd = ActivityLauncher.buildShellCommand(alarm, displayId = null)
        assertTrue(alarmCmd.contains("--eial 'android.intent.extra.alarm.DAYS' 2,3,4"))
        assertTrue(alarmCmd.contains("intent:#Intent;"))
    }

    @Test fun `isChooserPackage identifies system resolvers`() {
        assertTrue(ActivityLauncher.isChooserPackage("android"))
        assertTrue(ActivityLauncher.isChooserPackage("com.android.intentresolver"))
        assertTrue(ActivityLauncher.isChooserPackage("com.hihonor.intentresolver"))
        assertTrue(ActivityLauncher.isChooserPackage("com.huawei.android.chooser"))
        assertFalse(ActivityLauncher.isChooserPackage("com.alibaba.android.rimet"))
        assertFalse(ActivityLauncher.isChooserPackage(null))
        assertFalse(ActivityLauncher.isChooserPackage(""))
    }

    @Test fun `notInFrontNote gives chooser-specific and explicit-activity recovery hints`() {
        val chooserAgent = ActivityLauncher.notInFrontNote("com.alibaba.android.rimet", "android", onAgentScreen = true)
        assertTrue(chooserAgent.contains("system chooser"))
        assertTrue(chooserAgent.contains("closing the chooser cancels the launch"))
        assertTrue(chooserAgent.contains("app_info"))
        assertTrue(chooserAgent.contains("screen: \"main\""))

        val chooserMain = ActivityLauncher.notInFrontNote("com.alibaba.android.rimet", "com.android.intentresolver", onAgentScreen = false)
        assertTrue(chooserMain.contains("system chooser"))
        assertFalse(chooserMain.contains("screen: \"main\""))

        val stuckAgent = ActivityLauncher.notInFrontNote("com.alibaba.android.rimet", "com.hihonor.launcher", onAgentScreen = true)
        assertTrue(stuckAgent.contains("current: com.hihonor.launcher"))
        assertTrue(stuckAgent.contains("app_info"))
        assertTrue(stuckAgent.contains("screen: \"main\""))
    }
}
