package dev.pane.receiver

import android.content.Context

/**
 * Where the Mac's sound should come out: on this phone (default) or on the Mac itself.
 * Stored in SharedPreferences; the UI changes it through [ReceiverCore.setAudioOutput] so the
 * running audio streams and the mDNS advertisement follow.
 */
object AudioOutput {

    enum class Target { PHONE, MAC }

    private const val PREFS = "settings"
    private const val KEY = "audio_output"

    @Volatile private var cached: Target? = null

    fun get(ctx: Context): Target {
        cached?.let { return it }
        val v = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
        val t = if (v == "mac") Target.MAC else Target.PHONE
        cached = t
        return t
    }

    fun set(ctx: Context, t: Target) {
        cached = t
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, if (t == Target.MAC) "mac" else "phone").apply()
    }
}
