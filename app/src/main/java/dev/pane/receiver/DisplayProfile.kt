package dev.pane.receiver

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Decides which picture size and frame rate this phone asks the Mac to send.
 *
 * The Mac sizes its mirror stream to whatever the receiver advertises in `GET /info`, so
 * this is where "4K support" and "adapts to any phone" live:
 *  - the shape (aspect ratio) always follows the real screen of the phone,
 *  - the size is limited by the picture-quality setting AND by what the phone's
 *    hardware H.264 decoder can really handle, so we never ask for more than we can show.
 */
object DisplayProfile {

    enum class Quality(val key: String, val longEdge: Int) {
        /** The phone's own screen resolution (capped at 4K). */
        AUTO("auto", 0),
        HD("1080", 1920),
        QHD("1440", 2560),
        UHD("4k", 3840),
    }

    /** [limited] is true when the decoder forced a lower size than the quality asked for. */
    data class Mode(val width: Int, val height: Int, val fps: Int, val limited: Boolean)

    private const val PREFS = "settings"
    private const val KEY_QUALITY = "quality"
    private const val MIME = "video/avc"
    private val FALLBACK_STEPS = intArrayOf(3840, 3200, 2560, 1920, 1600, 1280)

    fun quality(ctx: Context): Quality {
        val key = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_QUALITY, Quality.AUTO.key)
        return Quality.values().firstOrNull { it.key == key } ?: Quality.AUTO
    }

    /**
     * The quality the Mac was last told about in `GET /info`. The Mac only reads it when it connects,
     * so while mirroring this is the quality of the running stream, which can differ from [quality].
     */
    @Volatile var advertised: Quality? = null
        private set

    fun noteAdvertised(q: Quality?) {
        advertised = q
    }

    fun setQuality(ctx: Context, q: Quality) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_QUALITY, q.key).apply()
    }

    /** Real screen size in pixels, long edge first (the Mac always gets a landscape picture). */
    fun nativeLandscape(ctx: Context): Pair<Int, Int> {
        val wm = ctx.applicationContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val w: Int
        val h: Int
        if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            w = b.width()
            h = b.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            w = dm.widthPixels
            h = dm.heightPixels
        }
        return max(w, h) to min(w, h)
    }

    fun resolve(ctx: Context, q: Quality = quality(ctx)): Mode {
        val (nativeLong, nativeShort) = nativeLandscape(ctx)
        val aspect = nativeLong.toDouble() / nativeShort.toDouble()
        val wanted = if (q == Quality.AUTO) min(nativeLong, 3840) else q.longEdge

        val candidates = ArrayList<Int>()
        candidates.add(wanted)
        FALLBACK_STEPS.filter { it < wanted }.forEach { candidates.add(it) }

        val caps = decoderCaps()
        for (long in candidates) {
            val w = even(long)
            val h = even((long / aspect).roundToInt())
            val fps = bestFps(caps, w, h) ?: continue
            return Mode(w, h, fps, limited = long < wanted)
        }
        // Nothing matched (or no decoder info): play it safe with 720p.
        return Mode(1280, even((1280 / aspect).roundToInt()), 30, limited = true)
    }

    private fun even(v: Int) = v - (v % 2)

    private fun bestFps(caps: MediaCodecInfo.VideoCapabilities?, w: Int, h: Int): Int? {
        if (caps == null) return if (max(w, h) <= 1920) 60 else null
        return try {
            when {
                !caps.isSizeSupported(w, h) -> null
                caps.areSizeAndRateSupported(w, h, 60.0) -> 60
                caps.areSizeAndRateSupported(w, h, 30.0) -> 30
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Capabilities of the decoder MediaCodec will pick (the first listed H.264 decoder). */
    private val decoderCapsCache: MediaCodecInfo.VideoCapabilities? by lazy {
        try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { !it.isEncoder && it.supportedTypes.any { t -> t.equals(MIME, ignoreCase = true) } }
                .firstNotNullOfOrNull {
                    try {
                        it.getCapabilitiesForType(MIME).videoCapabilities
                    } catch (_: Exception) {
                        null
                    }
                }
        } catch (_: Exception) {
            null
        }
    }

    private fun decoderCaps() = decoderCapsCache
}
