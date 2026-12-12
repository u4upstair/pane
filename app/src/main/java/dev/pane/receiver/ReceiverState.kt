package dev.pane.receiver

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Single source of truth for "what is the receiver doing right now?".
 * Network threads write to it, the UI listens to it. Listeners are called on the
 * calling thread, so UI code must hop to the main thread itself.
 */
object ReceiverState {

    enum class Phase {
        /** Receiver switched off. */
        OFF,

        /** Advertised on the network, waiting for a Mac. */
        READY,

        /** A Mac has paired and is starting a mirroring session. */
        CONNECTING,

        /** Video is arriving. */
        STREAMING,
    }

    @Volatile var running = false
        private set
    @Volatile var sessions = 0
        private set
    @Volatile var streaming = false
        private set
    @Volatile var videoWidth = 0
        private set
    @Volatile var videoHeight = 0
        private set
    @Volatile var fps = 0
        private set

    /** Short, user-readable problem to show on the home screen, or null. */
    @Volatile var error: String? = null
        private set

    /**
     * One-off message for the home screen, for example "Picture set to 3840×2160. Choose Pane in
     * Screen Mirroring to apply it." Cleared when the receiver is switched or a Mac connects.
     */
    @Volatile var notice: String? = null
        private set

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    val phase: Phase
        get() = when {
            !running -> Phase.OFF
            streaming -> Phase.STREAMING
            sessions > 0 -> Phase.CONNECTING
            else -> Phase.READY
        }

    fun addListener(l: () -> Unit) {
        listeners.add(l)
    }

    fun removeListener(l: () -> Unit) {
        listeners.remove(l)
    }

    private fun changed() {
        listeners.forEach { it() }
    }

    fun setRunning(value: Boolean) {
        synchronized(this) {
            running = value
            if (!value) {
                sessions = 0
                streaming = false
                fps = 0
            }
            error = null
            notice = null
        }
        changed()
    }

    fun sessionStarted() {
        synchronized(this) {
            sessions++
            error = null
            notice = null
        }
        changed()
    }

    fun sessionEnded() {
        synchronized(this) {
            if (sessions > 0) sessions--
            if (sessions == 0) {
                streaming = false
                fps = 0
            }
        }
        changed()
    }

    fun streamStarted(width: Int, height: Int) {
        synchronized(this) {
            videoWidth = width
            videoHeight = height
            streaming = true
            error = null
        }
        changed()
    }

    fun streamEnded() {
        val wasStreaming = synchronized(this) {
            val was = streaming
            streaming = false
            fps = 0
            was
        }
        if (wasStreaming) changed()
    }

    /** Frame rate measured by the decoder; only the overlay reads it, so no notification. */
    fun setFps(value: Int) {
        fps = value
    }

    fun setError(message: String?) {
        synchronized(this) { error = message }
        changed()
    }

    fun setNotice(message: String?) {
        synchronized(this) { notice = message }
        changed()
    }
}
