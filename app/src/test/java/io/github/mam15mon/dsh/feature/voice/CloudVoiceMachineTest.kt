package io.github.mam15mon.dsh.feature.voice

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

class CloudVoiceMachineTest {
    @Test fun keepsSavedProviderKeysAndRejectsUnknownProviders() {
        assertEquals("doubao-key", CloudVoiceConfigStore.decodeKey(
            """{"provider":"Doubao","endpoint":"wss://openspeech.bytedance.com/api/v3/sauc/bigmodel_async","model":"volc.seedasr.sauc.duration","key":"doubao-key"}"""
        ))
        assertEquals("doubao-key", CloudVoiceConfigStore.decodeKey("""{"provider":"Doubao","key":"doubao-key"}"""))
        val stored = """{"provider":"MiMo","keys":{"Doubao":"doubao-key","MiMo":"mimo-key"}}"""
        assertEquals("doubao-key", CloudVoiceConfigStore.decodeKey(stored, VoiceRecognitionMode.Doubao))
        assertEquals("mimo-key", CloudVoiceConfigStore.decodeKey(stored, VoiceRecognitionMode.MiMo))
        assertEquals("mimo-key", CloudVoiceConfigStore.decodeKey("""{"provider":"MiMo","key":"mimo-key"}""", VoiceRecognitionMode.MiMo))
        assertNull(CloudVoiceConfigStore.decodeKey("""{"provider":"Custom","key":"custom-key"}"""))
        assertNull(CloudVoiceConfigStore.decodeKey("""{"key":"old-key"}"""))
        assertNull(CloudVoiceConfigStore.decodeKey("""{"provider":"Doubao","key":null}"""))
        assertNull(CloudVoiceConfigStore.decodeKey("""{"provider":"MiMo","key":""}""", VoiceRecognitionMode.MiMo))
        assertNull(CloudVoiceConfigStore.decodeKey("""{"provider":"System","key":"key"}""", VoiceRecognitionMode.System))
        assertNull(CloudVoiceConfigStore.decodeKey(stored, VoiceRecognitionMode.System))
        assertNull(CloudVoiceConfigStore.validateKey(""))
    }

    @Test fun encodesMiMoWavHeaderAndPcm() {
        val pcm = byteArrayOf(1, 2, 3, 4)
        val wav = MiMoVoiceService.encodeWav(pcm)
        val header = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", wav.copyOfRange(0, 4).decodeToString())
        assertEquals(36 + pcm.size, header.getInt(4))
        assertEquals("WAVEfmt ", wav.copyOfRange(8, 16).decodeToString())
        assertEquals(16000, header.getInt(24))
        assertEquals("data", wav.copyOfRange(36, 40).decodeToString())
        assertEquals(pcm.size, header.getInt(40))
        assertArrayEquals(pcm, wav.copyOfRange(44, wav.size))
    }

    @Test fun buildsMiMoRequestJson() {
        for (stream in listOf(true, false)) {
            val request = Json.parseToJsonElement(MiMoVoiceService.buildRequestJson("AQID", "zh", stream)).jsonObject
            val audio = request.getValue("messages").jsonArray[0].jsonObject
                .getValue("content").jsonArray[0].jsonObject
            assertEquals("mimo-v2.5-asr", request.getValue("model").jsonPrimitive.content)
            assertEquals("input_audio", audio.getValue("type").jsonPrimitive.content)
            assertEquals("data:audio/wav;base64,AQID", audio.getValue("input_audio").jsonObject.getValue("data").jsonPrimitive.content)
            assertEquals("zh", request.getValue("asr_options").jsonObject.getValue("language").jsonPrimitive.content)
            assertEquals(stream.toString(), request.getValue("stream").jsonPrimitive.content)
        }
    }

    @Test fun parsesMiMoSseDeltas() {
        assertEquals("你好", MiMoVoiceService.parseSseDelta("""data: {"choices":[{"delta":{"content":"你好"}}]}"""))
        assertEquals("世界", MiMoVoiceService.parseSseDelta("""data: {"choices":[{"message":{"content":"世界"}}]}"""))
        assertNull(MiMoVoiceService.parseSseDelta("data: [DONE]"))
        assertNull(MiMoVoiceService.parseSseDelta(""))
        assertNull(MiMoVoiceService.parseSseDelta(": comment"))
    }

    @Test fun buildsDoubaoInitAndAudioFrames() {
        fun payload(frame: ByteArray, header: ByteArray, sequence: Int): ByteArray {
            assertArrayEquals(header, frame.copyOf(4))
            val fields = ByteBuffer.wrap(frame).apply { position(4) }
            assertEquals(sequence, fields.int)
            assertEquals(frame.size - 12, fields.int)
            return GZIPInputStream(frame.inputStream(12, frame.size - 12)).use { it.readBytes() }
        }
        val init = payload(DoubaoVoiceService.initFrame().toByteArray(), byteArrayOf(0x11, 0x11, 0x11, 0), 1)
        val request = Json.parseToJsonElement(init.decodeToString()).jsonObject
        assertEquals("""{"format":"pcm","codec":"raw","rate":16000,"bits":16,"channel":1}""", request["audio"].toString())
        assertEquals("""{"model_name":"bigmodel","enable_nonstream":true,"show_utterances":true,"end_window_size":1500}""", request["request"].toString())
        val pcm = byteArrayOf(1, 2, 3, 4)
        assertArrayEquals(pcm, payload(DoubaoVoiceService.audioFrame(pcm, 2).toByteArray(), byteArrayOf(0x11, 0x21, 0x11, 0), 2))
        assertArrayEquals(pcm, payload(DoubaoVoiceService.audioFrame(pcm, -3).toByteArray(), byteArrayOf(0x11, 0x23, 0x11, 0), -3))
    }

    @Test fun parsesDoubaoPartialAndFinalRepliesAndRejectsTruncatedFrames() {
        fun reply(last: Boolean, json: String): ByteArray {
            val payload = ByteArrayOutputStream().apply {
                GZIPOutputStream(this).use { it.write(json.toByteArray()) }
            }.toByteArray()
            return ByteBuffer.allocate(12 + payload.size)
                .put(byteArrayOf(0x11, if (last) 0x93.toByte() else 0x91.toByte(), 0x11, 0))
                .putInt(if (last) -2 else 1).putInt(payload.size).put(payload).array()
        }
        val partial = reply(false, """{"result":{"text":"打开 Git"}}""")
        val final = reply(true, """{"result":{"text":"打开 GitHub"}}""")
        assertEquals(DoubaoVoiceService.Reply("打开 Git", false), DoubaoVoiceService.parseResponse(partial))
        val talking = reply(false, """{"result":{"text":"打开 GitHub 看一下","utterances":[{"definite":true},{"definite":false}]}}""")
        assertFalse(DoubaoVoiceService.parseResponse(talking).speechEnded)
        val confirmed = reply(false, """{"result":{"text":"打开 GitHub","utterances":[{"definite":true}]}}""")
        assertEquals(DoubaoVoiceService.Reply("打开 GitHub", false, speechEnded = true), DoubaoVoiceService.parseResponse(confirmed))
        assertEquals(DoubaoVoiceService.Reply("打开 GitHub", true), DoubaoVoiceService.parseResponse(final))
        assertEquals(DoubaoVoiceService.Reply(null, false), DoubaoVoiceService.parseResponse(reply(false, "{}")))
        val emptyFinal = ByteBuffer.allocate(16)
            .put(byteArrayOf(0x11, 0x97.toByte(), 0x11, 0)).putInt(-2).putInt(0).putInt(0).array()
        assertEquals(DoubaoVoiceService.Reply(null, true), DoubaoVoiceService.parseResponse(emptyFinal))
        assertEquals(VoiceError.CloudService, assertThrows(CloudVoiceException::class.java) {
            DoubaoVoiceService.parseResponse(final.copyOf(final.size - 1))
        }.reason)
        val error = ByteBuffer.allocate(12)
            .put(byteArrayOf(0x11, 0xf0.toByte(), 0x10, 0)).putInt(45000002).putInt(0).array()
        assertEquals(VoiceError.NoMatch, assertThrows(CloudVoiceException::class.java) {
            DoubaoVoiceService.parseResponse(error)
        }.reason)
    }

    @Test fun cancellationDuringUploadDropsLateResults() {
        val machine = VoiceMachine()
        machine.on(VoiceEvent.Start)
        machine.on(VoiceEvent.Transcribe)
        assertEquals(VoiceState.Transcribing, machine.state)
        assertEquals(VoiceEffect.Release, machine.on(VoiceEvent.Cancel))
        assertNull(machine.on(VoiceEvent.Final("late text")))
        assertEquals(VoiceState.Idle, machine.state)
    }

    @Test fun cloudResultStartsTheSendCountdownWithTheCompleteText() {
        val machine = VoiceMachine()
        machine.on(VoiceEvent.Start)
        machine.on(VoiceEvent.Transcribe)
        assertEquals(VoiceEffect.Release, machine.on(VoiceEvent.Final("  GitHub 上的 PR  ")))
        assertEquals("GitHub 上的 PR", (machine.state as VoiceState.Countdown).text)
    }
}
