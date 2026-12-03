package com.shuttlewatch.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.SoundPool
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import java.io.File
import java.io.FileOutputStream
import kotlin.math.PI
import kotlin.math.sin

/**
 * Ultra-low-latency audio engine:
 * 1. Pre-loads synthesized WAV tones into SoundPool (direct native AudioFlinger mixer, <15ms latency).
 * 2. Runs a zero-gain AudioTrack keep-alive loop during active sessions so hardware DAC never sleeps.
 * 3. Schedules multi-interval tones on an URGENT_AUDIO HandlerThread using absolute uptimeMs.
 */
class PhoneLowLatencyAudioEngine(context: Context) {

    private val sampleRate = 44100
    private val soundPool: SoundPool
    private var startSoundId: Int = 0
    private var turnSoundId: Int = 0
    private var endSoundId: Int = 0
    private var totalEndSoundId: Int = 0

    private val audioThread = HandlerThread("PhoneAudioUrgent", Process.THREAD_PRIORITY_URGENT_AUDIO).apply {
        start()
    }
    private val audioHandler = Handler(audioThread.looper)

    @Volatile
    private var keepAliveTrack: AudioTrack? = null

    init {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        soundPool = SoundPool.Builder()
            .setMaxStreams(4)
            .setAudioAttributes(attrs)
            .build()

        val cacheDir = context.cacheDir
        startSoundId = loadTone(cacheDir, "p_start.wav", buildTone(1480.0, 180))
        turnSoundId = loadTone(cacheDir, "p_turn.wav", buildTone(1100.0, 160))
        endSoundId = loadTone(cacheDir, "p_end.wav", buildDoubleTone(1560.0, 140, 55, 1860.0, 220))
        totalEndSoundId = loadTone(cacheDir, "p_total_end.wav", buildTripleTone(1400.0, 140, 50, 1760.0, 140, 50, 2100.0, 320))
    }

    fun setKeepAlive(active: Boolean) {
        if (active) {
            if (keepAliveTrack != null) return
            try {
                val silentSamples = ShortArray(sampleRate / 2) // 0.5s silent loop
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(silentSamples.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()

                track.write(silentSamples, 0, silentSamples.size)
                track.setLoopPoints(0, silentSamples.size, -1)
                track.setVolume(0f)
                track.play()
                keepAliveTrack = track
            } catch (_: Throwable) {
            }
        } else {
            val track = keepAliveTrack
            keepAliveTrack = null
            try {
                track?.stop()
                track?.release()
            } catch (_: Throwable) {
            }
        }
    }

    fun playStartImmediate() {
        soundPool.play(startSoundId, 1.0f, 1.0f, 10, 0, 1.0f)
    }

    fun playTurnImmediate() {
        soundPool.play(turnSoundId, 1.0f, 1.0f, 10, 0, 1.0f)
    }

    fun playEndImmediate() {
        soundPool.play(endSoundId, 1.0f, 1.0f, 10, 0, 1.0f)
    }

    fun playTotalEndImmediate() {
        soundPool.play(totalEndSoundId, 1.0f, 1.0f, 10, 0, 1.0f)
    }

    /**
     * Schedules exact turn and completion tones on URGENT_AUDIO thread anchored to startUptimeMs.
     */
    fun scheduleSet(
        startUptimeMs: Long,
        intervalMs: Long,
        effectiveRepeats: Int,
        endsWithTotalComplete: Boolean,
        onTurnCallback: ((Int) -> Unit)? = null,
        onCompleteCallback: ((Boolean) -> Unit)? = null
    ) {
        cancelScheduled()
        for (rep in 1 until effectiveRepeats) {
            val targetTime = startUptimeMs + (rep * intervalMs)
            audioHandler.postAtTime({
                playTurnImmediate()
                onTurnCallback?.invoke(rep)
            }, targetTime)
        }
        val endTime = startUptimeMs + (effectiveRepeats * intervalMs)
        audioHandler.postAtTime({
            if (endsWithTotalComplete) {
                playTotalEndImmediate()
            } else {
                playEndImmediate()
            }
            onCompleteCallback?.invoke(endsWithTotalComplete)
        }, endTime)
    }

    fun cancelScheduled() {
        audioHandler.removeCallbacksAndMessages(null)
    }

    fun release() {
        cancelScheduled()
        setKeepAlive(false)
        audioThread.quitSafely()
        soundPool.release()
    }

    private fun loadTone(dir: File, filename: String, pcm: ShortArray): Int {
        val file = File(dir, filename)
        writeWavFile(file, pcm)
        return soundPool.load(file.absolutePath, 1)
    }

    private fun buildTone(freqHz: Double, durationMs: Int): ShortArray {
        val count = (sampleRate * durationMs) / 1000
        val fadeSamples = minOf((sampleRate * 4) / 1000, count / 4)
        val out = ShortArray(count)
        for (i in 0 until count) {
            val env = when {
                i < fadeSamples -> i.toDouble() / fadeSamples
                i > count - fadeSamples -> (count - i).toDouble() / fadeSamples
                else -> 1.0
            }
            val angle = 2.0 * PI * i * freqHz / sampleRate
            val wave = 0.85 * sin(angle) + 0.15 * sin(2.0 * angle)
            out[i] = (wave * env * 32000.0).toInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    private fun buildDoubleTone(
        f1: Double, d1: Int,
        gapMs: Int,
        f2: Double, d2: Int
    ): ShortArray {
        val t1 = buildTone(f1, d1)
        val gap = ShortArray((sampleRate * gapMs) / 1000)
        val t2 = buildTone(f2, d2)
        val out = ShortArray(t1.size + gap.size + t2.size)
        System.arraycopy(t1, 0, out, 0, t1.size)
        System.arraycopy(gap, 0, out, t1.size, gap.size)
        System.arraycopy(t2, 0, out, t1.size + gap.size, t2.size)
        return out
    }

    private fun buildTripleTone(
        f1: Double, d1: Int, gap1: Int,
        f2: Double, d2: Int, gap2: Int,
        f3: Double, d3: Int
    ): ShortArray {
        val t1 = buildTone(f1, d1)
        val g1 = ShortArray((sampleRate * gap1) / 1000)
        val t2 = buildTone(f2, d2)
        val g2 = ShortArray((sampleRate * gap2) / 1000)
        val t3 = buildTone(f3, d3)
        val out = ShortArray(t1.size + g1.size + t2.size + g2.size + t3.size)
        var pos = 0
        System.arraycopy(t1, 0, out, pos, t1.size); pos += t1.size
        System.arraycopy(g1, 0, out, pos, g1.size); pos += g1.size
        System.arraycopy(t2, 0, out, pos, t2.size); pos += t2.size
        System.arraycopy(g2, 0, out, pos, g2.size); pos += g2.size
        System.arraycopy(t3, 0, out, pos, t3.size)
        return out
    }

    private fun writeWavFile(file: File, pcm: ShortArray) {
        val dataSize = pcm.size * 2
        val byteRate = sampleRate * 2
        val header = ByteArray(44)
        header[0] = 'R'.code.toByte(); header[1] = 'I'.code.toByte(); header[2] = 'F'.code.toByte(); header[3] = 'F'.code.toByte()
        writeIntLE(header, 4, 36 + dataSize)
        header[8] = 'W'.code.toByte(); header[9] = 'A'.code.toByte(); header[10] = 'V'.code.toByte(); header[11] = 'E'.code.toByte()
        header[12] = 'f'.code.toByte(); header[13] = 'm'.code.toByte(); header[14] = 't'.code.toByte(); header[15] = ' '.code.toByte()
        writeIntLE(header, 16, 16)
        writeShortLE(header, 20, 1)
        writeShortLE(header, 22, 1)
        writeIntLE(header, 24, sampleRate)
        writeIntLE(header, 28, byteRate)
        writeShortLE(header, 32, 2)
        writeShortLE(header, 34, 16)
        header[36] = 'd'.code.toByte(); header[37] = 'a'.code.toByte(); header[38] = 't'.code.toByte(); header[39] = 'a'.code.toByte()
        writeIntLE(header, 40, dataSize)

        val pcmBytes = ByteArray(dataSize)
        for (i in pcm.indices) {
            val v = pcm[i].toInt()
            pcmBytes[i * 2] = (v and 0xFF).toByte()
            pcmBytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }

        FileOutputStream(file).use { fos ->
            fos.write(header)
            fos.write(pcmBytes)
        }
    }

    private fun writeIntLE(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value shr 8) and 0xFF).toByte()
        buf[offset + 2] = ((value shr 16) and 0xFF).toByte()
        buf[offset + 3] = ((value shr 24) and 0xFF).toByte()
    }

    private fun writeShortLE(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value shr 8) and 0xFF).toByte()
    }
}
