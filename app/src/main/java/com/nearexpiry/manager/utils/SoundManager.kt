package com.nearexpiry.manager.utils

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.PI
import kotlin.math.sin

/**
 * Generates short PCM beep tones via [AudioTrack] — far more reliable than
 * [android.media.ToneGenerator] which is silenced on many devices when the
 * notification stream is muted or the volume is low.
 *
 * Single beep → new (unique) barcode
 * Double beep → duplicate barcode
 * Triple beep → barcode/item code is absent from the catalog
 */
@Singleton
class SoundManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val scope = CoroutineScope(Dispatchers.IO)

    // PCM parameters
    private val sampleRate = 44_100
    private val beepFreq   = 1_800.0   // Hz – classic scanner tone
    private val beepMs     = 140       // ms per success pulse
    private val gapMs      = 120L      // ms gap between double-beep pulses

    /** Build a sine-wave PCM buffer with fade-in/out to avoid clicks. */
    private fun buildBeepBuffer(frequency: Double, durationMs: Int): ShortArray {
        val numSamples = sampleRate * durationMs / 1000
        val buf        = ShortArray(numSamples)
        val fadeLen    = minOf(numSamples / 10, 200)
        for (i in 0 until numSamples) {
            val angle  = 2.0 * PI * frequency * i / sampleRate
            var sample = sin(angle)
            if (i < fadeLen)                  sample *= i.toDouble() / fadeLen
            if (i > numSamples - fadeLen)     sample *= (numSamples - i).toDouble() / fadeLen
            buf[i] = (sample * Short.MAX_VALUE * 0.85).toInt().toShort()
        }
        return buf
    }

    private val beepBuffer: ShortArray by lazy { buildBeepBuffer(beepFreq, beepMs) }

    private val lock = Any()
    private val activeTracks = mutableSetOf<AudioTrack>()

    /** Play a generated tone immediately on the IO dispatcher. */
    private fun playOnce(buffer: ShortArray, durationMs: Int) {
        var track: AudioTrack? = null
        try {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val format = AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val created = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minBuf, buffer.size * 2))
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            if (created.state != AudioTrack.STATE_INITIALIZED) {
                runCatching { created.release() }
                return
            }
            track = created
            synchronized(lock) { activeTracks.add(created) }
            created.write(buffer, 0, buffer.size)
            created.play()
            // Release after playback finishes
            scope.launch {
                delay(durationMs.toLong() + 60)
                releaseTrack(created)
            }
        } catch (_: Exception) {
            track?.let { releaseTrack(it) }
        }
    }

    private fun releaseTrack(track: AudioTrack) {
        val removed = synchronized(lock) { activeTracks.remove(track) }
        if (removed) {
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    /** Single short beep – used for new (unique) barcodes. */
    fun playSingleBeep() {
        scope.launch { playOnce(beepBuffer, beepMs) }
    }

    /** Double beep – used for duplicate barcodes. */
    fun playDoubleBeep() {
        scope.launch {
            playOnce(beepBuffer, beepMs)
            delay(beepMs.toLong() + gapMs)
            playOnce(beepBuffer, beepMs)
        }
    }

    /**
     * Three success-tone pulses used as the warning for a barcode that is not
     * present in the catalog. The matching tone keeps audio consistent while
     * the three-pulse pattern remains immediately recognisable as a warning.
     */
    fun playWarningTripleBeep() {
        scope.launch {
            repeat(3) { index ->
                playOnce(beepBuffer, beepMs)
                if (index < 2) delay(beepMs.toLong() + gapMs)
            }
        }
    }

    /** Compatibility alias for existing callers. */
    fun playErrorBeep() = playWarningTripleBeep()

    /** Legacy alias. */
    fun playBeep() = playSingleBeep()

    fun release() {
        val tracks = synchronized(lock) {
            activeTracks.toList().also { activeTracks.clear() }
        }
        tracks.forEach { track ->
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }
}
