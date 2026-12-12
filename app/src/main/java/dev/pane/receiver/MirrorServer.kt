package dev.pane.receiver

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/**
 * Receives the mirroring video stream the Mac pushes over TCP.
 *
 * Each packet = 128-byte header + payload. Header (little endian):
 *   [0..3]  payload size
 *   [4]     type: 0 = video frame (AES-CTR encrypted), 1 = codec data (avcC, plain),
 *                 2 = keep-alive, 5 = streaming report
 *   [8..15] timestamp
 *   codec packets also carry picture size as float32 at [16]/[20] and [40]/[44], [56]/[60]
 *
 * Key and IV: first 16 bytes of SHA-512("AirPlayStreamKey<id>" + aesKey) and
 * SHA-512("AirPlayStreamIV<id>" + aesKey), as done by UxPlay.
 */
class MirrorServer(aesKey: ByteArray, streamConnectionId: Long) {

    // Big receive buffer: a 4K keyframe is several MB arriving in one burst.
    private val server = ServerSocket().apply {
        receiveBufferSize = 1 shl 21
        bind(java.net.InetSocketAddress(0))
    }
    private val cipher: Cipher
    @Volatile private var running = true
    private var current: Socket? = null

    val port: Int get() = server.localPort

    init {
        val id = java.lang.Long.toUnsignedString(streamConnectionId)
        val key = MessageDigest.getInstance("SHA-512")
            .digest("AirPlayStreamKey$id".toByteArray(Charsets.US_ASCII) + aesKey).copyOf(16)
        val iv = MessageDigest.getInstance("SHA-512")
            .digest("AirPlayStreamIV$id".toByteArray(Charsets.US_ASCII) + aesKey).copyOf(16)
        cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
    }

    fun start() {
        thread(name = "mirror-accept", isDaemon = true) {
            LogBus.log("Mirror server listening on TCP $port")
            while (running) {
                val s = try {
                    server.accept()
                } catch (e: Exception) {
                    break
                }
                current = s
                LogBus.log("Mirror: Mac connected from ${s.inetAddress?.hostAddress}")
                try {
                    receive(s)
                } catch (e: Exception) {
                    if (running) LogBus.log("Mirror: stream ended (${e.javaClass.simpleName}: ${e.message})")
                } finally {
                    try {
                        s.close()
                    } catch (_: Exception) {
                    }
                    ReceiverState.streamEnded()
                }
            }
        }
    }

    fun stop() {
        running = false
        try {
            current?.close()
        } catch (_: Exception) {
        }
        try {
            server.close()
        } catch (_: Exception) {
        }
        VideoOutput.stop()
    }

    private fun receive(sock: Socket) {
        sock.tcpNoDelay = true
        val input = DataInputStream(BufferedInputStream(sock.getInputStream(), 1 shl 18))
        val header = ByteArray(128)
        var frames = 0L
        var badFrames = 0
        var bytes = 0L
        var keepAlives = 0

        while (running) {
            input.readFully(header)
            val size = le32(header, 0)
            val type = header[4].toInt() and 0xFF
            if (size < 0 || size > 16 * 1024 * 1024) {
                LogBus.log("Mirror: absurd payload size $size, closing")
                return
            }
            val payload = ByteArray(size)
            input.readFully(payload)

            when (type) {
                0 -> {
                    val plain = cipher.update(payload) ?: ByteArray(0)
                    val key = toAnnexB(plain)
                    if (key == null) {
                        badFrames++
                        if (badFrames <= 5) {
                            LogBus.log("Mirror: frame $frames has invalid NAL layout ($size bytes): decryption key is probably wrong")
                        }
                        continue
                    }
                    VideoOutput.feed(plain, key)
                    frames++
                    bytes += size
                    if (frames == 1L || frames % 300L == 0L) {
                        LogBus.log("Mirror: $frames frames received ($bytes bytes), bad frames $badFrames")
                    }
                }
                1 -> handleCodec(header, payload)
                2 -> {
                    keepAlives++
                    if (keepAlives == 1) LogBus.log("Mirror: keep-alive packet")
                }
                5 -> {
                    if (frames == 0L) LogBus.log("Mirror: streaming report packet (${size} bytes)")
                }
                else -> LogBus.log("Mirror: unknown packet type $type ($size bytes)")
            }
        }
    }

    /** avcC codec packet: version, profile, compat, level, 0xFF, 0xE1, spsLen(2), sps, numPps, ppsLen(2), pps */
    private fun handleCodec(header: ByteArray, p: ByteArray) {
        if (p.isEmpty()) {
            LogBus.log("Mirror: codec packet without payload (the Mac may be sending non-H.264 video)")
            return
        }
        if (p.size < 12) {
            LogBus.log("Mirror: codec packet too short (${p.size} bytes)")
            return
        }
        if (p[4] == 'h'.code.toByte() && p[5] == 'v'.code.toByte()) {
            LogBus.log("Mirror: the Mac is sending HEVC (H.265); this app only supports H.264")
            return
        }
        val spsLen = be16(p, 6)
        if (8 + spsLen + 3 > p.size) {
            LogBus.log("Mirror: bad SPS length $spsLen")
            return
        }
        val sps = p.copyOfRange(8, 8 + spsLen)
        val ppsLen = be16(p, spsLen + 9)
        if (spsLen + 11 + ppsLen > p.size) {
            LogBus.log("Mirror: bad PPS length $ppsLen")
            return
        }
        val pps = p.copyOfRange(spsLen + 11, spsLen + 11 + ppsLen)

        var w = floatLe(header, 56).toInt()
        var h = floatLe(header, 60).toInt()
        if (w <= 0 || h <= 0) {
            w = floatLe(header, 16).toInt()
            h = floatLe(header, 20).toInt()
        }
        if (w <= 0 || h <= 0) {
            w = 1920
            h = 1080
        }
        LogBus.log("Mirror: codec data  SPS ${sps.size} bytes, PPS ${pps.size} bytes, picture ${w}x$h")
        VideoOutput.configure(w, h, sps, pps)
    }

    /**
     * Converts length-prefixed NAL units to Annex-B (00 00 00 01) in place.
     * Returns whether the frame holds an IDR (key frame), or null if the layout is invalid.
     */
    private fun toAnnexB(d: ByteArray): Boolean? {
        if (d.isEmpty()) return null
        var pos = 0
        var key = false
        while (pos < d.size) {
            if (pos + 5 > d.size) return null
            val len = be32(d, pos)
            if (len <= 0 || len > d.size - pos - 4) return null
            val nalHeader = d[pos + 4].toInt() and 0xFF
            if (nalHeader and 0x80 != 0) return null
            if ((nalHeader and 0x1F) == 5) key = true
            d[pos] = 0
            d[pos + 1] = 0
            d[pos + 2] = 0
            d[pos + 3] = 1
            pos += 4 + len
        }
        return key
    }

    private fun le32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)

    private fun be32(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)

    private fun be16(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)

    private fun floatLe(b: ByteArray, o: Int): Float =
        java.lang.Float.intBitsToFloat(le32(b, o))
}
