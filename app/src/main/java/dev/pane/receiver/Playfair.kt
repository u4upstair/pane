package dev.pane.receiver

/**
 * JNI bridge to the FairPlay key decryption from UxPlay's "playfair" library
 * (GPL-3, see app/src/main/cpp/playfair/LICENSE.md).
 */
object Playfair {
    @Volatile
    var available = false
        private set

    init {
        try {
            System.loadLibrary("playfair_jni")
            available = true
        } catch (t: Throwable) {
            LogBus.log("Native library failed to load: ${t.message}")
        }
    }

    /** keyMessage: the 164-byte message from the second fp-setup. ekey: 72 bytes. Returns 16-byte AES key. */
    @JvmStatic
    external fun decrypt(keyMessage: ByteArray, ekey: ByteArray): ByteArray?
}
