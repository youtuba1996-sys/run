package com.shuttlewatch.app

import android.content.Intent
import android.os.Build
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import java.nio.charset.StandardCharsets

class PhoneListenerService : WearableListenerService() {

    override fun onMessageReceived(messageEvent: MessageEvent) {
        // If PhoneAudioService is already running in foreground, its direct MessageClient listener
        // handles the event immediately with <5ms latency; skip duplicate startService dispatch.
        if (PhoneAudioService.isServiceRunning) return

        val path = messageEvent.path
        val payload = String(messageEvent.data, StandardCharsets.UTF_8)

        val intent = Intent(this, PhoneAudioService::class.java)
        when (path) {
            "/shuttle/start" -> {
                val parts = payload.split("|")
                val intervalMs = parts.getOrNull(0)?.toLongOrNull() ?: 5760L
                val repeats = parts.getOrNull(1)?.toIntOrNull() ?: 1
                val endsTotal = (parts.getOrNull(2)?.toIntOrNull() ?: 0) == 1
                intent.action = PhoneAudioService.ACTION_START_SET
                intent.putExtra(PhoneAudioService.EXTRA_INTERVAL_MS, intervalMs)
                intent.putExtra(PhoneAudioService.EXTRA_REPEATS, repeats)
                intent.putExtra(PhoneAudioService.EXTRA_ENDS_TOTAL, endsTotal)
            }

            "/shuttle/stop" -> {
                intent.action = PhoneAudioService.ACTION_STOP_SET
            }

            "/shuttle/total_end" -> {
                intent.action = PhoneAudioService.ACTION_TOTAL_END
            }

            "/shuttle/test" -> {
                intent.action = PhoneAudioService.ACTION_TEST_TONE
                intent.putExtra(PhoneAudioService.EXTRA_TONE_TYPE, payload)
            }

            "/shuttle/arm" -> {
                intent.action = PhoneAudioService.ACTION_ARM
                intent.putExtra(PhoneAudioService.EXTRA_KEEP_ALIVE, payload == "1")
            }

            else -> return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }
}
