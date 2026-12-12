package dev.pane.receiver

import android.graphics.ImageFormat
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer

/**
 * Hardware H.264 decoder that renders straight onto the SurfaceView.
 * Frames are rendered as soon as they are decoded (lowest latency, no pacing).
 *
 * Surviving the app going to the background:
 * When the SurfaceView's surface is destroyed the codec is NOT released. Releasing it means the
 * decoder restarts in the middle of a stream and shows nothing until the next keyframe, which the
 * Mac may take a long time to send (and never sends while its screen is static). Instead the codec
 * is "parked": its output is switched to a throw-away ImageReader surface, it keeps decoding, and
 * only the newest decoded frame is held back. When a real surface comes back the output is switched
 * over and that held frame is shown at once.
 * If any of this fails on a particular phone it falls back to the old release-and-restart behaviour.
 */
object VideoOutput {
    private val START_CODE = byteArrayOf(0, 0, 0, 1)

    @Volatile var surface: Surface? = null

    /**
     * One-shot: called (on the decoder thread) when the next frame has been put on the real surface,
     * then cleared. The UI uses it to remove its freeze-frame.
     */
    @Volatile var onFirstFrame: (() -> Unit)? = null

    private var codec: MediaCodec? = null
    private var width = 0
    private var height = 0
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var frameIndex = 0L
    private var dropped = 0
    private val info = MediaCodec.BufferInfo()
    private var fpsWindowStart = 0L
    private var fpsCount = 0

    // Parking
    private var parked = false
    private var heldBuffer = -1
    private var parkReader: ImageReader? = null
    private var parkThread: HandlerThread? = null

    @Synchronized
    fun configure(w: Int, h: Int, spsNal: ByteArray, ppsNal: ByteArray) {
        width = w
        height = h
        sps = spsNal
        pps = ppsNal
        ReceiverState.streamStarted(w, h)
        startDecoder()
    }

    @Synchronized
    fun onSurfaceReady(s: Surface) {
        surface = s
        val c = codec
        if (c == null) {
            if (sps != null && pps != null) {
                LogBus.log("Video: no decoder to resume, starting a new one")
                startDecoder()
            }
            return
        }
        val wasParked = parked
        try {
            c.setOutputSurface(s)
            parked = false
        } catch (e: Exception) {
            LogBus.log("Video: could not switch the decoder to the new surface (${e.javaClass.simpleName}: ${e.message}), restarting it")
            parked = false
            startDecoder()
            return
        }
        val held = heldBuffer
        heldBuffer = -1
        if (held >= 0) {
            try {
                c.releaseOutputBuffer(held, true)
                LogBus.log("Video: back on screen, showed the latest frame")
                fireFirstFrame()
            } catch (e: Exception) {
                LogBus.log("Video: could not show the held frame (${e.javaClass.simpleName}: ${e.message}); waiting for the next one")
            }
        } else if (wasParked) {
            LogBus.log("Video: back on screen, no new frame arrived while away")
        }
        releasePark()
    }

    @Synchronized
    fun onSurfaceLost() {
        surface = null
        val c = codec ?: return
        if (parked) return
        try {
            c.setOutputSurface(ensureParkSurface())
            parked = true
            heldBuffer = -1
            LogBus.log("Video: screen surface lost, decoder parked (it keeps decoding in the background)")
        } catch (e: Exception) {
            LogBus.log("Video: parking the decoder failed (${e.javaClass.simpleName}: ${e.message}); it is released and restarts on return")
            releaseCodec()
            releasePark()
        }
    }

    @Synchronized
    private fun startDecoder() {
        releaseCodec()
        val spsNal = sps
        val ppsNal = pps
        if (spsNal == null || ppsNal == null) return
        val real = surface
        var c: MediaCodec? = null
        try {
            // No real surface (stream starts or changes size while the app is in the background):
            // decode into the parking surface so nothing is lost.
            val target = real ?: ensureParkSurface()
            val fmt = MediaFormat.createVideoFormat("video/avc", width, height)
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(START_CODE + spsNal))
            fmt.setByteBuffer("csd-1", ByteBuffer.wrap(START_CODE + ppsNal))
            // A 4K keyframe can be several MB; the default input buffer is far too small for it.
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, (width * height).coerceIn(1 shl 20, 8 shl 20))
            fmt.setInteger(MediaFormat.KEY_PRIORITY, 0)
            fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, 60)
            if (Build.VERSION.SDK_INT >= 30) fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            val created = MediaCodec.createDecoderByType("video/avc")
            c = created
            created.configure(fmt, target, null, 0)
            created.start()
            codec = created
            parked = real == null
            heldBuffer = -1
            if (real != null) releasePark() // a parking surface left over from an earlier period away
            frameIndex = 0
            dropped = 0
            fpsWindowStart = 0L
            fpsCount = 0
            LogBus.log(
                "Video: decoder started ${width}x$height (${created.name})" +
                    if (parked) ", parked until the app is on screen" else ""
            )
        } catch (e: Exception) {
            LogBus.log("Video: decoder start failed: ${e.javaClass.simpleName}: ${e.message}")
            try {
                c?.release()
            } catch (_: Exception) {
            }
            codec = null
            ReceiverState.setError("This phone could not start the video decoder at ${width}×$height. Try a lower picture quality.")
            ReceiverState.streamEnded()
        }
    }

    @Synchronized
    fun feed(annexB: ByteArray, keyFrame: Boolean) {
        val c = codec ?: return
        try {
            drain(c) // free decoder buffers first so 4K bursts are less likely to be dropped
            val idx = c.dequeueInputBuffer(30_000)
            if (idx >= 0) {
                val buf = c.getInputBuffer(idx)!!
                buf.clear()
                if (annexB.size > buf.capacity()) {
                    LogBus.log("Video: frame larger than decoder buffer (${annexB.size} > ${buf.capacity()}), dropped")
                    c.queueInputBuffer(idx, 0, 0, 0, 0)
                } else {
                    buf.put(annexB)
                    val flags = if (keyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    c.queueInputBuffer(idx, 0, annexB.size, frameIndex * 16_666L, flags)
                    frameIndex++
                    countFrame()
                }
            } else {
                dropped++
                if (dropped == 1 || dropped % 100 == 0) LogBus.log("Video: decoder busy, dropped $dropped frames")
            }
            drain(c)
        } catch (e: Exception) {
            LogBus.log("Video: decoder error: ${e.javaClass.simpleName}: ${e.message}")
            releaseCodec()
        }
    }

    /**
     * Shows every decoded frame at once. While parked nothing is shown: only the newest frame is
     * kept (the one before it is dropped), so the screen can be redrawn instantly on return.
     */
    private fun drain(c: MediaCodec) {
        while (true) {
            val out = c.dequeueOutputBuffer(info, 0)
            if (out >= 0) {
                if (parked) {
                    val previous = heldBuffer
                    heldBuffer = out
                    if (previous >= 0) c.releaseOutputBuffer(previous, false)
                } else {
                    c.releaseOutputBuffer(out, true)
                    fireFirstFrame()
                }
            } else if (out == MediaCodec.INFO_TRY_AGAIN_LATER) {
                break
            }
            // INFO_OUTPUT_FORMAT_CHANGED / INFO_OUTPUT_BUFFERS_CHANGED: nothing to do, keep draining.
        }
    }

    private fun fireFirstFrame() {
        val cb = onFirstFrame ?: return
        onFirstFrame = null
        try {
            cb()
        } catch (_: Exception) {
        }
    }

    private fun countFrame() {
        val now = System.nanoTime()
        if (fpsWindowStart == 0L) fpsWindowStart = now
        fpsCount++
        val elapsed = now - fpsWindowStart
        if (elapsed >= 1_000_000_000L) {
            ReceiverState.setFps((fpsCount * 1_000_000_000L / elapsed).toInt())
            fpsWindowStart = now
            fpsCount = 0
        }
    }

    @Synchronized
    fun stop() {
        releaseCodec()
        releasePark()
        parked = false
        sps = null
        pps = null
        ReceiverState.streamEnded()
    }

    private fun releaseCodec() {
        heldBuffer = -1
        val c = codec ?: return
        codec = null
        try {
            c.stop()
        } catch (_: Exception) {
        }
        try {
            c.release()
        } catch (_: Exception) {
        }
    }

    // ---------------------------------------------------------------- parking surface

    /** A surface nobody looks at, sized like the video. Frames are never rendered to it. */
    private fun ensureParkSurface(): Surface {
        val existing = parkReader
        if (existing != null && existing.width == width && existing.height == height) return existing.surface
        releasePark()
        val thread = HandlerThread("video-park").also { it.start() }
        val reader = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, 3)
        reader.setOnImageAvailableListener({ r ->
            try {
                r.acquireLatestImage()?.close()
            } catch (_: Exception) {
            }
        }, Handler(thread.looper))
        parkThread = thread
        parkReader = reader
        return reader.surface
    }

    /** Only call when the codec is not using the parking surface. */
    private fun releasePark() {
        val reader = parkReader
        val thread = parkThread
        parkReader = null
        parkThread = null
        try {
            reader?.close()
        } catch (_: Exception) {
        }
        thread?.quitSafely()
    }
}
