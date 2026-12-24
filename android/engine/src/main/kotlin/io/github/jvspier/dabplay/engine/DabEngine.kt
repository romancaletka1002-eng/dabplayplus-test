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
    val reception: Reception = Reception.GOOD,
    val announcement: AnnouncementInfo? = null,
    val taSupported: Boolean = false,
    val following: String? = null,
    val problem: String? = null,
    val error: String? = null,
    val unsupportedDongle: Boolean = false,
    val notResponding: Boolean = false,
)

class DabEngine(
    private val store: StationStore,
    private val focus: Focus,
    private val newAudio: () -> AudioOut,
    private val events: EngineLog,
    private val resumeOnStart: () -> Boolean = { true },
    private val followStation: () -> Boolean = { true },
    private val trafficAnnouncements: () -> Boolean = { false },
    private val timings: EngineTimings = EngineTimings(),
    private val drivers: Drivers = DriverRegistry,
    private val usbThreadSetup: () -> Unit = {},
) {
    private val _state = MutableStateFlow(EngineState(current = store.state.value.let { s -> s.lastPlayed?.let(s::station) }))
    val state: StateFlow<EngineState> = _state

    private sealed interface Cmd {
        data object Scan : Cmd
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
        thread = Thread({ runCatching { old?.join(3000) }; run(dev, resume) }, "dab-usb").apply { isDaemon = true; start() }
    }

    @Volatile private var playingAtDetach: ServiceKey? = null
    @Volatile private var pendingResume: ServiceKey? = null
    val wantsDongleBack: Boolean get() = playingAtDetach != null

    fun detached(deviceName: String?) {
        if (deviceName != null && deviceName != device?.name) return
        val s = _state.value
        playingAtDetach = if (s.playing || s.tuning) s.announcement?.returnTo ?: s.current?.key else pendingResume
        device = null; thread?.interrupt()
        _state.update { it.copy(unsupportedDongle = false) }
    }

    fun scan() = commands.offer(Cmd.Scan)
    fun scanStep(dir: Int) = commands.offer(Cmd.ScanStep(if (dir >= 0) 1 else -1))
    fun play(key: ServiceKey) = commands.offer(Cmd.Play(key))
    fun pause() = commands.offer(Cmd.Pause)
    fun resume() { listenerKey()?.let(::play) ?: store.state.value.lastPlayed?.let(::play) }

    private fun listenerKey() = state.value.announcement?.returnTo ?: state.value.current?.key

    fun skipAnnouncement() = commands.offer(Cmd.SkipAnnouncement)

    fun skip(delta: Int) {
        val s = store.state.value
        val list = s.stations.sortedWith(compareBy({ it.ensemble.freqKhz }, { it.label.lowercase() }))
        if (list.isEmpty()) return
        val cur = listenerKey()
        val i = list.indexOfFirst { it.key == cur }
        play(list[Math.floorMod((if (i < 0) -1 else i) + delta, list.size)].key)
    }

    private fun status(s: String) { events.i(TAG, s); _state.update { it.copy(status = s) } }

    private fun run(dev: Dongle, resumeFirst: ServiceKey? = null) {
        runCatching { usbThreadSetup() }
        commands.clear()
        events.i(TAG, "USB device: ${dev.details}")
        var failures = 0
        var resume: ServiceKey? = resumeFirst
        while (device?.name == dev.name && !Thread.currentThread().isInterrupted) {
            val failed = session(dev, resume) ?: break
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

    private fun session(dev: Dongle, resume: ServiceKey?): Failure? {
        var conn: OpenDongle? = null
        var radio: RadioSession? = null
        val player = newAudio()
        try {
            val kind = dev.kind ?: error("unsupported dongle ${dev.name}")
            conn = dev.open()
            val transport = conn.transport
            val log: (String) -> Unit = { events.i(TAG, it) }
            val r: RadioSession = drivers.rawTuner(kind, transport, log)?.let { Session(it, player) }
                ?: ModuleSession({ listener -> drivers.moduleTuner(kind, transport, listener, log) ?: error("no driver for $kind") }, player)
            radio = r
            _state.update { it.copy(dongle = true, error = null, unsupportedDongle = false, notResponding = false) }
            pendingResume = null
            status("Dongle ready (${r.description})")
            when {
                resume != null -> commands.offerFirst(Cmd.Play(resume))
                store.state.value.ensembles.isEmpty() -> commands.offer(Cmd.Scan)
                resumeOnStart() -> store.state.value.lastPlayed?.let { commands.offer(Cmd.Play(it)) }
            }
            while (!Thread.currentThread().isInterrupted) {
                when (val c = commands.take()) {
                    Cmd.Scan -> r.scan()
                    is Cmd.ScanStep -> r.scanStep(c.dir)
                    is Cmd.Play -> r.play(c.key)
                    Cmd.Pause, Cmd.SkipAnnouncement -> Unit
                }
            }
            return null
        } catch (e: InterruptedException) {
            events.i(TAG, "engine stopped")
            return null
        } catch (e: UnsupportedDongle) {
            events.w(TAG, "not a dongle we can use: ${e.message}")
            _state.update { it.copy(unsupportedDongle = true, error = e.message) }
            return null
        } catch (e: Exception) {
            events.e(TAG, "engine error", e)
            val s = _state.value
            _state.update { it.copy(error = e.message) }
            return Failure(if (s.playing || s.tuning) (s.announcement?.returnTo ?: s.current?.key) else null)
        } finally {
            val interrupted = Thread.interrupted()
            runCatching { radio?.close() }
            runCatching { player.release() }
            runCatching { conn?.close() }
            _state.update {
                it.copy(dongle = false, playing = false, scan = null, tuning = false, following = null, reception = Reception.GOOD,
                    announcement = null, taSupported = false, signalBars = 0,
                    current = it.announcement?.returnTo?.let(store.state.value::station) ?: it.current)
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun showText(t: String, st: Station) {
        val text = t.map { if (it < ' ') ' ' else it }.joinToString("").replace(Regex("\\s+"), " ").trim()
        if (text.isNotEmpty()) events.logcatOnly(TAG, "DLS: $text")
        _state.update { it.copy(nowPlaying = if (text.isEmpty()) null else DlsParser.parse(text, st.key.ecc, st.key.sid, st.label)) }
    }

    private fun showSlide(body: ByteArray) {
        val info = ImageSniff.info(body)
        if (info != null && info.width <= MAX_SLIDE_PX && info.height <= MAX_SLIDE_PX) _state.update { if (it.slide?.contentEquals(body) == true) it else it.copy(slide = body) }
