package io.github.mam15mon.dsh.core.engine

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.serialization.json.*
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Crash evidence for the `:engine` process (review §12):
 *  - `files/logs/engine.log` is Node's stderr for the current run; each start rotates the previous
 *    runs to `engine.log.1` … `engine.log.3` (oldest dropped), so the log of a crashed run survives.
 *  - On every `:main` start and after each unexpected engine exit, [collectExitInfo] reads
 *    ActivityManager#getHistoricalProcessExitReasons for `:engine` (Android 11+) and stores each new
 *    record as `exit-<time>.txt`; for REASON_CRASH_NATIVE the tombstone (protobuf, Android 12+) is
 *    saved raw as `tombstone-<time>.pb` (decode with `pbtombstone` / ndk-stack) and its readable
 *    strings (cause, abort message, frames) are appended to the text record. The last 3 are kept.
 * Doctor / About shows the latest record and the log tail.
 */
object EngineDiagnostics {
    private const val TAG = "EngineDiagnostics"
    private const val KEEP_LOGS = 3
    private const val KEEP_EXITS = 3
    private const val KEEP_CRASH_TIMES = 16

    fun logsDir(context: Context) = File(context.filesDir, "logs").apply { mkdirs() }
    fun currentLog(context: Context) = File(logsDir(context), "engine.log")

    /** Runs in `:engine` before Node starts: engine.log → .1 → .2 → .3. Returns the fresh log file. */
    fun rotateLogs(context: Context): File {
        val dir = logsDir(context)
        File(dir, "engine.log.$KEEP_LOGS").delete()
        for (i in KEEP_LOGS - 1 downTo 1) File(dir, "engine.log.$i").takeIf { it.exists() }?.renameTo(File(dir, "engine.log.${i + 1}"))
        currentLog(context).takeIf { it.exists() }?.renameTo(File(dir, "engine.log.1"))
        return currentLog(context)
    }

    internal fun recordNodeExit(log: File, root: Boolean, code: Int) {
        if (code != 0) record(log, "error", "${if (root) "Root" else "App"} Node returned code=$code")
    }

    // SDK shutdown can close the connection before the host receives Binder stop().
    internal fun recordRootClosed(log: File) = record(log, "event", "Root connection closed")

    private fun record(log: File, level: String, event: String) {
        runCatching { log.appendText("\n[engine] $level at=${System.currentTimeMillis()} $event\n") }
    }

    internal val EXIT_EVENT = Regex("""\[engine] (?:error at=\d{13} (?:App|Root) Node returned code=-?[1-9]\d{0,9}|event at=\d{13} Root connection closed)""")

    /** A restart may already have produced stderr. Carry over only fixed exit events in that case. */
    fun logTail(context: Context, chars: Int): String? = logTail(logsDir(context), chars)

    internal fun logTail(dir: File, chars: Int): String? {
        fun tail(name: String, limit: Int) = runCatching {
            RandomAccessFile(File(dir, name), "r").use { f ->
                val size = f.length()
                val bytes = ByteArray(minOf(size, limit * 4L).toInt())
                f.seek(size - bytes.size)
                f.readFully(bytes)
                bytes.toString(Charsets.UTF_8).trim().takeLast(limit).ifBlank { null }
            }
        }.getOrNull()
        val current = tail("engine.log", chars).orEmpty()
        if (current.lineSequence().any(EXIT_EVENT::matches)) return current
        val previous = tail("engine.log.1", 1024)?.lineSequence()?.filter(EXIT_EVENT::matches)
            ?.joinToString("\n") { "previous run $it" }.orEmpty()
        if (previous.isEmpty() || previous.length > chars) return current.ifBlank { null }
        return "$current\n$previous".takeLast(chars).trimStart()
    }

    /** Called in `:engine` right before it kills itself after a normal Node exit. */
    fun markCleanExit(context: Context, pid: Int) {
        runCatching {
            val dir = logsDir(context)
            dir.listFiles { f -> f.name.startsWith(".clean-") }.orEmpty().sortedBy { it.lastModified() }.dropLast(8).forEach { it.delete() }
            File(dir, ".clean-$pid").writeText("")
        }
    }

    data class ExitRecord(val time: Long, val summary: String, val file: File)

    /** Newest saved exit records first. */
    fun exitRecords(context: Context): List<ExitRecord> = exitRecords(logsDir(context))

    private val HOST_EXIT = Regex("""\d{4}-\d\d-\d\d \d\d:\d\d:\d\d  (?:[A-Z_]+|CRASH \(Java\)|reason \d+) \((?:signal|status) -?\d+\)""")
    private val MEMORY = Regex("""pid=\d+ importance=\d+ pss=\d+kB rss=\d+kB""")

    internal fun exitRecords(dir: File): List<ExitRecord> {
        val files = dir.listFiles { f -> f.name.startsWith("exit-") && f.name.endsWith(".txt") }.orEmpty()
            .mapNotNull { f -> f.nameWithoutExtension.removePrefix("exit-").toLongOrNull()?.let { it to f } }
            .sortedByDescending { it.first }
        return files.mapIndexedNotNull { i, (ts, f) ->
            runCatching {
                val host = f.bufferedReader().use { reader ->
                    val header = reader.readLine()?.substringBefore(" — ")?.takeIf(HOST_EXIT::matches) ?: return@mapIndexedNotNull null
                    listOfNotNull(":engine host", header, reader.readLine()?.takeIf(MEMORY::matches)).joinToString(" ")
                }
                val crash = if (i == 0) jsCrash(dir, ts, files.getOrNull(1)?.first ?: 0L) else null
                ExitRecord(ts, listOfNotNull(host, crash).joinToString(" · "), f)
            }.getOrNull()
        }
    }

    // process.exit can bypass the JNI return. Match the recorder's event time, never the file's
    // mtime (the next boot rewrites it). A nearby JS failure does not identify who killed the host.
    private fun jsCrash(dir: File, exit: Long, previous: Long): String? = runCatching {
        val android = File(dir.parentFile, "dsh-home/android")
        val crash = Json.parseToJsonElement(File(android, "last-crash.json").readText()).jsonObject
        val at = crash.getValue("at").jsonPrimitive.long
        if (at <= previous || at !in (exit - 5_000)..exit) return null
        if (crash["handled"]?.jsonPrimitive?.boolean == true) {
            val boots = Json.parseToJsonElement(File(android, "boot-journal.json").readText()).jsonObject.getValue("boots").jsonArray
            val nextBoot = boots.map { it.jsonObject.getValue("at").jsonPrimitive.long }.firstOrNull { it > at }
            if (nextBoot == null || nextBoot <= exit) return null
        }
        val origin = crash.getValue("origin").jsonPrimitive.content
        if (origin != "uncaughtException" && origin != "unhandledRejection") return null
        val code = crash.getValue("code").jsonPrimitive.int
        if (code == 0) return null
        val kind = if (crash["message"]?.jsonPrimitive?.content == "write EPIPE") " write EPIPE" else ""
        "JS $origin$kind at=$at code=$code"
    }.getOrNull()

    /** Imports exit reasons and persists native crash times across app starts and Doctor checks. */
    @Synchronized fun collectExitInfo(context: Context) {
        if (Build.VERSION.SDK_INT < 30) return
        runCatching {
            val am = context.getSystemService(ActivityManager::class.java)
            val dir = logsDir(context)
            val marker = File(dir, ".exit-seen")
            val seen = marker.takeIf { it.exists() }?.readText()?.trim()?.toLongOrNull() ?: 0L
            val engine = context.packageName + ":engine"
            val fresh = am.getHistoricalProcessExitReasons(context.packageName, 0, 16)
                .filter { it.processName == engine && it.timestamp > seen }
                .sortedBy { it.timestamp }
            val crashes = fresh.filter { save(dir, it) && isNativeCrash(it.reason, it.status) }.map { it.timestamp }
            if (crashes.isNotEmpty()) crashTimes(dir).let { f -> f.writeText(mergeCrashTimes(readCrashTimes(f), crashes).joinToString("\n")) }
            fresh.maxOfOrNull { it.timestamp }?.let { marker.writeText(it.toString()) }
            prune(dir)
        }.onFailure { Log.w(TAG, "exit info unavailable", it) }
    }

    @Synchronized fun repeatedNativeCrashes(context: Context, now: Long): Boolean =
        repeatedNativeCrashes(readCrashTimes(crashTimes(logsDir(context))), now)

    internal fun repeatedNativeCrashes(times: List<Long>, now: Long): Boolean =
        times.count { it in (now - RestartPolicy.WINDOW_MS)..now } >= 2

    private fun crashTimes(dir: File) = File(dir, ".native-crashes")
    private fun readCrashTimes(f: File): List<Long> = runCatching { f.readLines().mapNotNull { it.trim().toLongOrNull() } }.getOrDefault(emptyList())

    /** Known crash times plus new ones, sorted, the last [KEEP_CRASH_TIMES] kept. */
    internal fun mergeCrashTimes(old: List<Long>, new: List<Long>): List<Long> = (old + new).distinct().sorted().takeLast(KEEP_CRASH_TIMES)

    /** A crash signal of the native code itself (not a kill): SIGILL 4, SIGBUS 7, SIGSEGV 11. */
    internal fun isNativeCrash(reason: Int, status: Int) =
        reason == ApplicationExitInfo.REASON_SIGNALED && status in setOf(4, 7, 11) || reason == ApplicationExitInfo.REASON_CRASH_NATIVE

    /** Writes the record of one exit; false for exits that are not crashes (nothing written). */
    @androidx.annotation.RequiresApi(30)
    private fun save(dir: File, info: ApplicationExitInfo): Boolean {
        val ts = info.timestamp
        val reason = reasonName(info.reason)
        // User/app-initiated exits (our own idle shutdown kills the process) are not crashes.
        if (info.reason == ApplicationExitInfo.REASON_EXIT_SELF && info.status == 0) return false
        if (info.reason == ApplicationExitInfo.REASON_USER_REQUESTED) return false
        // EngineService kills its own process after Node exits normally; it leaves this marker first.
        File(dir, ".clean-${info.pid}").let { if (it.exists()) { it.delete(); return false } }
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(ts))
        val text = StringBuilder()
        text.append("$time  $reason").append(if (info.reason == ApplicationExitInfo.REASON_SIGNALED || info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) " (signal ${info.status})" else " (status ${info.status})")
        info.description?.let { text.append(" — ").append(it) }
        text.append('\n')
        text.append("pid=${info.pid} importance=${info.importance} pss=${info.pss}kB rss=${info.rss}kB\n")
        val trace = runCatching { info.traceInputStream?.use { it.readBytes() } }.getOrNull()
        if (trace != null && trace.isNotEmpty()) {
            if (info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) {
                File(dir, "tombstone-$ts.pb").writeBytes(trace)
                text.append("\ntombstone-$ts.pb (protobuf; decode with pbtombstone or ndk-stack). Readable strings:\n")
                printableStrings(trace).take(120).forEach { text.append(it).append('\n') }
            } else {
                text.append('\n').append(String(trace, Charsets.UTF_8).take(64_000))
            }
        }
        if ((trace == null || trace.isEmpty()) && isNativeCrash(info.reason, info.status)) {
            // A SIGSEGV that never reached the tombstone writer leaves nothing to decode (#66):
            // the threadtime crash/main buffers are then the only evidence of where it died.
            val crashLog = crashSlice(info.pid)
            if (crashLog.isEmpty()) {
                text.append("\nno system trace and no logcat lines for pid ").append(info.pid).append('\n')
            } else {
                File(dir, "logcat-$ts.txt").writeText(crashLog)
                text.append("\nno system trace; logcat-$ts.txt:")
                crashLog.lineSequence().take(20).forEach { text.append("\n  ").append(it) }
                text.append('\n')
            }
        }
        File(dir, "exit-$ts.txt").writeText(text.toString())
        Log.w(TAG, "engine exit recorded: ${text.lineSequence().first()}")
        return true
    }

    /** `logcat -d` crash + main buffers, filtered to one (already dead) pid. Best effort, bounded. */
    private fun crashSlice(pid: Int): String = runCatching {
        val process = ProcessBuilder("logcat", "-b", "crash", "-b", "main", "-d", "-t", "2000", "-v", "threadtime", "libc:F", "DEBUG:F", "*:S")
            .redirectErrorStream(true).start()
        val raw = process.inputStream.bufferedReader().use { it.readText() }
        process.waitFor()
        filterLogcatForPid(raw, pid)
    }.onFailure { Log.w(TAG, "logcat slice unavailable", it) }.getOrDefault("")

    /**
     * The lines `logcat -v threadtime` logged for [pid], last [maxLines] kept. threadtime is
     * `MM-DD HH:MM:SS.mmm PID TID LEVEL TAG: message`, so the third whitespace-separated column is
     * the pid; `--pid` cannot be used because the process is already gone by the time we read.
     */
    internal fun filterLogcatForPid(raw: String, pid: Int, maxLines: Int = 200): String =
        raw.lineSequence()
            .filter { line -> line.trim().split(WHITESPACE, limit = 4).getOrNull(2) == pid.toString() }
            .toList().takeLast(maxLines).joinToString("\n")

    private val WHITESPACE = Regex("\\s+")

    private fun prune(dir: File) {
        listOf("exit-" to ".txt", "tombstone-" to ".pb", "logcat-" to ".txt").forEach { (prefix, suffix) ->
            dir.listFiles { f -> f.name.startsWith(prefix) && f.name.endsWith(suffix) }.orEmpty()
                .sortedByDescending { it.name }.drop(KEEP_EXITS).forEach { it.delete() }
        }
    }

    /** UTF-8 runs of printable characters (≥ 6), which in a tombstone carry cause, abort message and frame names. */
    internal fun printableStrings(bytes: ByteArray): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        fun flush() { if (cur.length >= 6) out += cur.toString(); cur.setLength(0) }
        for (b in bytes) {
            val c = b.toInt() and 0xff
            if (c in 0x20..0x7e) cur.append(c.toChar()) else flush()
        }
        flush()
        return out.distinct()
    }

    private fun reasonName(r: Int) = when (r) {
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_CRASH -> "CRASH (Java)"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_OTHER -> "OTHER"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        else -> "reason $r"
    }
}
