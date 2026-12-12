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
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager

/**
 * Foreground service (type microphone) that keeps the sonar running with the screen off.
 * Handles the countdown before a recording and the automatic stop after its duration.
 * The run itself lives in [SonarController]; the activity puts the request in
 * [SonarController.pending] before starting this service.
 */
class SonarService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var ticker: Runnable? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                goForeground("Stopping")
                SonarController.stop("user")
                finish()
            }
            ACTION_START -> {
                val req = SonarController.pending
                if (req == null) {
                    goForeground("Idle")
                    finish()
                } else {
                    SonarController.pending = null
                    goForeground(if (req.record) "Preparing recording" else "Live detection")
                    acquireWakeLock()
                    SonarController.onRunEnded = { handler.post { finish() } }
                    if (req.record && req.settings.countdownS > 0) countdown(req) else begin(req)
                }
            }
            else -> {
                goForeground("Idle")
                finish()
            }
        }
        return START_NOT_STICKY
    }

    private fun countdown(req: SonarController.RunRequest) {
        SonarController.setCountdown(req.settings.countdownS)
        ticker = object : Runnable {
            override fun run() {
                if (SonarController.mode != SonarController.Mode.COUNTDOWN) return
                val left = SonarController.countdownLeft
                if (left <= 0) {
                    SonarController.cancelCountdown()
                    begin(req)
                } else {
                    notifyText("Recording starts in $left s. Leave the room now if recording an empty room.")
                    SonarController.countdownLeft = left - 1
                    handler.postDelayed(this, 1000)
                }
            }
        }.also { handler.post(it) }
    }

    private fun begin(req: SonarController.RunRequest) {
        if (!SonarController.startRun(this, req)) {
            finish()
            return
        }
        if (req.record) {
            val dur = req.settings.durationS
            notifyText("Recording '${req.label?.label}' for $dur s")
            if (dur > 0) {
                ticker = Runnable { SonarController.stop("timer") }.also { handler.postDelayed(it, dur * 1000L) }
            }
        } else {
            notifyText("Live detection running")
        }
    }

    private fun finish() {
        ticker?.let { handler.removeCallbacks(it) }
        ticker = null
        SonarController.onRunEnded = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        ticker?.let { handler.removeCallbacks(it) }
        if (SonarController.mode == SonarController.Mode.COUNTDOWN) SonarController.cancelCountdown()
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SonarPresence:run").apply {
            setReferenceCounted(false)
            acquire(6 * 60 * 60 * 1000L)
        }
    }

    private fun notification(text: String): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Sonar", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 1, Intent(this, SonarService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_sonar)
            .setContentTitle("Sonar presence")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null as Icon?, "Stop", stop).build())
            .build()
    }

    private fun goForeground(text: String) {
        val n = notification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    private fun notifyText(text: String) {
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, notification(text))
    }

    companion object {
        const val ACTION_START = "com.sonarpresence.recorder.START"
        const val ACTION_STOP = "com.sonarpresence.recorder.STOP"
        private const val CHANNEL = "sonar"
        private const val NOTIFICATION_ID = 7

        fun start(ctx: Context, req: SonarController.RunRequest) {
            SonarController.pending = req
            ctx.startForegroundService(Intent(ctx, SonarService::class.java).setAction(ACTION_START))
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, SonarService::class.java).setAction(ACTION_STOP))
        }
    }
}
