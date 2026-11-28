package com.shuttlewatch.app

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.sin

class TonePlayer {
    private val sampleRate = 44100
    private val executor = Executors.newSingleThreadExecutor()

    private val startPcm: ShortArray = buildTone(freqHz = 1400.0, durationMs = 200)
    private val turnPcm: ShortArray = buildTone(freqHz = 1050.0, durationMs = 180)
    private val endPcm: ShortArray = buildDoubleTone(
        freqHz1 = 1600.0,
        durationMs1 = 170,
        gapMs = 70,
        freqHz2 = 1800.0,
        durationMs2 = 280
    )

    fun playStart() {
        playAsync(startPcm)
    }

    fun playTurn() {
        playAsync(turnPcm)
    }

    fun playEnd() {
        playAsync(endPcm)
    }

    fun release() {
        executor.shutdownNow()
    }

    private fun playAsync(pcm: ShortArray) {
        if (executor.isShutdown) return
        executor.execute {
            var track: AudioTrack? = null
            try {
                val minBufBytes = AudioTrack.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(4096)

                track = AudioTrack.Builder()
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
                    .setBufferSizeInBytes(minBufBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                track.play()
                track.write(pcm, 0, pcm.size)
                // Brief tail silence so hardware buffer flushes cleanly before stop()
                val tailSilence = ShortArray(sampleRate / 25)
                track.write(tailSilence, 0, tailSilence.size)
            } catch (_: Throwable) {
                // Ignore audio interruption during shutdown
            } finally {
                try {
                    track?.stop()
                } catch (_: Throwable) {
                }
                try {
                    track?.release()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun buildTone(freqHz: Double, durationMs: Int): ShortArray {
        val count = (sampleRate * durationMs) / 1000
        val fadeSamples = minOf((sampleRate * 5) / 1000, count / 4)
        val out = ShortArray(count)
        for (i in 0 until count) {
            val env = when {
                i < fadeSamples -> i.toDouble() / fadeSamples
                i > count - fadeSamples -> (count - i).toDouble() / fadeSamples
                else -> 1.0
            }
            val angle = 2.0 * PI * i * freqHz / sampleRate
            // Blend fundamental + slight 2nd harmonic for clearer output on watch speaker
            val wave = 0.85 * sin(angle) + 0.15 * sin(2.0 * angle)
            out[i] = (wave * env * 32000.0).toInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    private fun buildDoubleTone(
        freqHz1: Double,
        durationMs1: Int,
        gapMs: Int,
        freqHz2: Double,
        durationMs2: Int
    ): ShortArray {
        val t1 = buildTone(freqHz1, durationMs1)
        val gap = ShortArray((sampleRate * gapMs) / 1000)
        val t2 = buildTone(freqHz2, durationMs2)
        val combined = ShortArray(t1.size + gap.size + t2.size)
        System.arraycopy(t1, 0, combined, 0, t1.size)
        System.arraycopy(gap, 0, combined, t1.size, gap.size)
        System.arraycopy(t2, 0, combined, t1.size + gap.size, t2.size)
        return combined
    }
}
