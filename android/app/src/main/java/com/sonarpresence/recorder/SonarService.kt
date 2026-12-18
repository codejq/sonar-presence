package com.sonarpresence.recorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import com.sonarpresence.web.PinAuth
import com.sonarpresence.web.WebApi
import com.sonarpresence.web.WebServer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Foreground service (type microphone) that keeps the sonar running with the screen off,
 * and hosts the optional web server for browser access.
 *
 * It stays alive while a run is active or browser access is on. Because it is started
 * from the visible app, it keeps microphone access, so a run can also be started from
 * the browser while the app is in the background.
 */
class SonarService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var ticker: Runnable? = null
    private var server: WebServer? = null
    private var auth: PinAuth? = null

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Always enter the foreground first: Android requires it soon after startForegroundService.
        goForeground()
        when (intent?.action) {
            ACTION_START -> {
                val req = SonarController.pending
                SonarController.pending = null
                if (req != null) beginRequest(req)
            }
            ACTION_STOP -> stopRun()
            ACTION_SERVER_ON -> startServer()
            ACTION_SERVER_OFF -> stopServer()
            ACTION_SERVER_RESTART -> {
                stopServer()
                startServer()
            }
            ACTION_SERVER_OFF_FROM_NOTIFICATION -> {
                ServerSettings.load(this).copy(enabled = false).save(this)
                stopServer()
            }
        }
        finishIfIdle()
        return START_NOT_STICKY
    }

    // ---- runs ----

    /** Starts a run (after a countdown for recordings). Returns an error message or null. */
    private fun beginRequest(req: SonarController.RunRequest): String? {
        if (SonarController.isBusy || SonarController.mode == SonarController.Mode.DEVICE_CHECK) {
            return getString(R.string.err_busy)
        }
        acquireLocks()
        SonarController.onRunEnded = { handler.post { onRunEnded() } }
        if (req.record && req.settings.countdownS > 0) countdown(req) else begin(req)
        updateNotification()
        return if (SonarController.isBusy) null else (SonarController.lastError ?: getString(R.string.err_start))
    }

    private fun countdown(req: SonarController.RunRequest) {
        SonarController.setCountdown(req, req.settings.countdownS)
        ticker = object : Runnable {
            override fun run() {
                if (SonarController.mode != SonarController.Mode.COUNTDOWN) return
                val left = SonarController.countdownLeft
                if (left <= 0) {
                    SonarController.cancelCountdown()
                    begin(req)
                    updateNotification()
                } else {
                    SonarController.countdownLeft = left - 1
                    updateNotification()
                    handler.postDelayed(this, 1000)
                }
            }
        }.also { handler.post(it) }
    }

    private fun begin(req: SonarController.RunRequest) {
        if (!SonarController.startRun(this, req)) {
            onRunEnded()
            return
        }
        val dur = req.settings.durationS
        if (req.record && dur > 0) {
            ticker = Runnable { SonarController.stop("timer") }.also { handler.postDelayed(it, dur * 1000L) }
        }
    }

    private fun stopRun() {
        ticker?.let { handler.removeCallbacks(it) }
        ticker = null
        SonarController.stop("user")
    }

    private fun onRunEnded() {
        ticker?.let { handler.removeCallbacks(it) }
        ticker = null
        if (!SonarController.isBusy) SonarController.onRunEnded = null
        finishIfIdle()
    }

    // ---- web server ----

    private fun startServer() {
        if (server?.isRunning == true) return
        val s = ServerSettings.load(this)
        val a = PinAuth({ ServerSettings.load(applicationContext).pin })
        val srv = WebServer(WebApi(AppWebBackend(applicationContext, this), a)) { Log.w(TAG, it) }
        try {
            srv.start(s.port)
            server = srv
            auth = a
            serverError = null
            acquireLocks()
        } catch (e: Exception) {
            Log.e(TAG, "web server failed", e)
            serverError = getString(R.string.server_err_port, s.port)
            server = null
        }
    }

    private fun stopServer() {
        server?.stop()
        server = null
        auth = null
    }

    /** Logs every browser out (after the PIN changed). */
    fun revokeSessions() {
        auth?.revokeAll()
    }

    /** Called from web worker threads: runs on the main thread and waits for the answer. */
    fun startFromWeb(req: SonarController.RunRequest): String? = onMain { beginRequest(req) }

    fun stopFromWeb() {
        onMain { stopRun() }
    }

    private fun <T> onMain(block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        var out: T? = null
        val done = CountDownLatch(1)
        handler.post {
            try {
                out = block()
            } finally {
                done.countDown()
            }
        }
        done.await(5, TimeUnit.SECONDS)
        return out
    }

    // ---- lifecycle ----

    private fun finishIfIdle() {
        if (SonarController.isBusy || server?.isRunning == true) {
            updateNotification()
            return
        }
        releaseLocks()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        ticker?.let { handler.removeCallbacks(it) }
        if (SonarController.mode == SonarController.Mode.COUNTDOWN) SonarController.cancelCountdown()
        if (SonarController.isBusy) SonarController.stop("service_destroyed")
        stopServer()
        releaseLocks()
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun acquireLocks() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SonarPresence:run").apply {
                setReferenceCounted(false)
                acquire(12 * 60 * 60 * 1000L)
            }
        }
        if (server != null && wifiLock == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "SonarPresence:web").apply {
                setReferenceCounted(false)
                runCatching { acquire() }
            }
        }
    }

    private fun releaseLocks() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
    }

    // ---- notification ----

    private fun notificationText(): String {
        val c = SonarController
        val parts = mutableListOf<String>()
        when (c.mode) {
            SonarController.Mode.COUNTDOWN -> parts += getString(R.string.n_countdown, c.countdownLeft)
            SonarController.Mode.RECORDING -> parts += getString(R.string.n_recording,
                RecordingStore.labelName(this, c.request?.label?.label ?: "unlabeled"))
            SonarController.Mode.LIVE -> parts += getString(R.string.n_live)
            else -> {}
        }
        if (server?.isRunning == true) {
            val url = NetUtil.urls(server!!.port).firstOrNull()
            parts += if (url != null) getString(R.string.n_server, url) else getString(R.string.n_server_no_net)
        }
        return parts.joinToString("\n").ifEmpty { getString(R.string.n_idle) }
    }

    private fun notification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val text = notificationText()
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_sonar)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text.substringBefore('\n'))
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
        if (SonarController.isBusy) {
            val stop = PendingIntent.getService(this, 1, Intent(this, SonarService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            b.addAction(Notification.Action.Builder(null as Icon?, getString(R.string.stop), stop).build())
        }
        if (server != null) {
            val off = PendingIntent.getService(this, 2, Intent(this, SonarService::class.java).setAction(ACTION_SERVER_OFF_FROM_NOTIFICATION),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            b.addAction(Notification.Action.Builder(null as Icon?, getString(R.string.n_server_off), off).build())
        }
        return b.build()
    }

    private fun goForeground() {
        val n = notification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    private fun updateNotification() {
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, notification())
    }

    companion object {
        private const val TAG = "SonarService"
        const val ACTION_START = "com.sonarpresence.recorder.START"
        const val ACTION_STOP = "com.sonarpresence.recorder.STOP"
        const val ACTION_SERVER_ON = "com.sonarpresence.recorder.SERVER_ON"
        const val ACTION_SERVER_OFF = "com.sonarpresence.recorder.SERVER_OFF"
        const val ACTION_SERVER_RESTART = "com.sonarpresence.recorder.SERVER_RESTART"
        private const val ACTION_SERVER_OFF_FROM_NOTIFICATION = "com.sonarpresence.recorder.SERVER_OFF_N"
        private const val CHANNEL = "sonar"
        private const val NOTIFICATION_ID = 7

        @Volatile var instance: SonarService? = null
            private set
        /** Why the server could not start, shown in Settings. */
        @Volatile var serverError: String? = null
            private set

        val serverRunning: Boolean get() = instance?.server?.isRunning == true
        val serverPort: Int get() = instance?.server?.port ?: -1

        fun start(ctx: Context, req: SonarController.RunRequest) {
            SonarController.pending = req
            ctx.startForegroundService(Intent(ctx, SonarService::class.java).setAction(ACTION_START))
        }

        fun stop(ctx: Context) {
            if (instance == null) return
            ctx.startService(Intent(ctx, SonarService::class.java).setAction(ACTION_STOP))
        }

        fun serverOn(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, SonarService::class.java).setAction(ACTION_SERVER_ON))
        }

        fun serverRestart(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, SonarService::class.java).setAction(ACTION_SERVER_RESTART))
        }

        fun serverOff(ctx: Context) {
            if (instance == null) return
            ctx.startService(Intent(ctx, SonarService::class.java).setAction(ACTION_SERVER_OFF))
        }
    }
}
