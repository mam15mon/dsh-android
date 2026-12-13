package io.github.mam15mon.dsh.core.session

import io.github.mam15mon.dsh.core.engine.RpcJson
import io.github.mam15mon.dsh.core.engine.nextEngineGeneration
import io.github.mam15mon.dsh.core.extensions.PluginCommand
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** #100: a plugin's "/" commands in the conversation, and what a rewind takes back from it. */
class PluginCommandProjectionTest {
    @Test fun firstFailedStartupDoesNotRetireTheSuccessfulRetry() {
        val failed = nextEngineGeneration(current = 0, retired = 0)
        val ready = nextEngineGeneration(current = 0, retired = failed)
        assertEquals(1, failed)
        assertEquals(2, ready)
        assertEquals(3, nextEngineGeneration(current = ready, retired = failed))
        val live = SessionLive("s").withLogged(run(1, "c", "echo", ""))
        assertEquals(setOf("c"), live.activeCommandIds)
        assertEquals(emptySet<String>(), live.withLogged(done(2, "c", "success", "ok")).activeCommandIds)
    }

    @Test fun consecutiveRewindsResolveBothEndpointsInTheReplacedSurface() {
        fun rewind(seq: Long, from: Long, to: Long) = ev(seq, "user/message",
            """{"content":[],"$SURFACE_OP_KEY":{"op":"replace","startSeq":$from,"endSeq":$to}}""")
        val events = turn(0, 1, "first") + turn(5, 2, "second") + turn(10, 3, "third") + rewind(15, 7, 8)
        for ((marker, kept) in listOf(rewind(16, 2, 15) to "third", rewind(16, 15, 13) to "first")) {
            val c = Projector.conversation(events + marker, false)
            assertEquals(kept, c.turns.single().user?.text)
            assertEquals(330L, c.usage.total)
        }
    }

    @Test fun selectedCommandRemovedBeforeSendCannotDispatchItsDraftOrAttachments() {
        val picked = PluginCommand("once")
        val text = "/once private"
        assertEquals(true, PluginQuery.stillListed(picked.name, text, listOf(picked)))
        assertEquals(false, PluginQuery.stillListed(picked.name, text, emptyList()))
        assertEquals(false, PluginQuery.stillListed(picked.name, "/other private", listOf(picked)))
        val query = PluginQuery(text)
        assertEquals("/once", query.label)
        assertEquals("""{"line":"/once"}""", query.failure().toString())
        assertNull(query.failure().s("retryText"))
    }

    private fun ev(seq: Long, type: String, json: String, time: Long = seq * 1000) =
        LoggedEvent(seq, type, time, RpcJson.parseToJsonElement(json) as JsonObject)

    /** One prompt and its reply, as dsh logs them (inbox entry, turn, message, reply, end). */
    private fun turn(first: Long, n: Int, text: String) = listOf(
        ev(first, "agent/inbox/spliced", """{"target":"next-turn","inserted":[{"id":"m$n"}]}"""),
        ev(first + 1, "turn/start", """{"turn":$n}"""),
        ev(first + 2, "user/message", """{"id":"m$n","source":{"kind":"user"},"content":[{"type":"text","text":"$text"}]}"""),
        ev(first + 3, "assistant/message", """{"message":{"content":[{"type":"text","text":"reply $n"}]},"usage":{"inputTokens":100,"outputTokens":10}}"""),
        ev(first + 4, "turn/end", """{"turn":$n,"reason":{"kind":"completed"}}"""),
    )

    private fun run(seq: Long, id: String, name: String, args: String) =
        ev(seq, "command/run", """{"commandId":"$id","name":"$name","args":"$args","source":{"kind":"user"}}""")
    private fun done(seq: Long, id: String, kind: String, text: String) =
        ev(seq, "command/done", """{"commandId":"$id","kind":"$kind","text":"$text"}""")

    @Test fun `the command line and its answer are an entry of their own`() {
        val events = turn(0, 1, "hello") + run(5, "cmd-1", "rewind", "") + done(6, "cmd-1", "success", "1. hello")
        val conv = Projector.conversation(events, running = false)
        assertEquals(2, conv.turns.size)
        val cmd = conv.turns[1]
        assertEquals("/rewind", cmd.user?.text)
        assertNull("not a message of the conversation: no edit / retry / fork", cmd.user?.messageId)
        assertEquals(Block.Command("c5", "cmd-1", CommandState.Done, "1. hello"), cmd.command)
    }

    @Test fun `a command still running, a failed one, and one the engine never ran`() {
        val events = listOf(run(0, "a", "echo", " hi"), done(1, "a", "error", "nope"), run(2, "b", "slow", ""),
            ev(-5, "app/command", """{"line":"/echo x","error":"engine failed to start"}"""))
        val turns = Projector.conversation(events, running = false).turns
        assertEquals(listOf("/echo hi", "/slow", "/echo x"), turns.map { it.user?.text })
        assertEquals(listOf(CommandState.Failed, CommandState.Running, CommandState.Failed), turns.map { it.command?.state })
        assertEquals("engine failed to start", turns[2].command?.text)
    }

    @Test fun `a command sent while a turn runs is listed after that turn`() {
        val events = listOf(
            ev(0, "turn/start", """{"turn":1}"""),
            ev(1, "user/message", """{"id":"m1","source":{"kind":"user"},"content":[{"type":"text","text":"work"}]}"""),
            run(2, "c", "echo", " x"),
            done(3, "c", "success", "x"),
            ev(4, "assistant/message", """{"message":{"content":[{"type":"text","text":"done"}]}}"""),
            ev(5, "turn/end", """{"turn":1,"reason":{"kind":"completed"}}"""),
        )
        val turns = Projector.conversation(events, running = false).turns
        assertEquals(listOf("work", "/echo x"), turns.map { it.user?.text })
        assertEquals("done", turns[0].reply?.text)
        assertEquals(TurnStatus.Completed, turns[0].status)
    }

    @Test fun `a rewind's empty replacement takes its range out of the conversation`() {
        // Two exchanges, then /rewind 1: an empty marker replaces the second prompt through its reply.
        val events = turn(0, 1, "first") + turn(5, 2, "second") + run(10, "r", "rewind", " 1") +
            ev(11, "user/message", """{"id":"rewind-x","source":{"kind":"user"},"content":[],"$SURFACE_OP_KEY":{"op":"replace","startSeq":7,"endSeq":8}}""") +
            done(12, "r", "success", "rewound") + turn(13, 3, "third")
        val conv = Projector.conversation(events, running = false)
        assertEquals(listOf("first", "/rewind 1", "third"), conv.turns.map { it.user?.text })
        assertEquals(CommandState.Done, conv.turns[1].command?.state)
        // What the taken-back reply cost still counts.
        assertEquals(330L, conv.usage.input + conv.usage.output)
    }

    @Test fun `an empty assistant marker removes too, and a compaction (with content) removes nothing`() {
        val marker = ev(10, "assistant/message", """{"message":{"content":[]},"$SURFACE_OP_KEY":{"op":"replace","startSeq":2,"endSeq":8}}""")
        val removed = Projector.conversation(turn(0, 1, "first") + turn(5, 2, "second") + marker, running = false)
        assertEquals(emptyList<String?>(), removed.turns.map { it.user?.text })

        val summary = ev(10, "user/message", """{"source":{"kind":"compaction"},"content":[{"type":"text","text":"summary"}],"$SURFACE_OP_KEY":{"op":"replace","startSeq":2,"endSeq":8}}""")
        val kept = Projector.conversation(turn(0, 1, "first") + turn(5, 2, "second") + summary, running = false)
        assertEquals(listOf("first", "second"), kept.turns.map { it.user?.text })
    }

    @Test fun `rewind of the first exchange preserves later turns tools and todos`() {
        val later = turn(5, 2, "keep").dropLast(1) +
            ev(9, "tool/call", """{"callId":"later","name":"read","arguments":"{}"}""") +
            ev(10, "todo/write", """{"todos":[{"content":"keep","status":"pending"}]}""") +
            ev(11, "turn/end", """{"turn":2,"reason":{"kind":"completed"}}""")
        val marker = ev(12, "user/message", """{"content":[],"$SURFACE_OP_KEY":{"op":"replace","startSeq":2,"endSeq":3}}""")
        val c = Projector.conversation(turn(0, 1, "remove") + later + marker, false)
        assertEquals("keep", c.turns.single().user?.text)
        assertEquals("read", c.tool("later")?.name)
        assertEquals("keep", c.todos?.single()?.content)
    }

    @Test fun `a marker maps each endpoint to its own generation even after a reload`() {
        val log = turn(0, 1, "old") + turn(5, 2, "crashed") +
            ev(12, "user/message", """{"${Surface.ENGINE_SEQ}":9}""") +
            ev(13, "assistant/message", """{"${Surface.ENGINE_SEQ}":10}""")
        val reloaded = log.map { ev(it.seq, it.type, it.data.toString()) }
        fun mapped(start: Long, end: Long) = Surface.mapped(
            RpcJson.parseToJsonElement("""{"op":"replace","startSeq":$start,"endSeq":$end}""") as JsonObject, reloaded)
        assertEquals(2L, mapped(2, 3).l("startSeq"))
        assertEquals(3L, mapped(2, 3).l("endSeq"))
        assertEquals(2L, mapped(2, 10).l("startSeq"))
        assertEquals(13L, mapped(2, 10).l("endSeq"))
        assertEquals(12L, mapped(9, 10).l("startSeq"))
        assertNull(mapped(10, 12).l("endSeq"))
    }

    @Test fun `interleaved commands preserve model progress and only explicit success counts`() {
        val events = turn(0, 1, "work").dropLast(1) + run(4, "a", "slow", "") + run(5, "b", "echo", " input") +
            done(6, "b", "success", "input") + done(7, "a", "unexpected", "unknown")
        val conv = Projector.conversation(events, running = true)
        assertEquals(TurnStatus.Running, conv.lastModelTurn?.status)
        assertEquals(listOf(CommandState.Unknown, CommandState.Done), conv.turns.mapNotNull { it.command?.state })
        assertEquals(7000L, conv.turns[1].endTime)
        assertEquals(6000L, conv.turns[2].endTime)
    }

    @Test fun `a matched command is command only and phone records never copy its arguments`() {
        val q = PluginQuery("/private  secret")
        val params = q.params("s", listOf("image/png" to "img"))
        assertEquals(true, params.b("commandOnly"))
        assertEquals("s", params.s("sessionId"))
        assertEquals("/private  secret", (params.a("contentBlocks")!![0] as JsonObject).s("text"))
        assertEquals("img", (params.a("contentBlocks")!![1] as JsonObject).s("data"))
        assertEquals("/private", q.label)
        assertEquals("""{"line":"/private"}""", q.failure().toString())
        val run = ev(0, "command/run", """{"name":"private","commandId":"c"}""")
        val failed = LoggedEvent(-1, "app/command", 2L, q.failure())
        val turns = Projector.conversation(listOf(run, done(1, "c", "success", "ok"), failed), false).turns
        assertEquals(listOf("/private", "/private"), turns.map { it.user?.text })
    }

    @Test fun `live command ids survive out of order completion and do not restart from history`() {
        val first = run(1, "a", "echo", "")
        val second = run(2, "b", "echo", "")
        val live = SessionLive("s").withLogged(first).withLogged(second)
        assertEquals(setOf("a", "b"), live.activeCommandIds)
        assertEquals(setOf("a"), live.withLogged(done(3, "b", "success", "ok")).activeCommandIds)
        assertEquals(emptySet<String>(), SessionLive("s", events = listOf(first, second)).activeCommandIds)
    }

    @Test fun `commands never take over retry and continue targets`() {
        val base = turn(0, 1, "work").dropLast(1) + run(4, "c", "echo", "") + done(5, "c", "success", "ok")
        val failed = Projector.conversation(base + ev(6, "turn/end", """{"turn":1,"reason":{"kind":"error","error":{"message":"fail"}}}"""), false)
        assertEquals("fail", failed.lastModelTurn?.error?.message)
        val capped = base + ev(6, "turn/end", """{"turn":1,"reason":{"kind":"max-tokens"}}""")
        assertEquals(EndReason.MaxTokens, Projector.conversation(capped, false).lastModelTurn?.endReason)
        val continued = capped + ev(-1, "app/notice", """{"kind":"$USER_CONTINUE"}""") +
            ev(7, "turn/start", """{"turn":2}""") +
            ev(8, "user/message", """{"source":{"kind":"user"},"content":[{"type":"text","text":"${APP_PROMPT_PREFIX}continue"}]}""")
        val c = Projector.conversation(continued, true)
        assertEquals(2, c.turns.size)
        assertEquals("work", c.lastModelTurn?.user?.text)
        assertEquals(TurnStatus.Running, c.lastModelTurn?.status)
        assertEquals(CommandState.Done, c.turns.last().command?.state)
    }

    @Test fun `command names as dsh parses them`() {
        assertEquals("rewind", PluginCommand.nameOf("/rewind"))
        assertEquals("rewind", PluginCommand.nameOf("  /rewind 2 --code"))
        assertEquals("un-rewind_2", PluginCommand.nameOf("/un-rewind_2\nmore"))
        assertNull(PluginCommand.nameOf("/home/user/a.txt 看一下"))
        assertNull(PluginCommand.nameOf("/Rewind"))
        assertNull(PluginCommand.nameOf("rewind"))
        assertNull(PluginCommand.nameOf("/"))
    }
}
