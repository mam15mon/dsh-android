package io.github.mam15mon.dsh.core.session

import io.github.mam15mon.dsh.core.engine.RpcJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class ReasoningTranslatorTest {
    private val zh = Locale.forLanguageTag("zh-CN")
    private val en = Locale.ENGLISH
    private val ru = Locale.forLanguageTag("ru")

    @Test fun sameScriptAsTheUiHidesTheAction() {
        val chinese = "用户想读取 config.json，我先调用 read 工具，然后用 grep 搜索 TODO。"
        val english = "The user wants me to read the file first. Then I'll call grep."
        val russian = "Пользователь хочет, чтобы я сначала прочитал файл."
        assertFalse("Chinese reasoning with identifiers, zh UI", ReasoningTranslator.needsTranslation(chinese, zh))
        assertTrue(ReasoningTranslator.needsTranslation(english, zh))
        assertTrue(ReasoningTranslator.needsTranslation(chinese, en))
        assertFalse(ReasoningTranslator.needsTranslation(english, en))
        assertTrue(ReasoningTranslator.needsTranslation(english, ru))
        assertFalse(ReasoningTranslator.needsTranslation(russian, ru))
        assertTrue(ReasoningTranslator.needsTranslation(russian, en))
        assertTrue(ReasoningTranslator.needsTranslation("The setting is called 自动化 in the app; I should open it and check the rules.", zh))
        assertTrue(ReasoningTranslator.needsTranslation(english, Locale.FRENCH))
        assertFalse(ReasoningTranslator.needsTranslation("123 + 456 = ?", en))
    }

    @Test fun targetTags() {
        assertEquals("zh-Hans", ReasoningTranslator.targetTag(Locale.forLanguageTag("zh-Hans-CN")))
        assertEquals("zh-Hans", ReasoningTranslator.targetTag(zh))
        assertEquals("zh-Hant", ReasoningTranslator.targetTag(Locale.forLanguageTag("zh-TW")))
        assertEquals("zh-Hant", ReasoningTranslator.targetTag(Locale.forLanguageTag("zh-Hant-HK")))
        assertEquals("ru", ReasoningTranslator.targetTag(Locale.forLanguageTag("ru-RU")))
        assertEquals("en", ReasoningTranslator.targetTag(Locale.US))
    }

    @Test fun answersAndErrorCodes() {
        val ok = RpcJson.parseToJsonElement("""{"text":"你好","provider":"bing"}""")
        assertEquals(ReasoningTranslator.State.Done("你好"), ReasoningTranslator.parse(ok))
        val err = { code: String -> buildJsonObject { putJsonObject("error") { put("code", code); put("message", "m") } } }
        assertEquals(ReasoningTranslator.State.Failed(ReasoningTranslator.Failure.Unreachable, "m"), ReasoningTranslator.parse(err("TRANSLATION_TIMEOUT")))
        assertEquals(ReasoningTranslator.Failure.Unreachable, (ReasoningTranslator.parse(err("TRANSLATION_HTTP_ERROR")) as ReasoningTranslator.State.Failed).reason)
        assertEquals(ReasoningTranslator.Failure.BadResponse, (ReasoningTranslator.parse(err("TRANSLATION_INVALID_RESPONSE")) as ReasoningTranslator.State.Failed).reason)
        assertEquals(ReasoningTranslator.Failure.Other, (ReasoningTranslator.parse(err("TRANSLATION_TEXT_LIMIT")) as ReasoningTranslator.State.Failed).reason)
    }
}
