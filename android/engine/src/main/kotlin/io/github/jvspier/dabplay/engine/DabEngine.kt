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
        if (info != null && info.width <= MAX_SLIDE_PX && info.height <= MAX_SLIDE_PX) {
            _state.update { if (it.slide?.contentEquals(body) == true) it else it.copy(slide = body) }
        } else {
            events.w(TAG, "slide dropped: ${info?.let { "${it.width}x${it.height} ${it.mime}" } ?: "not a JPEG/PNG"}")
        }
    }

    private fun problemOnly(st: Station, msg: String) {
        status(msg)
        _state.update { it.copy(current = st, playing = false, tuning = false, problem = msg, nowPlaying = null, slide = null) }
    }

    private inner class ModuleSession(open: (ModuleListener) -> ModuleTuner, private val player: AudioOut) : RadioSession, ModuleListener {
        private val m = open(this)
        override val description get() = m.description
        @Volatile private var station: Station? = null

        private val audioLock = Any()
        override fun onPcm(data: ByteArray, sampleRate: Int, channels: Int) =
            synchronized(audioLock) { if (station != null) player.feedPcm(data, sampleRate, channels) }
        override fun onText(text: String) { station?.let { showText(text, it) } }
        override fun onSlide(bytes: ByteArray) { if (station != null) showSlide(bytes) }
        override fun onStarted() {
            station?.let { st -> _state.update { it.copy(tuning = false, playing = true, problem = null) }; status("Playing ${st.label} (${st.ensemble.channel})") }
        }
        override fun onServiceNotFound() { station?.let { problemOnly(it, "The dongle can't find this station: scan again") } }

        override fun scanStep(dir: Int) { status("Manual scan isn't available with this dongle: use Auto scan") }

        override fun scan() {
            stopAudio(); focus.abandon()
            _state.update { it.copy(scan = ScanProgress("", 0, 100, 0, 0)) }
            val list = try {
                m.scan({ p, n -> _state.update { it.copy(scan = ScanProgress("$p %", p, 100, 0, n)) } })
            } catch (e: IOException) {
                _state.update { it.copy(scan = null) }; status("Scan failed: ${e.message}"); return
            }
            val country = Locale.getDefault().country
            val found = list.groupBy { it.freqIdx }.map { (fi, svcs) ->
                val first = svcs.first()
                StoredEnsemble(MODULE_EID + fi, first.channel, first.freqKhz, first.ensembleLabel.ifEmpty { first.channel }, 0, 0,
                    svcs.distinctBy { it.sid }.map { StoredService(ServiceKey(EccGuess.ecc(it.sid, country), it.sid), it.label, it.cid, 0, MODULE_ASCTY) })
            }
            store.applyScan(found, Frames.BAND3.map { it.first }.toSet())
            _state.update { it.copy(scan = null) }
            status("Scan done: ${found.size} ensembles, ${found.sumOf { it.services.size }} stations")
        }

        override fun play(key: ServiceKey) {
            val st = store.state.value.station(key) ?: return status("Station not found, please scan")
            val fi = Frames.BAND3.indexOfFirst { it.second == st.ensemble.freqKhz }
            if (st.ensemble.eid < MODULE_EID || fi < 0) return problemOnly(st, "Scanned with another dongle: scan again with this one")
            stopAudio()
            _state.update { it.copy(current = st, nowPlaying = null, slide = null, problem = null, tuning = true, reception = Reception.GOOD, following = null) }
            if (!requestFocus(player)) return problemOnly(st, "Audio focus denied")
            store.played(key)
            station = st
            status("Tuning ${st.label}...")
            m.play(ModuleService(fi, st.ensemble.freqKhz, st.ensemble.channel, st.key.sid, st.service.subchannel, st.label, st.ensemble.label, 0),
                serviceFollowing = followStation())
            _state.update { it.copy(playing = true) }
            while (true) {
                when (val c = commands.poll(500, TimeUnit.MILLISECONDS)) {
                    null, Cmd.SkipAnnouncement -> Unit
                    Cmd.Pause -> { stopAudio(); focus.abandon(); status("Paused"); return }
                    else -> { commands.offerFirst(c); return }
                }
                if (m.silentForMs > timings.moduleSilentMs) throw IOException("the module stopped answering")
                val sr = m.signal
                val r = when { sr == null -> Reception.GOOD; sr.none -> Reception.LOST; sr.weak -> Reception.WEAK; else -> Reception.GOOD }
                val following = if (m.following) st.ensemble.channel else null
                val prev = _state.value
                if (prev.signalBars != (sr?.bars ?: 0) || prev.reception != r || prev.following != following)
                    _state.update { it.copy(signalBars = sr?.bars ?: 0, reception = r, following = following) }
            }
        }

        private fun stopAudio() {
            synchronized(audioLock) { station = null }
            m.stop()
            player.release()
            _state.update { it.copy(playing = false) }
        }

        override fun close() = m.close()
    }

    private interface RadioSession {
        val description: String
        fun scan()
        fun scanStep(dir: Int)
        fun play(key: ServiceKey)
        fun close() {}
    }

    @Volatile private var focusLevel = 1f

    private fun requestFocus(player: AudioOut): Boolean {
        val ok = focus.request { c ->
            focusLevel = when (c) {
                FocusChange.LOST -> { pause(); 1f }
                FocusChange.SILENCE -> 0f
                FocusChange.DUCK -> DUCK_LEVEL
                FocusChange.RESTORE -> 1f
            }
            player.setLevel(focusLevel)
            events.i(TAG, "audio focus: $c")
        }
        if (ok) player.setLevel(focusLevel)
        return ok
    }

    private inner class Session(private val d: RawTuner, private val player: AudioOut) : RadioSession {
        override val description get() = d.description
        override fun close() = d.close()
        private var tunedKhz: Int? = null

        private fun tune(khz: Int, retries: Boolean): Tuned {
            val t = d.tune(khz, retries)
            tunedKhz = if (t.locked) khz else null
            if (t.locked) _state.update { it.copy(signalBars = t.bars) }
            return t
        }

        private fun readFic(): FicDecoder {
            val f = FicDecoder()
            val t0 = System.currentTimeMillis()
            var lastChange = t0; var lastKey = ""
            while (System.currentTimeMillis() - t0 < 3000) {
                val data = d.ficRead()
                if (data == null) { Thread.sleep(5); continue }
                guarded("FIC") { f.feed(data) }
                val k = "${f.ensembleLabel}/${f.services.size}/${f.components.size}/${f.subchannels.size}"
                if (k != lastKey) { lastKey = k; lastChange = System.currentTimeMillis() }
                val complete = f.ensembleLabel != null && f.components.isNotEmpty() && f.components.keys.all { it in f.services } &&
                    f.components.values.flatten().all { it.subchannel in f.subchannels }
                if (complete && System.currentTimeMillis() - lastChange >= 300) break
            }
            return f
        }

        override fun scan() {
            stopAudio(); focus.abandon(); dropAnnouncement()
            val found = ArrayList<StoredEnsemble>()
            val tried = HashSet<String>()
            val total = Band3.CHANNELS.size
            for ((i, ch) in Band3.CHANNELS.withIndex()) {
                if (commands.peek() is Cmd.Play) break
                val (name, khz) = ch
                tried += name
                _state.update { it.copy(scan = ScanProgress(name, i + 1, total, found.size, found.sumOf { e -> e.services.size })) }
                if (!tune(khz, retries = true).locked) continue
                var fic = readFic()
                if (fic.fibsOk == 0 && tune(khz, retries = false).locked) fic = readFic()
                ensembleFrom(fic, name, khz)?.let { found += it }
            }
            store.applyScan(found, tried)
            _state.update { it.copy(scan = null) }
            status("Scan done: ${found.size} ensembles, ${found.sumOf { it.services.size }} stations")
        }

        override fun scanStep(dir: Int) {
            val channels = Band3.CHANNELS
            val from = tunedKhz ?: _state.value.current?.ensemble?.freqKhz
            val at = channels.indexOfFirst { it.second == from }
            val start = if (at >= 0) at else if (dir > 0) -1 else channels.size
            stopAudio(); focus.abandon(); dropAnnouncement()
            var aborted = false
            for (n in 1..channels.size) {
                if (commands.peek() != null) { aborted = true; break }
                val (name, khz) = channels[Math.floorMod(start + dir * n, channels.size)]
                _state.update { it.copy(scan = ScanProgress(name, n, channels.size, 0, 0)) }
                if (!tune(khz, retries = true).locked) continue
                var fic = readFic()
                if (fic.fibsOk == 0 && tune(khz, retries = false).locked) fic = readFic()
                val ens = ensembleFrom(fic, name, khz) ?: continue
                store.applyScan(listOf(ens), setOf(name))
                _state.update { it.copy(scan = null) }
                status("Found ${ens.label} on $name: ${ens.services.size} stations")
                commands.offerFirst(Cmd.Play(ens.services.first().key))
                return
            }
            _state.update { it.copy(scan = null) }
            if (!aborted) status("No ensemble found on this lap of the band")
        }

        private fun ensembleFrom(fic: FicDecoder, name: String, khz: Int): StoredEnsemble? {
            val ecc = fic.ecc ?: 0xE3
            val services = fic.services.mapNotNull { (sid, label) ->
                val c = fic.components[sid]?.let { cs -> cs.firstOrNull { it.primary } ?: cs.first() } ?: return@mapNotNull null
                val sc = fic.subchannels[c.subchannel] ?: return@mapNotNull null
                val br = sc.bitrateKbps?.takeIf { it in SuperframeDecoder.MIN_KBPS..SuperframeDecoder.MAX_KBPS } ?: return@mapNotNull null
                StoredService(ServiceKey(ecc, sid), label, c.subchannel, br, c.ascty)
            }
            return if (services.isEmpty()) null else StoredEnsemble(fic.eid ?: 0, name, khz, fic.ensembleLabel ?: name, 0, 0, services)
        }
