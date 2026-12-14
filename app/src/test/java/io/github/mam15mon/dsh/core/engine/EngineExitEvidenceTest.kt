package io.github.mam15mon.dsh.core.engine

import io.github.mam15mon.dsh.core.diagnostics.DiagnosticsReport
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class EngineExitEvidenceTest {
    @get:Rule val files = TemporaryFolder()
    private val logs by lazy { files.newFolder("logs") }
    private val android by lazy { files.newFolder("dsh-home", "android") }
    private val log get() = File(logs, "engine.log")
    private val crash get() = File(android, "last-crash.json")
    private val at = 1797265332061L
    private val header = "2026-12-14 16:22:12  SIGNALED (signal 9)"
    private val memory = "pid=4321 importance=100 pss=12500kB rss=23000kB"

    private fun exit(time: Long = at + 200, second: String = memory) {
        File(logs, "exit-$time.txt").writeText("$header — private description\n$second\n\nError: private stack\n$memory\n")
    }

    private fun summary() = EngineDiagnostics.exitRecords(logs).first().summary
    private fun errors() = DiagnosticsReport.errorLines(EngineDiagnostics.logTail(logs, 20_000))

    @Test fun hostAndJsEvidenceSurviveWithoutStderrOrJniReturn() {
        exit()
        crash.writeText("""{"origin":"uncaughtException","message":"write EPIPE","stack":"Error: private stack","at":$at,"code":1}""")
        assertNull(EngineDiagnostics.logTail(logs, 20_000))
        assertEquals(":engine host $header $memory · JS uncaughtException write EPIPE at=$at code=1", summary())
        assertTrue(crash.readText().contains("private stack"))
    }

    @Test fun onlyFixedFieldsAreCopied() {
        exit(second = "$memory private")
        crash.writeText("""{"origin":"unhandledRejection","at":$at,"code":2,"message":"private write EPIPE","stack":"Error: write EPIPE"}""")
        assertEquals(":engine host $header · JS unhandledRejection at=$at code=2", summary())
        for (invalid in listOf(
            "{", """{"origin":"private","at":$at,"code":1}""",
            """{"origin":"uncaughtException","at":$at,"code":"private"}""",
            """{"origin":"uncaughtException","at":$at,"code":0}""",
        )) {
            crash.writeText(invalid)
            assertEquals(":engine host $header", summary())
        }
    }

    @Test fun neverAttachAnotherRunsCrashEvenWhenTheFileWasJustRewritten() {
        exit()
        fun record(time: Long, handled: Boolean = false) {
            crash.writeText("""{"origin":"uncaughtException","message":"write EPIPE","at":$time,"code":1,"handled":$handled}""")
        }
        val host = ":engine host $header $memory"
        record(at - 60_000)
        assertEquals(host, summary())
        record(at + 201)
        assertEquals(host, summary())
        record(at, handled = true)
        assertEquals(host, summary())
        val journal = File(android, "boot-journal.json")
        journal.writeText("""{"boots":[{"at":${at - 500}},{"at":${at + 100}}]}""")
        assertEquals(host, summary())
        journal.writeText("""{"boots":[{"at":${at - 500}},{"at":${at + 500}}]}""")
        assertTrue(summary().contains("write EPIPE"))
        exit(at + 50)
        assertEquals(host, summary())
    }

    @Test fun abnormalReturnsAndRootClosureReachCopyAfterRotation() {
        assertTrue(errors().isEmpty())
        EngineDiagnostics.recordNodeExit(log, root = false, code = 0)
        assertFalse(log.exists())
        log.writeText("partial stderr")
        EngineDiagnostics.recordNodeExit(log, root = false, code = -1)
        assertTrue(errors().single().matches(Regex("""\[engine] error at=\d{13} App Node returned code=-1""")))
        log.writeText("Error: private previous stderr\n[engine] error at=123 Root connection died private")
        EngineDiagnostics.recordNodeExit(log, root = true, code = 1)
        EngineDiagnostics.recordRootClosed(log)
        assertTrue(log.renameTo(File(logs, "engine.log.1")))
        log.writeText("Error: new run\n".repeat(2000))
        val previous = errors().takeLast(2)
        assertTrue(previous.first().matches(Regex("""previous run \[engine] error at=\d{13} Root Node returned code=1""")))
        assertTrue(previous.last().matches(Regex("""previous run \[engine] event at=\d{13} Root connection closed""")))
        assertFalse(errors().any { "private" in it })
        EngineDiagnostics.recordNodeExit(log, root = false, code = 2)
        assertTrue(errors().last().endsWith("App Node returned code=2"))
        assertFalse(errors().any { "Root" in it })
    }

    @Test fun failedDiagnosticWritesDoNotThrow() {
        log.mkdir()
        EngineDiagnostics.recordNodeExit(log, root = true, code = 1)
        EngineDiagnostics.recordRootClosed(log)
        assertTrue(errors().isEmpty())
        assertTrue(EngineDiagnostics.exitRecords(logs).isEmpty())
    }

    @Test fun truncatedFatalObjectsNeverCopyInnerTextEvenAfterAppendingPreviousEvents() {
        val header = "dsh: fatal load failure: Error: private context\n"
        val body = "\nError: private prompt\n    at Error.private\nUnhandled private text"
        fun fatal(size: Int) = header.padEnd(size - body.length, 'x') + body
        log.writeText(fatal(21_000))
        assertTrue(errors().isEmpty())
        EngineDiagnostics.recordRootClosed(File(logs, "engine.log.1"))
        log.writeText(fatal(19_978))
        val tail = EngineDiagnostics.logTail(logs, 20_000)!!
        assertFalse(tail.contains("dsh: fatal"))
        assertTrue(tail.contains("Error: private prompt"))
        assertTrue(DiagnosticsReport.errorLines(tail).single().startsWith("previous run [engine] event at="))
    }

    @Test fun previousRootEventsStayLabelledWhenCurrentAppLogIsMissingEmptyOrUnreadable() {
        val previous = File(logs, "engine.log.1")
        previous.writeText("Error: ECONNREFUSED private text")
        EngineDiagnostics.recordNodeExit(previous, root = true, code = 1)
        val expected = "previous run " + previous.readLines().last()
        assertEquals(listOf(expected), errors())
        log.createNewFile()
        assertEquals(listOf(expected), errors())
        log.delete()
        assertTrue(log.mkdir())
        assertEquals(listOf(expected), errors())
        assertNull(EngineDiagnostics.logTail(logs, expected.length - 1))
    }

    @Test fun normalRootExitAndEarlyConnectionClosureAreNotErrors() {
        EngineDiagnostics.recordNodeExit(log, root = true, code = 0)
        assertTrue(errors().isEmpty())
        // SDK shutdown may close the connection before Binder stop clears the log reference.
        EngineDiagnostics.recordRootClosed(log)
        val event = errors().single()
        assertTrue(event.matches(Regex("""\[engine] event at=\d{13} Root connection closed""")))
        assertTrue(DiagnosticsReport.errorLines("[engine] error at=$at Root connection died").isEmpty())
    }
}
