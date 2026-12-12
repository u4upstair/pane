package dev.pane.receiver

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.concurrent.thread

/**
 * AirPlay control server (RTSP/HTTP-shaped text protocol on one TCP port).
 *
 * Flow seen from macOS:
 *   POST /fp-setup (x2)  FairPlay handshake
 *   SETUP #1             ekey+eiv (key decrypted via Playfair), NTP timing port
 *   SETUP #2             stream type 110 = screen mirroring -> we open a video TCP port
 *   RECORD / GET_PARAMETER / SET_PARAMETER / FEEDBACK ... housekeeping
 *   TEARDOWN             stop
 * Every request is logged (see the Diagnostics screen); unsupported ones are answered with 501.
 */
class RtspServer(
    private val port: Int,
    private val identity: Identity,
    private val ctx: Context,
) {
    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null
    private val conns = CopyOnWriteArraySet<Conn>()

    /** Per-connection state. */
    private class Conn(val sock: Socket) {
        var keyMessage: ByteArray? = null
        var aesKey: ByteArray? = null
        var aesIv: ByteArray? = null
        @Volatile var audio: AudioReceiver? = null
        var counted = false
        var timing: TimingClient? = null
        var mirror: MirrorServer? = null
        val sinks = ArrayList<UdpSink>()

        fun stopMedia() {
            mirror?.stop(); mirror = null
            audio?.stop(); audio = null
            timing?.stop(); timing = null
            sinks.forEach { it.stop() }; sinks.clear()
        }
    }

    fun start() {
        if (running) return
        running = true
        thread(name = "rtsp-accept", isDaemon = true) {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(java.net.InetSocketAddress(port))
                serverSocket = ss
                LogBus.log("Server listening on TCP $port")
                while (running) {
                    val s = try {
                        ss.accept()
                    } catch (e: Exception) {
                        break
                    }
                    thread(name = "rtsp-conn", isDaemon = true) { handle(s) }
                }
            } catch (e: Exception) {
                LogBus.log("Server error: ${e.message}")
                ReceiverState.setError("Port $port is already in use. Close any other receiver app (for example the old Android Display app) and start again.")
            } finally {
                LogBus.log("Server stopped")
            }
        }
    }

    fun stop() {
        running = false
        conns.forEach {
            it.stopMedia()
            try {
                it.sock.close()
            } catch (_: Exception) {
            }
        }
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        VideoOutput.stop()
    }

    /** Turns sound playback on (Pane) or off (Mac) for every running audio stream. */
    fun setAudioEnabled(enabled: Boolean) {
        conns.forEach { it.audio?.setEnabled(enabled) }
    }

    /** Closes every Mac connection (ends mirroring) but leaves the server listening. */
    fun disconnectAll() {
        conns.forEach {
            it.stopMedia()
            try {
                it.sock.close()
            } catch (_: Exception) {
            }
        }
        VideoOutput.stop()
    }

    private fun handle(sock: Socket) {
        val remote = sock.inetAddress?.hostAddress ?: "?"
        val c = Conn(sock)
        conns.add(c)
        LogBus.log("[$remote] connection opened")
        try {
            sock.tcpNoDelay = true
            val input = sock.getInputStream()
            val output = sock.getOutputStream()
            var closeAfter = false
            while (running && !closeAfter) {
                val head = readHead(input) ?: break
                val lines = head.split("\r\n").filter { it.isNotEmpty() }
                if (lines.isEmpty()) continue

                val requestLine = lines[0]
                val headers = LinkedHashMap<String, String>()
                for (l in lines.drop(1)) {
                    val i = l.indexOf(':')
                    if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
                }
                val bodyLen = headers["content-length"]?.toIntOrNull() ?: 0
                val body = ByteArray(bodyLen)
                var read = 0
                while (read < bodyLen) {
                    val n = input.read(body, read, bodyLen - read)
                    if (n < 0) break
                    read += n
                }

                logRequest(remote, requestLine, headers, body)

                val parts = requestLine.split(" ")
                val method = parts.getOrNull(0) ?: ""
                val path = parts.getOrNull(1) ?: ""
                val proto = parts.getOrNull(2) ?: "RTSP/1.0"
                val cseq = headers["cseq"]
                val plistType = "application/x-apple-binary-plist"

                when {
                    method == "GET" && path == "/info" -> {
                        val plist = BinaryPlist.encode(infoPlist())
                        respond(output, proto, 200, "OK", cseq, plistType, plist)
                        LogBus.log("[$remote] <<< 200 OK  (/info plist, ${plist.size} bytes)")
                    }

                    method == "POST" && path == "/fp-setup" -> {
                        val reply = when (body.size) {
                            16 -> FairPlay.setup(body)
                            164 -> FairPlay.handshake(body)?.also { c.keyMessage = body.copyOf() }
                            else -> null
                        }
                        if (reply != null) {
                            respond(output, proto, 200, "OK", cseq, "application/octet-stream", reply)
                            LogBus.log("[$remote] <<< 200 OK  (fp-setup: ${body.size}-byte request -> ${reply.size}-byte reply)")
                        } else {
                            respond(output, proto, 501, "Not Implemented", cseq, null, ByteArray(0))
                            LogBus.log("[$remote] <<< 501  fp-setup variant not supported (${body.size} bytes)")
                        }
                    }

                    method == "OPTIONS" -> {
                        respond(
                            output, proto, 200, "OK", cseq, null, ByteArray(0),
                            mapOf("Public" to "SETUP, RECORD, FLUSH, TEARDOWN, OPTIONS, GET_PARAMETER, SET_PARAMETER")
                        )
                        LogBus.log("[$remote] <<< 200 OK  (OPTIONS)")
                    }

                    method == "SETUP" -> {
                        val reply = try {
                            handleSetup(c, remote, body)
                        } catch (e: Exception) {
                            LogBus.log("[$remote] SETUP error: ${e.javaClass.simpleName}: ${e.message}")
                            null
                        }
                        if (reply != null) {
                            respond(output, proto, 200, "OK", cseq, plistType, reply)
                            LogBus.log("[$remote] <<< 200 OK  (SETUP reply, ${reply.size} bytes)")
                        } else {
                            respond(output, proto, 400, "Bad Request", cseq, null, ByteArray(0))
                            LogBus.log("[$remote] <<< 400 Bad Request  (SETUP failed, see lines above)")
                            closeAfter = true
                        }
                    }

                    method == "GET_PARAMETER" -> {
                        val text = String(body, Charsets.ISO_8859_1)
                        if (text.contains("volume")) {
                            respond(output, proto, 200, "OK", cseq, "text/parameters", "volume: 0.000000\r\n".toByteArray())
                        } else {
                            respond(output, proto, 200, "OK", cseq, null, ByteArray(0))
                        }
                        LogBus.log("[$remote] <<< 200 OK  (GET_PARAMETER)")
                    }

                    method == "SET_PARAMETER" || method == "FLUSH" || (method == "POST" && path == "/feedback") -> {
                        if (method == "SET_PARAMETER") {
                            val text = String(body, Charsets.ISO_8859_1)
                            val m = Regex("volume:\\s*(-?[0-9.]+)").find(text)
                            m?.groupValues?.get(1)?.toFloatOrNull()?.let { db -> c.audio?.setVolumeDb(db) }
                        }
                        respond(output, proto, 200, "OK", cseq, null, ByteArray(0))
                        LogBus.log("[$remote] <<< 200 OK  ($method $path)")
                    }

                    method == "RECORD" -> {
                        respond(
                            output, proto, 200, "OK", cseq, null, ByteArray(0),
                            mapOf("Audio-Latency" to "0", "Audio-Jack-Status" to "connected; type=analog")
                        )
                        LogBus.log("[$remote] <<< 200 OK  (RECORD)")
                    }

                    method == "TEARDOWN" -> {
                        // macOS tears down single streams (audio 96, mirroring 110) while the session goes on,
                        // for example when the sound output is changed. Only an empty request ends everything.
                        val streams = (PlistReader.parse(body) as? Map<*, *>)?.get("streams") as? List<*>
                        val types = streams.orEmpty()
                            .mapNotNull { ((it as? Map<*, *>)?.get("type") as? Long)?.toInt() }
                        if (types.isEmpty()) {
                            respond(output, proto, 200, "OK", cseq, null, ByteArray(0), mapOf("Connection" to "close"))
                            LogBus.log("[$remote] <<< 200 OK  (TEARDOWN, whole session)")
                            c.stopMedia()
                            VideoOutput.stop()
                            closeAfter = true
                        } else {
                            respond(output, proto, 200, "OK", cseq, null, ByteArray(0))
                            LogBus.log("[$remote] <<< 200 OK  (TEARDOWN, partial: stream types $types)")
                            if (96 in types) {
                                c.audio?.stop(); c.audio = null
                                c.sinks.forEach { it.stop() }; c.sinks.clear()
                                LogBus.log("[$remote] TEARDOWN: audio stopped, session and video continue")
                            }
                            if (110 in types) {
                                c.mirror?.stop(); c.mirror = null
                                LogBus.log("[$remote] TEARDOWN: mirroring stopped, connection stays open")
                            }
                            types.filter { it != 96 && it != 110 }.forEach {
                                LogBus.log("[$remote] TEARDOWN: unknown stream type $it ignored")
                            }
                        }
                    }

                    else -> {
                        respond(output, proto, 501, "Not Implemented", cseq, null, ByteArray(0))
                        LogBus.log("[$remote] <<< 501 Not Implemented  (unsupported request: $method $path)")
                    }
                }
            }
        } catch (e: Exception) {
            LogBus.log("[$remote] connection error: ${e.message}")
        } finally {
            c.stopMedia()
            if (c.counted) ReceiverState.sessionEnded()
            conns.remove(c)
            try {
                sock.close()
            } catch (_: Exception) {
            }
            LogBus.log("[$remote] connection closed")
        }
    }

    /** First SETUP: key + timing. Later SETUP: streams. Both can be in one request. */
    private fun handleSetup(c: Conn, remote: String, body: ByteArray): ByteArray? {
        val root = PlistReader.parse(body) as? Map<*, *>
        if (root == null) {
            LogBus.log("[$remote] SETUP: body is not a readable plist")
            return null
        }
        val res = LinkedHashMap<String, Any>()

        val ekey = root["ekey"] as? ByteArray
        val eiv = root["eiv"] as? ByteArray
        if (ekey != null && eiv != null) {
            val km = c.keyMessage
            if (km == null) {
                LogBus.log("[$remote] SETUP 1: no FairPlay key message stored (fp-setup was not completed)")
                return null
            }
            if (ekey.size != 72 || eiv.size != 16) {
                LogBus.log("[$remote] SETUP 1: unexpected ekey/eiv sizes ${ekey.size}/${eiv.size} (want 72/16)")
                return null
            }
            if (!Playfair.available) {
                LogBus.log("[$remote] SETUP 1: native FairPlay library is not loaded")
                return null
            }
            val key = Playfair.decrypt(km, ekey)
            if (key == null || key.size != 16) {
                LogBus.log("[$remote] SETUP 1: FairPlay key decryption failed")
                return null
            }
            c.aesKey = key
            c.aesIv = eiv
            LogBus.log("[$remote] SETUP 1: stream key decrypted (16 bytes)")
            if (!c.counted) {
                c.counted = true
                ReceiverState.sessionStarted()
            }

            val timingProtocol = root["timingProtocol"] as? String
            val timingPort = (root["timingPort"] as? Long)?.toInt() ?: 0
            if (timingPort > 0) {
                val addr = c.sock.inetAddress
                val t = TimingClient(addr, timingPort)
                t.start()
                c.timing = t
                res["timingPort"] = t.localPort.toLong()
            } else {
                LogBus.log("[$remote] SETUP 1: no timingPort in request (protocol=$timingProtocol)")
                res["timingPort"] = 0L
            }
            res["eventPort"] = 0L
        }

        val streams = root["streams"] as? List<*>
        if (streams != null) {
            val out = ArrayList<Any>()
            for (s in streams) {
                val sm = s as? Map<*, *> ?: continue
                when (val type = (sm["type"] as? Long)?.toInt()) {
                    110 -> {
                        val key = c.aesKey
                        if (key == null) {
                            LogBus.log("[$remote] SETUP 2: mirroring requested but no stream key yet")
                            return null
                        }
                        val id = (sm["streamConnectionID"] as? Long) ?: 0L
                        c.mirror?.stop()
                        val m = MirrorServer(key, id)
                        m.start()
                        c.mirror = m
                        out.add(linkedMapOf<String, Any>("dataPort" to m.port.toLong(), "type" to 110L))
                        LogBus.log("[$remote] SETUP 2: mirroring stream, video port ${m.port}")
                    }

                    96 -> {
                        val key = c.aesKey
                        val iv = c.aesIv
                        val ct = (sm["ct"] as? Long)?.toInt() ?: 0
                        c.audio?.stop()
                        val audio = if (key != null && iv != null) {
                            AudioReceiver(key, iv, ct).also {
                                it.setEnabled(AudioOutput.get(ctx) == AudioOutput.Target.PHONE)
                                it.start()
                            }
                        } else {
                            LogBus.log("[$remote] SETUP 2: audio requested but no stream key yet")
                            null
                        }
                        if (audio != null) {
                            c.audio = audio
                            out.add(
                                linkedMapOf<String, Any>(
                                    "dataPort" to audio.dataPort.toLong(),
                                    "controlPort" to audio.controlPort.toLong(),
                                    "type" to 96L
                                )
                            )
                        } else {
                            val data = UdpSink()
                            val ctl = UdpSink()
                            c.sinks.add(data)
                            c.sinks.add(ctl)
                            out.add(
                                linkedMapOf<String, Any>(
                                    "dataPort" to data.port.toLong(),
                                    "controlPort" to ctl.port.toLong(),
                                    "type" to 96L
                                )
                            )
                        }
                        LogBus.log("[$remote] SETUP 2: audio stream accepted (ct=$ct)")
                    }

                    else -> LogBus.log("[$remote] SETUP 2: unknown stream type $type")
                }
            }
            res["streams"] = out
        }
        return BinaryPlist.encode(res)
    }

    private fun logRequest(remote: String, requestLine: String, headers: Map<String, String>, body: ByteArray) {
        val sb = StringBuilder()
        sb.append("[$remote] >>> $requestLine\n")
        headers.forEach { (k, v) -> sb.append("      $k: $v\n") }
        if (body.isNotEmpty()) {
            val ct = headers["content-type"] ?: ""
            if (ct.contains("bplist")) {
                val parsed = PlistReader.parse(body)
                sb.append("      plist body (${body.size} bytes):\n")
                sb.append(PlistReader.describe(parsed, "        ")).append('\n')
            } else {
                sb.append("      body (${body.size} bytes):\n").append(hexDump(body, 64))
            }
        }
        LogBus.log(sb.toString().trimEnd())
    }

    private fun readHead(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var matched = 0 // how many bytes of \r\n\r\n matched
        val pattern = byteArrayOf(13, 10, 13, 10)
        while (buf.size() < 65536) {
            val b = input.read()
            if (b < 0) return null
            buf.write(b)
            matched = if (b.toByte() == pattern[matched]) matched + 1 else if (b.toByte() == pattern[0]) 1 else 0
            if (matched == 4) return String(buf.toByteArray(), Charsets.ISO_8859_1)
        }
        return null
    }

    private fun respond(
        out: OutputStream,
        proto: String,
        code: Int,
        text: String,
        cseq: String?,
        contentType: String?,
        body: ByteArray,
        extra: Map<String, String> = emptyMap(),
    ) {
        val h = StringBuilder()
        h.append("$proto $code $text\r\n")
        if (cseq != null) h.append("CSeq: $cseq\r\n")
        h.append("Server: AirTunes/220.68\r\n")
        extra.forEach { (k, v) -> h.append("$k: $v\r\n") }
        if (contentType != null) h.append("Content-Type: $contentType\r\n")
        h.append("Content-Length: ${body.size}\r\n\r\n")
        out.write(h.toString().toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }

    private fun infoPlist(): Map<String, Any> {
        // Size and frame rate come from DisplayProfile: the phone's real screen shape,
        // limited by the picture-quality setting and by what the hardware decoder can do.
        val quality = DisplayProfile.quality(ctx)
        val mode = DisplayProfile.resolve(ctx, quality)
        DisplayProfile.noteAdvertised(quality)
        val audio = AudioOutput.get(ctx)
        val w = mode.width.toLong()
        val h = mode.height.toLong()
        LogBus.log("Advertising display ${mode.width}x${mode.height} @ ${mode.fps} fps" +
            if (mode.limited) " (reduced to fit this phone's decoder)" else "")
        LogBus.log("Advertising audio output: ${if (audio == AudioOutput.Target.PHONE) "Pane (audio bit set)" else "Mac (audio bit cleared)"}")
        return linkedMapOf(
            "deviceID" to identity.deviceId,
            "macAddress" to identity.deviceId,
            "name" to identity.name,
            "model" to ReceiverCore.MODEL,
            "sourceVersion" to ReceiverCore.SRC_VERSION,
            "features" to ReceiverCore.featuresLow(audio),
            "statusFlags" to 4L,
            "vv" to 2L,
            "pk" to identity.publicKeyBytes,
            "pi" to identity.pairingId,
            "keepAliveLowPower" to 1L,
            "keepAliveSendStatsAsBody" to 1L,
            "displays" to listOf(
                linkedMapOf<String, Any>(
                    "uuid" to "e5f7a68d-7b0f-4305-984b-974f677a150b",
                    "width" to w,
                    "height" to h,
                    "widthPixels" to w,
                    "heightPixels" to h,
                    "refreshRate" to mode.fps.toDouble(),
                    "maxFPS" to mode.fps.toLong(),
                    "features" to 14L,
                    "overscanned" to false,
                    "rotation" to false,
                )
            ),
        )
    }

    private fun hexDump(data: ByteArray, max: Int): String {
        val n = minOf(data.size, max)
        val sb = StringBuilder()
        var i = 0
        while (i < n) {
            val end = minOf(i + 16, n)
            sb.append("        ")
            for (j in i until end) sb.append("%02x ".format(data[j]))
            for (j in end until i + 16) sb.append("   ")
            sb.append(" ")
            for (j in i until end) {
                val c = data[j].toInt() and 0xFF
                sb.append(if (c in 32..126) c.toChar() else '.')
            }
            sb.append('\n')
            i += 16
        }
        if (data.size > max) sb.append("        ... (${data.size - max} more bytes)\n")
        return sb.toString()
    }
}
