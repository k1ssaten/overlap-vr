package io.github.haor.overlap

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

/** Short soft tones, so that the user need not read. */
enum class Chime(private vararg val notes: Double) {
    FOUND(659.0),
    MEASURED(784.0),
    ALIGNED(659.0, 988.0);

    fun play() {
        val gap = RATE / 9
        val n = gap * (notes.size - 1) + RATE / 2
        val wave = ShortArray(n)
        for ((k, f) in notes.withIndex()) for (i in 0 until n - k * gap) {
            val t = i / RATE.toDouble()
            val v = sin(2 * PI * f * t) * min(1.0, t / .006) * exp(-t * 9) * .22
            wave[i + k * gap] = (wave[i + k * gap] + v * Short.MAX_VALUE).toInt().toShort()
        }
        val track =
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(2 * n)
                .build()
        track.write(wave, 0, n)
        track.setNotificationMarkerPosition(n - 1)
        track.setPlaybackPositionUpdateListener(
            object : AudioTrack.OnPlaybackPositionUpdateListener {
                override fun onMarkerReached(t: AudioTrack) = t.release()

                override fun onPeriodicNotification(t: AudioTrack) = Unit
            }
        )
        track.play()
    }

    private companion object {
        const val RATE = 44100
    }
}
