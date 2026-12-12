package dev.pane.receiver

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Log shared by the network threads and the UI.
 * Every line is also written to a file, and the file of the previous app run is kept,
 * so the log of a session survives if the app crashes or is killed.
 */
object LogBus {
    private const val TAG = "Pane"
    private const val MAX_CHARS = 400_000
    private const val SHARE_CHARS = 60_000
    private const val MAX_FILE_BYTES = 2_000_000L

    private val buffer = StringBuilder()
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private var file: File? = null
    private var prevFile: File? = null
    private var initialized = false

    @Synchronized
    fun init(ctx: Context) {
        if (initialized) return
        initialized = true
        val dir = ctx.applicationContext.filesDir
        val cur = File(dir, "log.txt")
        val prev = File(dir, "log_prev.txt")
        try {
            if (cur.exists()) {
                prev.delete()
                cur.renameTo(prev)
            }
        } catch (_: Exception) {
        }
        file = cur
        prevFile = prev

        val old = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            log("CRASH in thread ${t.name}: ${Log.getStackTraceString(e)}")
            old?.uncaughtException(t, e)
        }
    }

    @Synchronized
    fun log(message: String) {
        val line = "${fmt.format(Date())}  $message\n"
        Log.d(TAG, message)
        buffer.append(line)
        if (buffer.length > MAX_CHARS) buffer.delete(0, buffer.length - MAX_CHARS)
        file?.let {
            try {
                if (it.length() > MAX_FILE_BYTES) it.delete()
                it.appendText(line)
            } catch (_: Exception) {
            }
        }
        listeners.forEach { l -> l(line) }
    }

    @Synchronized
    fun snapshot(): String = buffer.toString()

    /** End of the current log, small enough to hand to the share sheet. */
    @Synchronized
    fun shareText(): String = buffer.toString().takeLast(SHARE_CHARS)

    /** End of the log of the previous app run (empty text if there was none). */
    @Synchronized
    fun previousRunText(): String {
        val f = prevFile ?: return "(no previous run)"
        return try {
            if (f.exists()) f.readText().takeLast(SHARE_CHARS) else "(no previous run)"
        } catch (e: Exception) {
            "(could not read previous run: ${e.message})"
        }
    }

    @Synchronized
    fun clear() {
        buffer.setLength(0)
    }

    fun addListener(l: (String) -> Unit) {
        listeners.add(l)
    }

    fun removeListener(l: (String) -> Unit) {
        listeners.remove(l)
    }
}
