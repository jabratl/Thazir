package com.jabra.mgb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

/**
 * 0.0.296: Media > Background play. Only keeps the process alive while a page plays sound and Thazir is not in front.
 * Started by MediaPrefs.onPause, stopped when Thazir comes back, on Stop, or after sound has been silent for ~12 s.
 *
 * 0.0.489: layers, each one has a fallback so one failing part does not end the sound:
 *  1. foreground service (type mediaPlayback) + notification            -> always (fallback: plain startForeground without type)
 *  2. MediaSession + media-style notification with Play / Pause / Stop   -> lock screen controls, the phone treats it as a real media app
 *                                                                           (fallback: the old compat notification with a Stop button)
 *  3. CPU wake lock (4 h max) + Wi-Fi lock                                -> the stream is not cut when the screen is off (each in its own try)
 *  4. "playing" = Android says sound OR the page says so (MediaPrefs.playing); a pause made with the Pause button keeps the service 10 min
 *     so Play on the lock screen still works, otherwise silent for 2 checks (12 s) = stop.
 * Every Android call is in try / catch; a failure is written to the trace (tag media), the service goes on with the other layers.
 */
class WebAudioService : Service() {
    private val h = Handler(Looper.getMainLooper())
    private var wl: android.os.PowerManager.WakeLock? = null // 0.0.302: CPU stays awake while the screen is off
    private var wifi: android.net.wifi.WifiManager.WifiLock? = null // 0.0.489
    private var ms: android.media.session.MediaSession? = null // 0.0.489
    private var quiet = 0
    private var userPaused = false
    private var noteOn = true
    private var noteTitle = ""
    private var fg = false

    private val tick = object : Runnable {
        override fun run() {
            val p = MediaPrefs.playing(this@WebAudioService)
            if (p) userPaused = false // the page plays again (started in the page): the Pause state is over
            quiet = if (p) 0 else quiet + 1
            val limit = if (userPaused) 100 else 2 // 100 x 6 s = 10 min paused with the button
            if (quiet >= limit) {
                CrashTrace.e("media", "service: silent $quiet checks -> stops")
                try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) { }
                stopSelf()
            } else {
                refreshNote(p)
                h.postDelayed(this, 6000)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun openPi(): PendingIntent = PendingIntent.getActivity(this, 1,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun svcPi(code: Int, act: String): PendingIntent = PendingIntent.getService(this, code,
        Intent(this, WebAudioService::class.java).setAction(act), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    // ---- layer 2: MediaSession (lock screen controls)

    private fun session(): android.media.session.MediaSession? {
        ms?.let { return it }
        return try {
            val s = android.media.session.MediaSession(this, "mgb-web")
            s.setCallback(object : android.media.session.MediaSession.Callback() {
                override fun onPlay() { userCmd("play") }
                override fun onPause() { userCmd("pause") }
                override fun onStop() { userCmd("stop") }
            })
            s.isActive = true
            ms = s
            s
        } catch (e: Throwable) {
            CrashTrace.e("media", "service: MediaSession failed: " + e.javaClass.simpleName + " " + e.message)
            null
        }
    }

    private fun setSessionState(s: android.media.session.MediaSession, playing: Boolean, title: String) {
        try {
            val st = android.media.session.PlaybackState.Builder()
                .setActions(android.media.session.PlaybackState.ACTION_PLAY or android.media.session.PlaybackState.ACTION_PAUSE or
                    android.media.session.PlaybackState.ACTION_PLAY_PAUSE or android.media.session.PlaybackState.ACTION_STOP)
                .setState(if (playing) android.media.session.PlaybackState.STATE_PLAYING else android.media.session.PlaybackState.STATE_PAUSED,
                    android.media.session.PlaybackState.PLAYBACK_POSITION_UNKNOWN, if (playing) 1f else 0f)
                .build()
            s.setPlaybackState(st)
            s.setMetadata(android.media.MediaMetadata.Builder().putString(android.media.MediaMetadata.METADATA_KEY_TITLE, title).build())
        } catch (_: Throwable) { }
    }

    private fun userCmd(cmd: String) {
        CrashTrace.e("media", "service: button $cmd")
        when (cmd) {
            "play" -> { userPaused = false; MediaPrefs.control("play"); noteOn = true }
            "pause" -> { userPaused = true; MediaPrefs.control("pause"); noteOn = false }
            "toggle" -> {
                if (noteOn) { userPaused = true; MediaPrefs.control("pause"); noteOn = false }
                else { userPaused = false; MediaPrefs.control("play"); noteOn = true }
            }
            "stop" -> { MediaPrefs.control("pause"); try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) { }; stopSelf(); return }
        }
        quiet = 0
        pushNote()
    }

    // ---- notification: media style with a session (layer 2), the old simple one as fallback (layer 1)

    @Suppress("DEPRECATION")
    private fun note(playing: Boolean): Notification {
        val title = MediaPrefs.title().ifEmpty { "Thazir is playing media" }
        try {
            val s = session()
            if (s != null) {
                setSessionState(s, playing, title)
                val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CH) else Notification.Builder(this)
                b.setSmallIcon(R.drawable.ic_play).setContentTitle(title).setContentText(if (playing) "Background play is on" else "Paused")
                    .setContentIntent(openPi()).setOngoing(true).setShowWhen(false)
                val toggle = Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, if (playing) R.drawable.ic_pause else R.drawable.ic_play),
                    if (playing) "Pause" else "Play", svcPi(3, ACT_TOGGLE)).build()
                val stop = Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_play), "Stop", svcPi(2, ACT_STOP)).build()
                b.addAction(toggle)
                b.addAction(stop)
                b.setStyle(Notification.MediaStyle().setMediaSession(s.sessionToken).setShowActionsInCompactView(0, 1))
                return b.build()
            }
        } catch (e: Throwable) {
            CrashTrace.e("media", "service: media notification failed, simple one used: " + e.javaClass.simpleName + " " + e.message)
        }
        return NotificationCompat.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_play).setContentTitle("Thazir is playing media").setContentText("Background play is on")
            .setContentIntent(openPi()).setOngoing(true).setSilent(true)
            .addAction(0, "Stop", svcPi(2, ACT_STOP)).build()
    }

    private fun pushNote() {
        try {
            noteTitle = MediaPrefs.title()
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTE_ID, note(noteOn))
        } catch (_: Throwable) { }
    }

    /** Only when the state or the title changed. */
    private fun refreshNote(playing: Boolean) {
        val t = MediaPrefs.title()
        val on = if (userPaused) false else playing
        if (on == noteOn && t == noteTitle) return
        noteOn = on
        pushNote()
    }

    /** 0.0.317: startForegroundService() must be answered by startForeground() at once, on EVERY path (stop, error, restart), or Android kills the app (ForegroundServiceDidNotStartInTimeException). */
    private fun goForeground(): Boolean {
        if (fg) return true
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                if (nm.getNotificationChannel(CH) == null) nm.createNotificationChannel(NotificationChannel(CH, "Background play", NotificationManager.IMPORTANCE_LOW))
            } catch (_: Throwable) { }
        }
        noteTitle = MediaPrefs.title()
        val n = note(true)
        try {
            ServiceCompat.startForeground(this, NOTE_ID, n, if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0)
            fg = true
        } catch (e: Exception) {
            CrashTrace.e("media", "service: startForeground(mediaPlayback) failed: " + e.javaClass.simpleName + " " + e.message)
            try { startForeground(NOTE_ID, n); fg = true } catch (e2: Exception) { CrashTrace.e("media", "service: plain startForeground failed too: " + e2.javaClass.simpleName + " " + e2.message) }
        }
        CrashTrace.e("media", "service: foreground=$fg mediaSession=" + (ms != null))
        return fg
    }

    override fun onCreate() {
        super.onCreate()
        goForeground() // first thing, before anything else can return or throw
    }

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val ok = goForeground()
        val act = intent?.action
        if (act == ACT_STOP || !ok) { try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) { }; stopSelf(); return START_NOT_STICKY }
        if (act == ACT_TOGGLE) userCmd("toggle")
        // layer 3: CPU + Wi-Fi stay awake while the screen is off (each one on its own: a failure of one must not stop the other)
        try {
            if (wl == null) wl = (getSystemService(POWER_SERVICE) as android.os.PowerManager).newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "mgb:webaudio").apply { setReferenceCounted(false) }
            wl?.acquire(4 * 60 * 60 * 1000L)
        } catch (e: Exception) { CrashTrace.e("media", "service: wake lock failed: " + e.javaClass.simpleName) }
        try {
            if (wifi == null) {
                val wm = applicationContext.getSystemService(WIFI_SERVICE) as android.net.wifi.WifiManager
                wifi = wm.createWifiLock(if (Build.VERSION.SDK_INT >= 34) android.net.wifi.WifiManager.WIFI_MODE_FULL else android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "mgb:webaudio").apply { setReferenceCounted(false) }
            }
            if (wifi?.isHeld != true) wifi?.acquire()
        } catch (e: Exception) { CrashTrace.e("media", "service: wifi lock failed: " + e.javaClass.simpleName) }
        h.removeCallbacks(tick); quiet = 0; h.postDelayed(tick, 6000)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        CrashTrace.e("media", "service: destroyed")
        h.removeCallbacks(tick)
        try { if (wl?.isHeld == true) wl?.release() } catch (_: Exception) { }
        try { if (wifi?.isHeld == true) wifi?.release() } catch (_: Exception) { }
        try { ms?.isActive = false; ms?.release() } catch (_: Throwable) { }
        ms = null
        super.onDestroy()
    }

    companion object {
        private const val CH = "mgb_webaudio"
        private const val NOTE_ID = 7003
        private const val ACT_STOP = "com.jabra.mgb.WEBAUDIO_STOP"
        private const val ACT_TOGGLE = "com.jabra.mgb.WEBAUDIO_TOGGLE"
    }
}
