package io.github.mam15mon.dsh.core.capability.tools

import android.app.Application
import android.os.Environment
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import io.github.mam15mon.dsh.core.capability.CallContext
import io.github.mam15mon.dsh.core.capability.Content
import io.github.mam15mon.dsh.core.platform.IShellService
import io.github.mam15mon.dsh.core.platform.ShellAccess
import io.github.mam15mon.dsh.core.platform.ShellFiles
import io.github.mam15mon.dsh.core.platform.ShizukuShell
import io.github.mam15mon.dsh.nativeextra.NativeRoot
import io.github.mam15mon.dsh.nativeextra.PhoneShell
import io.github.mam15mon.dsh.nativeextra.RootConnection
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowEnvironment
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36], shadows = [FileToolsTest.Storage::class])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class FileToolsTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val dir = Environment.getExternalStorageDirectory().resolve("paging").apply { mkdirs() }
    private val tools = FileTools(app, PhoneShell(app, ShizukuShell(app, ShellAccess(app)))).tools

    @Implements(Environment::class)
    class Storage : ShadowEnvironment() {
        companion object {
            @JvmStatic @Implementation fun isExternalStorageManager() = true
        }
    }

    private fun call(name: String, args: JsonObjectBuilder.() -> Unit = {}): String = runBlocking {
        val params = buildJsonObject {
            put(if (name == "file_search") "dir" else "path", dir.path)
            args()
        }
        val result = tools.single { it.name == name }.invoke(params, CallContext("test", "page", false))
        assertTrue(result.errorMessage, result.ok)
        (result.content.single() as Content.Text).text
    }

    /** Exercise the same FileTools calls through the shell service's filesystem implementation. */
    private fun bothPaths(check: () -> Unit) {
        check()
        val fs = ShellFiles(allowed = { it == dir.path || it.startsWith("${dir.path}/") })
        val service = object : IShellService.Stub(), IShellService by IShellService.Default() {
            // Force the generated proxy and stub to round-trip offset + NUL + path through Parcel.
            override fun queryLocalInterface(descriptor: String) = null
            override fun asBinder() = this
            override fun fsList(path: String, recursive: Boolean, limit: Int) = fs.list(path, recursive, limit)
            override fun fsSearch(dir: String, name: String?, content: String?, regex: Boolean, limit: Int, sort: String?) =
                fs.search(dir, name, content, regex, limit, sort)
            override fun fsStat(path: String) = fs.stat(path)
            override fun fsOpen(path: String, mode: String) = ParcelFileDescriptor.open(fs.openable(path), ParcelFileDescriptor.MODE_READ_ONLY)
        }
        val binder = RootConnection::class.java.getDeclaredField("binder").apply { isAccessible = true }
        val proxy = IShellService.Stub.asInterface(service)
        assertNotSame(service, proxy)
        binder.set(null, proxy)
        NativeRoot.setEnabled(app, true)
        try { check() } finally { NativeRoot.setEnabled(app, false); binder.set(null, null) }
    }

    @Test fun directoryPages() {
        dir.resolve("z").mkdir()
        repeat(51) { dir.resolve(it.toString().padStart(2, '0')).createNewFile() }
        bothPaths {
            val first = call("file_list")
            assertTrue(first.lines().first().endsWith("/z/"))
            assertTrue(first.endsWith("/48\n… (next offset=50, 2 remaining)"))
            val last = call("file_list") { put("offset", 50); put("limit", 2) }
            assertEquals(listOf("49", "50"), last.lines().map { it.substringAfterLast('/') })
            assertEquals("(empty)", call("file_list") { put("offset", Int.MAX_VALUE) })
            assertTrue(call("file_list") { put("offset", -1); put("limit", 0) }.endsWith("/z/\n… (next offset=1, 51 remaining)"))
            val walk = call("file_list") { put("recursive", true); put("limit", 1) }
            assertTrue(walk.endsWith("… (next offset=1)"))
            assertFalse(call("file_list") { put("recursive", true); put("offset", 51) }.contains("offset="))
        }
    }

    private fun rgOutput(files: List<File>) {
        app.filesDir.resolve("bin/rg").apply {
            parentFile!!.mkdirs()
            writeText("#!/bin/sh\ncat <<'END'\n" + files.joinToString("\n") { it.path } + "\nEND\n")
            check(setExecutable(true))
        }
    }

    @Test fun searchSortsBeforePaging() {
        val files = (0..31).map { dir.resolve("${it.toString().padStart(2, '0')}.txt").apply { writeText("x".repeat(it + 1)) } }
        rgOutput(files.asReversed())
        bothPaths {
            val first = call("file_search") { put("sort", "name") }
            assertTrue(first.endsWith("/29.txt\n… (next offset=30, 2 remaining)"))
            val last = call("file_search") { put("sort", "name"); put("offset", 30) }
            assertEquals(listOf("30.txt", "31.txt"), last.lines().drop(1).map { it.substringAfterLast('/') })
            assertEquals("No files found.", call("file_search") { put("offset", Int.MAX_VALUE) })
            assertTrue(call("file_search") { put("limit", -1); put("offset", -1) }.endsWith("(next offset=1, 31 remaining)"))
        }
    }

    @Test fun searchKeepsTheBestMatchesAcrossUnorderedPagesOverTheCap() {
        repeat(ShellFiles.MAX_HITS + 30) { dir.resolve("$it.txt").createNewFile() }
        val files = dir.walkTopDown().filter { it.isFile }.toList()
        // Half the largest files are beyond the old walk cutoff. Give the newest files a different order.
        val largest = files.takeLast(60)
        largest.forEach { it.writeText("x") }
        val recent = largest.asReversed()
        val future = System.currentTimeMillis() + 120_000
        recent.forEachIndexed { i, file -> check(file.setLastModified(future - i * 1000)) }
        fun page(sort: String, offset: Int) = call("file_search") { put("sort", sort); put("offset", offset) }
        fun names(page: String) = page.lines().filter { it.startsWith("- ") }.map { it.substringAfterLast('/') }
        val expected = mapOf(
            "largest" to largest.map { it.name }.sorted(),
            "recent" to recent.map { it.name },
            "name" to files.map { it.name }.sorted().take(60),
        )
        bothPaths {
            for ((sort, best) in expected) {
                rgOutput(files)
                val first = page(sort, 0)
                rgOutput(files.asReversed())
                val second = page(sort, 30)
                assertEquals(sort, best, names(first) + names(second))
                assertTrue(first.contains("next offset=30, 19970 remaining"))
                assertTrue(second.contains("next offset=60, 19940 remaining"))
                assertTrue(second.contains("limited to the top 20000 matches"))
            }
            val last = page("name", ShellFiles.MAX_HITS - 1)
            assertEquals(1, names(last).size)
            assertFalse(last.contains("next offset="))
        }
    }

    @Test fun textUsesLineOffsetsAndLooksAheadOnlyForMore() {
        val file = dir.resolve("lines.txt").apply { writeText((0..4000).joinToString("\n")) }
        bothPaths {
            fun read(offset: Int, limit: Int? = null) = call("file_read") {
                put("path", file.path); put("offset", offset); if (limit != null) put("limit", limit)
            }
            assertTrue(read(0).endsWith("99\n… (next offset=100)"))
            assertEquals("0\n… (next offset=1)", read(-10, 0))
            assertTrue(read(0, Int.MAX_VALUE).endsWith("3999\n… (next offset=4000)"))
            assertEquals("4000", read(4000, 1))
            assertEquals("", read(Int.MAX_VALUE))
        }
    }

    @Test fun characterCapDoesNotSkipTheNextLineOrGiveTwoOffsets() {
        val file = dir.resolve("long.txt").apply { writeText("start\n" + "a".repeat(100_001) + "\nend") }
        assertEquals("start\n… (next offset=1)", call("file_read") { put("path", file.path) })
        val second = call("file_read") { put("path", file.path); put("offset", 1) }
        assertTrue(second.endsWith("… (line truncated at 100000 characters)\n… (next offset=2)"))
        assertEquals("end", call("file_read") { put("path", file.path); put("offset", 2) })
    }

    @Test fun extractedTextHasAKnownRemainingCount() {
        val doc = dir.resolve("lines.docx")
        ZipOutputStream(doc.outputStream()).use {
            it.putNextEntry(ZipEntry("word/document.xml"))
            it.write("<w:p>one</w:p><w:p>two</w:p><w:p>three</w:p>".toByteArray())
        }
        val page = call("file_read") { put("path", doc.path); put("offset", 1); put("limit", 1) }
        assertTrue(page.endsWith("two\n… (next offset=2, 1 remaining)"))
        assertTrue(call("file_read") { put("path", doc.path); put("offset", 2) }.endsWith("\nthree"))
        assertFalse(call("file_read") { put("path", doc.path); put("offset", Int.MAX_VALUE) }.contains("offset="))
    }
}
