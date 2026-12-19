package com.shilapi.diplay.lite

import android.annotation.TargetApi
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sin

object AudioChannelPreview {

    private const val SAMPLE_RATE = 48000
    private const val TONE_DURATION_MS = 600
    private const val FADE_SAMPLES = SAMPLE_RATE * 10 / 1000
    private const val VOLUME = 0.45

    private val requestLock = Object()
    private val generation = AtomicInteger(0)
    private val handler = Handler(Looper.getMainLooper())
    private var pending: Pair<Int, Boolean>? = null
    private val tone = ShortArray(SAMPLE_RATE * TONE_DURATION_MS / 1000) { index ->
        val edge = minOf(index, SAMPLE_RATE * TONE_DURATION_MS / 1000 - 1 - index)
        val envelope = minOf(1.0, edge.toDouble() / FADE_SAMPLES)
        (sin(2.0 * PI * 880.0 * index / SAMPLE_RATE) * envelope * Short.MAX_VALUE * VOLUME).toInt().toShort()
    }

    init {
        Thread { loop() }.apply {
            name = "audio-channel-preview"
            isDaemon = true
            start()
        }
    }

    fun play(activity: android.app.Activity, stream: Int, media: Boolean) {
        synchronized(requestLock) {
            currentActivity = activity
            pending = stream to media
            generation.incrementAndGet()
            requestLock.notifyAll()
        }
    }

    fun close() {
        synchronized(requestLock) {
            pending = null
            generation.incrementAndGet()
            requestLock.notifyAll()
        }
    }

    private fun loop() {
        var lastGeneration = 0
        while (true) {
            val task = synchronized(requestLock) {
                while (generation.get() == lastGeneration) requestLock.wait()
                lastGeneration = generation.get()
                pending.also { pending = null }
            }
            val activity = currentActivity ?: continue
            if (task != null && generation.get() == lastGeneration) {
                playTone(activity, task.first, task.second, lastGeneration)
            }
        }
    }

    private fun playTone(activity: android.app.Activity, stream: Int, media: Boolean, gen: Int) {
        val track = try {
            buildTrack(stream, media, SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO)
        } catch (_: Exception) {
            null
        }
        if (track == null) {
            if (generation.get() == gen) notifyUnavailable(activity, stream)
            return
        }
        try {
            if (track.state != AudioTrack.STATE_INITIALIZED) {
                if (generation.get() == gen) notifyUnavailable(activity, stream)
                return
            }
            if (generation.get() != gen) return
            track.play()
            var offset = 0
            while (offset < tone.size && generation.get() == gen) {
                val written = track.write(tone, offset, minOf(tone.size - offset, FADE_SAMPLES))
                if (written <= 0) {
                    if (generation.get() == gen) notifyUnavailable(activity, stream)
                    return
                }
                offset += written
            }

            synchronized(requestLock) {
                if (generation.get() == gen) {
                    val remaining = (offset - track.playbackHeadPosition).coerceAtLeast(0)
                    if (remaining > 0) requestLock.wait(remaining * 1000L / SAMPLE_RATE + 20)
                }
            }
        } catch (_: Exception) {
            if (generation.get() == gen) notifyUnavailable(activity, stream)
        } finally {
            try {
                track.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun buildTrack(stream: Int, media: Boolean, sampleRate: Int, channelMask: Int): AudioTrack? {
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuffer = AudioTrack.getMinBufferSize(sampleRate, channelMask, encoding)
        if (minBuffer <= 0) return null
        return if (stream <= 0) {

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                buildUsageTrack(media, sampleRate, channelMask, minBuffer)
            } else {
                buildLegacyTrack(sampleRate, channelMask, minBuffer)
            }
        } else {
            @Suppress("DEPRECATION")
            AudioTrack(stream, sampleRate, channelMask, encoding, minBuffer, AudioTrack.MODE_STREAM)
        }
    }

    @TargetApi(23)
    private fun buildUsageTrack(
        media: Boolean,
        sampleRate: Int,
        channelMask: Int,
        minBuffer: Int,
    ): AudioTrack {
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val usage = if (media) AudioAttributes.USAGE_MEDIA else AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
        val contentType = if (media) AudioAttributes.CONTENT_TYPE_MUSIC else AudioAttributes.CONTENT_TYPE_SPEECH
        return AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(usage).setContentType(contentType).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setChannelMask(channelMask).setEncoding(encoding).build())
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(minBuffer)
            .build()
    }

    @Suppress("DEPRECATION")
    private fun buildLegacyTrack(
        sampleRate: Int,
        channelMask: Int,
        minBuffer: Int,
    ): AudioTrack {
        return AudioTrack(
            AudioManager.STREAM_MUSIC,
            sampleRate,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuffer,
            AudioTrack.MODE_STREAM,
        )
    }

    private fun notifyUnavailable(activity: android.app.Activity, stream: Int) {
        handler.post {
            if (!activity.isFinishing) {
                Toast.makeText(activity, "通道 $stream 试听不可用（该 ROM 拒绝此音频流）", Toast.LENGTH_SHORT).show()
            }
        }
    }

    @Volatile var currentActivity: android.app.Activity? = null
}
