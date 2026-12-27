package com.jabra.mgb

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import androidx.core.content.ContextCompat

/**
 * 0.0.296: Settings > Media (Brave style). Keys live in "mgb_ui", all inside Reset / Backup.
 *  md_drm      Widevine DRM: the page may ask for protected media (default ON). Playing only; the downloader still skips DRM items (it reads the manifest, not this switch).
 *  md_bg       Background play: YouTube keeps playing when the tab / app changes or the screen is off (default ON).
 *  md_ytlinks  Stay in Thazir: YouTube pages cannot jump to the YouTube app (default ON).
 *  md_ytrec / md_ytdist / md_ytshorts  hide up-next + end cards / sign-in, menu, comments, video info / Shorts (default OFF).
 */
object MediaPrefs {
    const val DRM = "md_drm"; const val BG = "md_bg"; const val YTLINKS = "md_ytlinks"; const val NOISY = "md_noisy"
    const val YTREC = "md_ytrec"; const val YTDIST = "md_ytdist"; const val YTSHORTS = "md_ytshorts"
    val KEYS = listOf(DRM, BG, YTLINKS, NOISY, YTREC, YTDIST, YTSHORTS)
    private val DEF_ON = setOf(DRM, BG, YTLINKS, NOISY)

    private fun sp(c: Context) = c.getSharedPreferences("mgb_ui", Context.MODE_PRIVATE)
    fun get(c: Context, k: String): Boolean = sp(c).getBoolean(k, k in DEF_ON)
    fun set(c: Context, k: String, on: Boolean) { sp(c).edit().putBoolean(k, on).apply() }
    fun drm(c: Context) = get(c, DRM)
    fun bg(c: Context) = get(c, BG)

    /** JS object read by shim/yt-media.js (set by YtAds.flag on every youtube.com page start / finish). */
    fun ytJs(c: Context): String =
        "window.__mgbYm={bg:" + (if (bg(c)) 1 else 0) + ",rec:" + (if (get(c, YTREC)) 1 else 0) + ",dist:" + (if (get(c, YTDIST)) 1 else 0) +
            ",sh:" + (if (get(c, YTSHORTS)) 1 else 0) + ",away:" + (if (away) 1 else 0) + "};window.__mgbYmApply&&window.__mgbYmApply();"

    /** YouTube app links (vnd.youtube:, intent: for com.google.android.youtube) stay in the tab. */
    fun blockYtApp(c: Context, u: Uri): Boolean {
        if (!get(c, YTLINKS)) return false
        val s = u.scheme?.lowercase() ?: return false
        if (s == "vnd.youtube" || s == "youtube") return true
        if (s == "intent") { val t = u.toString(); return t.contains("com.google.android.youtube") }
        return false
    }

    /** 0.0.302: true while Thazir is not in front and a page was playing (read by yt-media.js: a pause now is not the user's). */
    @Volatile var away = false
    @Volatile private var inFront = true // 0.0.489

    // ---- background play: keep the process alive while sound plays and the app is not in front
    fun audible(c: Context): Boolean = try { (c.getSystemService(Context.AUDIO_SERVICE) as AudioManager).isMusicActive } catch (_: Exception) { false }

    // ---- 0.0.489: the page tells the app too (shim/bg-media.js and yt-media.js call window.MGBMEDIA.state(playing, title) on play / pause / end and every 5 s while playing),
    // so "is something playing" does not depend on AudioManager.isMusicActive alone (some phones report false for a moment, or for a WebView).
    @Volatile private var pagePlaying = false
    @Volatile private var pageAt = 0L
    @Volatile private var pageTitle = ""
    @Volatile private var pagePriv = false

    internal fun setPage(playing: Boolean, title: String?, priv: Boolean) {
        pagePlaying = playing
        pageAt = android.os.SystemClock.elapsedRealtime()
        pagePriv = priv
        if (priv) pageTitle = "" else if (title != null) pageTitle = title.trim().take(80)
    }

    /** Added to every tab's WebView as "MGBMEDIA". A private tab never gives its title (the notification is on the lock screen). */
    class Bridge(private val priv: Boolean) {
        @android.webkit.JavascriptInterface
        fun state(playing: Boolean, title: String?) { MediaPrefs.setPage(playing, title, priv) }
    }

    /** true = sound plays: Android says so, or a page said so in the last 15 s. */
    fun playing(c: Context): Boolean = audible(c) || (pagePlaying && android.os.SystemClock.elapsedRealtime() - pageAt < 15_000L)

    /** Title of the playing page for the notification ("" = unknown or private). */
    fun title(): String = if (pagePriv) "" else pageTitle

    /** Notification / lock screen buttons -> the page in front (set by MainActivity): "play", "pause", "toggle". */
    @Volatile var controller: ((String) -> Unit)? = null
    fun control(cmd: String) { try { controller?.invoke(cmd) } catch (_: Throwable) { } }

    /** The WebView of the tab in front (set by MainActivity). */
    @Volatile var activeWeb: (() -> android.webkit.WebView?)? = null

    // ---- renderer priority: a hidden page's renderer process may be throttled or killed by Android while the screen is off even if the app has a foreground service
    private var rpWeb: java.lang.ref.WeakReference<android.webkit.WebView>? = null
    private var rpPrio = android.webkit.WebView.RENDERER_PRIORITY_IMPORTANT
    private var rpWaived = false

    fun keepRenderer(web: android.webkit.WebView?) {
        if (web == null || android.os.Build.VERSION.SDK_INT < 26) return
        try {
            if (rpWeb?.get() !== web) {
                restoreRenderer()
                rpPrio = web.rendererRequestedPriority
                rpWaived = web.rendererPriorityWaivedWhenNotVisible
                rpWeb = java.lang.ref.WeakReference(web)
            }
            web.setRendererPriorityPolicy(android.webkit.WebView.RENDERER_PRIORITY_IMPORTANT, false)
            CrashTrace.e("media", "renderer kept important (was priority=$rpPrio waivedWhenHidden=$rpWaived)")
        } catch (_: Throwable) { }
    }

    fun restoreRenderer() {
        try {
            val w = rpWeb?.get()
            rpWeb = null
            if (w != null && android.os.Build.VERSION.SDK_INT >= 26) w.setRendererPriorityPolicy(rpPrio, rpWaived)
        } catch (_: Throwable) { }
    }

    /** Page side of "keep going": the page is told it is away (before it gets hidden), the WebView keeps running, its renderer stays important. */
    private fun keepPage(web: android.webkit.WebView?) {
        if (web == null) return
        try { keepRenderer(web) } catch (_: Throwable) { }
        try {
            web.post {
                try {
                    web.onResume(); web.resumeTimers()
                    web.evaluateJavascript("window.__mgbAway=1;window.__mgbYm&&(window.__mgbYm.away=1);window.__mgbYmKeep&&window.__mgbYmKeep();", null)
                } catch (_: Exception) { }
            }
        } catch (_: Exception) { }
    }

    private fun startService(a: Context, why: String) {
        away = true
        stopPending?.let { stopH.removeCallbacks(it) }; stopPending = null // 0.0.317: a late stop from a quick Home / back must not kill this start
        try { ContextCompat.startForegroundService(a, Intent(a, WebAudioService::class.java)); CrashTrace.e("media", "background play service requested ($why)") }
        catch (e: Exception) { CrashTrace.e("media", "background play service FAILED to start ($why): " + e.javaClass.simpleName + " " + e.message) }
        try { keepPage(activeWeb?.invoke()) } catch (_: Throwable) { }
    }

    /** Activity.onPause: sound is playing and the pref is ON = small foreground service (notification) so Android does not freeze the page. */
    fun onPause(a: Activity) {
        inFront = false
        val au = playing(a)
        CrashTrace.e("media", "onPause bg=" + bg(a) + " androidSound=" + audible(a) + " pageSaysPlaying=" + (pagePlaying && android.os.SystemClock.elapsedRealtime() - pageAt < 15_000L) +
            " finishing=" + a.isFinishing + " cfgChange=" + a.isChangingConfigurations) // 0.0.488 / 0.0.489
        if (!bg(a) || a.isFinishing || a.isChangingConfigurations) return
        if (au) { startService(a, "sound at onPause"); return }
        // 0.0.489 fallback: the sound / page report can come a moment late (the page pauses and resumes around the screen change). Look again twice;
        // a start from the background can be refused by Android 12+, then the log says so.
        val app = a.applicationContext
        for (d in longArrayOf(600L, 1800L)) {
            stopH.postDelayed({
                try { if (!inFront && !away && bg(app) && playing(app)) startService(app, "late check ${d} ms after onPause") } catch (_: Throwable) { }
            }, d)
        }
    }

    /** 0.0.302: Activity.onStop. Android hides the WebView window here and the page stops; keep it running and tell the page it is "away". */
    fun onStop(a: Activity, web: android.webkit.WebView?) {
        CrashTrace.e("media", "onStop away=$away androidSound=" + audible(a) + " pageSaysPlaying=" + (pagePlaying && android.os.SystemClock.elapsedRealtime() - pageAt < 15_000L)) // 0.0.488 (0.0.490: an old report does not count)
        if (!away || web == null) return
        try { web.onResume(); web.resumeTimers() } catch (_: Exception) { }
        try { keepRenderer(web) } catch (_: Throwable) { } // 0.0.489
        try { web.evaluateJavascript("window.__mgbAway=1;window.__mgbYm&&(window.__mgbYm.away=1);window.__mgbYmKeep&&window.__mgbYmKeep();", null) } catch (_: Exception) { }
    }

    fun onResume(a: Activity, web: android.webkit.WebView? = null) {
        CrashTrace.e("media", "onResume (was away=$away)") // 0.0.488
        inFront = true
        away = false
        restoreRenderer() // 0.0.489
        try { web?.evaluateJavascript("window.__mgbAway=0;window.__mgbHold0&&window.__mgbHold0();window.__mgbYm&&(window.__mgbYm.away=0);", null) } catch (_: Exception) { }
        // 0.0.317: stop a moment later, so a stop can never overtake startForegroundService() (ForegroundServiceDidNotStartInTimeException)
        val app = a.applicationContext
        stopPending?.let { stopH.removeCallbacks(it) }
        val r = Runnable { stopPending = null; try { app.stopService(Intent(app, WebAudioService::class.java)) } catch (_: Exception) { } }
        stopPending = r
        stopH.postDelayed(r, 800)
    }

    /** Lines for Report center > Background play log. */
    fun statusLines(c: Context): List<String> {
        val out = ArrayList<String>()
        try {
            out.add("Switch Settings > Media > Background play: " + (if (bg(c)) "ON" else "OFF"))
            out.add("Sound now (Android): " + audible(c) + "; page says playing: " + pagePlaying + (if (pageAt > 0L) " (" + (android.os.SystemClock.elapsedRealtime() - pageAt) / 1000L + " s ago)" else " (never reported)") +
                (if (title().isNotEmpty()) "; title: " + title().take(40) else ""))
            val pm = c.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            out.add("Battery optimisation exempt: " + pm.isIgnoringBatteryOptimizations(c.packageName) + "; notifications allowed: " + androidx.core.app.NotificationManagerCompat.from(c).areNotificationsEnabled())
        } catch (_: Throwable) { out.add("status not readable") }
        return out
    }

    private val stopH = android.os.Handler(android.os.Looper.getMainLooper())
    private var stopPending: Runnable? = null
}
