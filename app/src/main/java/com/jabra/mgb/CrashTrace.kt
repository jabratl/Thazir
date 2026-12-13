package com.jabra.mgb

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.WeakHashMap

/**
 * 0.0.487: CRASH TRACE. A native WebView crash (SIGSEGV in libwebviewchromium.so) kills the process at once and the tombstone has no symbols,
 * so the Report center could say WHAT crashed but never WHAT THE APP WAS DOING. This keeps a breadcrumb file per run:
 *   filesDir/crash_trace/s_<start millis>.log   (this run + the 3 runs before, ~160 KB each, older half dropped when full)
 * Every event is one unbuffered write() = it is already in the kernel page cache when the process dies, so nothing is lost in a crash.
 * Line: "HH:mm:ss.SSS <M|b> <tag> <message>". Header line (#) = app / WebView / device. Tags: act (activity lifecycle, memory trim, config, focus),
 * tab (new / switch / suspend / close), wv (WebView made, profile), page (start / progress / finish / error), net (request counter, 2 s),
 * win (pop-up window), fs (fullscreen video), perm (page permission), render (render process gone), ui (touch), vit (vitals every 15 s in the foreground).
 * Private tabs: never an address, only "(private)". Query and fragment of an address are cut. Nothing leaves the phone except what the person sends
 * in the Report center. The report shows: "Crash pattern" (what the runs that ended in the foreground have in common) and "Trace before last crash".
 * Never throws; every call is a no-op until init().
 */
object CrashTrace {
    private const val DIR = "crash_trace"
    private const val CAP = 160_000L
    private const val KEEP = 4

    private val lock = Any()
    private val netLock = Any()
    @Volatile private var out: FileOutputStream? = null
    @Volatile private var file: File? = null
    @Volatile private var appCtx: Context? = null
    private var size = 0L
    private val tf = SimpleDateFormat("HH:mm:ss.SSS", Locale.US) // used under [lock] only
    private val lastAt = HashMap<String, Long>()
    private val prof = WeakHashMap<Any, String>()

    @Volatile private var fg = false
    @Volatile private var th: Thread? = null
    @Volatile var tabInfo: (() -> String)? = null // set by TabManager: one line of tab state for the vitals

    @Volatile private var touches = 0
    @Volatile private var touchLogAt = 0L
    @Volatile private var lastTouch = 0L

    private var netN = 0
    private var netMain = 0
    private var netLast = ""
    private var netAt = 0L

    // ------------------------------------------------------------------ writing

    fun init(ctx: Context) {
        try {
            synchronized(lock) {
                if (out != null) return
                val app = ctx.applicationContext
                appCtx = app
                val dir = File(app.filesDir, DIR)
                dir.mkdirs()
                val old = (dir.listFiles() ?: emptyArray<File>()).filter { it.name.startsWith("s_") && it.name.endsWith(".log") }.sortedByDescending { it.name }
                for (f in old.drop(KEEP - 1)) try { f.delete() } catch (_: Throwable) { }
                val now = System.currentTimeMillis()
                val f = File(dir, "s_$now.log")
                val o = FileOutputStream(f, true)
                file = f
                out = o
                val wv = try { if (android.os.Build.VERSION.SDK_INT >= 26) android.webkit.WebView.getCurrentWebViewPackage()?.versionName ?: "?" else "?" } catch (_: Throwable) { "?" }
                val hdr = "# start=" + now + " app=" + BuildConfig.VERSION_NAME + " wv=" + wv + " sdk=" + android.os.Build.VERSION.SDK_INT +
                    " device=" + android.os.Build.MODEL.replace(' ', '_') + " pid=" + android.os.Process.myPid() + "\n"
                val b = hdr.toByteArray(Charsets.UTF_8)
                o.write(b)
                size = b.size.toLong()
            }
        } catch (_: Throwable) { }
    }

    /** One breadcrumb. Safe from any thread. */
    fun e(tag: String, msg: String) {
        try {
            if (out == null) return
            val th = if (Looper.myLooper() == Looper.getMainLooper()) "M" else "b"
            synchronized(lock) {
                val o = out ?: return
                val line = tf.format(Date()) + " " + th + " " + tag + " " + msg.replace('\n', ' ').replace('\r', ' ').take(300) + "\n"
                val b = line.toByteArray(Charsets.UTF_8)
                o.write(b)
                size += b.size
                if (size > CAP) trim()
            }
        } catch (_: Throwable) { }
    }

    /** Same as [e] but at most once per [ms] for [key]. */
    fun every(key: String, ms: Long, tag: String, msg: String) {
        try {
            val now = SystemClock.elapsedRealtime()
            synchronized(lock) {
                val last = lastAt[key]
                if (last != null && now - last < ms) return
                lastAt[key] = now
                if (lastAt.size > 200) lastAt.clear()
            }
            e(tag, msg)
        } catch (_: Throwable) { }
    }

    private fun trim() { // under [lock]: keep the header and the newest half
        try {
            val f = file ?: return
            try { out?.close() } catch (_: Throwable) { }
            val all = f.readBytes()
            var hEnd = all.indexOf(10.toByte())
            if (hEnd < 0) hEnd = 0
            val keepFrom = (all.size - (CAP / 2).toInt()).coerceAtLeast(hEnd + 1)
            var s = keepFrom
            while (s < all.size && all[s] != 10.toByte()) s++
            s = (s + 1).coerceAtMost(all.size)
            val head = all.copyOfRange(0, (hEnd + 1).coerceAtMost(all.size))
            val tail = all.copyOfRange(s, all.size)
            f.writeBytes(head + tail)
            out = FileOutputStream(f, true)
            size = f.length()
        } catch (_: Throwable) {
            try { out = file?.let { FileOutputStream(it, true) } } catch (_: Throwable) { }
        }
    }

    /** Address without query and fragment, 90 chars at most. */
    fun u(url: String?): String {
        if (url == null) return "-"
        var s: String = url
        val q = s.indexOfFirst { it == '?' || it == '#' }
        if (q >= 0) s = s.substring(0, q)
        return if (s.length > 90) s.take(90) + "~" else s
    }

    fun setProfile(w: Any?, name: String) { try { if (w != null) synchronized(prof) { prof[w] = name } } catch (_: Throwable) { } }
    fun profileOf(w: Any?): String = try { if (w == null) "-" else synchronized(prof) { prof[w] } ?: "-" } catch (_: Throwable) { "-" }

    fun touch() {
        try {
            touches++
            val now = SystemClock.elapsedRealtime()
            lastTouch = now
            if (now - touchLogAt > 2000L) { touchLogAt = now; e("ui", "touch down") }
        } catch (_: Throwable) { }
    }

    /** Request counter: one line per 2 s ("n" requests, how many of them main-frame, the last host). Called from the WebView IO threads. */
    fun net(host: String?, main: Boolean) {
        try {
            val now = SystemClock.elapsedRealtime()
            var line: String? = null
            synchronized(netLock) {
                netN++
                if (main) netMain++
                netLast = host ?: "?"
                if (now - netAt >= 2000L) {
                    line = "req n=$netN main=$netMain last=$netLast"
                    netN = 0; netMain = 0; netAt = now
                }
            }
            line?.let { e("net", it) }
        } catch (_: Throwable) { }
    }

    // ------------------------------------------------------------------ vitals (foreground only)

    fun setFg(on: Boolean) {
        fg = on
        if (!on) return
        try {
            synchronized(lock) {
                if (th?.isAlive == true) return
                val t = Thread({ loop() }, "crash-trace")
                t.isDaemon = true
                th = t
                t.start()
            }
        } catch (_: Throwable) { }
    }

    private fun loop() {
        while (true) {
            try { Thread.sleep(15_000L) } catch (_: InterruptedException) { return }
            if (!fg) { synchronized(lock) { th = null }; return }
            vitals()
        }
    }

    private fun countLines(path: String): Int = try {
        var n = 0
        File(path).bufferedReader().use { r -> while (r.readLine() != null) n++ }
        n
    } catch (_: Throwable) { -1 }

    private fun vitals() {
        try {
            val c = appCtx ?: return
            val rt = Runtime.getRuntime()
            val java = (rt.totalMemory() - rt.freeMemory()) / 1048576L
            val nat = Debug.getNativeHeapAllocatedSize() / 1048576L
            val pss = Debug.getPss() / 1024L
            val am = c.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mi)
            val fd = try { File("/proc/self/fd").list()?.size ?: -1 } catch (_: Throwable) { -1 }
            val thr = try { File("/proc/self/task").list()?.size ?: -1 } catch (_: Throwable) { -1 }
            val maps = countLines("/proc/self/maps")
            val n = touches; touches = 0
            val ago = if (lastTouch == 0L) -1L else (SystemClock.elapsedRealtime() - lastTouch) / 1000L
            val ti = try { tabInfo?.invoke() ?: "" } catch (_: Throwable) { "" }
            e("vit", "up=" + (SystemClock.elapsedRealtime() - startedAt) / 1000L + " java=" + java + "M nat=" + nat + "M pss=" + pss + "M avail=" + (mi.availMem / 1048576L) + "M" +
                (if (mi.lowMemory) " LOWMEM" else "") + " fd=" + fd + " maps=" + maps + " thr=" + thr + " touches=" + n + " lastTouchAgo=" + ago + "s " + ti)
        } catch (_: Throwable) { }
    }

    private val startedAt: Long = SystemClock.elapsedRealtime()

    // ------------------------------------------------------------------ report

    private class Sess(val name: String, val start: Long, val end: Long, val hdr: String, val lines: List<String>)

    private fun tagOf(l: String): String { val p = l.split(' ', limit = 4); return if (p.size >= 3) p[2] else "" }
    private fun msgOf(l: String): String { val p = l.split(' ', limit = 4); return if (p.size >= 4) p[3] else "" }
    private fun kv(m: String): Map<String, String> {
        val r = HashMap<String, String>()
        for (t in m.split(' ')) { val i = t.indexOf('='); if (i > 0) r[t.substring(0, i)] = t.substring(i + 1) }
        return r
    }

    /** Earlier runs, newest first (this run is not included). */
    private fun sessions(ctx: Context): List<Sess> {
        val dir = File(ctx.applicationContext.filesDir, DIR)
        val cur = file?.name
        val fs = (dir.listFiles() ?: emptyArray<File>()).filter { it.name.startsWith("s_") && it.name.endsWith(".log") && it.name != cur }.sortedByDescending { it.name }
        val res = ArrayList<Sess>()
        for (f in fs) {
            try {
                val all = f.readLines()
                val hdr = all.firstOrNull { it.startsWith("#") } ?: ""
                val st = Regex("start=(\\d+)").find(hdr)?.groupValues?.get(1)?.toLongOrNull() ?: f.name.removePrefix("s_").removeSuffix(".log").toLongOrNull() ?: 0L
                res.add(Sess(f.name, st, f.lastModified(), hdr, all.filter { !it.startsWith("#") }))
            } catch (_: Throwable) { }
        }
        return res
    }

    /** true = the run ended while the app was in front (crash or kill), false = it was in the background, null = no lifecycle line. */
    private fun fgEnd(lines: List<String>): Boolean? {
        for (i in lines.indices.reversed()) {
            val l = lines[i]
            if (tagOf(l) != "act") continue
            val m = msgOf(l)
            if (m.startsWith("onStop")) return false
            if (m.startsWith("onStart") || m.startsWith("onResume") || m.startsWith("onPause")) return true
        }
        return null
    }

    private fun lastOf(lines: List<String>, tag: String): String? = lines.lastOrNull { tagOf(it) == tag }

    private fun rng(rows: List<Map<String, String>>, key: String, unit: String): String? {
        val v = rows.mapNotNull { r -> r[key]?.filter { it.isDigit() }?.toLongOrNull() }
        if (v.isEmpty()) return null
        val lo = v.minOrNull() ?: 0L
        val hi = v.maxOrNull() ?: 0L
        return key + " " + lo + (if (lo != hi) "-" + hi else "") + unit
    }

    private fun top(rows: List<Map<String, String>>, key: String): String? {
        val g = rows.mapNotNull { it[key] }.filter { it.isNotEmpty() && it != "-" }.groupingBy { it }.eachCount()
        if (g.isEmpty()) return null
        return g.entries.sortedByDescending { it.value }.take(4).joinToString(", ") { it.key + " x" + it.value }
    }

    fun patternSection(ctx: Context): DiagReport.Section {
        val ss = sessions(ctx)
        if (ss.isEmpty()) return DiagReport.Section("crashpat", "Device", "Crash pattern", DiagReport.INFO,
            listOf("No earlier run recorded yet. The trace starts with this version: after the next crash, open the app again and send a new report."))
        val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
        val L = ArrayList<String>()
        val vit = ArrayList<Map<String, String>>()
        var fgN = 0
        for ((i, s) in ss.withIndex()) {
            val fg = fgEnd(s.lines)
            val ran = ((s.end - s.start) / 1000L).coerceAtLeast(0L)
            L.add("Run " + (i + 1) + ": ended " + fmt.format(Date(s.end)) + ", ran " + ran + " s, " +
                (when (fg) { true -> "ENDED IN THE FOREGROUND (crash or kill)"; false -> "ended in the background (normal or killed by the system)"; null -> "no lifecycle line" }))
            if (fg == true) {
                fgN++
                lastOf(s.lines, "vit")?.let { L.add("  last vitals: " + msgOf(it).take(230)); vit.add(kv(msgOf(it))) }
                lastOf(s.lines, "tab")?.let { L.add("  last tab event: " + it.take(170)) }
                lastOf(s.lines, "page")?.let { L.add("  last page event: " + it.take(170)) }
                lastOf(s.lines, "ui")?.let { L.add("  last touch: " + it.take(40)) }
                val lastLine = s.lines.lastOrNull()
                if (lastLine != null) L.add("  very last line: " + lastLine.take(170))
            }
        }
        L.add(0, fgN.toString() + " of " + ss.size + " earlier run(s) ended in the foreground")
        if (vit.size >= 2) {
            L.add("Common at the end of those runs:")
            listOfNotNull(top(vit, "host")?.let { "site in front: $it" }, top(vit, "prof")?.let { "WebView profile: $it" },
                rng(vit, "tabs", ""), rng(vit, "live", ""), rng(vit, "avail", " MB"), rng(vit, "java", " MB"), rng(vit, "nat", " MB"), rng(vit, "pss", " MB"),
                rng(vit, "fd", ""), rng(vit, "maps", ""), rng(vit, "thr", ""), top(vit, "fs")?.let { "fullscreen video: $it" }, top(vit, "load")?.let { "page loading (1 = yes): $it" })
                .forEach { L.add("  $it") }
        }
        return DiagReport.Section("crashpat", "Device", "Crash pattern", if (fgN >= 2) DiagReport.WARN else DiagReport.INFO, L.map { Diag.mask(it.take(240)) })
    }

    /** 0.0.488: Background play events (MediaPrefs / WebAudioService) of this run and the earlier runs: did the app see sound, did the service start, did it stop. */
    fun mediaSection(ctx: Context): DiagReport.Section {
        val all = ArrayList<String>()
        for (s in sessions(ctx).reversed()) all.addAll(s.lines.filter { tagOf(it) == "media" })
        try { file?.let { f -> all.addAll(f.readLines().filter { !it.startsWith("#") && tagOf(it) == "media" }) } } catch (_: Throwable) { }
        val L = ArrayList<String>()
        L.addAll(MediaPrefs.statusLines(ctx))
        if (all.isEmpty()) {
            L.add("No event yet. Play a video, press Home or turn the screen off, wait 20 s, come back and send a new report.")
            return DiagReport.Section("bgplay", "Browser", "Background play log", DiagReport.INFO, L)
        }
        L.add("Last " + 40.coerceAtMost(all.size) + " events, oldest first (onPause audible=false = Android said no sound at that moment, so no service starts):")
        for (l in all.takeLast(40)) L.add("  " + Diag.mask(l.take(210)))
        return DiagReport.Section("bgplay", "Browser", "Background play log", DiagReport.INFO, L)
    }

    fun traceSection(ctx: Context): DiagReport.Section {
        val ss = sessions(ctx)
        val pick = ss.firstOrNull { fgEnd(it.lines) == true } ?: ss.firstOrNull()
            ?: return DiagReport.Section("crashtrace", "Device", "Trace before last crash", DiagReport.INFO, listOf("No earlier run recorded yet (the trace starts with this version)"))
        val L = ArrayList<String>()
        L.add((if (fgEnd(pick.lines) == true) "Newest run that ended in the foreground" else "Newest earlier run (it ended in the background)") + ": " + pick.hdr.removePrefix("# ").take(200))
        L.add("Last " + 90.coerceAtMost(pick.lines.size) + " events, oldest first (M = main thread, b = other thread):")
        for (l in pick.lines.takeLast(90)) L.add("  " + Diag.mask(l.take(210)))
        return DiagReport.Section("crashtrace", "Device", "Trace before last crash", DiagReport.INFO, L)
    }
}
