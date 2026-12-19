package com.shilapi.xcertplay.media

import android.media.AudioAttributes
import android.media.AudioFormat as AndroidAudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import com.shilapi.xcertplay.airplay.MediaSink
import com.shilapi.xcertplay.airplay.MicrophoneConfig
import com.shilapi.xcertplay.airplay.VideoCodec
import com.shilapi.xcertplay.airplay.toHexString
import com.shilapi.xcertplay.diag.boundedTrace
import com.shilapi.xcertplay.media.BandwidthMonitor
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.TimeUnit

class AndroidMediaSink(
    surface: Surface? = null,
    private val videoWidth: Int = 1280,
    private val videoHeight: Int = 720,
    private val preferSoftwareHevcDecoder: Boolean = false,
    private val advancedAudioChannelMapping: Boolean = false,
    onScreenStreamActiveChanged: ((Int, Boolean) -> Unit)? = null,
    private val mediaBufferMillis: Int = MediaAudioBuffer.DEFAULT_MILLIS,

    private val audioPrebufferEnabled: Boolean = true,
    private val onAudioDiagnostic: (String) -> Unit = {},

    private val onPhoneChannelActive: ((Boolean) -> Unit)? = null,

    private val navigationDuckPercent: () -> Int = { 100 },

    private val mediaStreamOverride: Int = 0,
    private val navStreamOverride: Int = 0,

    private val callsRoutedToMedia: () -> Boolean = { false },

    private val voiceRoutedToMedia: () -> Boolean = { false },

    private val onVideoOutputSizeChanged: ((Int, Int) -> Unit)? = null,

    private val microphoneSystemSnapshot: () -> String = { "" },

    private val networkDiagnostics: () -> String = { "" },

    private val microphoneMuteRestore: (() -> String)? = null,

    private val rootMicSource: RootMicSource? = null,

    private val keepAliveUplink: Boolean = false,

    private val microphoneGainDb: () -> Int = { 0 },

    private val onMediaPlaybackStarted: (() -> Unit)? = null,

    private val onMediaStall: (() -> Unit)? = null,

    private val videoVsyncPacing: Boolean = false,

    private val videoNoCoalesce: Boolean = false,
) : MediaSink {

    private class VsyncPacer {
        private val thread = HandlerThread("carplay-vsync")
        private val handler: Handler
        @Volatile var seq: Long = 0L
            private set

        init {
            thread.start()
            handler = Handler(thread.looper)
            handler.post {
                try {
                    val choreographer = Choreographer.getInstance()
                    choreographer.postFrameCallback(object : Choreographer.FrameCallback {
                        override fun doFrame(frameTimeNanos: Long) {
                            seq++
                            choreographer.postFrameCallback(this)
                        }
                    })
                } catch (error: Throwable) {
                    Log.w("xcertplay-usb", "vsync pacer unavailable: ${error.javaClass.simpleName}")
                }
            }
        }

        fun close() {

            runCatching { thread.quit() }
        }
    }

    private val vsyncPacer: VsyncPacer? = if (videoVsyncPacing) {
        Log.i("xcertplay-usb", "video vsync pacing: enabled")
        VsyncPacer()
    } else null

    init {
        if (videoNoCoalesce) Log.i("xcertplay-usb", "video no-coalesce: enabled")
    }
    private val screenStateLock = Any()
    private val activeScreenTypes = mutableSetOf<Int>()
    private val defaultSurface = surface
    @Volatile private var screenStreamActiveChanged = onScreenStreamActiveChanged
    private val surfaces = ConcurrentHashMap<Int, Surface>()
    private val videoDecoders = ConcurrentHashMap<Int, VideoDecoder>()
    private val audioRenderers = ConcurrentHashMap<Int, AudioRenderer>()

    private val audioStreamTypes =
        java.util.Collections.synchronizedSet(java.util.LinkedHashSet<String>())
    private val microphoneUplinks = ConcurrentHashMap<Int, MicrophoneUplink>()

    private val microphoneRetryExecutor =
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "carplay-mic-retry").apply { isDaemon = true }
        }
    private val microphoneRetryFutures =
        ConcurrentHashMap<Int, MutableList<java.util.concurrent.ScheduledFuture<*>>>()
    private val pendingVideoCodec = ConcurrentHashMap<Int, VideoCodec>()
    private val videoRecoveryHandlers = ConcurrentHashMap<Int, () -> Unit>()
    private val videoDiagnosticHandlers = ConcurrentHashMap<Int, (String) -> Unit>()
    private val recoveryPending = AtomicBoolean(false)
    private val recoveryExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "carplay-video-recovery").apply { isDaemon = true }
    }

    private val mediaStallLatch = AtomicBoolean(false)

    @Volatile private var mediaStallVideoLastNs = 0L
    @Volatile private var mediaStallVideoSeen = false
    private val mediaStallMonitor = Thread({
        while (true) {
            try {
                Thread.sleep(5_000)
            } catch (_: InterruptedException) {
                return@Thread
            }
            val callback = onMediaStall ?: continue
            val video = videoDecoders[MEDIA_VIDEO_PAYLOAD_TYPE]
            if (video != null) {
                val videoLastNs = video.lastArrivalNanos()
                if (videoLastNs == 0L) continue
                mediaStallVideoSeen = true
                mediaStallVideoLastNs = videoLastNs
            } else if (!mediaStallVideoSeen) {
                continue
            }
            val now = System.nanoTime()
            val videoSilent = now - mediaStallVideoLastNs > MEDIA_STALL_SILENCE_NS
            if (videoSilent) {
                if (mediaStallLatch.compareAndSet(false, true)) {
                    Log.w(
                        "xcertplay-usb",
                        "media stall: video silent >${MEDIA_STALL_SILENCE_NS / 1_000_000}ms " +
                            "with stream established; reporting to orchestration",
                    )
                    callback()
                }
            } else {
                mediaStallLatch.set(false)
            }
        }
    }, "carplay-media-stall").apply { isDaemon = true; start() }

    private companion object {

        const val MEDIA_VIDEO_PAYLOAD_TYPE = 110
        const val MEDIA_STALL_SILENCE_NS = 300_000_000_000L
    }

    override fun setVideoRecoveryHandler(type: Int, handler: () -> Unit) {
        videoRecoveryHandlers[type] = handler
    }

    override fun setVideoDiagnosticHandler(type: Int, handler: (String) -> Unit) {
        videoDiagnosticHandlers[type] = handler
    }

    private fun requestVideoRecovery(type: Int) {
        if (!recoveryPending.compareAndSet(false, true)) return
        try {
            recoveryExecutor.execute {
                try { videoRecoveryHandlers[type]?.invoke() }
                catch (error: Exception) { Log.w("xcertplay-usb", "Video keyframe request failed", error) }
                finally { recoveryPending.set(false) }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { recoveryPending.set(false) }
    }

    fun setSurface(type: Int, surface: Surface) {
        surfaces[type] = surface
        videoDecoders[type]?.setSurface(surface)
    }

    fun clearSurface(type: Int, surface: Surface) {
        if (surfaces.remove(type, surface)) videoDecoders[type]?.setSurface(null)
    }

    fun setScreenStreamActiveChangedListener(listener: ((Int, Boolean) -> Unit)?) {
        synchronized(screenStateLock) {
            screenStreamActiveChanged = listener
            activeScreenTypes.forEach { listener?.invoke(it, true) }
        }
    }

    override fun onVideoCodec(type: Int, codec: VideoCodec) {
        pendingVideoCodec[type] = codec
    }

    override fun onVideoConfig(type: Int, codecData: ByteArray) {
        val codec = pendingVideoCodec[type] ?: VideoCodec.H264
        videoDecoder(type).configure(codec, codecData)
    }

    override fun onVideoFrame(type: Int, naluBytes: ByteArray) {
        videoDecoder(type).submit(naluBytes)
    }

    override fun onScreenStreamActive(type: Int, active: Boolean) {
        if (!active) {
            videoRecoveryHandlers.remove(type)
            videoDiagnosticHandlers.remove(type)
            videoDecoders.remove(type)?.close()
            pendingVideoCodec.remove(type)
        }
        synchronized(screenStateLock) {
            if (active) activeScreenTypes.add(type) else activeScreenTypes.remove(type)
            screenStreamActiveChanged?.invoke(type, active)
        }
    }

    override fun onAudioStarted(type: Int, format: AudioFormat, firstSample: Int) {
        noteAudioStreamType(type, format.audioType)
        audioRenderer(type, format).start()
        if (format.audioType == "media") onMediaPlaybackStarted?.invoke()
    }

    private fun noteAudioStreamType(type: Int, audioType: String) {
        if (!audioStreamTypes.add("$type/$audioType")) return
        val summary = synchronized(audioStreamTypes) { audioStreamTypes.joinToString(",") }
        onAudioDiagnostic("Audio: stream types so far=$summary")
    }

    override fun onAudioRtp(type: Int, format: AudioFormat, rtp: ByteArray, sample: Int) {
        audioRenderer(type, format).submit(rtp, sample)
    }

    override fun onAudioStopped(type: Int) {
        audioRenderers.remove(type)?.close()
    }

    override fun onMicrophoneStarted(type: Int, config: MicrophoneConfig) {

        cancelMicrophoneRetries(type)
        startMicrophoneUplink(type, config, retriesLeft = 2)
    }

    private fun startMicrophoneUplink(type: Int, config: MicrophoneConfig, retriesLeft: Int) {

        var uplink = microphoneUplinks[type]
        if (uplink == null) {
            val created = MicrophoneUplink(
                config,
                onAudioDiagnostic,
                microphoneMuteRestore,
                rootMicSource,
                keepAliveUplink,
                microphoneGainDb,
            )
            val raced = microphoneUplinks.putIfAbsent(type, created)
            uplink = raced ?: created
        }
        if (uplink.start()) {
            cancelMicrophoneRetries(type)
            return
        }
        microphoneUplinks.remove(type, uplink)
        if (retriesLeft <= 0) {
            onAudioDiagnostic(
                "Microphone uplink start failed after retries; " +
                    "uplink stays silent until iPhone re-SETUP. snapshot: ${microphoneSystemSnapshot()}",
            )
            return
        }
        val delay = if (retriesLeft == 2) 800L else 2000L

        val selfRef = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.ScheduledFuture<*>?>()
        val future = microphoneRetryExecutor.schedule({
            val pending = microphoneRetryFutures[type]
            val self = selfRef.get()
            if (pending == null || self == null || self.isCancelled || !pending.remove(self)) {
                return@schedule
            }
            startMicrophoneUplink(type, config, retriesLeft - 1)
        }, delay, TimeUnit.MILLISECONDS)
        selfRef.set(future)
        microphoneRetryFutures.getOrPut(type) { mutableListOf() }.add(future)
    }

    private fun cancelMicrophoneRetries(type: Int) {
        microphoneRetryFutures.remove(type)?.forEach { it.cancel(false) }
    }

    override fun onMicrophoneStopped(type: Int) {
        cancelMicrophoneRetries(type)
        microphoneUplinks.remove(type)?.close()
    }

    fun close() {
        synchronized(screenStateLock) {
            activeScreenTypes.forEach { screenStreamActiveChanged?.invoke(it, false) }
            activeScreenTypes.clear()
            screenStreamActiveChanged = null
        }
        videoDecoders.values.forEach(VideoDecoder::close)
        videoDecoders.clear()

        vsyncPacer?.close()
        videoRecoveryHandlers.clear()
        videoDiagnosticHandlers.clear()
        recoveryExecutor.shutdownNow()
        audioRenderers.values.forEach(AudioRenderer::close)
        audioRenderers.clear()
        microphoneUplinks.values.forEach(MicrophoneUplink::close)
        microphoneUplinks.clear()
        microphoneRetryFutures.clear()
        microphoneRetryExecutor.shutdownNow()

        runCatching { mediaStallMonitor.interrupt() }
    }

    private fun videoDecoder(type: Int): VideoDecoder {

        val existing = videoDecoders[type]
        if (existing != null) return existing
        val created = VideoDecoder(
            type,
            surfaces[type] ?: defaultSurface,
            videoWidth,
            videoHeight,
            preferSoftwareHevcDecoder,
            requestKeyFrame = { requestVideoRecovery(type) },
            report = { videoDiagnosticHandlers[type]?.invoke(it) },
            onOutputSizeChanged = onVideoOutputSizeChanged,

            vsyncPacingSeq = { vsyncPacer?.seq ?: 0L },

            noCoalesce = videoNoCoalesce,

            networkDiagnostics = networkDiagnostics,
        )
        return videoDecoders.putIfAbsent(type, created) ?: created
    }

    private fun audioRenderer(type: Int, format: AudioFormat): AudioRenderer {
        val existing = audioRenderers[type]
        if (existing?.format == format) return existing
        return synchronized(this) { audioRendererLocked(type, format) }
    }

    @Synchronized
    private fun audioRendererLocked(type: Int, format: AudioFormat): AudioRenderer {
        val existing = audioRenderers[type]
        if (existing?.format == format) return existing
        existing?.close()
        return AudioRenderer(
            format,
            advancedAudioChannelMapping,
            mediaBufferMillis,

            audioPrebufferEnabled,
            onAudioDiagnostic,
            ::onRendererChannelState,
            mediaStreamOverride,
            navStreamOverride,

            callsRoutedToMedia(),

            voiceRoutedToMedia(),
        ).also { audioRenderers[type] = it }
    }

    private val duckLock = Any()
    @Volatile private var navigationActive = false

    private fun onRendererChannelState(channel: AudioChannel?, active: Boolean) {
        when (channel) {
            AudioChannel.PHONE -> onPhoneChannelActive?.invoke(active)
            AudioChannel.NAVIGATION -> {
                onAudioDiagnostic(
                    "Audio: navigation ${if (active) "start" else "end"} → " +
                        "音乐音量 ${if (active) "${navigationDuckPercent().coerceIn(0, 100)}%" else "100%"}",
                )
                synchronized(duckLock) {
                    navigationActive = active
                    applyDuckLocked()
                }
            }
            AudioChannel.MEDIA -> if (active) synchronized(duckLock) { applyDuckLocked() }
            else -> Unit
        }
    }

    private fun applyDuckLocked() {
        val factor = if (navigationActive) {
            (navigationDuckPercent().coerceIn(0, 100)) / 100f
        } else {
            1f
        }
        audioRenderers.values.forEach { renderer ->
            if (renderer.channel == AudioChannel.MEDIA) renderer.setPlaybackVolume(factor)
        }
    }
}

private class VideoDecoder(
    streamType: Int,
    surface: Surface?,
    private val width: Int,
    private val height: Int,
    private val preferSoftwareHevcDecoder: Boolean,
    private val requestKeyFrame: () -> Unit,
    private val report: (String) -> Unit,
    private val onOutputSizeChanged: ((Int, Int) -> Unit)? = null,

    private val vsyncPacingSeq: () -> Long = { 0L },

    private val noCoalesce: Boolean = false,

    private val networkDiagnostics: () -> String = { "" },
) : Closeable {
    private val queue = VideoDecodeQueue()
    @Volatile private var running = true
    @Volatile private var decoder: MediaCodec? = null
    private var outputSurface: Surface? = surface
    private var lastConfig: VideoJob.Config? = null
    private var renderedFrameLogged = false
    private var submittedFrameLogged = false
    private var duplicateConfigLogged = false

    private var decoderInventoryLogged = false

    private val decoderErrorDetailLogged = AtomicBoolean(false)

    @Volatile private var softwareDecoderDisabled = false

    private var softwareProbeLogged = false

    private var lastDecoderName: String? = null
    private val referenceChain = VideoReferenceChain()

    @Volatile private var renderHold = true

    @Volatile private var renderHoldSinceNs = System.nanoTime()

    private var holdSkippedFrames = 0

    private var lastRenderRequestNs = 0L

    private var lastRenderVsyncSeq = 0L

    private class PendingOutput(val index: Int, val enqueuedNs: Long)
    private val pendingOutputs = java.util.ArrayDeque<PendingOutput>()

    private val inputSubmitNs = java.util.ArrayDeque<Long>()

    @Volatile private var lastFrameKeyFrame = true

    private var keyframeRequestsWithoutRender = 0
    private var keyframeStallReported = false
    private var lastKeyFrameRequestNs = 0L

    private var lastRenderNanos = 0L
    private var lastStallRecoveryNanos = 0L

    private var lastStallReportNanos = 0L

    private var firstRenderNanos = 0L

    private val stats = VideoStats(if (streamType == 110) "" else " stream=$streamType")
    private val thread = Thread(::run, "carplay-video").apply { isDaemon = true; start() }

    fun configure(codec: VideoCodec, codecData: ByteArray) {
        queue.offer(VideoJob.Config(codec, codecData))
    }

    fun submit(nalus: ByteArray) {
        stats.onReceived(nalus.size)
        BandwidthMonitor.onVideoBytes(nalus.size)
        queue.offer(VideoJob.Frame(nalus))
    }

    fun lastArrivalNanos(): Long = stats.lastArrivalNanos()

    fun setSurface(surface: Surface?) {
        queue.offer(VideoJob.SurfaceChanged(surface))
    }

    override fun close() {
        running = false
        thread.interrupt()
    }

    private fun run() {

        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        } catch (error: Throwable) {
            report("Video: setThreadPriority(-8) refused ${error.javaClass.simpleName}")
        }
        try {
            while (running) {
                val job = queue.poll(5)
                try {
                    when (job) {
                        is VideoJob.Config -> configureDecoder(job)
                        is VideoJob.Frame -> {
                            if (System.nanoTime() - job.receivedNs > MAX_FRAME_AGE_NS) {

                                stats.onBacklog()
                                queue.discardFrames()
                                recover(
                                    "video backlog exceeded ${MAX_FRAME_AGE_NS / 1_000_000} ms",
                                    rebuildDecoder = false,
                                )
                            } else feed(job.nalus)
                        }
                        is VideoJob.SurfaceChanged -> changeSurface(job.surface)

                        is VideoJob.Resync -> recover("video queue overflow", rebuildDecoder = false)
                        null -> Unit
                    }
                    decoder?.let(::drainOutput)
                    stats.logIfDue()?.let { report(withWifiSample(it)) }
                    maybeRecoverRenderStall()
                    if (referenceChain.needsKeyFrame && lastConfig != null && outputSurface != null) requestKeyFrameIfDue()
                } catch (error: Exception) {
                    if (running) Log.e(TAG, "video decoder job failed: ${job?.javaClass?.simpleName} | ${error.boundedTrace()}")
                    if (running) report(errorReport("decoder error", error))
                    fallBackFromSoftwareDecoder(error)
                    releaseDecoder()
                    referenceChain.reset()
                    beginRenderHold("decoder error")
                    requestKeyFrameIfDue()
                } catch (error: Throwable) {

                    if (running) Log.e(TAG, "video decoder job crashed: ${job?.javaClass?.simpleName} | ${error.boundedTrace()}")
                    if (running) report(errorReport("decoder crashed", error))
                    fallBackFromSoftwareDecoder(error)
                    releaseDecoder()
                    referenceChain.reset()
                    beginRenderHold("decoder crashed")
                    requestKeyFrameIfDue()
                }
            }
        } catch (_: InterruptedException) {

        } finally {
            releaseDecoder()
        }
    }

    private fun maybeRecoverRenderStall() {
        if (lastRenderNanos == 0L || renderHold || outputSurface == null || lastConfig == null) return
        val now = System.nanoTime()
        if (lastStallRecoveryNanos != 0L && now - lastStallRecoveryNanos < RENDER_STALL_RECOVERY_INTERVAL_NS) return
        if (now - lastRenderNanos < RENDER_STALL_THRESHOLD_NS) return
        val lastArrival = stats.lastArrivalNanos()
        if (lastArrival == 0L || now - lastArrival > RENDER_STALL_THRESHOLD_NS) return
        lastStallRecoveryNanos = now

        if (lastStallReportNanos == 0L ||
            now - lastStallReportNanos >= RENDER_STALL_REPORT_INTERVAL_NS
        ) {
            lastStallReportNanos = now
            report("render stall: frames arriving but none rendered for ${RENDER_STALL_THRESHOLD_NS / 1_000_000} ms — request keyframe (incoming call/Siri stream reset)")
        }
        recover("video render stall (frames arriving, none rendered)", rebuildDecoder = false)
    }

    private fun beginRenderHold(reason: String) {
        renderHold = true
        renderHoldSinceNs = System.nanoTime()
        holdSkippedFrames = 0
        Log.i(TAG, "video render hold begin: $reason")
    }

    private fun releaseRenderHold(reason: String) {
        if (!renderHold) return
        renderHold = false
        renderHoldSinceNs = 0L
        report("render hold released: $reason")
    }

    private fun maybeReleaseStaleRenderHold() {
        if (!renderHold) return
        val since = renderHoldSinceNs
        if (since == 0L) return
        if (System.nanoTime() - since < RENDER_HOLD_FALLBACK_NS) return
        releaseRenderHold(
            "fallback timeout: no IDR within ${RENDER_HOLD_FALLBACK_NS / 1_000_000}ms " +
                "(resume non-IDR decoding; picture may glitch)",
        )
    }

    private fun configureDecoder(config: VideoJob.Config) {
        val previous = lastConfig
        if (
            decoder != null &&
            previous?.codec == config.codec &&
            previous.codecData.contentEquals(config.codecData)
        ) {
            if (!duplicateConfigLogged) {
                duplicateConfigLogged = true
                Log.i(TAG, "video decoder config unchanged; keeping existing decoder")
            }
            return
        }
        lastConfig = config
        duplicateConfigLogged = false
        releaseDecoder()
        referenceChain.reset()
        beginRenderHold("decoder reconfigured")
        val surface = outputSurface ?: return
        val codec = config.codec
        val codecData = config.codecData
        val mime = if (codec == VideoCodec.H265) MediaFormat.MIMETYPE_VIDEO_HEVC
        else MediaFormat.MIMETYPE_VIDEO_AVC
        if (!decoderInventoryLogged) {
            decoderInventoryLogged = true
            report(
                "Video: $mime decoders=${decoderNamesFor(mime)} " +
                    "software=${softwareDecoderNameFor(mime) ?: "none"} " +
                    "preferSoftware=$preferSoftwareHevcDecoder " +
                    "probe=${codecProbeNote()}",
            )
        }
        val csd = if (codec == VideoCodec.H265) {
            MediaCodecSupport.hevcCodecSpecificData(codecData).takeIf { it.isNotEmpty() }
                ?.let { listOf(it) } ?: emptyList()
        } else {
            val (sps, pps) = MediaCodecSupport.avcParameterSets(codecData)
            listOfNotNull(
                sps.takeIf { it.isNotEmpty() }?.let { START_CODE + it },
                pps.takeIf { it.isNotEmpty() }?.let { START_CODE + it },
            )
        }

        val attempts = listOf(
            DecoderAttempt(tuned = true),
            DecoderAttempt(tuned = false),
        )
        var next: MediaCodec? = null
        var chosenName: String? = null
        var chosenSrc: String? = null
        for (attempt in attempts) {
            next = tryConfigure(mime, csd, surface, attempt)
            if (next != null) {
                chosenName = attempt.name
                chosenSrc = attempt.nameSrc
                break
            }
        }
        if (next == null) {
            report("decoder configuration failed mime=$mime size=${width}x$height")
        }
        decoder = next
        renderedFrameLogged = false
        submittedFrameLogged = false
        if (next != null) {

            val probed = codecName(next)
            val name = if (probed != UNKNOWN_CODEC_NAME) probed else (chosenName ?: probed)
            val src = when {
                probed != UNKNOWN_CODEC_NAME -> "exact"
                chosenSrc != null -> chosenSrc
                else -> "none"
            }
            lastDecoderName = chosenName
            report("decoder=$name decoderSrc=$src mime=$mime size=${width}x$height")
            Log.i(
                TAG,
                "video decoder configured name=$name src=$src mime=$mime size=${width}x$height",
            )
        }
    }

    private data class DecoderAttempt(
        val tuned: Boolean,
        var name: String? = null,
        var nameSrc: String? = null,
    )

    private fun buildFormat(mime: String, csd: List<ByteArray>, tuned: Boolean): MediaFormat =
        MediaFormat.createVideoFormat(mime, width, height).apply {

            if (tuned && Build.VERSION.SDK_INT > 22) {
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_SIZE)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
            }
            csd.forEachIndexed { index, bytes -> setByteBuffer("csd-$index", ByteBuffer.wrap(bytes)) }
        }

    private fun tryConfigure(
        mime: String,
        csd: List<ByteArray>,
        surface: Surface,
        attempt: DecoderAttempt,
    ): MediaCodec? {
        var candidate: MediaCodec? = null
        return try {
            val format = buildFormat(mime, csd, attempt.tuned)
            val codec = createDecoder(mime, attempt)
            candidate = codec
            if (attempt.tuned && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                codec.codecInfo.getCapabilitiesForType(mime).isFeatureSupported("low-latency")) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            codec.configure(format, surface, null, 0)
            codec.start()
            codec
        } catch (error: Exception) {
            runCatching { candidate?.release() }
            Log.w(
                TAG,
                "video decoder configure failed tuned=${attempt.tuned} mime=$mime size=${width}x$height",
                error,
            )
            null
        }
    }

    private fun createDecoder(mime: String, attempt: DecoderAttempt): MediaCodec {

        if (preferSoftwareHevcDecoder && !softwareDecoderDisabled) {

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                val software = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull {
                    !it.isEncoder && it.isSoftwareDecoder() && mime in it.supportedTypes
                }
                if (software != null) {
                    try {
                        attempt.name = software.name
                        attempt.nameSrc = "exact"
                        return MediaCodec.createByCodecName(software.name)
                    } catch (error: Exception) {
                        Log.w(TAG, "software decoder unavailable name=${software.name} mime=$mime", error)
                    }
                }
            } else {

                val name = probeSoftwareDecoderName(mime)
                if (!softwareProbeLogged) {
                    softwareProbeLogged = true
                    report(
                        "Video: software decoder probe mime=$mime name=${name ?: "none"} " +
                            "probe=${codecProbeNote()}",
                    )
                }
                if (name != null) {
                    try {
                        attempt.name = name
                        attempt.nameSrc = "exact"
                        return MediaCodec.createByCodecName(name)
                    } catch (error: Exception) {
                        Log.w(TAG, "software decoder unavailable name=$name mime=$mime", error)
                    }
                }
            }
        }

        attempt.name = defaultDecoderNameFor(mime)
        attempt.nameSrc = if (attempt.name != null) "inferred" else null
        return MediaCodec.createDecoderByType(mime)
    }

    private fun MediaCodecInfo.isSoftwareDecoder(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            isSoftwareOnly
        } else {
            name.startsWith("OMX.google.") || name.startsWith("c2.android.") ||
                name.startsWith("c2.soft.")
        }

    private fun changeSurface(surface: Surface?) {
        if (outputSurface === surface) return
        outputSurface = surface
        if (surface == null) {
            releaseDecoder()
            Log.i(TAG, "video decoder detached from surface")
            return
        }
        val codec = decoder
        if (codec != null) {

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                try {

                    discardPendingOutputs(codec)
                    codec.setOutputSurface(surface)
                    Log.i(TAG, "video decoder output surface updated")

                    beginRenderHold("surface swapped (setOutputSurface)")

                    forceKeyFrameRequest("surface reattached")
                    return
                } catch (error: Exception) {
                    Log.w(TAG, "video decoder output surface update failed; reconfiguring", error)
                }
            }
        }
        releaseDecoder()

        beginRenderHold("surface reattached after reconfigure")
        lastConfig?.let(::configureDecoder)
        if (decoder != null) forceKeyFrameRequest("surface reattached after reconfigure")
    }

    private fun forceKeyFrameRequest(reason: String) {
        Log.i(TAG, "video keyframe requested early ($reason)")
        lastKeyFrameRequestNs = System.nanoTime()
        requestKeyFrame()
    }

    private fun feed(nalus: ByteArray) {
        val annexB = MediaCodecSupport.toAnnexB(nalus)
        val config = lastConfig ?: return
        if (outputSurface == null) return
        if (annexB.isEmpty()) { recover("invalid video access unit"); return }
        val keyFrame = MediaCodecSupport.isRandomAccess(annexB, config.codec)
        lastFrameKeyFrame = keyFrame
        if (!referenceChain.accepts(keyFrame)) {
            requestKeyFrameIfDue()
            return
        }

        if (renderHold && !keyFrame) {
            holdSkippedFrames++
            requestKeyFrameIfDue()

            maybeReleaseStaleRenderHold()
            return
        }
        if (decoder == null) configureDecoder(config)
        val codec = decoder ?: return
        if (!submittedFrameLogged) {
            submittedFrameLogged = true
            Log.i(
                TAG,
                "video decoder first input avcc=${nalus.size} annexB=${annexB.size} " +
                    "head=${annexB.take(16).joinToString("") { "%02x".format(it.toInt() and 0xff) }}",
            )
        }
        val index = VideoInputPump.acquire(
            running = { running }, drain = { drainOutput(codec) },
            dequeue = { codec.dequeueInputBuffer(INPUT_TIMEOUT_US) },
        )
        if (index < 0) { stats.onInputStalled(); recover("video decoder input stalled"); return }
        val input = codecInputBuffer(codec, index)
        if (input == null) {

            report(
                "Video: input buffer unavailable index=$index " +
                    "inputBuffers=${runCatching { codec.inputBuffers?.size }.getOrNull()} " +
                    "api=${Build.VERSION.SDK_INT}",
            )
            releaseDecoder()
            referenceChain.reset()
            beginRenderHold("input buffer unavailable")
            requestKeyFrameIfDue()
            return
        }
        input.clear()
        if (annexB.size <= input.remaining()) {
            input.put(annexB)
            codec.queueInputBuffer(index, 0, annexB.size, System.nanoTime() / 1000, 0)
            inputSubmitNs.addLast(System.nanoTime())
            referenceChain.onQueued()

            if (keyFrame) {
                releaseRenderHold("keyframe queued (skipped non-IDR=$holdSkippedFrames)")
                holdSkippedFrames = 0
            }
        } else {
            recover("video frame exceeded codec input capacity")
            return
        }
        drainOutput(codec)
    }

    private fun errorReport(prefix: String, error: Throwable): String {
        val detail = error.message?.let { ": $it" } ?: ""

        val frameKind = if (lastFrameKeyFrame) "IDR" else "non-IDR"
        if (!decoderErrorDetailLogged.compareAndSet(false, true)) {
            return "$prefix ${error.javaClass.simpleName}$detail lastFrame=$frameKind; waiting for keyframe"
        }
        val frames = error.stackTrace.take(ERROR_STACK_FRAMES)
            .joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
        return "$prefix ${error.javaClass.simpleName}$detail lastFrame=$frameKind; waiting for keyframe stack=$frames"
    }

    private fun fallBackFromSoftwareDecoder(error: Throwable) {
        if (!preferSoftwareHevcDecoder || softwareDecoderDisabled) return
        softwareDecoderDisabled = true
        report(
            "Video: 软解在本机不可用（${error.javaClass.simpleName}" +
                (error.message?.let { ": $it" } ?: "") + "），已自动回落默认解码器",
        )

        report(
            "Video: 软解回退诊断 from=software target=${lastDecoderName ?: "unknown"} " +
                "reason=${error.javaClass.simpleName}",
        )
    }

    private fun recover(reason: String, rebuildDecoder: Boolean = true) {

        val rebuild = rebuildDecoder || Build.VERSION.SDK_INT < Build.VERSION_CODES.P
        Log.w(TAG, "Video recovery: $reason; waiting for keyframe")
        stats.onRecovery()
        report("recovery: $reason; waiting for keyframe" + if (rebuild) "" else " (flush decoder)")
        beginRenderHold("recover: $reason")
        if (rebuild) {

            releaseDecoder()
        } else {

            flushDecoder()
        }
        referenceChain.reset()
        requestKeyFrameIfDue()
    }

    private fun flushDecoder() {
        val codec = decoder ?: return

        discardPendingOutputs(codec)
        try {
            codec.flush()
            stats.onFlush()

            inputSubmitNs.clear()
        } catch (error: Exception) {
            Log.w(TAG, "video decoder flush failed; rebuilding instead", error)
            releaseDecoder()
        }
    }

    private fun requestKeyFrameIfDue() {
        val now = System.nanoTime()
        if (lastKeyFrameRequestNs != 0L && now - lastKeyFrameRequestNs < 1_000_000_000L) return
        lastKeyFrameRequestNs = now

        keyframeRequestsWithoutRender++
        if (keyframeRequestsWithoutRender == KEYFRAME_STALL_REPORT_AFTER && !keyframeStallReported) {
            keyframeStallReported = true
            report(
                "recovery stalled: keyframe requested $keyframeRequestsWithoutRender times " +
                    "with no rendered frame; control channel may be dead",
            )
        }
        requestKeyFrame()
    }

    private fun drainOutput(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()

        var pendingIndex = -1

        var pendingSinceNs = 0L
        fun renderPending(): Boolean {

            maybeReleaseStaleRenderHold()

            val queued = if (noCoalesce) {
                synchronized(pendingOutputs) {
                    if (pendingOutputs.isEmpty()) null else pendingOutputs.removeFirst()
                }
            } else null
            val index = if (noCoalesce) (queued?.index ?: -1) else pendingIndex
            if (index >= 0) {

                val nowNs = System.nanoTime()

                val vsyncSeq = vsyncPacingSeq()
                val vsyncDriven = vsyncSeq != 0L
                val due = if (vsyncDriven) {
                    lastRenderRequestNs == 0L || lastRenderVsyncSeq != vsyncSeq
                } else {
                    lastRenderRequestNs == 0L || nowNs - lastRenderRequestNs >= RENDER_MIN_INTERVAL_NS
                }
                val render = outputSurface != null && !renderHold && due

                if (!render && !noCoalesce && outputSurface != null && !renderHold && !due) {
                    stats.onDueGated()
                }
                if (render) {
                    lastRenderRequestNs = nowNs
                    if (vsyncDriven) lastRenderVsyncSeq = vsyncSeq

                    val enqueuedNs = if (noCoalesce) (queued?.enqueuedNs ?: nowNs) else pendingSinceNs
                    if (enqueuedNs > 0) stats.onHold(nowNs - enqueuedNs)
                }

                if (render || !noCoalesce) {
                    if (noCoalesce) {
                        try {
                            codec.releaseOutputBuffer(index, render)
                        } catch (_: Exception) {

                        }
                    } else {
                        codec.releaseOutputBuffer(index, render)
                        pendingIndex = -1
                    }
                } else if (outputSurface != null && !renderHold) {

                    val frame = queued
                    if (frame != null) synchronized(pendingOutputs) { pendingOutputs.addFirst(frame) }
                } else {

                    try {
                        codec.releaseOutputBuffer(index, false)
                    } catch (_: Exception) {

                    }
                }
                if (render) {
                    stats.onRendered()
                    lastRenderNanos = nowNs

                    if (firstRenderNanos == 0L) firstRenderNanos = nowNs

                    keyframeRequestsWithoutRender = 0
                    keyframeStallReported = false
                    if (!renderedFrameLogged) {
                        renderedFrameLogged = true
                        report("first frame rendered")
                        Log.i(TAG, "video decoder rendered first frame")
                    }
                }
            }
            return false
        }
        while (running) {
            val index = codec.dequeueOutputBuffer(info, 0)
            when {

                index == MediaCodec.INFO_TRY_AGAIN_LATER -> { renderPending(); return }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    renderPending()
                    logOutputFormat(codec.outputFormat)
                }
                index >= 0 -> {

                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val submittedNs = inputSubmitNs.pollFirst()
                        if (submittedNs != null) {
                            stats.onDecodeLatency(System.nanoTime() - submittedNs)
                        }
                    }

                    if (noCoalesce) {

                        if (renderHold) {
                            codec.releaseOutputBuffer(index, false)
                        } else {

                            val pending = PendingOutput(index, System.nanoTime())

                            var droppedIndex = -1
                            val depth = synchronized(pendingOutputs) {
                                while (pendingOutputs.size >= MAX_PENDING_OUTPUT_FRAMES) {
                                    droppedIndex = pendingOutputs.removeFirst().index
                                }
                                pendingOutputs.addLast(pending)
                                pendingOutputs.size
                            }
                            if (droppedIndex >= 0) {
                                try {
                                    codec.releaseOutputBuffer(droppedIndex, false)
                                } catch (_: Exception) {

                                }
                                stats.onSuperseded()
                            }
                            stats.onPendingDepth(depth)
                        }
                    } else {

                        if (pendingIndex >= 0) {
                            codec.releaseOutputBuffer(pendingIndex, false)
                            stats.onSuperseded()
                        }
                        pendingIndex = index
                        pendingSinceNs = System.nanoTime()
                    }
                }

                else -> { renderPending(); return }
            }
        }
    }

    private fun logOutputFormat(format: MediaFormat) {

        val cropLeft = format.intOrNull("crop-left")
        val cropTop = format.intOrNull("crop-top")
        val cropRight = format.intOrNull("crop-right")
        val cropBottom = format.intOrNull("crop-bottom")
        val codedWidth = if (cropLeft != null && cropRight != null) cropRight - cropLeft + 1
            else format.intOrNull(MediaFormat.KEY_WIDTH) ?: width
        val codedHeight = if (cropTop != null && cropBottom != null) cropBottom - cropTop + 1
            else format.intOrNull(MediaFormat.KEY_HEIGHT) ?: height
        try {
            if (codedWidth > 0 && codedHeight > 0) onOutputSizeChanged?.invoke(codedWidth, codedHeight)
        } catch (error: Throwable) {
            Log.w(TAG, "video output size callback failed", error)
        }
        report("output format requested=${width}x${height} " +
            "coded=${format.intOrNull(MediaFormat.KEY_WIDTH)}x${format.intOrNull(MediaFormat.KEY_HEIGHT)} " +
            "crop=${format.intOrNull("crop-left")},${format.intOrNull("crop-top")}," +
            "${format.intOrNull("crop-right")},${format.intOrNull("crop-bottom")} " +
            "stride=${format.intOrNull(MediaFormat.KEY_STRIDE)} slice=${format.intOrNull(MediaFormat.KEY_SLICE_HEIGHT)} " +
            "color=${format.intOrNull(MediaFormat.KEY_COLOR_STANDARD)}/${format.intOrNull(MediaFormat.KEY_COLOR_RANGE)}/${format.intOrNull(MediaFormat.KEY_COLOR_TRANSFER)}")
        Log.i(
            TAG,
            "video decoder output format " +
                "size=${format.intOrNull(MediaFormat.KEY_WIDTH)}x" +
                "${format.intOrNull(MediaFormat.KEY_HEIGHT)} " +
                "stride=${format.intOrNull(MediaFormat.KEY_STRIDE)} " +
                "slice=${format.intOrNull(MediaFormat.KEY_SLICE_HEIGHT)} " +
                "standard=${format.intOrNull(MediaFormat.KEY_COLOR_STANDARD)} " +
                "range=${format.intOrNull(MediaFormat.KEY_COLOR_RANGE)} " +
                "transfer=${format.intOrNull(MediaFormat.KEY_COLOR_TRANSFER)}",
        )
    }

    private fun discardPendingOutputs(codec: MediaCodec) {
        while (true) {
            val index = synchronized(pendingOutputs) {
                if (pendingOutputs.isEmpty()) -1 else pendingOutputs.removeFirst().index
            }
            if (index < 0) return
            try {
                codec.releaseOutputBuffer(index, false)
            } catch (_: Exception) {

            }
        }
    }

    @Synchronized
    private fun releaseDecoder() {
        val codec = decoder
        decoder = null

        inputSubmitNs.clear()
        if (codec != null) {

            discardPendingOutputs(codec)
            try {
                codec.stop()
            } catch (_: Exception) {

            }
            try {
                codec.release()
            } catch (_: Exception) {

            }
        }
    }

    private fun withWifiSample(line: String): String {
        val anchor = firstRenderNanos
        if (anchor == 0L || System.nanoTime() - anchor > WIFI_SAMPLE_WINDOW_NS) return line
        val sample = try {
            networkDiagnostics()
        } catch (_: Throwable) {
            ""
        }
        return if (sample.isEmpty()) line else "$line sta=$sample"
    }

    private companion object {
        const val TAG = "xcertplay-usb"
        const val MAX_INPUT_SIZE = 8 * 1024 * 1024
        const val INPUT_TIMEOUT_US = 10_000L

        const val ERROR_STACK_FRAMES = 4

        const val KEYFRAME_STALL_REPORT_AFTER = 3

        const val WIFI_SAMPLE_WINDOW_NS = 60_000_000_000L

        const val MAX_FRAME_AGE_NS = 1_100_000_000L

        const val RENDER_MIN_INTERVAL_NS = 16_000_000L

        const val RENDER_STALL_THRESHOLD_NS = 3_000_000_000L
        const val RENDER_STALL_RECOVERY_INTERVAL_NS = 10_000_000_000L

        const val RENDER_STALL_REPORT_INTERVAL_NS = 60_000_000_000L

        const val RENDER_HOLD_FALLBACK_NS = 8_000_000_000L

        const val MAX_PENDING_OUTPUT_FRAMES = 2
        val START_CODE = byteArrayOf(0x00, 0x00, 0x00, 0x01)
    }
}

private fun MediaFormat.intOrNull(key: String): Int? =
    if (!containsKey(key)) {
        null
    } else {
        try {
            getInteger(key)
        } catch (_: Exception) {
            null
        }
    }

private class AudioRenderer(
    val format: AudioFormat,
    private val advancedAudioChannelMapping: Boolean,
    private val mediaBufferMillis: Int,

    private val prebufferEnabled: Boolean,
    private val report: (String) -> Unit,

    private val onChannelState: ((AudioChannel?, Boolean) -> Unit)? = null,

    private val mediaStreamOverride: Int = 0,
    private val navStreamOverride: Int = 0,

    private val callsRoutedToMedia: Boolean = false,

    private val voiceRoutedToMedia: Boolean = false,
) : Closeable {
    private data class AudioPacket(val rtp: ByteArray, val sample: Int)

    private val queue = LinkedBlockingQueue<AudioPacket>(MAX_QUEUED_PACKETS)

    private val mediaLagGuard = if (format.audioType == "media") MediaPacketLagGuard(format.sampleRate) else null
    private var lagRecoveryReports = 0
    @Volatile private var running = true
    @Volatile private var started = false
    private var codec: MediaCodec? = null

    private var nativeOpusDecoder: NativeOpusDecoder? = null
    private var firstSoftwareOpusLogged = false
    private var track: AudioTrack? = null
    private var pcm = ByteArray(64 * 1024)
    private var playbackStarted = false
    private var prebufferBytes = 0
    private var startThresholdBytes = 0

    private var lowWatermarkMs = 0L
    private var watermarkPauseNs = 0L
    private var lowWatermarkLogged = false
    private var fadeApplied = false

    private var fadeInAfterGap = false
    private var lastSampleValue = 0
    private var droppedPacketsLogged = false
    private var firstAacPayloadLogged = false
    private var firstOpusShortPacketLogged = false
    private var firstInputQueuedLogged = false
    private var inputQueued = 0
    private var inputDropped = 0
    private var outputBuffers = 0

    private var decoderSource = ""
    private var aacProbeKind = 0
    private var aacProbeStartNs = 0L
    private var aacProbeInFrames = 0
    private var aacProbeOutBytes = 0L
    private var aacFallbackPending = false
    private var aacFallbackReason = ""
    private var firstPcmLogged = false
    private val packetsReceived = AtomicInteger()
    private val packetsDropped = AtomicInteger()
    private val lastArrivalNs = AtomicLong()
    private val maxArrivalGapMs = AtomicLong()
    private var maxWriteMs = 0L

    private var maxDecodeMs = 0L
    private var statsWindowStartNs = 0L
    private var statsLastUnderruns = 0
    private var bytesPerSecond = 0

    private val processLoad = ProcessLoadSampler()
    private var bufferProgress = AudioBufferProgress(if (format.channels >= 2) 4 else 2)
    private var underrunsAtPlaybackStart = 0
    private var lastPcmWriteNs = 0L
    private var rebufferCount = 0

    private var lastTimestampUs = -1L
    private var lastIncrementUs = 0L
    private var expectedTimestampUs = -1L
    private var silenceScratch = ByteArray(0)

    private var lastPcmTail = ByteArray(0)
    private var packetsCompensated = 0L
    private var gapUsCompensated = 0L

    @Volatile private var routeChannel: AudioChannel? = null
    private var channelActiveNotified = false

    val channel: AudioChannel? get() = routeChannel

    fun setPlaybackVolume(factor: Float) {
        val current = track ?: return
        val volume = factor.coerceIn(0f, 1f)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            runCatching { current.setVolume(volume) }
        } else {

            @Suppress("DEPRECATION")
            runCatching { current.setStereoVolume(volume, volume) }
        }
    }
    private val thread = Thread({

        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        } catch (error: Throwable) {
            Log.w(TAG, "audio thread setThreadPriority refused", error)
            report("Audio: setThreadPriority(-16) refused ${error.javaClass.simpleName} audioType=${format.audioType}")
        }
        run()
    }, "carplay-audio").apply { isDaemon = true }

    fun start() {
        if (started) return
        started = true
        thread.start()
    }

    fun submit(rtp: ByteArray, sample: Int) {
        if (started) {
            packetsReceived.incrementAndGet()
            BandwidthMonitor.onAudioBytes(rtp.size)
            val now = System.nanoTime()
            val previous = lastArrivalNs.getAndSet(now)

            if (previous != 0L) updateMaxArrivalGap((now - previous) / 1_000_000L)

            val removed = mediaLagGuard?.recover(queue, sample, AudioPacket::sample, now) ?: 0
            if (removed > 0) {
                packetsDropped.addAndGet(removed)
                if (lagRecoveryReports < MAX_LAG_RECOVERY_REPORTS) {
                    lagRecoveryReports++
                    report(
                        "Audio: stale media packet backlog recovered audioType=${format.audioType} " +
                            "packetsDiscarded=$removed remaining=${queue.size}",
                    )
                }
            }
        }
        if (!started || !queue.offer(AudioPacket(rtp, sample))) {
            if (started) packetsDropped.incrementAndGet()
            if (started && !droppedPacketsLogged) {
                droppedPacketsLogged = true
                Log.w(TAG, "audio queue full; dropping newest packets to bound latency")
                report("Audio: queue full audioType=${format.audioType}")
            }
        }
    }

    fun lastArrivalNanos(): Long = lastArrivalNs.get()

    override fun close() {
        running = false

        runCatching { track?.stop() }
        thread.interrupt()
    }

    private fun run() {
        try {
            when (format.codec) {
                AudioCodecKind.AAC_LC -> configureCodec(MediaFormat.MIMETYPE_AUDIO_AAC)
                AudioCodecKind.OPUS -> {
                    configureCodec(MediaFormat.MIMETYPE_AUDIO_OPUS)

                    if (codec == null) {
                        nativeOpusDecoder = NativeOpusDecoder.create(format.sampleRate, format.channels)
                        report(
                            "Audio: opus software decoder " +
                                (if (nativeOpusDecoder != null) "ready" else "unavailable") +
                                " type=${format.payloadType} rate=${format.sampleRate} " +
                                "channels=${format.channels}（libopus）",
                        )
                    }
                }
                AudioCodecKind.LPCM -> Unit
            }
            createTrack()
            while (running) {
                queue.poll(AUDIO_POLL_MILLIS, TimeUnit.MILLISECONDS)?.let(::handle)

                codec?.let(::drainCodec)

                checkAacDecoderHealth()
                if (aacFallbackPending) {
                    aacFallbackPending = false
                    performAacFallback()
                }
                maintainPlaybackBuffer()
                logStatsIfDue()
            }
        } catch (_: InterruptedException) {

        } catch (error: Exception) {
            if (running) {
                Log.e(TAG, "audio renderer worker failed | ${error.boundedTrace()}")
                report("Audio: renderer failed audioType=${format.audioType} error=${error.javaClass.simpleName}")
            }
        } catch (error: Throwable) {

            if (running) {
                Log.e(TAG, "audio renderer worker crashed | ${error.boundedTrace()}")
                report("Audio: renderer crashed audioType=${format.audioType} error=${error.javaClass.name}")
            }
        } finally {
            runCatching { logStatsIfDue(force = true) }
            release()
        }
    }

    private fun buildAudioMediaFormat(mime: String): MediaFormat {
        val mediaFormat = MediaFormat().apply {
            setString(MediaFormat.KEY_MIME, mime)
            setInteger(MediaFormat.KEY_SAMPLE_RATE, format.sampleRate)
            setInteger(MediaFormat.KEY_CHANNEL_COUNT, format.channels)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
            if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) {
                setInteger(MediaFormat.KEY_IS_ADTS, 1)
                setByteBuffer("csd-0", ByteBuffer.wrap(aacAudioSpecificConfig()))
            } else {
                setByteBuffer("csd-0", ByteBuffer.wrap(opusHead()))
                setByteBuffer("csd-1", ByteBuffer.wrap(opusCodecDelay()))
                setByteBuffer("csd-2", ByteBuffer.wrap(opusSeekPreRoll()))
            }
        }
        if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) {
            Log.i(
                TAG,
                "audio AAC config rate=${format.sampleRate} channels=${format.channels} " +
                    "csd0=${aacAudioSpecificConfig().toHexString()}",
            )
        }
        return mediaFormat
    }

    private fun configureCodec(mime: String) {
        val mediaFormat = buildAudioMediaFormat(mime)
        if (mime != MediaFormat.MIMETYPE_AUDIO_AAC) {
            codec = createVendorDecoder(mime, mediaFormat, attempt = 1)
            return
        }
        val memoryName = SoftwareDecoderMemory.get(mime)
        if (memoryName != null) {
            val created = createNamedDecoder(memoryName, mime, mediaFormat)
            if (created != null) {
                codec = created
                decoderSource = "remembered"
                armAacProbe(AAC_PROBE_VERIFY)
                report("Audio: decoder source=remembered mime=$mime name=$memoryName type=${format.payloadType}")
                return
            }
            SoftwareDecoderMemory.clear(mime)
            report("Audio: decoder memory dropped mime=$mime name=$memoryName（记忆组件不可用，回到厂商优先）")
        }
        var vendor = createVendorDecoder(mime, mediaFormat, attempt = 1)
        if (vendor == null && running) {

            try {
                Thread.sleep(AAC_VENDOR_RETRY_DELAY_MS)
            } catch (_: InterruptedException) {
                return
            }
            if (running) vendor = createVendorDecoder(mime, mediaFormat, attempt = 2)
        }
        if (vendor != null) {
            codec = vendor
            decoderSource = "vendor"
            armAacProbe(AAC_PROBE_VENDOR)
            report(
                "Audio: decoder source=vendor mime=$mime name=${codecName(vendor)} " +
                    "type=${format.payloadType} probe=armed",
            )
            return
        }
        codec = fallbackToSoftware(mime, mediaFormat, reason = "exception")
    }

    private fun createVendorDecoder(mime: String, mediaFormat: MediaFormat, attempt: Int): MediaCodec? {
        return try {

            if (!codecComponentExists(mime, encoder = false)) {
                report(
                    "Audio: decoder absent，跳过创建 mime=$mime codec=${format.codec} " +
                        "type=${format.payloadType} attempt=$attempt（本机无该组件，创建会原生崩进程）",
                )
                null
            } else {
                report("Audio: creating decoder mime=$mime codec=${format.codec} type=${format.payloadType}")
                val created = MediaCodec.createDecoderByType(mime)
                try {
                    created.configure(mediaFormat, null, null, 0)
                    created.start()
                    Log.i(TAG, "audio decoder configured mime=$mime name=${codecName(created)}")
                    report("Audio: decoder ready mime=$mime name=${codecName(created)} type=${format.payloadType}")
                    created
                } catch (error: Exception) {

                    runCatching { created.release() }
                    throw error
                }
            }
        } catch (error: Exception) {
            Log.e(TAG, "audio decoder configuration failed mime=$mime | ${error.boundedTrace()}")
            report(
                "Audio: decoder unavailable mime=$mime codec=${format.codec} type=${format.payloadType} " +
                    "attempt=$attempt failureClass=${error.javaClass.simpleName}",
            )
            null
        }
    }

    private fun createNamedDecoder(name: String, mime: String, mediaFormat: MediaFormat): MediaCodec? {
        report("Audio: creating named decoder mime=$mime name=$name type=${format.payloadType}")
        return try {
            val created = MediaCodec.createByCodecName(name)
            try {
                created.configure(mediaFormat, null, null, 0)
                created.start()
                created
            } catch (error: Exception) {
                runCatching { created.release() }
                throw error
            }
        } catch (error: Exception) {
            Log.e(TAG, "audio named decoder configuration failed name=$name mime=$mime | ${error.boundedTrace()}")
            report(
                "Audio: named decoder unavailable mime=$mime name=$name " +
                    "failureClass=${error.javaClass.simpleName}",
            )
            null
        }
    }

    private fun softwareDecoderCandidates(mime: String): List<String> {
        val listed = decoderNamesFor(mime).filter(::isSoftwareDecoderName)
        val ordered = LinkedHashSet<String>()
        ordered.addAll(listed)
        for (name in KNOWN_SOFTWARE_DECODERS[mime].orEmpty()) {
            if (name !in ordered) ordered.add(name)
        }
        return ordered.filter { name ->
            name in listed || codecNameDeclaredInRom(name) == true
        }
    }

    private fun fallbackToSoftware(mime: String, mediaFormat: MediaFormat, reason: String): MediaCodec? {
        val candidates = softwareDecoderCandidates(mime)
        for (name in candidates) {
            val created = createNamedDecoder(name, mime, mediaFormat) ?: continue
            decoderSource = "software"
            SoftwareDecoderMemory.remember(mime, name)
            report(
                "Audio: decoder fallback mime=$mime from=vendor to=$name source=software " +
                    "reason=$reason candidates=$candidates",
            )
            armAacProbe(AAC_PROBE_VERIFY)
            return created
        }
        report("Audio: decoder fallback failed mime=$mime from=vendor source=none reason=$reason candidates=$candidates")
        decoderSource = ""
        return null
    }

    private fun armAacProbe(kind: Int) {
        aacProbeKind = kind
        aacProbeStartNs = 0L
        aacProbeInFrames = 0
        aacProbeOutBytes = 0L
    }

    private fun checkAacDecoderHealth() {
        val kind = aacProbeKind
        if (kind == 0) return
        val startNs = aacProbeStartNs
        if (startNs == 0L) return
        if (aacProbeInFrames < AAC_PROBE_MIN_FRAMES) return
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        if (elapsedMs < AAC_PROBE_MIN_MS) return
        val expected = bytesPerSecond.toLong() * elapsedMs / 1000L
        val healthy = expected > 0L && aacProbeOutBytes * 2 >= expected
        if (healthy) {
            aacProbeKind = 0
            val source = decoderSource
            if (kind == AAC_PROBE_VENDOR) SoftwareDecoderMemory.clear(MediaFormat.MIMETYPE_AUDIO_AAC)
            report(
                "Audio: decoder confirmed mime=${MediaFormat.MIMETYPE_AUDIO_AAC} source=$source " +
                    "probeMs=$elapsedMs outBytes=$aacProbeOutBytes inFrames=$aacProbeInFrames " +
                    "ratePct=${if (expected > 0L) aacProbeOutBytes * 100 / expected else 0L}",
            )
            return
        }
        if (elapsedMs < AAC_PROBE_STALL_MS) return
        aacProbeKind = 0
        val reason = if (aacProbeOutBytes == 0L) "no-output" else "insufficient-output"
        val detail = "reason=$reason probeMs=$elapsedMs outBytes=$aacProbeOutBytes inFrames=$aacProbeInFrames"
        if (kind == AAC_PROBE_VENDOR) {
            aacFallbackPending = true
            aacFallbackReason = detail
            report(
                "Audio: decoder unhealthy mime=${MediaFormat.MIMETYPE_AUDIO_AAC} source=vendor " +
                    "$detail -> fallback to software",
            )
        } else {
            report(
                "Audio: decoder unhealthy mime=${MediaFormat.MIMETYPE_AUDIO_AAC} source=$decoderSource " +
                    "$detail（无进一步回落）",
            )
            if (decoderSource == "remembered") SoftwareDecoderMemory.clear(MediaFormat.MIMETYPE_AUDIO_AAC)
        }
    }

    private fun performAacFallback() {
        val reason = aacFallbackReason
        aacFallbackReason = ""
        val previous = codec
        codec = null
        if (previous != null) {
            runCatching { previous.stop() }
            runCatching { previous.release() }
        }

        track?.let { failed ->
            runCatching { failed.pause() }
            runCatching { failed.flush() }
        }
        playbackStarted = false
        prebufferBytes = 0
        fadeApplied = false
        watermarkPauseNs = 0L
        bufferProgress = AudioBufferProgress(if (format.channels >= 2) 4 else 2)
        val mime = MediaFormat.MIMETYPE_AUDIO_AAC
        val mediaFormat = buildAudioMediaFormat(mime)
        codec = fallbackToSoftware(mime, mediaFormat, reason = reason)
    }

    private fun createTrack() {

        report("Audio: creating track type=${format.payloadType} codec=${format.codec} " +
            "rate=${format.sampleRate} channels=${format.channels} audioType=${format.audioType}")
        val encoding = AndroidAudioFormat.ENCODING_PCM_16BIT
        val channelMask = if (format.channels >= 2) AndroidAudioFormat.CHANNEL_OUT_STEREO
        else AndroidAudioFormat.CHANNEL_OUT_MONO
        val minBuffer = AudioTrack.getMinBufferSize(format.sampleRate, channelMask, encoding)
        if (minBuffer <= 0) {
            Log.e(TAG, "AudioTrack buffer size unavailable rate=${format.sampleRate} channels=${format.channels}")
            report("Audio: track unavailable (minBufferSize=$minBuffer) rate=${format.sampleRate}")
            return
        }
        val plan = MediaAudioBuffer.plan(format.audioType, format.sampleRate, format.channels, minBuffer, mediaBufferMillis)
        val frameBytes = if (format.channels >= 2) 4 else 2
        bytesPerSecond = format.sampleRate * frameBytes

        val route = audioRoute()

        val streamOverride = when (routeChannel) {
            AudioChannel.MEDIA -> mediaStreamOverride
            AudioChannel.NAVIGATION -> navStreamOverride
            else -> 0
        }
        var routeLabel: String? = null
        val built = if (streamOverride in 1..20) {
            routeLabel = "streamType=$streamOverride"
            val legacy = try {
                @Suppress("DEPRECATION")
                AudioTrack(
                    streamOverride,
                    format.sampleRate,
                    channelMask,
                    encoding,
                    plan.trackBufferBytes,
                    AudioTrack.MODE_STREAM,
                )
            } catch (error: Throwable) {
                Log.w(TAG, "streamType=$streamOverride rejected by this ROM; falling back to usage-based track", error)
                report("Audio: streamType=$streamOverride rejected by this ROM (${error.javaClass.simpleName}); " +
                    "falling back to usage routing audioType=${format.audioType}")
                null
            }
            if (legacy != null && legacy.state == AudioTrack.STATE_INITIALIZED) {
                legacy
            } else {
                routeLabel = "streamType=$streamOverride(fallback=usage)"
                Log.w(TAG, "streamType=$streamOverride rejected by this ROM (state=${legacy?.state}); " +
                    "falling back to usage-based track")
                report("Audio: streamType=$streamOverride rejected by this ROM (state=${legacy?.state}); " +
                    "falling back to usage routing audioType=${format.audioType}")
                legacy?.release()
                buildUsageRoutedTrack(route, channelMask, encoding, plan.trackBufferBytes)
            }
        } else {
            buildUsageRoutedTrack(route, channelMask, encoding, plan.trackBufferBytes)
        }
        track = built
        val capacityBytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            built.bufferSizeInFrames * frameBytes
        } else {
            plan.trackBufferBytes
        }
        startThresholdBytes = MediaAudioBuffer.startBytesFor(plan.startBytes, capacityBytes, PREBUFFER_WRITE_CHUNK_BYTES)

        if (prebufferEnabled && format.audioType == "media") {
            val leadBytes = (bytesPerSecond.toLong() * PREBUFFER_LEAD_MILLIS / 1000L).toInt()
            if (leadBytes > startThresholdBytes) {
                startThresholdBytes = MediaAudioBuffer.startBytesFor(
                    leadBytes,
                    capacityBytes,
                    PREBUFFER_WRITE_CHUNK_BYTES,
                )
                report(
                    "Audio: media prebuffer lead audioType=${format.audioType} " +
                        "startMs=${startThresholdBytes * 1000L / bytesPerSecond} " +
                        "(planned ${plan.startBytes * 1000L / bytesPerSecond}ms, lead=${PREBUFFER_LEAD_MILLIS}ms)",
                )
            }
        }

        lowWatermarkMs = minOf(
            capacityBytes * 1000L / bytesPerSecond / 4,
            startThresholdBytes * 1000L / bytesPerSecond / 2,
            (capacityBytes - startThresholdBytes) * 1000L / bytesPerSecond,
        )

        val routeFragment = routeLabel?.let { "route=$it " } ?: ""
        report("Audio: ready audioType=${format.audioType} codec=${format.codec} " +
            "rate=${format.sampleRate} channels=${format.channels} " + routeFragment +
            "bufferMs=${capacityBytes * 1000L / bytesPerSecond} startMs=${startThresholdBytes * 1000L / bytesPerSecond} " +
            "lowWaterMs=$lowWatermarkMs")
        Log.i(
            TAG,
            "audio track prepared type=${format.payloadType} audioType=${format.audioType} " +
                "codec=${format.codec} " +
                "rate=${format.sampleRate} channels=${format.channels} " + routeFragment +
                "buffer=${capacityBytes * 1000L / bytesPerSecond}ms start=${startThresholdBytes * 1000L / bytesPerSecond}ms",
        )

        if (routeChannel != null && !channelActiveNotified) {
            channelActiveNotified = true
            onChannelState?.invoke(routeChannel, true)
        }
    }

    private fun buildUsageRoutedTrack(
        route: AudioRoute,
        channelMask: Int,
        encoding: Int,
        trackBufferBytes: Int,
    ): AudioTrack =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {

            val attributes = AudioAttributes.Builder()
                .setUsage(route.usage)
                .setContentType(route.contentType)
                .build()
            AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(
                    AndroidAudioFormat.Builder()
                        .setEncoding(encoding)
                        .setSampleRate(format.sampleRate)
                        .setChannelMask(channelMask)
                        .build(),
                )
                .setBufferSizeInBytes(trackBufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } else {
            val streamType = if (route.usage == AudioAttributes.USAGE_VOICE_COMMUNICATION) {
                AudioManager.STREAM_VOICE_CALL
            } else {
                AudioManager.STREAM_MUSIC
            }

            report(
                "Audio: legacy track streamType=$streamType usage=${route.usage} " +
                    "(3=STREAM_MUSIC 媒体音量, 0=STREAM_VOICE_CALL 语音/通话音量)",
            )
            @Suppress("DEPRECATION")
            AudioTrack(
                streamType,
                format.sampleRate,
                channelMask,
                encoding,
                trackBufferBytes,
                AudioTrack.MODE_STREAM,
            )
        }

    private fun aacAudioSpecificConfig(): ByteArray {
        val frequencyIndex = MediaCodecSupport.aacFrequencyIndex(format.sampleRate)
        val value = (AAC_OBJECT_TYPE_LC shl 11) or
            (frequencyIndex shl 7) or
            (format.channels.coerceIn(1, 7) shl 3)
        return byteArrayOf((value ushr 8).toByte(), value.toByte())
    }

    private data class AudioRoute(val usage: Int, val contentType: Int)

    private fun audioRoute(): AudioRoute {
        val mode = if (advancedAudioChannelMapping) {
            AudioChannelMappingMode.AUTOMOTIVE_BUS
        } else {
            AudioChannelMappingMode.MOBILE_COMPATIBLE
        }
        val selection = AudioChannelMapper.map(
            audioType = format.audioType,
            payloadType = format.payloadType,
            mode = mode,
        )
        val usage = usageFor(selection.channel)
        val contentType = contentTypeFor(selection.contentType)
        routeChannel = selection.channel
        Log.i(
            TAG,
            "audio route type=${format.payloadType} audioType=${format.audioType} " +
                "mode=$mode channel=${selection.channel} " +
                "usage=$usage contentType=$contentType",
        )

        report(
            "Audio: route type=${format.payloadType} audioType=${format.audioType} " +
                "mode=$mode channel=${selection.channel} " +
                "usage=$usage contentType=$contentType",
        )
        return AudioRoute(usage, contentType)
    }

    private fun usageFor(channel: AudioChannel): Int = when (channel) {
        AudioChannel.MEDIA -> AudioAttributes.USAGE_MEDIA

        AudioChannel.PHONE ->
            if (callsRoutedToMedia) AudioAttributes.USAGE_MEDIA
            else AudioAttributes.USAGE_VOICE_COMMUNICATION
        AudioChannel.ASSISTANT ->

            if (voiceRoutedToMedia) AudioAttributes.USAGE_MEDIA
            else AudioAttributes.USAGE_ASSISTANT
        AudioChannel.NAVIGATION ->

            if (voiceRoutedToMedia) AudioAttributes.USAGE_MEDIA
            else AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
    }

    private fun contentTypeFor(contentType: AudioContentType): Int = when (contentType) {
        AudioContentType.MUSIC -> AudioAttributes.CONTENT_TYPE_MUSIC
        AudioContentType.SPEECH -> AudioAttributes.CONTENT_TYPE_SPEECH
    }

    private fun opusHead(): ByteArray {
        val head = ByteArray(19)
        "OpusHead".toByteArray(Charsets.US_ASCII).copyInto(head, 0)
        head[8] = 1
        head[9] = format.channels.toByte()
        head[10] = 0x38
        head[11] = 0x01
        head[12] = format.sampleRate.toByte()
        head[13] = (format.sampleRate ushr 8).toByte()
        head[14] = (format.sampleRate ushr 16).toByte()
        head[15] = (format.sampleRate ushr 24).toByte()
        return head
    }

    private fun opusCodecDelay(): ByteArray =
        java.nio.ByteBuffer.allocate(8)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putLong(OPUS_CODEC_DELAY_NANOS)
            .array()

    private fun opusSeekPreRoll(): ByteArray =
        java.nio.ByteBuffer.allocate(8)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putLong(OPUS_SEEK_PRE_ROLL_NANOS)
            .array()

    private fun handle(packet: AudioPacket) {
        val rtp = packet.rtp
        val timestampUs = sampleTimestampUs(packet.sample)
        compensateMissingFrames(timestampUs)
        when (format.codec) {
            AudioCodecKind.LPCM -> writePcm(byteSwapS16(rtp.copyOfRange(12, rtp.size)))
            AudioCodecKind.AAC_LC -> {

                val payloadLength = rtp.size - 12
                if (payloadLength > 0) {
                    if (!firstAacPayloadLogged) {
                        firstAacPayloadLogged = true
                        Log.i(
                            TAG,
                            "audio AAC access unit bytes=$payloadLength " +
                                "head=${rtp.copyOfRange(12, 12 + minOf(payloadLength, 16)).toHexString()}",
                        )
                    }
                    feedAdtsFromRtp(rtp, 12, payloadLength, timestampUs)
                }
            }
            AudioCodecKind.OPUS -> {
                val accessUnit = rtp.copyOfRange(12, rtp.size)
                if (accessUnit.size < MIN_OPUS_PACKET_BYTES) {
                    if (!firstOpusShortPacketLogged) {
                        firstOpusShortPacketLogged = true
                        Log.i(
                            TAG,
                            "audio Opus skipping short packet bytes=${accessUnit.size} " +
                                "head=${accessUnit.toHexString()}",
                        )
                    }
                    return
                }

                val decoder = nativeOpusDecoder
                if (decoder != null) {
                    val startedNs = System.nanoTime()

                    val decodedPcm = decoder.decode(accessUnit, format.sampleRate / 25)
                    val decodeMs = (System.nanoTime() - startedNs) / 1_000_000L
                    if (decodeMs > maxDecodeMs) maxDecodeMs = decodeMs
                    if (decodedPcm != null) {
                        outputBuffers++
                        if (!firstSoftwareOpusLogged) {
                            firstSoftwareOpusLogged = true
                            report(
                                "Audio: opus software decoded bytes=${decodedPcm.size} " +
                                    "type=${format.payloadType} decodeMs=$decodeMs（libopus）",
                            )
                        }
                        writePcm(decodedPcm)
                    }
                    return
                }
                feedCodec(accessUnit, timestampUs)
            }
        }
    }

    private fun sampleTimestampUs(sample: Int): Long =
        (sample.toLong() and 0xffff_ffffL) * 1_000_000L / format.sampleRate

    private fun compensateMissingFrames(timestampUs: Long) {
        if (lastTimestampUs < 0L) {
            lastTimestampUs = timestampUs
            expectedTimestampUs = timestampUs
            return
        }
        val incrementUs = timestampUs - lastTimestampUs
        if (incrementUs > 0L && incrementUs <= MAX_FRAME_US) lastIncrementUs = incrementUs
        val gapUs = timestampUs - expectedTimestampUs
        lastTimestampUs = timestampUs
        if (gapUs <= 0L || lastIncrementUs <= 0L) {
            expectedTimestampUs = timestampUs + lastIncrementUs
            return
        }
        val streamActive = System.nanoTime() - lastArrivalNs.get() <= MAX_PACKET_IDLE_NS
        if (streamActive && gapUs <= MAX_COMPENSATE_US) {
            val missingBytes = (gapUs * bytesPerSecond / 1_000_000L).toInt()
            if (missingBytes > 0) {
                writePcmConcealment(gapUs, missingBytes)
                packetsCompensated++
                gapUsCompensated += gapUs
                if (packetsCompensated <= MAX_COMPENSATE_LOG || packetsCompensated % 100 == 0L) {
                    Log.i(
                        TAG,
                        "audio gap compensated codec=${format.codec} gapMs=${gapUs / 1000} " +
                            "bytes=$missingBytes total=$packetsCompensated",
                    )
                }
            }
        }
        expectedTimestampUs = timestampUs + lastIncrementUs
    }

    private fun writePcmConcealment(gapUs: Long, bytes: Int) {
        val tailSamples = lastPcmTail.size / 2
        if (tailSamples == 0 || gapUs > MAX_CONCEAL_REPEAT_US) {
            writePcmSilence(bytes)
            return
        }
        if (bytes <= 0 || bytesPerSecond <= 0) return
        if (silenceScratch.size < bytes) silenceScratch = ByteArray(bytes)
        val sampleCount = bytes / 2
        for (index in 0 until sampleCount) {
            val value = readS16(lastPcmTail, (index % tailSamples) * 2).toLong() *
                (sampleCount - index) / sampleCount
            writeS16(silenceScratch, index * 2, value)
        }
        if (bytes % 2 != 0) silenceScratch[bytes - 1] = 0
        fadeInAfterGap = false
        writePcm(silenceScratch, 0, bytes)

        fadeInAfterGap = true
    }

    private fun rememberPcmTail(data: ByteArray, offset: Int, written: Int) {
        if (written <= 0 || bytesPerSecond <= 0) return
        val tailBytes = maxOf(2, (bytesPerSecond / 50 / 2) * 2)
        val copy = minOf(written, tailBytes)
        if (lastPcmTail.size != copy) lastPcmTail = ByteArray(copy)
        System.arraycopy(data, offset + written - copy, lastPcmTail, 0, copy)
    }

    private fun writePcmSilence(bytes: Int) {
        val track = track ?: return
        if (bytes <= 0 || bytesPerSecond <= 0) return
        if (silenceScratch.size < bytes) silenceScratch = ByteArray(bytes)
        java.util.Arrays.fill(silenceScratch, 0, bytes, 0)

        val fadeSamples = minOf((bytes - bytes % 2) / 2, maxOf(1, format.sampleRate / 200))
        val last = lastSampleValue
        for (index in 0 until fadeSamples) {
            writeS16(silenceScratch, index * 2, last.toLong() * (fadeSamples - index) / fadeSamples)
        }
        fadeInAfterGap = false
        writePcm(silenceScratch, 0, bytes)

        fadeInAfterGap = true
    }

    private fun feedCodec(payload: ByteArray, presentationTimeUs: Long) {
        feedCodecInternal(payload, 0, payload.size, presentationTimeUs, adtsHeader = null)
    }

    private fun feedAdtsFromRtp(rtp: ByteArray, payloadStart: Int, payloadLength: Int, presentationTimeUs: Long) {
        if (payloadLength <= 0) return
        val header = MediaCodecSupport.adtsHeader(payloadLength, format.sampleRate, format.channels)
        feedCodecInternal(rtp, payloadStart, payloadLength, presentationTimeUs, adtsHeader = header)
    }

    private fun feedCodecInternal(
        payload: ByteArray,
        offset: Int,
        length: Int,
        presentationTimeUs: Long,
        adtsHeader: ByteArray?,
    ) {
        val codec = codec ?: return
        val index = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
        if (index < 0) {
            inputDropped++
            if (inputDropped == 1) {
                Log.w(
                    TAG,
                    "audio decoder input unavailable codec=${format.codec} " +
                        "queued=$inputQueued dropped=$inputDropped",
                )
            }
            return
        }
        val input = codecInputBuffer(codec, index) ?: return
        input.clear()
        val total = length + (adtsHeader?.size ?: 0)
        if (total <= input.remaining()) {
            adtsHeader?.let { input.put(it) }
            input.put(payload, offset, length)
            codec.queueInputBuffer(index, 0, total, presentationTimeUs, 0)
            inputQueued++

            if (aacProbeKind != 0) {
                if (aacProbeStartNs == 0L) aacProbeStartNs = System.nanoTime()
                aacProbeInFrames++
            }
            if (!firstInputQueuedLogged) {
                firstInputQueuedLogged = true
                Log.i(
                    TAG,
                    "audio decoder first input codec=${format.codec} bytes=$total " +
                        "head=${payload.copyOfRange(offset, offset + minOf(length, 16)).toHexString()}",
                )
            }
        } else {
            codec.queueInputBuffer(index, 0, 0, 0, 0)
            inputDropped++
        }
        drainCodec(codec)
    }

    private fun drainCodec(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running) {
            val index = codec.dequeueOutputBuffer(info, 0)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                index >= 0 -> {
                    val size = info.size
                    if (size > 0) {
                        outputBuffers++

                        if (aacProbeKind != 0) aacProbeOutBytes += size.toLong()
                        if (outputBuffers == 1 || outputBuffers % DECODED_BUFFER_LOG_INTERVAL == 0) {
                            Log.i(
                                TAG,
                                "audio decoder output codec=${format.codec} " +
                                    "buffers=$outputBuffers bytes=$size " +
                                    "queued=$inputQueued dropped=$inputDropped",
                            )
                        }
                    }
                    if (size > 0) {
                        val output = codecOutputBuffer(codec, index)
                        if (output != null) {
                            if (size > pcm.size) pcm = ByteArray(size)
                            output.position(info.offset)
                            output.limit(info.offset + size)
                            output.get(pcm, 0, size)
                            writePcm(pcm, 0, size)
                        }
                    }
                    codec.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
                else -> return
            }
        }
    }

    private fun writePcm(data: ByteArray, offset: Int = 0, length: Int = data.size) {
        val track = track ?: return
        if (!firstPcmLogged && length > 0) {
            firstPcmLogged = true
            val end = minOf(data.size, offset + minOf(length, 16))
            Log.i(
                TAG,
                "audio first PCM type=${format.payloadType} bytes=$length " +
                    "head=${data.copyOfRange(offset, end).toHexString()}",
            )
        }

        if (!fadeApplied || fadeInAfterGap) {
            fadeInAfterGap = false
            fadeApplied = true
            applyFadeIn(data, offset, length)
        }
        var written = 0
        while (written < length && running) {
            val writeLength = if (playbackStarted) {
                length - written
            } else {
                minOf(length - written, PREBUFFER_WRITE_CHUNK_BYTES)
            }
            val writeStarted = System.nanoTime()

            val count = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                track.write(data, offset + written, writeLength, AudioTrack.WRITE_BLOCKING)
            } else {
                track.write(data, offset + written, writeLength)
            }
            maxWriteMs = maxOf(maxWriteMs, (System.nanoTime() - writeStarted) / 1_000_000L)
            if (count <= 0) break
            written += count
            bufferProgress.written(count)
            lastPcmWriteNs = System.nanoTime()
            if (!playbackStarted) {
                prebufferBytes += count
                if (prebufferBytes >= startThresholdBytes) {
                    startPlayback(track)
                    Log.i(TAG, "audio playback started type=${format.payloadType}")
                }
            }
        }

        if (length >= 2) lastSampleValue = readS16(data, offset + length - 2)

        rememberPcmTail(data, offset, written)
    }

    private fun startPlayback(track: AudioTrack) {
        underrunsAtPlaybackStart = trackUnderruns(track)
        track.play()
        playbackStarted = true
        watermarkPauseNs = 0L
    }

    private fun queuedMillis(track: AudioTrack): Long {
        if (bytesPerSecond <= 0) return 0L
        return bufferProgress.queuedBytes(track.playbackHeadPosition) * 1000L / bytesPerSecond
    }

    private fun pauseForRebuffer(track: AudioTrack) {
        track.pause()
        playbackStarted = false
        prebufferBytes = 0
        rebufferCount++
    }

    private fun lowWatermarkExempt(audioType: String): Boolean =
        audioType == "speechrecognition" || audioType == "alert"

    private fun maintainPlaybackBuffer() {
        val track = track ?: return
        if (bufferProgress.shouldRebuffer(format.audioType, playbackStarted,
                trackUnderruns(track) > underrunsAtPlaybackStart, queue.isEmpty(), track.playbackHeadPosition)) {

            pauseForRebuffer(track)
        } else if (playbackStarted && queue.isEmpty() && lowWatermarkMs > 0 &&
            queuedMillis(track) < lowWatermarkMs && !lowWatermarkExempt(format.audioType)) {

            if (!lowWatermarkLogged) {
                lowWatermarkLogged = true
                report("Audio: low watermark audioType=${format.audioType} queuedMs=${queuedMillis(track)} " +
                    "thresholdMs=$lowWatermarkMs → pause+rebuffer (no flush)")
            }
            pauseForRebuffer(track)
            watermarkPauseNs = System.nanoTime()
        } else if (!playbackStarted && watermarkPauseNs != 0L && queue.isEmpty() &&
            System.nanoTime() - watermarkPauseNs >= WATERMARK_PAUSE_MAX_NS) {

            watermarkPauseNs = 0L
            if (queuedMillis(track) > 0L) startPlayback(track)
        }

        if (!playbackStarted && prebufferBytes > 0 && queue.isEmpty() &&
            System.nanoTime() - lastPcmWriteNs >= BUFFER_TAIL_WAIT_NS) {
            startPlayback(track)
        }
    }

    private fun logStatsIfDue(force: Boolean = false) {
        val now = System.nanoTime()
        if (statsWindowStartNs == 0L) statsWindowStartNs = now
        if (!force && now - statsWindowStartNs < STATS_WINDOW_NS) return
        val underruns = track?.let(::trackUnderruns) ?: 0

        val queuedMs = track?.let { queuedMillis(it) } ?: -1L
        val lastRx = lastArrivalNs.get()
        BandwidthMonitor.setAudioMetrics(
            maxArrivalGapMs.get().toInt(),
            (underruns - statsLastUnderruns).toInt(),
            rebufferCount,
        )
        val line = "audio stats audioType=${format.audioType} codec=${format.codec} rx=${packetsReceived.getAndSet(0)} " +
            "dropped=${packetsDropped.getAndSet(0)} underruns=+${underruns - statsLastUnderruns} queue=${queue.size} " +
            "queuedMs=$queuedMs lowWaterMs=$lowWatermarkMs " +
            "playing=$playbackStarted maxGapMs=${maxArrivalGapMs.getAndSet(0)} " +
            "gapCompMs=${gapUsCompensated / 1000} gapFrames=$packetsCompensated " +
            "sinceRxMs=${if (lastRx == 0L) -1 else (now - lastRx) / 1_000_000L} maxWriteMs=$maxWriteMs " +
            "maxDecodeMs=$maxDecodeMs " +
            "decoderDroppedTotal=$inputDropped outputBuffersTotal=$outputBuffers rebuffers=$rebufferCount ended=$force " +
            (processLoad.sample(now) ?: "cpu=? threads=?")
        Log.i(STATS_TAG, line)
        report(line)
        statsLastUnderruns = underruns
        maxWriteMs = 0L
        maxDecodeMs = 0L
        gapUsCompensated = 0L
        packetsCompensated = 0L
        statsWindowStartNs = now
    }

    private fun readS16(data: ByteArray, position: Int): Int {
        val raw = (data[position].toInt() and 0xff) or (data[position + 1].toInt() shl 8)
        return if (raw >= 0x8000) raw - 0x10000 else raw
    }

    private fun writeS16(data: ByteArray, position: Int, value: Long) {
        val clamped = value.coerceIn(-32768L, 32767L).toInt()
        data[position] = clamped.toByte()
        data[position + 1] = (clamped shr 8).toByte()
    }

    private fun applyFadeIn(data: ByteArray, offset: Int, length: Int) {
        val samples = (length - length % 2) / 2
        val fadeSamples = minOf(samples, maxOf(1, format.sampleRate / 100))
        for (index in 0 until fadeSamples) {
            val position = offset + index * 2
            writeS16(data, position, readS16(data, position).toLong() * (index + 1) / fadeSamples)
        }
    }

    private fun byteSwapS16(source: ByteArray): ByteArray {
        for (index in 0 until source.size - 1 step 2) {
            val tmp = source[index]
            source[index] = source[index + 1]
            source[index + 1] = tmp
        }
        return source
    }

    @Synchronized
    private fun release() {

        if (channelActiveNotified) {
            channelActiveNotified = false
            onChannelState?.invoke(routeChannel, false)
        }

        val currentNativeDecoder = nativeOpusDecoder
        nativeOpusDecoder = null
        if (currentNativeDecoder != null) {
            runCatching { currentNativeDecoder.close() }
        }
        val codec = codec
        this.codec = null
        if (codec != null) {
            try {
                codec.stop()
            } catch (_: Exception) {

            }
            try {
                codec.release()
            } catch (_: Exception) {

            }
        }
        val track = track
        this.track = null
        if (track != null) {
            try {
                track.pause()
            } catch (_: Exception) {

            }
            try {
                track.flush()
            } catch (_: Exception) {

            }
            try {
                track.release()
            } catch (_: Exception) {

            }
        }
    }

    private fun updateMaxArrivalGap(value: Long) {
        while (true) {
            val current = maxArrivalGapMs.get()
            if (value <= current || maxArrivalGapMs.compareAndSet(current, value)) return
        }
    }

    private companion object {
        const val TAG = "xcertplay-usb"
        const val AAC_OBJECT_TYPE_LC = 2
        const val MIN_OPUS_PACKET_BYTES = 4
        const val OPUS_CODEC_DELAY_NANOS = 6_500_000L
        const val OPUS_SEEK_PRE_ROLL_NANOS = 80_000_000L
        const val INPUT_TIMEOUT_US = 10_000L

        const val AAC_PROBE_VENDOR = 1
        const val AAC_PROBE_VERIFY = 2
        const val AAC_PROBE_MIN_MS = 1_000L
        const val AAC_PROBE_STALL_MS = 1_500L
        const val AAC_PROBE_MIN_FRAMES = 20
        const val AAC_VENDOR_RETRY_DELAY_MS = 250L
        const val AUDIO_POLL_MILLIS = 10L
        const val BUFFER_TAIL_WAIT_NS = 500_000_000L

        const val WATERMARK_PAUSE_MAX_NS = 1_000_000_000L

        const val MAX_QUEUED_PACKETS = 192
        const val PREBUFFER_WRITE_CHUNK_BYTES = 2 * 1024

        const val PREBUFFER_LEAD_MILLIS = 1000L

        const val MAX_LAG_RECOVERY_REPORTS = 5
        const val STATS_TAG = "DiPlay-AudioStats"
        const val STATS_WINDOW_NS = 5_000_000_000L
        const val DECODED_BUFFER_LOG_INTERVAL = 50

        const val MAX_FRAME_US = 1_000_000L
        const val MAX_COMPENSATE_US = 1_000_000L

        const val MAX_CONCEAL_REPEAT_US = 40_000L
        const val MAX_PACKET_IDLE_NS = 1_000_000_000L
        const val MAX_COMPENSATE_LOG = 20
    }
}

private const val UNKNOWN_CODEC_NAME = "unknown"

private const val AAC_SOFTWARE_MEMORY_TTL_MS = 30 * 60 * 1000L

private fun codecName(codec: MediaCodec): String =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR2) codec.name else UNKNOWN_CODEC_NAME

private fun codecInputBuffer(codec: MediaCodec, index: Int): ByteBuffer? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
        codec.getInputBuffer(index)
    } else {
        codec.inputBuffers.getOrNull(index)
    }

private fun codecOutputBuffer(codec: MediaCodec, index: Int): ByteBuffer? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
        codec.getOutputBuffer(index)
    } else {
        codec.outputBuffers.getOrNull(index)
    }

private fun trackUnderruns(track: AudioTrack): Int =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) track.underrunCount else 0

internal fun codecComponentExists(mime: String, encoder: Boolean): Boolean {
    val infos = codecProbe.infos
    if (infos.isNotEmpty()) {
        return infos.any { it.isEncoder == encoder && mime in it.supportedTypes }
    }
    return !(Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP &&
        mime == MediaFormat.MIMETYPE_AUDIO_OPUS)
}

internal fun decoderNamesFor(mime: String): List<String> =
    codecProbe.infos
        .filter { !it.isEncoder && mime in it.supportedTypes }
        .map { it.name }

internal fun codecProbeNote(): String = codecProbe.note

private class CodecProbe(val infos: List<MediaCodecInfo>, val note: String)

private val codecProbe: CodecProbe by lazy { probeCodecList() }

private class LegacyCodecProbe(val name: String, val load: () -> List<MediaCodecInfo>)

private val LEGACY_CODEC_PROBES = listOf(
    LegacyCodecProbe("MediaCodec.static") {
        val clazz = Class.forName("android.media.MediaCodec")
        val count = clazz.getMethod("getCodecCount").invoke(null) as Int
        val getCodecInfoAt = clazz.getMethod("getCodecInfoAt", java.lang.Integer.TYPE)
        (0 until count).mapNotNull { index ->
            getCodecInfoAt.invoke(null, index) as? MediaCodecInfo
        }
    },
    LegacyCodecProbe("MediaCodecList.static") {
        val clazz = Class.forName("android.media.MediaCodecList")
        val count = clazz.getMethod("getCodecCount").invoke(null) as Int
        val getCodecInfoAt = clazz.getMethod("getCodecInfoAt", java.lang.Integer.TYPE)
        (0 until count).mapNotNull { index ->
            getCodecInfoAt.invoke(null, index) as? MediaCodecInfo
        }
    },
    LegacyCodecProbe("MediaCodecList.instance") {
        val clazz = Class.forName("android.media.MediaCodecList")
        val instance = clazz.getConstructor(java.lang.Integer.TYPE).newInstance(0)
        val count = clazz.getMethod("getCodecCount").invoke(instance) as Int
        val getCodecInfoAt = clazz.getMethod("getCodecInfoAt", java.lang.Integer.TYPE)
        (0 until count).mapNotNull { index ->
            getCodecInfoAt.invoke(instance, index) as? MediaCodecInfo
        }
    },
)

private fun probeCodecList(): CodecProbe {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
        return try {
            val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.toList()
            CodecProbe(infos, "MediaCodecList=${infos.size}")
        } catch (error: Throwable) {
            CodecProbe(emptyList(), "MediaCodecList=" + describe(error))
        }
    }
    val reasons = StringBuilder()
    for (strategy in LEGACY_CODEC_PROBES) {
        try {
            val infos = strategy.load()
            if (infos.isNotEmpty()) {
                reasons.append(strategy.name).append("=ok(").append(infos.size).append(')')
                return CodecProbe(infos, reasons.toString())
            }
            reasons.append(strategy.name).append("=empty;")
        } catch (error: Throwable) {
            reasons.append(strategy.name).append('=').append(describe(error)).append(';')
        }
    }
    return CodecProbe(emptyList(), reasons.toString())
}

private fun describe(error: Throwable): String =
    error.javaClass.simpleName + (error.message?.let { "($it)" } ?: "")

internal fun probeSoftwareDecoderName(mime: String): String? {
    decoderNamesFor(mime).firstOrNull(::isSoftwareDecoderName)?.let { return it }
    for (name in KNOWN_SOFTWARE_DECODERS[mime].orEmpty()) {
        when (codecNameDeclaredInRom(name)) {
            true -> return name
            false -> continue
            null -> if (canCreateCodec(name)) return name
        }
    }
    return null
}

private fun isSoftwareDecoderName(name: String): Boolean =
    name.startsWith("OMX.google.") || name.startsWith("c2.android.") ||
        name.startsWith("c2.soft.") || name.contains("sw.decoder", ignoreCase = true)

private fun codecNameDeclaredInRom(name: String): Boolean? {
    for (path in MEDIA_CODECS_XML_PATHS) {
        val file = java.io.File(path)
        if (!file.canRead()) continue
        val declared = try {
            file.readText().contains(name)
        } catch (_: Throwable) {
            null
        }
        if (declared != null) return declared
    }
    return null
}

private fun canCreateCodec(name: String): Boolean = try {
    MediaCodec.createByCodecName(name).release()
    true
} catch (error: Throwable) {
    Log.w("xcertplay-usb", "software decoder probe failed name=$name", error)
    false
}

private val KNOWN_SOFTWARE_DECODERS = mapOf(

    MediaFormat.MIMETYPE_AUDIO_AAC to listOf(
        "OMX.google.aac.decoder",
        "c2.android.aac.decoder",
    ),
    MediaFormat.MIMETYPE_VIDEO_AVC to listOf(
        "OMX.google.h264.decoder",
        "c2.android.avc.decoder",
    ),
    MediaFormat.MIMETYPE_VIDEO_HEVC to listOf(
        "OMX.google.hevc.decoder",
        "c2.android.hevc.decoder",
    ),
)

private object SoftwareDecoderMemory {
    private data class Entry(val name: String, val expiresAtMs: Long)
    private val entries = ConcurrentHashMap<String, Entry>()

    fun get(mime: String): String? {
        val entry = entries[mime] ?: return null
        val nowMs = System.nanoTime() / 1_000_000L
        if (entry.expiresAtMs <= nowMs) {
            entries.remove(mime, entry)
            return null
        }
        return entry.name
    }

    fun remember(mime: String, name: String) {
        val nowMs = System.nanoTime() / 1_000_000L
        entries[mime] = Entry(name, nowMs + AAC_SOFTWARE_MEMORY_TTL_MS)
    }

    fun clear(mime: String) {
        entries.remove(mime)
    }
}

private val MEDIA_CODECS_XML_PATHS = listOf(
    "/system/etc/media_codecs.xml",
    "/etc/media_codecs.xml",
    "/vendor/etc/media_codecs.xml",
    "/system/vendor/etc/media_codecs.xml",
)

internal fun softwareDecoderNameFor(mime: String): String? =
    decoderNamesFor(mime).firstOrNull(::isSoftwareDecoderName)

private fun defaultDecoderNameFor(mime: String): String? = try {
    decoderNamesFor(mime).firstOrNull()
} catch (error: Throwable) {
    null
}
