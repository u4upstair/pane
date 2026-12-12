package dev.pane.receiver

import android.content.Context
import java.security.SecureRandom
import java.util.UUID

/**
 * Stable identity of this receiver. Generated once and stored, so the Mac
 * sees the same "device" every time the app starts.
 *
 * NOTE: [publicKeyHex] is random bytes, not a real Ed25519 key. Mirroring works without
 * pairing, so it is only there to make the advertisement look complete.
 */
class Identity(ctx: Context) {
    /** The name the Mac shows in Screen Mirroring. */
    val name: String = "Pane"
    val deviceId: String
    val publicKeyHex: String
    val pairingId: String

    init {
        val prefs = ctx.getSharedPreferences("identity", Context.MODE_PRIVATE)
        var id = prefs.getString("deviceId", null)
        var pk = prefs.getString("pk", null)
        var pi = prefs.getString("pi", null)
        if (id == null || pk == null || pi == null) {
            val rnd = SecureRandom()
            val mac = ByteArray(6).also { rnd.nextBytes(it) }
            // locally administered, unicast
            mac[0] = ((mac[0].toInt() and 0xFE) or 0x02).toByte()
            id = mac.joinToString(":") { "%02X".format(it) }
            pk = ByteArray(32).also { rnd.nextBytes(it) }.joinToString("") { "%02x".format(it) }
            pi = UUID.randomUUID().toString()
            prefs.edit().putString("deviceId", id).putString("pk", pk).putString("pi", pi).apply()
        }
        deviceId = id
        publicKeyHex = pk
        pairingId = pi
    }

    val publicKeyBytes: ByteArray
        get() = ByteArray(publicKeyHex.length / 2) {
            publicKeyHex.substring(it * 2, it * 2 + 2).toInt(16).toByte()
        }
}
