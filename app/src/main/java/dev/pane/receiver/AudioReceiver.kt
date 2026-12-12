package dev.pane.receiver

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread
import kotlin.math.max

/**
 * Plays the sound that comes with a screen-mirroring session.
 *
 * The Mac sends audio as RTP packets over UDP. Each packet is AES-CBC encrypted (same key and IV
 * the Mac gave us during SETUP) and holds one AAC frame. We decrypt, decode with the phone's
 * MediaCodec and play through AudioTrack, so the sound follows the phone's normal output
 * (speaker, wired or Bluetooth headphones).
 *
 * Supported: AAC-ELD (ct=8, what macOS uses for mirroring) and AAC-LC (ct=4), 44.1 kHz stereo.
 * Not supported: ALAC (ct=2), because Android has no ALAC decoder.
 */
class AudioReceiver(
    private val aesKey: ByteArray,
    private val aesIv: ByteArray,
    private val codecType: Int,
) {
    companion object {
        const val CT_ALAC = 2
        const val CT_AAC_LC = 4
        const val CT_AAC_ELD = 8
        private const val SAMPLE_RATE = 44100
        private const val MIME = "audio/mp4a-latm"

        // AudioSpecificConfig, 44.1 kHz stereo. ELD uses 480-sample frames.
        private val ASC_ELD = byteArrayOf(0xF8.toByte(), 0xE8.toByte(), 0x50, 0x00)
        private val ASC_LC = byteArrayOf(0x12, 0x10)
    }

    private val dataSocket = DatagramSocket(0)
    private val controlSocket = DatagramSocket(0)
    @Volatile private var running = true
    @Volatile private var gain = 1f
    @Volatile private var enabled = true
    @Volatile private var track: AudioTrack? = null

    val dataPort: Int get() = dataSocket.localPort
    val controlPort: Int get() = controlSocket.localPort

    /** Mac volume as AirPlay sends it: -144 = mute, -30 (quiet) .. 0 (full) dB. */
    fun setVolumeDb(db: Float) {
        gain = if (db <= -144f) 0f else ((db + 30f) / 30f).coerceIn(0f, 1f)
        track?.setVolume(gain)
    }

    /**
     * Pane (true) or Mac (false). Off: packets are still received (so the Mac keeps streaming) but not
     * decrypted, decoded or played, and the AudioTrack is paused and emptied. On: playback resumes.
     */
    fun setEnabled(on: Boolean) {
        if (enabled == on) return
        enabled = on
        val t = track
        try {
            if (t != null) {
                if (on) {
                    t.play()
                } else {
                    t.pause()
                    t.flush()
                }
            }
        } catch (e: Exception) {
            LogBus.log("Audio: could not ${if (on) "resume" else "pause"} playback (${e.javaClass.simpleName})")
        }
        LogBus.log("Audio: playback ${if (on) "on (Pane)" else "off (Mac)"}")
    }

    fun start() {
        // The control port only carries sync / resend packets; we don't need them, just drain it.
        thread(name = "audio-control", isDaemon = true) {
            val buf = ByteArray(2048)
            while (running) {
                try {
                    controlSocket.receive(DatagramPacket(buf, buf.size))
                } catch (_: Exception) {
                    break
                }
            }
        }
        thread(name = "audio-data", isDaemon = true) { receiveLoop() }
        LogBus.log("Audio: listening on UDP $dataPort (format ${describe(codecType)})")
    }

    fun stop() {
        running = false
        try { dataSocket.close() } catch (_: Exception) {}
        try { controlSocket.close() } catch (_: Exception) {}
    }

    private fun describe(ct: Int) = when (ct) {
        CT_ALAC -> "ALAC"
        CT_AAC_LC -> "AAC-LC"
        CT_AAC_ELD -> "AAC-ELD"
        else -> "unknown ct=$ct"
    }

    private fun receiveLoop() {
        if (codecType != CT_AAC_ELD && codecType != CT_AAC_LC) {
            LogBus.log("Audio: ${describe(codecType)} is not supported on Android, no sound will play")
            drainOnly()
            return
        }

        val decoder: MediaCodec
        try {
            val fmt = MediaFormat.createAudioFormat(MIME, SAMPLE_RATE, 2)
            val eld = codecType == CT_AAC_ELD
            fmt.setInteger(
                MediaFormat.KEY_AAC_PROFILE,
                if (eld) MediaCodecInfo.CodecProfileLevel.AACObjectELD else MediaCodecInfo.CodecProfileLevel.AACObjectLC
            )
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(if (eld) ASC_ELD else ASC_LC))
            decoder = MediaCodec.createDecoderByType(MIME)
            decoder.configure(fmt, null, null, 0)
            decoder.start()
        } catch (e: Exception) {
            LogBus.log("Audio: decoder start failed: ${e.javaClass.simpleName}: ${e.message}")
            drainOnly()
            return
        }

        val info = MediaCodec.BufferInfo()
        val buf = ByteArray(4096)
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        val keySpec = SecretKeySpec(aesKey, "AES")
        var lastSeq = -1
        var packets = 0L
        var pts = 0L

        try {
            while (running) {
                val p = DatagramPacket(buf, buf.size)
                dataSocket.receive(p)
                val len = p.length
                if (len <= 12) continue
                val payloadType = buf[1].toInt() and 0x7F
                if (payloadType != 0x60 && payloadType != 0x56) continue // 0x56 = resent audio

                val seq = ((buf[2].toInt() and 0xFF) shl 8) or (buf[3].toInt() and 0xFF)
                if (lastSeq >= 0) {
                    val diff = ((seq - lastSeq) shl 16) shr 16 // signed 16-bit distance
                    if (diff <= 0) continue // late or duplicate
                }
                lastSeq = seq
                if (!enabled) continue // sound stays on the Mac: no decrypt, no decode, no playback

                val size = len - 12
                val payload = buf.copyOfRange(12, len)
                val whole = size - size % 16
                if (whole > 0) {
                    cipher.init(Cipher.DECRYPT_MODE, keySpec, IvParameterSpec(aesIv))
                    cipher.doFinal(payload, 0, whole, payload, 0)
                }

                val idx = decoder.dequeueInputBuffer(5_000)
                if (idx >= 0) {
                    val ib = decoder.getInputBuffer(idx)!!
                    ib.clear()
                    ib.put(payload)
                    decoder.queueInputBuffer(idx, 0, size, pts, 0)
                    pts += 10_000
                    packets++
                    if (packets == 1L) LogBus.log("Audio: first packet received ($size bytes)")
                }
                drain(decoder, info)
            }
        } catch (e: Exception) {
            if (running) LogBus.log("Audio: stopped (${e.javaClass.simpleName}: ${e.message})")
        } finally {
            try { decoder.stop() } catch (_: Exception) {}
            try { decoder.release() } catch (_: Exception) {}
            try { track?.stop() } catch (_: Exception) {}
            try { track?.release() } catch (_: Exception) {}
            track = null
        }
    }

    private fun drain(decoder: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            val out = decoder.dequeueOutputBuffer(info, 0)
            when {
                out >= 0 -> {
                    if (info.size > 0 && enabled) {
                        val ob = decoder.getOutputBuffer(out)!!
                        val pcm = ByteArray(info.size)
                        ob.position(info.offset)
                        ob.get(pcm, 0, info.size)
                        val t = track ?: createTrack(
                            decoder.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                            decoder.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
                        )
                        t.write(pcm, 0, pcm.size)
                    }
                    decoder.releaseOutputBuffer(out, false)
                }
                out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val f = decoder.outputFormat
                    LogBus.log("Audio: decoder output ${f.getInteger(MediaFormat.KEY_SAMPLE_RATE)} Hz, ${f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)} ch")
                }
                else -> return
            }
        }
    }

    private fun createTrack(rate: Int, channels: Int): AudioTrack {
        val mask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val min = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(mask)
                    .build()
            )
            .setBufferSizeInBytes(max(min * 4, rate / 5 * channels * 2)) // about 200 ms of headroom
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
        t.setVolume(gain)
        t.play()
        track = t
        LogBus.log("Audio: playing $rate Hz, $channels ch")
        return t
    }

    private fun drainOnly() {
        val buf = ByteArray(2048)
        while (running) {
            try {
                dataSocket.receive(DatagramPacket(buf, buf.size))
            } catch (_: Exception) {
                break
            }
        }
    }
}
