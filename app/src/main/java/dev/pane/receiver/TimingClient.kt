package dev.pane.receiver

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.concurrent.thread

/**
 * AirPlay timing: the receiver sends small NTP-style requests to the sender's timing port
 * and the sender answers. We send requests every 3 seconds and count the answers.
 * (Clock offset maths is not needed because frames are rendered as they arrive.)
 */
class TimingClient(private val remote: InetAddress, private val remotePort: Int) {
    private val socket = DatagramSocket(0)
    @Volatile private var running = true

    val localPort: Int get() = socket.localPort

    fun start() {
        thread(name = "timing-send", isDaemon = true) {
            val req = ByteArray(32)
            req[0] = 0x80.toByte()
            req[1] = 0xd2.toByte()
            req[3] = 0x07
            while (running) {
                try {
                    putNtp(req, 24, System.currentTimeMillis())
                    socket.send(DatagramPacket(req, req.size, remote, remotePort))
                } catch (e: Exception) {
                    if (running) LogBus.log("timing send error: ${e.message}")
                }
                try {
                    Thread.sleep(3000)
                } catch (_: InterruptedException) {
                }
            }
        }
        thread(name = "timing-recv", isDaemon = true) {
            val buf = ByteArray(128)
            var n = 0
            while (running) {
                try {
                    val p = DatagramPacket(buf, buf.size)
                    socket.receive(p)
                    n++
                    if (n <= 3) LogBus.log("timing reply #$n (${p.length} bytes)")
                } catch (e: Exception) {
                    if (running) LogBus.log("timing recv error: ${e.message}")
                    break
                }
            }
        }
        LogBus.log("Timing client: local UDP ${socket.localPort} -> ${remote.hostAddress}:$remotePort")
    }

    fun stop() {
        running = false
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }

    private fun putNtp(b: ByteArray, off: Int, unixMillis: Long) {
        val seconds = unixMillis / 1000 + 2_208_988_800L
        val fraction = ((unixMillis % 1000) shl 32) / 1000
        for (i in 0 until 4) b[off + i] = (seconds shr (24 - 8 * i)).toByte()
        for (i in 0 until 4) b[off + 4 + i] = (fraction shr (24 - 8 * i)).toByte()
    }
}

/** A UDP port that just swallows packets (used for audio ports we do not play yet). */
class UdpSink {
    private val socket = DatagramSocket(0)
    val port: Int get() = socket.localPort
    @Volatile private var running = true

    init {
        thread(name = "udp-sink", isDaemon = true) {
            val buf = ByteArray(2048)
            while (running) {
                try {
                    socket.receive(DatagramPacket(buf, buf.size))
                } catch (_: Exception) {
                    break
                }
            }
        }
    }

    fun stop() {
        running = false
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }
}
