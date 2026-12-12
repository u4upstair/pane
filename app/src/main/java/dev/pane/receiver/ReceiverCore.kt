package dev.pane.receiver

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager

/**
 * Makes the phone visible to the Mac as an AirPlay receiver:
 *  1. holds a Wi-Fi multicast lock (otherwise Android drops mDNS packets),
 *  2. registers _airplay._tcp and _raop._tcp via NsdManager,
 *  3. runs the TCP server the Mac connects to.
 *
 * The feature flags and TXT records below are modelled on open-source receivers
 * (UxPlay). They are the first thing to tune if the Mac does not list the phone,
 * or lists it but only offers mirroring.
 *
 * Audio output: with [AudioOutput.Target.MAC] the audio bit (0x200) is cleared from the advertised
 * features and the _raop service is withdrawn, so the Mac does not offer this phone as a speaker.
 */
class ReceiverCore(private val ctx: Context) {

    companion object {
        const val PORT = 7000
        const val MODEL = "AppleTV3,2"
        const val SRC_VERSION = "220.68"

        /** Everything we support, including audio. */
        const val FEATURES_LOW = 0x527FFEE6L

        /** AirPlay feature bit 9: audio. */
        private const val FEATURE_AUDIO = 0x200L

        /** Feature flags to advertise (the low 32 bits) for the chosen audio output. */
        fun featuresLow(target: AudioOutput.Target): Long =
            if (target == AudioOutput.Target.MAC) FEATURES_LOW and FEATURE_AUDIO.inv() else FEATURES_LOW

        fun featuresTxt(target: AudioOutput.Target): String = "0x%X,0x0".format(featuresLow(target))
    }

    private val nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private var multicastLock: WifiManager.MulticastLock? = null
    private var server: RtspServer? = null

    val identity = Identity(ctx)

    @Volatile var running = false
        private set

    // ---- mDNS state. Guarded by adLock; see settleAds().
    private val adLock = Any()
    private var adGeneration = 0                 // bumped on start/stop so stale callbacks are ignored
    private var adUp = false                     // registrations are held (or being made)
    private var adBusy = 0                       // register/unregister calls still waiting for their callback
    private var adTarget: AudioOutput.Target? = null
    private val adHeld = ArrayList<NsdManager.RegistrationListener>()

    fun start() {
        if (running) return
        running = true

        multicastLock = wifi.createMulticastLock("pane-mdns").apply {
            setReferenceCounted(false)
            acquire()
        }
        LogBus.log("Device ID ${identity.deviceId}, name \"${identity.name}\"")

        ReceiverState.setRunning(true) // before the server starts, so a bind error is not cleared
        server = RtspServer(PORT, identity, ctx.applicationContext).also { it.start() }

        synchronized(adLock) {
            adGeneration++
            adUp = false
            adBusy = 0
            adHeld.clear()
            settleAds()
        }
    }

    /** Drops the current Mac connection(s) but keeps the receiver visible for the next one. */
    fun disconnect() {
        server?.disconnectAll()
    }

    /**
     * Sends the Mac's sound to this phone or leaves it on the Mac.
     * Takes effect immediately on running audio streams; the advertisement is updated in the background.
     */
    fun setAudioOutput(target: AudioOutput.Target) {
        if (AudioOutput.get(ctx) == target) return
        AudioOutput.set(ctx, target)
        LogBus.log(
            if (target == AudioOutput.Target.MAC) {
                "Audio output -> Mac: audio playback off, feature bit 9 cleared, _raop withdrawn"
            } else {
                "Audio output -> Pane: audio playback on, feature bit 9 set, _raop registered"
            }
        )
        server?.setAudioEnabled(target == AudioOutput.Target.PHONE)
        if (running) {
            synchronized(adLock) {
                if (adBusy > 0) {
                    LogBus.log("mDNS: update in progress, the newest audio setting is applied when it finishes")
                } else {
                    settleAds()
                }
            }
        }
    }

    fun stop() {
        if (!running) return
        running = false
        synchronized(adLock) {
            adGeneration++ // callbacks of the listeners below are now ignored
            val held = ArrayList(adHeld)
            adHeld.clear()
            adUp = false
            adBusy = 0
            held.forEach {
                try {
                    nsd.unregisterService(it)
                } catch (_: Exception) {
                }
            }
        }
        server?.stop()
        server = null
        try {
            multicastLock?.release()
        } catch (_: Exception) {
        }
        multicastLock = null
        DisplayProfile.noteAdvertised(null)
        ReceiverState.setRunning(false)
        LogBus.log("Receiver stopped")
    }

    // ---------------------------------------------------------------- mDNS

    /**
     * Brings the advertisement in line with the audio setting. Caller holds adLock and no call is pending.
     *
     * NsdManager cannot change a registered service, so a change means unregister, wait for
     * onServiceUnregistered, then register again. Registering before the old one is gone makes NSD
     * rename the new one ("Pane (2)"). The setting is read again every time this runs, so a toggle
     * that arrives while a call is pending is simply picked up when that call finishes.
     */
    private fun settleAds() {
        if (!running) return
        val want = AudioOutput.get(ctx)
        if (!adUp) {
            registerAds(want)
        } else if (adTarget != want) {
            unregisterAds()
        }
    }

    private fun registerAds(target: AudioOutput.Target) {
        adUp = true
        adTarget = target
        val services = ArrayList<Pair<NsdServiceInfo, String>>()
        services.add(airPlayInfo(target) to "_airplay._tcp")
        if (target == AudioOutput.Target.PHONE) services.add(raopInfo(target) to "_raop._tcp")
        adBusy = services.size
        val gen = adGeneration
        services.forEach { (info, label) ->
            val l = adListener(label, gen)
            adHeld.add(l)
            try {
                nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
            } catch (e: Exception) {
                LogBus.log("mDNS register $label threw ${e.javaClass.simpleName}: ${e.message}")
                adStepDone(gen)
            }
        }
    }

    private fun unregisterAds() {
        val toDrop = ArrayList(adHeld)
        adHeld.clear()
        adUp = false
        adBusy = toDrop.size
        val gen = adGeneration
        if (toDrop.isEmpty()) {
            settleAds()
            return
        }
        toDrop.forEach {
            try {
                nsd.unregisterService(it)
            } catch (e: Exception) {
                LogBus.log("mDNS unregister threw ${e.javaClass.simpleName}: ${e.message}")
                adStepDone(gen)
            }
        }
    }

    /** One register/unregister call has finished. When all have, look at the setting again. */
    private fun adStepDone(gen: Int) {
        synchronized(adLock) {
            if (gen != adGeneration) return
            if (adBusy > 0) adBusy--
            if (adBusy == 0) settleAds()
        }
    }

    private fun adListener(label: String, gen: Int) = object : NsdManager.RegistrationListener {
        override fun onServiceRegistered(i: NsdServiceInfo) {
            LogBus.log("mDNS registered $label as \"${i.serviceName}\"")
            adStepDone(gen)
        }

        override fun onRegistrationFailed(i: NsdServiceInfo, errorCode: Int) {
            LogBus.log("mDNS registration FAILED for $label (error $errorCode)")
            adStepDone(gen)
        }

        override fun onServiceUnregistered(i: NsdServiceInfo) {
            LogBus.log("mDNS unregistered $label")
            adStepDone(gen)
        }

        override fun onUnregistrationFailed(i: NsdServiceInfo, errorCode: Int) {
            LogBus.log("mDNS unregister failed for $label (error $errorCode)")
            adStepDone(gen)
        }
    }

    private fun airPlayInfo(target: AudioOutput.Target) = NsdServiceInfo().apply {
        serviceName = identity.name
        serviceType = "_airplay._tcp"
        port = PORT
        setAttribute("deviceid", identity.deviceId)
        setAttribute("features", featuresTxt(target))
        setAttribute("flags", "0x4")
        setAttribute("model", MODEL)
        setAttribute("pk", identity.publicKeyHex)
        setAttribute("pi", identity.pairingId)
        setAttribute("srcvers", SRC_VERSION)
        setAttribute("vv", "2")
    }

    private fun raopInfo(target: AudioOutput.Target) = NsdServiceInfo().apply {
        serviceName = identity.deviceId.replace(":", "") + "@" + identity.name
        serviceType = "_raop._tcp"
        port = PORT
        setAttribute("txtvers", "1")
        setAttribute("ch", "2")
        setAttribute("cn", "0,1,2,3")
        setAttribute("da", "true")
        setAttribute("et", "0,3,5")
        setAttribute("vv", "2")
        setAttribute("ft", featuresTxt(target))
        setAttribute("am", MODEL)
        setAttribute("md", "0,1,2")
        setAttribute("pw", "false")
        setAttribute("sr", "44100")
        setAttribute("ss", "16")
        setAttribute("sv", "false")
        setAttribute("tp", "UDP")
        setAttribute("sf", "0x4")
        setAttribute("vs", SRC_VERSION)
        setAttribute("vn", "65537")
        setAttribute("pk", identity.publicKeyHex)
    }
}
