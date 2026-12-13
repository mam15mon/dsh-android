package io.github.mam15mon.dsh.core.session

import io.github.mam15mon.dsh.core.engine.JsonRpcException
import io.github.mam15mon.dsh.core.engine.JsonRpcPeer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream

class PluginQueryOrderingTest {
    @Test fun `a thrown handler cannot outrun its queued lifecycle events`() = runBlocking {
        val input = PipedInputStream()
        val pipe = PipedOutputStream(input)
        val output = ByteArrayOutputStream()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val queries = PluginQueries()
        val query = PluginQuery("/echo secret")
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val results = mutableListOf<String>()
        val peer = JsonRpcPeer("sdk", input, output, scope, { _, _ -> error("unexpected") }, { method, _ ->
            if (method == "command/run") {
                held.complete(Unit)
                release.await()
                queries.started("s", "echo", "c1")
            }
            if (method == "command/done") results += "command/done"
        }, {})
        try {
            withTimeout(5_000) {
                peer.start()
                val call = async {
                    try {
                        queries.send("s", query) { peer.request("session/query", query.params("s", emptyList())) }
                    } catch (_: JsonRpcException) {
                        if (query.started.await() == null) results += "app/command"
                    }
                }
                while (output.size() == 0) kotlinx.coroutines.yield()
                pipe.write(("""{"method":"command/run"}
{"method":"command/done"}
{"id":1,"error":{"code":-1,"message":"handler threw"}}
""").toByteArray())
                pipe.flush()
                held.await()
                assertFalse(call.isCompleted)
                release.complete(Unit)
                call.await()
                assertEquals("c1", query.started.await())
                assertEquals(listOf("command/done"), results)
            }
        } finally {
            pipe.close()
            scope.cancel()
        }
    }

    @Test fun `same name requests pair to their own start even on reverse completion`() = runBlocking {
        val queries = PluginQueries()
        val a = PluginQuery("/echo a")
        val b = PluginQuery("/echo b")
        val finish = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) { queries.send("s", a) { finish.await() } }
        val second = async(start = CoroutineStart.UNDISPATCHED) { queries.send("s", b) { queries.started("s", "echo", "b") } }
        assertFalse(second.isCompleted)
        queries.started("s", "echo", "a")
        second.await()
        assertTrue(first.isActive)
        assertEquals("a", a.started.await())
        assertEquals("b", b.started.await())
        finish.complete(Unit)
        first.await()
    }
}
