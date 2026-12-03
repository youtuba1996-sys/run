package com.shuttlewatch.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock

class PhoneAudioService : Service() {

    companion object {
        const val CHANNEL_ID = "shuttle_phone_audio_channel"
        const val NOTIF_ID = 7801

        const val ACTION_ARM = "com.shuttlewatch.app.ACTION_ARM"
        const val ACTION_START_SET = "com.shuttlewatch.app.ACTION_START_SET"
        const val ACTION_STOP_SET = "com.shuttlewatch.app.ACTION_STOP_SET"
        const val ACTION_TOTAL_END = "com.shuttlewatch.app.ACTION_TOTAL_END"
        const val ACTION_TEST_TONE = "com.shuttlewatch.app.ACTION_TEST_TONE"
        const val ACTION_SHUTDOWN = "com.shuttlewatch.app.ACTION_SHUTDOWN"

        const val EXTRA_INTERVAL_MS = "interval_ms"
        const val EXTRA_REPEATS = "repeats"
        const val EXTRA_ENDS_TOTAL = "ends_total"
        const val EXTRA_TONE_TYPE = "tone_type"
        const val EXTRA_KEEP_ALIVE = "keep_alive"

        @Volatile
        var isServiceRunning: Boolean = false
            private set

        @Volatile
        var lastEventStatus: String = "대기 중"
            private set
    }

    private lateinit var audioEngine: PhoneLowLatencyAudioEngine
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        isServiceRunning = true
        audioEngine = PhoneLowLatencyAudioEngine(this)
        createNotificationChannel()
        startForegroundSafe("워치 신호 대기 중 (블루투스/스피커 준비 완료)")
        // Keep phone speaker & Bluetooth earphones awake so zero codec wake-up lag occurs
        audioEngine.setKeepAlive(true)
        acquireWakeLock()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_ARM -> {
                val keepAlive = intent.getBooleanExtra(EXTRA_KEEP_ALIVE, true)
                audioEngine.setKeepAlive(keepAlive)
                lastEventStatus = if (keepAlive) "대기 중 (무지연 유지 ON)" else "대기 중"
                updateNotification(lastEventStatus)
            }

            ACTION_START_SET -> {
                val intervalMs = intent.getLongExtra(EXTRA_INTERVAL_MS, 5760L)
                val repeats = intent.getIntExtra(EXTRA_REPEATS, 1)
                val endsTotal = intent.getBooleanExtra(EXTRA_ENDS_TOTAL, false)

                val nowUptime = SystemClock.uptimeMillis()
                audioEngine.setKeepAlive(true)
                audioEngine.playStartImmediate()
                audioEngine.scheduleSet(
                    startUptimeMs = nowUptime,
                    intervalMs = intervalMs,
                    effectiveRepeats = repeats,
                    endsWithTotalComplete = endsTotal,
                    onCompleteCallback = {
                        lastEventStatus = if (endsTotal) "총 시간 종료음 출력 완료" else "구간 종료음 출력 완료"
                        updateNotification(lastEventStatus)
                    }
                )
                lastEventStatus = String.format("실행 중 (%.2f초 × %d회)", intervalMs / 1000.0, repeats)
                updateNotification(lastEventStatus)
            }

            ACTION_STOP_SET -> {
                audioEngine.cancelScheduled()
                lastEventStatus = "정지됨 (대기 중)"
                updateNotification(lastEventStatus)
            }

            ACTION_TOTAL_END -> {
                audioEngine.cancelScheduled()
                audioEngine.playTotalEndImmediate()
                lastEventStatus = "총 시간(30분) 종료음 출력"
                updateNotification(lastEventStatus)
            }

            ACTION_TEST_TONE -> {
                when (intent.getStringExtra(EXTRA_TONE_TYPE)) {
                    "START" -> audioEngine.playStartImmediate()
                    "TURN" -> audioEngine.playTurnImmediate()
                    "TOTAL_END" -> audioEngine.playTotalEndImmediate()
                    else -> audioEngine.playEndImmediate()
                }
                lastEventStatus = "테스트음 출력 완료"
                updateNotification(lastEventStatus)
            }

            ACTION_SHUTDOWN -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isServiceRunning = false
        lastEventStatus = "서비스 중지됨"
        audioEngine.release()
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundSafe(contentText: String) {
        val notif = buildNotification(contentText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotification(contentText: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(contentText))
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = Intent(this, PhoneMainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("왕오달 수신기 작동 중")
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "왕오달 알림음 수신 서비스",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ShuttlePhone::AudioWakeLock")
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(90 * 60 * 1000L)
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Throwable) {
        }
    }
}
