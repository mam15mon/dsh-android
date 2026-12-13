package io.github.mam15mon.dsh.feature.conversation

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.IntentFilter
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Looper
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.platform.LocalView
import io.github.mam15mon.dsh.core.data.Effort
import io.github.mam15mon.dsh.core.extensions.PluginCommand
import io.github.mam15mon.dsh.core.model.PermissionPreset
import io.github.mam15mon.dsh.core.provider.ModelChoice
import io.github.mam15mon.dsh.core.session.PluginQuery
import io.github.mam15mon.dsh.feature.voice.CloudVoiceConfigStore
import io.github.mam15mon.dsh.feature.voice.VoiceInput
import io.github.mam15mon.dsh.feature.voice.VoiceMachine
import io.github.mam15mon.dsh.feature.voice.VoiceRecognitionMode
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowSpeechRecognizer
import java.time.Duration

/**
 * #100: "/" opens the command list while the keyboard keeps typing into the same editor. The list is part of
 * the composer, not a popup: a popup took the keyboard's key taps (switching 符号 → 字母) as taps outside it,
 * closed, cleared the "/" and dropped the keyboard.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class ComposerImeTest {
    private fun speech(text: String) = Bundle().apply {
        putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text))
    }

    private fun dictate(state: ComposerState, send: () -> Unit, beforeTimeout: (ShadowSpeechRecognizer) -> Unit) {
        val app = RuntimeEnvironment.getApplication()
        CloudVoiceConfigStore.writeMode(app, VoiceRecognitionMode.System)
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val service = ComponentName("test.voice", "test.voice.Recognizer")
        shadowOf(app.packageManager).apply {
            addServiceIfNotPresent(service)
            addIntentFilterForService(service, IntentFilter(RecognitionService.SERVICE_INTERFACE))
        }
        val scope = MainScope()
        val voice = VoiceInput(app, state, scope)
        voice.onSend = send
        try {
            voice.start()
            ShadowLooper.idleMainLooper()
            beforeTimeout(shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer()))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(VoiceMachine.COUNTDOWN_MS + 100))
        } finally {
            voice.cancel()
            scope.cancel()
        }
    }

    @Test fun selectedVoiceCommandKeepsChineseArgumentsAndImageOutOfPrompts() {
        val command = PluginCommand("once", hint = "value")
        for (remove in listOf(false, true)) {
            val state = ComposerState()
            state.pickCommand(command)
            state.images += ImageAttachment("image/png", "AQID", Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888))
            var commands = listOf(command)
            val requests = mutableListOf<JsonObject>()
            val titles = mutableListOf<String>()
            dictate(state, send = {
                val picked = checkNotNull(state.pickedCommand) { "Voice draft would become a prompt" }
                if (PluginQuery.stillListed(picked, state.text, commands)) {
                    val query = PluginQuery(state.text)
                    titles += query.label
                    requests += query.params("s", state.images.map { it.mime to it.base64 })
                }
            }) { recognizer ->
                recognizer.triggerOnPartialResults(speech("订单"))
                assertEquals("/once 订单", state.text)
                assertEquals("once", state.pickedCommand)
                assertEquals("", state.savedText)
                recognizer.triggerOnResults(speech("订单备注"))
                assertEquals("/once 订单备注", state.text)
                assertEquals("once", state.pickedCommand)
                assertEquals("", state.savedText)
                if (remove) commands = emptyList()
            }
            if (remove) {
                assertTrue(requests.isEmpty())
                assertTrue(titles.isEmpty())
            } else {
                assertEquals(listOf("/once"), titles)
                val request = requests.single()
                assertEquals(JsonPrimitive(true), request["commandOnly"])
                val blocks = request.getValue("contentBlocks").jsonArray
                assertEquals(JsonPrimitive("/once 订单备注"), blocks.first().jsonObject["text"])
                assertEquals(JsonPrimitive("AQID"), blocks.last().jsonObject["data"])
            }
        }
    }

    @Test fun lateVoiceResultsAndCountdownCannotReplaceOrSendAnotherDraft() {
        val state = ComposerState()
        var sends = 0
        state.pickCommand(PluginCommand("once"))
        dictate(state, send = { sends++ }) { recognizer ->
            recognizer.triggerOnPartialResults(speech("订单"))
            state.text = "另一条消息"
            recognizer.triggerOnResults(speech("订单备注"))
        }
        assertEquals("另一条消息", state.text)
        state.pickCommand(PluginCommand("once"))
        dictate(state, send = { sends++ }) { recognizer ->
            recognizer.triggerOnResults(speech("订单备注"))
            assertEquals("/once 订单备注", state.text)
            state.text = "/once 其他参数"
        }
        assertEquals("/once 其他参数", state.text)
        state.pickCommand(PluginCommand("once"))
        dictate(state, send = { sends++ }) { recognizer ->
            recognizer.triggerOnResults(speech("订单备注"))
            state.clear()
            state.text = "/once 订单备注"
        }
        assertEquals(null, state.pickedCommand)
        state.pickCommand(PluginCommand("once"))
        dictate(state, send = { sends++ }) { recognizer ->
            recognizer.triggerOnResults(speech("订单备注"))
            state.files += FileAttachment("other", "/other", 1)
        }
        assertEquals(0, sends)
    }

    @Test fun commandArgumentsStayInMemoryAndChangingTheFirstWordClearsTheBinding() {
        val state = ComposerState()
        state.pickCommand(PluginCommand("once", hint = "value"))
        state.text = "/once private"
        assertEquals("once", state.pickedCommand)
        assertEquals("", state.savedText)
        state.text = "/different private"
        state.text = "/once ordinary"
        assertEquals(null, state.pickedCommand)
        assertEquals(state.text, state.savedText)
        state.pickCommand(PluginCommand("once"))
        state.clear()
        assertEquals(null, state.pickedCommand)
    }

    @Test fun `the slash list keeps the editor, its input connection and the keyboard`() {
        val state = ComposerState()
        var view: View? = null
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent {
            view = LocalView.current
            Composer(state, running = false, preset = PermissionPreset.Ask, onPreset = {}, model = ModelChoice(null, Models.first().first),
                providers = emptyList(), pluginCommands = listOf(PluginCommand("rewind", hint = "n")), effort = Effort.High, onModel = { _, _ -> }, onEffort = {}, contextTokens = 0,
                onSend = {}, onStop = {}, actions = ComposerActions(onNewSession = {}, onAutomation = {}))
        }
        idle()
        state.focusRequest++ // focus the editor, keyboard up
        idle()
        val host = view!!
        assertTrue(host.hasFocus())
        // The keyboard's connection; a restarted input session (the field replaced, refocused) would orphan it.
        val ic: InputConnection = host.onCreateInputConnection(EditorInfo())!!

        ic.commitText("/", 1)
        idle()
        assertEquals("/", state.text)
        assertEquals("", SlashCommands.query(state.text)) // the full command list is up

        // Gboard / Simple Keyboard switching layouts: it settles any composition and re-reads around the caret.
        ic.beginBatchEdit(); ic.finishComposingText(); ic.endBatchEdit()
        ic.getTextBeforeCursor(64, 0); ic.getExtractedText(android.view.inputmethod.ExtractedTextRequest(), 0)
        ic.setComposingRegion(0, 1); ic.finishComposingText()
        idle()
        assertEquals("/", state.text)
        assertTrue(host.hasFocus())
        assertNotNull(host.onCreateInputConnection(EditorInfo()))

        // Typing on: the same connection still edits the draft; the list filters and then gives way to plain text.
        ic.setComposingText("rew", 1); ic.finishComposingText()
        idle()
        assertEquals("/rew", state.text)
        ic.commitText("ind", 1)
        idle()
        assertEquals("/rewind", state.text)
        assertTrue(host.hasFocus())

        state.pickCommand(PluginCommand("rewind", hint = "n"))
        idle()
        assertEquals("/rewind ", state.text)
        assertEquals(state.text.length, state.editor.selection.start)
        assertTrue(host.hasFocus())
        host.onCreateInputConnection(EditorInfo())!!.commitText("2", 1)
        idle()
        assertEquals("/rewind 2", state.text)
        state.pickCommand(PluginCommand("status"))
        assertEquals("/status", state.text)
    }

    private fun idle() = repeat(3) { ShadowLooper.idleMainLooper(); Thread.sleep(20) }
}
