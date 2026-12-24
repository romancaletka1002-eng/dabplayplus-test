package io.github.jvspier.dabplay.engine

import io.github.jvspier.dabplay.core.Band3
import io.github.jvspier.dabplay.core.dabplus.SuperframeDecoder
import io.github.jvspier.dabplay.core.mp2.DabMp2Pad
import io.github.jvspier.dabplay.core.mp2.Mp2Decoder
import io.github.jvspier.dabplay.core.mp2.Mp2Framer
import io.github.jvspier.dabplay.core.fic.FicDecoder
import io.github.jvspier.dabplay.core.fic.dabAlternatives
import io.github.jvspier.dabplay.core.Announcement
import io.github.jvspier.dabplay.core.AnnouncementWatcher
import io.github.jvspier.dabplay.core.Reception
import io.github.jvspier.dabplay.core.ReceptionMonitor
import io.github.jvspier.dabplay.core.pad.DlsParser
import io.github.jvspier.dabplay.core.pad.NowPlaying
import io.github.jvspier.dabplay.core.pad.PadDecoder
import io.github.jvspier.dabplay.logos.ImageSniff
import io.github.jvspier.dabplay.data.AltFreq
import io.github.jvspier.dabplay.data.ServiceKey
import io.github.jvspier.dabplay.data.Station
import io.github.jvspier.dabplay.data.StationStore
import io.github.jvspier.dabplay.data.StoredEnsemble
import io.github.jvspier.dabplay.data.StoredService
import io.github.jvspier.dabplay.tuner.RawTuner
import io.github.jvspier.dabplay.core.EccGuess
import io.github.jvspier.dabplay.driver.si4684.Frames
import io.github.jvspier.dabplay.tuner.ModuleListener
import io.github.jvspier.dabplay.tuner.ModuleService
import io.github.jvspier.dabplay.tuner.ModuleTuner
import java.io.IOException
import java.util.Locale
import io.github.jvspier.dabplay.tuner.Tuned
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

data class ScanProgress(val channel: String, val index: Int, val total: Int, val ensembles: Int, val services: Int)

/** An announcement on air: its type ([Announcement] flags), who's announcing, and the station to return to. */
data class AnnouncementInfo(val flags: Int, val station: String, val returnTo: ServiceKey)

data class EngineState(
    val dongle: Boolean = false,
    val status: String = "Connect the DAB dongle",
    val scan: ScanProgress? = null,
    val current: Station? = null,
    val playing: Boolean = false,
    val nowPlaying: NowPlaying? = null,
    val slide: ByteArray? = null,
    val signalBars: Int = 0,
    val tuning: Boolean = false,
    /** While playing: GOOD, WEAK (marginal) or LOST (no signal; audio silent, resumes by itself). */
    val reception: Reception = Reception.GOOD,
    /** A traffic (or alarm) announcement being played instead of the listener's station, else null. */
    val announcement: AnnouncementInfo? = null,
    /** The listener's station takes part in traffic announcements (FIG 0/18): the TA badge is lit. */
    val taSupported: Boolean = false,
    /** Service following: the channel being tried while the signal is gone (e.g. "7C"), else null. */
    val following: String? = null,
    val problem: String? = null,
    val error: String? = null,
    /** A device with a dongle's USB id is connected, but it isn't one we can use: the screen says so. */
    val unsupportedDongle: Boolean = false,
    /** The dongle is plugged in, but its last init or session failed: reconnecting (not "not connected", issue #3). */
    val notResponding: Boolean = false,
)

/**
 * The radio engine: one USB thread runs the dtr100 driver; commands arrive through a queue. Scans the band, plays a
 * station (retuning only when it's on another ensemble), decodes audio and PAD, and publishes [state].
 */
class DabEngine(
    private val store: StationStore,
    private val focus: Focus,
    /** A fresh audio output per connection (the app's AudioPlayer). */
    private val newAudio: () -> AudioOut,
    private val events: EngineLog,
    private val resumeOnStart: () -> Boolean = { true },
    private val followStation: () -> Boolean = { true },
    private val trafficAnnouncements: () -> Boolean = { false },
    private val timings: EngineTimings = EngineTimings(),
    private val drivers: Drivers = DriverRegistry,
    /** Runs first on the USB thread (the app raises its priority: the MSC reader must never fall behind). */
    private val usbThreadSetup: () -> Unit = {},
) {
    // show the last-played station straight away (car start: the dongle takes a moment; or it isn't plugged in)
    private val _state = MutableStateFlow(EngineState(current = store.state.value.let { s -> s.lastPlayed?.let(s::station) }))
    val state: StateFlow<EngineState> = _state

    private sealed interface Cmd {
        data object Scan : Cmd
        /** Manual scan: one step up (+1) or down (-1) the band, to the next channel with an ensemble. */
        data class ScanStep(val dir: Int) : Cmd
        data class Play(val key: ServiceKey) : Cmd
        data object Pause : Cmd
        data object SkipAnnouncement : Cmd
    }

    private val commands = LinkedBlockingDeque<Cmd>()
    private var thread: Thread? = null
    @Volatile private var device: Dongle? = null

    fun attach(dev: Dongle) {
        if (thread?.isAlive == true && device?.name == dev.name) return
        val old = thread
        device = dev
        old?.interrupt()
        val resume = playingAtDetach.also { playingAtDetach = null }
        // a quick re-plug: let the old session finish its cleanup first, so it can't undo the new one's state
        thread = Thread({ runCatching { old?.join(3000) }; run(dev, resume) }, "dab-usb").apply { isDaemon = true; start() }
    }

    /**
     * The station that was playing when our dongle went away (a voltage dip while cranking, a loose plug): it plays
     * again when the dongle is back, without the app having to come to the front (UsbAttachActivity).
     */
    @Volatile private var playingAtDetach: ServiceKey? = null
    /** What the reconnect loop will resume after a failed session (null once a session runs again). */
    @Volatile private var pendingResume: ServiceKey? = null
    val wantsDongleBack: Boolean get() = playingAtDetach != null

    /** A USB device went away ([deviceName]); only our dongle leaving stops the engine (a USB stick or phone doesn't). */
    fun detached(deviceName: String?) {
        if (deviceName != null && deviceName != device?.name) return
        val s = _state.value
        // the USB read usually fails a moment before Android reports the unplug: the session has ended by then, and
        // what was playing is the reconnect loop's pending resume
        playingAtDetach = if (s.playing || s.tuning) s.announcement?.returnTo ?: s.current?.key else pendingResume
        device = null; thread?.interrupt()
        _state.update { it.copy(unsupportedDongle = false) }
    }

    fun scan() = commands.offer(Cmd.Scan)
    /** Manual scan: [dir] +1 up / -1 down to the next channel that carries an ensemble; its first station plays. */
    fun scanStep(dir: Int) = commands.offer(Cmd.ScanStep(if (dir >= 0) 1 else -1))
    fun play(key: ServiceKey) = commands.offer(Cmd.Play(key))
    fun pause() = commands.offer(Cmd.Pause)
    fun resume() { listenerKey()?.let(::play) ?: store.state.value.lastPlayed?.let(::play) }

    /** The listener's station: during an announcement the one to return to, not the announcing one. */
    private fun listenerKey() = state.value.announcement?.returnTo ?: state.value.current?.key

    /** Back to the listener's station now; this announcement is ignored until its cluster goes quiet. */
    fun skipAnnouncement() = commands.offer(Cmd.SkipAnnouncement)

    /** Next/previous station from Autoscan (steering-wheel buttons). */
    fun skip(delta: Int) {
        val s = store.state.value
        val list = s.stations.sortedWith(compareBy({ it.ensemble.freqKhz }, { it.label.lowercase() }))
        if (list.isEmpty()) return
        val cur = listenerKey()
        val i = list.indexOfFirst { it.key == cur }
        play(list[Math.floorMod((if (i < 0) -1 else i) + delta, list.size)].key)
    }

    private fun status(s: String) { events.i(TAG, s); _state.update { it.copy(status = s) } }

    /**
     * The USB thread. A USB or driver error (a timeout on a voltage dip while cranking, a stale reply) doesn't end it:
     * it reconnects with the same init sequence as at startup, backing off 0.5 s -> 8 s, and carries on with the
     * station that was playing. It ends only when the dongle is detached (or another attach replaces it).
     */
    private fun run(dev: Dongle, resumeFirst: ServiceKey? = null) {
        // the MSC reader must never fall behind the dongle (its buffer overflows: audible skips)
        runCatching { usbThreadSetup() }
        commands.clear()                                     // buttons pressed while there was no dongle: don't replay
        events.i(TAG, "USB device: ${dev.details}")
        var failures = 0
        var resume: ServiceKey? = resumeFirst
        while (device?.name == dev.name && !Thread.currentThread().isInterrupted) {
            val failed = session(dev, resume) ?: break          // null: stopped on purpose
            // a session that never got the dongle ready (pendingResume still set) can't know what played before: keep it
            resume = failed.resume ?: pendingResume
            pendingResume = resume
            failures++
            val wait = minOf(timings.reconnectMaxMs, timings.reconnectBaseMs shl minOf(failures - 1, 4))
            _state.update { it.copy(notResponding = true) }
            status("Dongle error, reconnecting in ${"%.1f".format(wait / 1000.0)} s")
            try { Thread.sleep(wait) } catch (_: InterruptedException) { break }
        }
        _state.update { it.copy(notResponding = false) }
        runCatching { focus.abandon() }
    }

    private class Failure(val resume: ServiceKey?)

    /** One connection: open, init, serve commands. Null when stopped on purpose, else what to resume after reconnecting. */
