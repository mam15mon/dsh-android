package io.github.mam15mon.dsh.core.platform

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ShellFilesTest {
    private val root: File = Files.createTempDirectory("shellfiles").toFile().canonicalFile
    private val fs = ShellFiles(allowed = { it == root.path || it.startsWith(root.path + File.separator) })
    private fun f(rel: String) = File(root, rel)
    private fun write(rel: String, text: String) = f(rel).apply { parentFile.mkdirs(); writeText(text) }

    @After fun cleanup() { root.deleteRecursively() }

    private fun paths(raw: String) = raw.lines().mapNotNull { ShellFiles.parseRow(it)?.path }

    @Test fun offsetsCanExceedTheBinderPageSize() {
        repeat(2002) { f(it.toString().padStart(4, '0')).createNewFile() }
        assertEquals(root.path, ShellFiles.pagePath(root.path, 0))
        assertEquals(2000, paths(fs.list(root.path, false, Int.MAX_VALUE)).size)
        val last = fs.list(ShellFiles.pagePath(root.path, 2000), false, 2)
        assertEquals(listOf(f("2000").path, f("2001").path), paths(last))
        assertTrue(last.endsWith("#total 2002"))
        fun search(offset: Int, limit: Int) = fs.search(ShellFiles.pagePath(root.path, offset), null, null, false, limit, "name")
        assertEquals(1000, paths(search(0, Int.MAX_VALUE)).size)
        assertEquals(listOf(f("1001").path), paths(search(1001, 0)))
        assertEquals("#total 2002", search(Int.MAX_VALUE, 1))
    }

    @Test fun recursivePagesKeepWalkOrderAndStopAtTheEnd() {
        write("sub/a", "a"); write("sub/b", "b"); write("c", "c")
        val all = root.walkTopDown().drop(1).map { it.path }.toList()
        fun page(offset: Int) = fs.list(ShellFiles.pagePath(root.path, offset), true, 2)
        assertEquals(all, paths(page(0)) + paths(page(2)))
        assertTrue(page(0).endsWith("#more"))
        assertTrue(page(2).endsWith("#total 4"))
        assertEquals("#total 4", page(Int.MAX_VALUE))
    }

    @Test fun searchFiltersThenBreaksSortTiesByPath() {
        val b = write("b/same.txt", "hit")
        val a = write("a/same.txt", "HIT")
        a.setLastModified(b.lastModified())
        write("a/skip.txt", "miss"); write("a/skip.log", "hit")
        for (sort in listOf("recent", "largest", "name")) {
            assertEquals(listOf(a.path), paths(fs.search(root.path, "*.txt", "hit", false, 1, sort)))
            val page = fs.search(ShellFiles.pagePath(root.path, 1), "*.txt", "hit", false, 1, sort)
            assertEquals(listOf(b.path), paths(page))
            assertTrue(page.endsWith("#total 2"))
        }
    }

    @Test fun searchReturnsOnlyTheMatchesSeenBeforeTheDeadline() {
        repeat(4) { f("$it.txt").createNewFile() }
        val first = root.walkTopDown().filter { it.isFile }.take(2).map { it.path }.sorted().toList()
        var now = 0L
        val timed = ShellFiles(allowed = { it == root.path }, clock = { now++ * 1_000_000 })
        val result = timed.search(root.path, null, null, false, 30, "name", timeoutMs = 3)
        assertEquals(first, paths(result))
        assertTrue(result.contains("#total 2\n#note search stopped"))
        assertTrue(result.contains("results are partial"))
    }

    @Test fun statAndList() {
        write("pkg/files/a.txt", "hello")
        write("pkg/files/b.log", "12345678")
        f("pkg/cache").mkdirs()
        assertNull(fs.stat(f("missing").path))
        val file = ShellFiles.parseRow(fs.stat(f("pkg/files/a.txt").path)!!)!!
        assertFalse(file.dir); assertEquals(5, file.size)
        val dir = ShellFiles.parseRow(fs.stat(f("pkg").path)!!)!!
        assertTrue(dir.dir); assertEquals(13, dir.size); assertEquals(2, dir.count)
        val listing = fs.list(f("pkg").path, recursive = false, limit = 10).lines()
        assertEquals(listOf("cache", "files"), listing.mapNotNull { ShellFiles.parseRow(it) }.map { File(it.path).name })
        assertEquals("#total 2", listing.last())
        val walk = fs.list(f("pkg").path, recursive = true, limit = 2)
        assertTrue(walk, walk.endsWith("#more"))
    }

    @Test fun refusesPathsOutsideTheAllowedScope() {
        for (p in listOf("/etc/hosts", root.path + "/../escape")) {
            assertThrows(IllegalArgumentException::class.java) { fs.list(ShellFiles.pagePath(p, 5), false, 1) }
            try { fs.stat(p); fail("allowed $p") } catch (_: IllegalArgumentException) {}
        }
        assertTrue(ShellFiles.sharedStorage("/storage/emulated/0/Android/data/x"))
        assertFalse(ShellFiles.sharedStorage("/data/data/com.example"))
    }

    @Test fun moveCopyAndDeleteFollowFileMoveSemantics() {
        write("src/a.txt", "A")
        f("dst").mkdirs()
        assertTrue(fs.move(f("src/a.txt").path, f("dst").path, copy = true).startsWith("copied"))
        assertTrue(f("src/a.txt").exists() && f("dst/a.txt").exists())
        assertTrue(fs.move(f("src/a.txt").path, f("dst").path, copy = false).startsWith("skip"))
        assertTrue(fs.move(f("src/a.txt").path, f("new/").path + "/", copy = false).startsWith("moved"))
        assertTrue(f("new/a.txt").exists() && !f("src/a.txt").exists())
        assertTrue(fs.move(f("nope").path, f("dst").path, copy = false).startsWith("failed"))
        assertTrue(fs.move(f("dst").path, f("dst/inner/").path + "/", copy = false).startsWith("failed"))
        assertTrue(fs.delete(f("dst").path).startsWith("deleted"))
        assertFalse(f("dst").exists())
        assertTrue(fs.delete(f("dst").path).startsWith("not found"))
    }

    @Test fun writeTargetsGetTheirFolders() {
        val t = fs.prepareWrite(f("deep/er/file.txt").path)
        assertTrue(t.parentFile!!.isDirectory)
    }

    @Test fun searchByNameAndContent() {
        write("p/a.json", "{\"Token\": 1}")
        write("p/sub/b.json", "nothing")
        write("p/sub/c.txt", "token here")
        f("p/bin.dat").writeBytes(byteArrayOf(0, 1, 2, 't'.code.toByte(), 'o'.code.toByte(), 'k'.code.toByte()))
        fun names(out: String) = out.lines().mapNotNull { ShellFiles.parseRow(it) }.map { File(it.path).name }.sorted()
        assertEquals(listOf("a.json", "b.json"), names(fs.search(f("p").path, "*.json", null, false, 100, "name")))
        assertEquals(listOf("a.json", "c.txt"), names(fs.search(f("p").path, null, "TOKEN", false, 100, null)))
        assertEquals(listOf("c.txt"), names(fs.search(f("p").path, null, "^tok.n", true, 100, null)))
        assertEquals(listOf("b.json"), names(fs.search(f("p").path, "sub/*.json", null, false, 100, null)))
        val limited = fs.search(f("p").path, null, null, false, 1, "largest")
        assertEquals(1, limited.lines().count { ShellFiles.parseRow(it) != null })
        assertTrue(limited, limited.contains("#total 4"))
    }

    @Test fun globs() {
        assertTrue(ShellFiles.globRegex("*.PDF").matches("a.pdf"))
        assertFalse(ShellFiles.globRegex("*.pdf").matches("dir/a.pdf"))
        assertTrue(ShellFiles.globRegex("**/*.pdf").matches("dir/x/a.pdf"))
        assertTrue(ShellFiles.globRegex("**/*.pdf").matches("a.pdf"))
        assertTrue(ShellFiles.globRegex("*.{jpg,png}").matches("x.png"))
        assertTrue(ShellFiles.globRegex("file?.[0-9]").matches("file1.7"))
        assertTrue(ShellFiles.globRegex("a(b).txt").matches("a(b).txt"))
    }
}
