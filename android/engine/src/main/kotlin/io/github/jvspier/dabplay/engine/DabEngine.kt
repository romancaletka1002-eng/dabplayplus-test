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
val found = ArrayList()
val tried = HashSet()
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
private var playingKey: ServiceKey? = null
private var liveFic = FicDecoder()
private var liveFicKhz = 0
private val watcher = AnnouncementWatcher()
private var taReturn: Station? = null
private var taCluster = -1
private var nextFollowAt = 0L
private fun dropAnnouncement() {
val back = taReturn ?: return
taReturn = null; taCluster = -1
_state.update { it.copy(announcement = null, current = back) }
}
private fun stopAudio() {
if (playingKey != null) { d.stopAudio(); playingKey = null }
player.release()
_state.update { it.copy(playing = false) }
}
override fun play(key: ServiceKey) {
val st = store.state.value.station(key) ?: return status("Station not found, please scan")
if (st.ensemble.eid >= MODULE_EID) return problemOnly(st, "Scanned with another dongle: scan again with this one")
stopAudio()
_state.update { it.copy(current = st, nowPlaying = null, slide = null, problem = null, tuning = true, reception = Reception.GOOD, following = null) }
fun problem(msg: String) { status(msg); _state.update { it.copy(tuning = false, problem = msg) } }
if (st.service.ascty != 0 && st.service.ascty != 63) return problem("This station's audio format is not supported")
if (st.service.bitrateKbps !in SuperframeDecoder.MIN_KBPS..SuperframeDecoder.MAX_KBPS) return problem("This station can't be played")
if (tunedKhz != st.ensemble.freqKhz) {
status("Tuning ${st.ensemble.channel}...")
tune(st.ensemble.freqKhz, retries = true)
}
if (!requestFocus(player)) return problem("Audio focus denied")
store.played(key)
taReturn = null; taCluster = -1; _state.update { it.copy(announcement = null) }
var cur: Station = st
while (true) cur = stream(cur) ?: return
}
private fun pauseStream() { if (playingKey != null) { d.stopAudio(); playingKey = null }; player.release() }
private fun stream(st: Station): Station? {
val key = st.key
if (nextFollowAt == 0L) nextFollowAt = System.currentTimeMillis() + timings.followAfterMs
while (tunedKhz != st.ensemble.freqKhz) {
if (tune(st.ensemble.freqKhz, retries = false).locked) break
_state.update { it.copy(current = if (taReturn == null) st else it.current, reception = Reception.LOST,
signalBars = 0, playing = true, tuning = false) }
when (val c = commands.poll(timings.relockEveryMs, TimeUnit.MILLISECONDS)) {
null, Cmd.SkipAnnouncement -> Unit
Cmd.Pause -> { pauseStream(); focus.abandon(); dropAnnouncement(); _state.update { it.copy(playing = false) }; status("Paused"); return null }
else -> { commands.offerFirst(c); return null }
}
if (followStation() && System.currentTimeMillis() >= nextFollowAt) {
nextFollowAt = System.currentTimeMillis() + timings.followRetryMs
follow(st)?.let { if (it !== st) return it }
}
}
d.startAudio(st.service.subchannel, st.service.bitrateKbps)
playingKey = key
_state.update { it.copy(current = st, playing = true, tuning = false, following = null,
nowPlaying = if (it.current?.key == st.key) it.nowPlaying else null, slide = if (it.current?.key == st.key) it.slide else null) }
status("Playing ${st.label} (${st.ensemble.channel})")
val dec = SuperframeDecoder(st.service.bitrateKbps)
val framer = if (st.service.ascty == 0) Mp2Framer() else null
var mp2Frames = 0; var mp2Bad = 0
fun good() = if (framer != null) mp2Frames else dec.ausOk
fun bad() = if (framer != null) framer.resyncs + mp2Bad else dec.ausBad
val pad = PadDecoder(
onDls = { t -> showText(t, st) },
onSlide = { s -> showSlide(s.body) },
)
val monitor = ReceptionMonitor().apply { start(System.currentTimeMillis()) }
var checkAt = 0L; var diagAt = 0L; var diag = IntArray(4); var diagBytes = 0
var summaryAt = System.currentTimeMillis()
if (st.ensemble.freqKhz != liveFicKhz) { liveFic = FicDecoder(); liveFicKhz = st.ensemble.freqKhz }
val ficLive = liveFic; var ficAt = 0L; var learnedKey = ""; var learnedAt = 0L
val base = taReturn ?: st
while (true) {
val next = commands.poll(0, TimeUnit.MILLISECONDS)
if (next != null) {
if (next is Cmd.Pause) { stopAudio(); focus.abandon(); dropAnnouncement(); status("Paused"); return null }
if (next is Cmd.SkipAnnouncement) {
if (taReturn != null) { watcher.skip(taCluster); return endAnnouncement("skipped") }
continue
}
commands.offerFirst(next)
return null
}
val now = System.currentTimeMillis()
if (now - checkAt >= 500) {
checkAt = now
val sr = d.signal
val sig = sr?.raw ?: 0
val r = monitor.update(now, good(), bad(), noSignal = sr?.none == true, weakSignal = sr?.weak == true)
val want = if (r == Reception.LOST) 0 else sr?.bars ?: 4
val have = _state.value.signalBars
val bars = if (want == 0) 0 else have + (want - have).coerceIn(-1, 1)
val prev = _state.value
if (r != prev.reception || bars != prev.signalBars) {
if (r != prev.reception) events.i(TAG, "reception ${prev.reception} -> $r (sig $sig)")
if (r == Reception.LOST && prev.reception != Reception.LOST) pad.resetPartial()
_state.update { it.copy(reception = r, signalBars = bars) }
}
if (now - summaryAt >= 30_000) {
summaryAt = now
events.i(TAG, "rx30 ${st.label} ${st.ensemble.channel} sig=$sig bars=$bars $r sf=${dec.superframes} " +
"rsFail=${dec.rsFail} ${if (framer != null) "frames" else "au"}=${good()}/${bad()}")
}
if (r != Reception.GOOD && now - diagAt >= 1000) {
diagAt = now
events.i(TAG, "rx sig=$sig bytes=$diagBytes sf=${dec.superframes - diag[0]} rsFail=${dec.rsFail - diag[1]} " +
"${if (framer != null) "frames" else "au"}=${good() - diag[2]}/${bad() - diag[3]}")
diag = intArrayOf(dec.superframes, dec.rsFail, good(), bad()); diagBytes = 0
}
val wanted = Announcement.ALARM or (if (trafficAnnouncements()) Announcement.TRAFFIC else 0)
val ta = watcher.supports(ficLive, base.key.sid, Announcement.TRAFFIC)
if (ta != _state.value.taSupported) _state.update { it.copy(taSupported = ta) }
val act = watcher.update(now, ficLive, base.key.sid, base.service.subchannel, wanted)
if (taReturn == null && act != null) announcementStation(base, act.subchannel)?.let { src ->
events.i(TAG, "announcement (flags ${act.flags}) in cluster ${act.cluster}: ${base.label} -> ${src.label}")
pauseStream()
taReturn = base; taCluster = act.cluster
_state.update { it.copy(announcement = AnnouncementInfo(act.flags, src.label, base.key)) }
return src
}
if (taReturn != null && act?.cluster != taCluster) return endAnnouncement("over")
if (r == Reception.LOST && followStation() && monitor.lostSince >= 0 &&
now - monitor.lostSince >= timings.followAfterMs && now >= nextFollowAt) {
nextFollowAt = now + timings.followRetryMs
follow(st)?.let { return it }
}
}
if (now - ficAt >= 50 && monitor.state != Reception.LOST) {
ficAt = now
d.ficRead()?.let { f ->
guarded("FIC") { ficLive.feed(f) }
val k = "${ficLive.otherEnsembleServices.values.sumOf { it.size }}/${ficLive.frequencyInfo.size}"
if (k != learnedKey && now - learnedAt >= timings.learnEveryMs) { learnedKey = k; learnedAt = now; learnAlternatives(ficLive, st) }
}
}
val t0 = System.nanoTime()
val data = d.mscRead()
diagBytes += data.size
val ms = (System.nanoTime() - t0) / 1_000_000
if (ms > 150) events.w(TAG, "slow MSC read: $ms ms")
if (data.isEmpty()) { Thread.sleep(5); continue }
if (framer != null) {
guarded("MP2") {
framer.feed(data) { frame, h ->
if (Mp2Decoder.crcOk(frame)) mp2Frames++ else mp2Bad++
guarded("PAD") { DabMp2Pad.split(frame, h)?.let { (x, f) -> pad.feedPad(x, f, exact = false) } }
player.feedMp2(frame)
}
}
continue
}
guarded("DAB+") { dec.feed(data, lost = { n -> dec.format?.let { f -> player.feedSilence(n * 120 / f.ausPerSuperframe) } }) { au ->
pad.feedAu(au.data)
player.feedAac(au.asc, au.data, au.format.outputRate)
} }
}
}
private fun announcementStation(base: Station, subchannel: Int): Station? {
fun playable(ascty: Int, br: Int) = (ascty == 0 || ascty == 63) && br in SuperframeDecoder.MIN_KBPS..SuperframeDecoder.MAX_KBPS
base.ensemble.services.firstOrNull { it.subchannel == subchannel }?.let {
return if (playable(it.ascty, it.bitrateKbps)) Station(it, base.ensemble) else null }
val (sid, comp) = liveFic.components.entries.firstNotNullOfOrNull { (sid, cs) ->
cs.firstOrNull { it.subchannel == subchannel }?.let { sid to it } } ?: return null
val br = liveFic.subchannels[subchannel]?.bitrateKbps ?: return null
if (!playable(comp.ascty, br)) return null
val label = liveFic.services[sid] ?: "Announcement"
return Station(StoredService(ServiceKey(base.key.ecc, sid), label, subchannel, br, comp.ascty), base.ensemble)
}
private fun endAnnouncement(why: String): Station? {
val back = taReturn ?: return null
events.i(TAG, "announcement $why: back to ${back.label}")
pauseStream()
taReturn = null; taCluster = -1
_state.update { it.copy(announcement = null) }
return back
}
private var decodeErrors = 0
private inline fun guarded(what: String, block: () -> Unit) {
try { block() } catch (e: RuntimeException) {
decodeErrors++
if (decodeErrors <= 5 || decodeErrors % 100 == 0) events.w(TAG, "$what decode error #$decodeErrors", e)
}
}
private fun learnAlternatives(f: FicDecoder, st: Station) {
val found = f.otherEnsembleServices.keys.associate { sid ->
ServiceKey(st.key.ecc, sid) to dabAlternatives(f.otherEnsembleServices, f.frequencyInfo, sid, st.ensemble.eid)
.filter { a -> Band3.CHANNELS.any { it.second == a.khz } }
.map { AltFreq(it.eid, it.khz) }
}.filterValues { it.isNotEmpty() }
if (found.isEmpty()) return
events.i(TAG, "learned alternatives: " + found.entries.joinToString { (k, v) -> "$k on ${v.joinToString("/") { channelName(it.khz) }}" })
store.learnAlternatives(found)
}
private fun follow(st: Station): Station? {
val snap = store.state.value
val own = st.ensemble.freqKhz
val cands = (snap.alternatives[st.key].orEmpty().map { it.khz } +
snap.ensembles.filter { e -> e.services.any { it.key == st.key } }.sortedByDescending { it.lastSeen }.map { it.freqKhz })
.distinct().filter { it != own && Band3.CHANNELS.any { c -> c.second == it } }
if (cands.isEmpty()) return null
pauseStream()
for (khz in cands) {
if (commands.peek() != null) break
val ch = channelName(khz)
_state.update { it.copy(following = ch) }
events.i(TAG, "following ${st.label}: trying $ch")
val ens = try {
if (!tune(khz, retries = false).locked) continue
ensembleFrom(readFic(), ch, khz) ?: continue
} catch (e: java.io.IOException) { events.w(TAG, "following: $ch failed: ${e.message}"); continue }
val svc = ens.services.firstOrNull { it.key == st.key } ?: continue
events.i(TAG, "following ${st.label}: continuing on $ch (${ens.label})")
_state.update { it.copy(following = null) }
return Station(svc, ens.copy(lastSeen = System.currentTimeMillis()))
}
_state.update { it.copy(following = null) }
events.i(TAG, "following ${st.label}: no alternative receivable, back to ${st.ensemble.channel}")
runCatching { tune(own, retries = false) }
return st
}
private fun channelName(khz: Int) = Band3.CHANNELS.firstOrNull { it.second == khz }?.first ?: "%.3f MHz".format(khz / 1000.0)
}
private companion object {
const val TAG = "DabEngine"
const val MODULE_EID = 0x10000
const val MODULE_ASCTY = -1
const val MAX_SLIDE_PX = 1280
const val DUCK_LEVEL = 0.25f
}
}
        private var playingKey: ServiceKey? = null
        private var liveFic = FicDecoder()
        private var liveFicKhz = 0
        private val watcher = AnnouncementWatcher()
        private var taReturn: Station? = null
        private var taCluster = -1
        private var nextFollowAt = 0L

        private fun dropAnnouncement() {
            val back = taReturn ?: return
            taReturn = null; taCluster = -1
            _state.update { it.copy(announcement = null, current = back) }
        }

        private fun stopAudio() {
            if (playingKey != null) { d.stopAudio(); playingKey = null }
            player.release()
            _state.update { it.copy(playing = false) }
        }

        override fun play(key: ServiceKey) {
            val st = store.state.value.station(key) ?: return status("Station not found, please scan")
            if (st.ensemble.eid >= MODULE_EID) return problemOnly(st, "Scanned with another dongle: scan again with this one")
            stopAudio()
            _state.update { it.copy(current = st, nowPlaying = null, slide = null, problem = null, tuning = true, reception = Reception.GOOD, following = null) }
            fun problem(msg: String) { status(msg); _state.update { it.copy(tuning = false, problem = msg) } }
            if (st.service.ascty != 0 && st.service.ascty != 63) return problem("This station's audio format is not supported")
            if (st.service.bitrateKbps !in SuperframeDecoder.MIN_KBPS..SuperframeDecoder.MAX_KBPS) return problem("This station can't be played")
            if (tunedKhz != st.ensemble.freqKhz) {
                status("Tuning ${st.ensemble.channel}...")
                tune(st.ensemble.freqKhz, retries = true)
            }
            if (!requestFocus(player)) return problem("Audio focus denied")
            store.played(key)
            taReturn = null; taCluster = -1; _state.update { it.copy(announcement = null) }
            var cur: Station = st
            while (true) cur = stream(cur) ?: return
        }

        private fun pauseStream() { if (playingKey != null) { d.stopAudio(); playingKey = null }; player.release() }

        private fun stream(st: Station): Station? {
            val key = st.key
            if (nextFollowAt == 0L) nextFollowAt = System.currentTimeMillis() + timings.followAfterMs
            while (tunedKhz != st.ensemble.freqKhz) {
                if (tune(st.ensemble.freqKhz, retries = false).locked) break
                _state.update { it.copy(current = if (taReturn == null) st else it.current, reception = Reception.LOST,
                    signalBars = 0, playing = true, tuning = false) }
                when (val c = commands.poll(timings.relockEveryMs, TimeUnit.MILLISECONDS)) {
                    null, Cmd.SkipAnnouncement -> Unit
                    Cmd.Pause -> { pauseStream(); focus.abandon(); dropAnnouncement(); _state.update { it.copy(playing = false) }; status("Paused"); return null }
                    else -> { commands.offerFirst(c); return null }
                }
                if (followStation() && System.currentTimeMillis() >= nextFollowAt) {
                    nextFollowAt = System.currentTimeMillis() + timings.followRetryMs
                    follow(st)?.let { if (it !== st) return it }
                }
            }
            d.startAudio(st.service.subchannel, st.service.bitrateKbps)
            playingKey = key
            _state.update { it.copy(current = st, playing = true, tuning = false, following = null,
                nowPlaying = if (it.current?.key == st.key) it.nowPlaying else null, slide = if (it.current?.key == st.key) it.slide else null) }
            status("Playing ${st.label} (${st.ensemble.channel})")
            val dec = SuperframeDecoder(st.service.bitrateKbps)
            val framer = if (st.service.ascty == 0) Mp2Framer() else null
            var mp2Frames = 0; var mp2Bad = 0
            fun good() = if (framer != null) mp2Frames else dec.ausOk
            fun bad() = if (framer != null) framer.resyncs + mp2Bad else dec.ausBad
            val pad = PadDecoder(
                onDls = { t -> showText(t, st) },
                onSlide = { s -> showSlide(s.body) },
            )
            val monitor = ReceptionMonitor().apply { start(System.currentTimeMillis()) }
            var checkAt = 0L; var diagAt = 0L; var diag = IntArray(4); var diagBytes = 0
            var summaryAt = System.currentTimeMillis()
            if (st.ensemble.freqKhz != liveFicKhz) { liveFic = FicDecoder(); liveFicKhz = st.ensemble.freqKhz }
            val ficLive = liveFic; var ficAt = 0L; var learnedKey = ""; var learnedAt = 0L
            val base = taReturn ?: st
            while (true) {
                val next = commands.poll(0, TimeUnit.MILLISECONDS)
                if (next != null) {
                    if (next is Cmd.Pause) { stopAudio(); focus.abandon(); dropAnnouncement(); status("Paused"); return null }
                    if (next is Cmd.SkipAnnouncement) {
                        if (taReturn != null) { watcher.skip(taCluster); return endAnnouncement("skipped") }
                        continue
                    }
                    commands.offerFirst(next)
                    return null
                }
                val now = System.currentTimeMillis()
                if (now - checkAt >= 500) {
                    checkAt = now
                    val sr = d.signal
                    val sig = sr?.raw ?: 0
                    val r = monitor.update(now, good(), bad(), noSignal = sr?.none == true, weakSignal = sr?.weak == true)
                    val want = if (r == Reception.LOST) 0 else sr?.bars ?: 4
                    val have = _state.value.signalBars
                    val bars = if (want == 0) 0 else have + (want - have).coerceIn(-1, 1)
                    val prev = _state.value
                    if (r != prev.reception || bars != prev.signalBars) {
                        if (r != prev.reception) events.i(TAG, "reception ${prev.reception} -> $r (sig $sig)")
                        if (r == Reception.LOST && prev.reception != Reception.LOST) pad.resetPartial()
                        _state.update { it.copy(reception = r, signalBars = bars) }
                    }
                    if (now - summaryAt >= 30_000) {
                        summaryAt = now
                        events.i(TAG, "rx30 ${st.label} ${st.ensemble.channel} sig=$sig bars=$bars $r sf=${dec.superframes} " +
                            "rsFail=${dec.rsFail} ${if (framer != null) "frames" else "au"}=${good()}/${bad()}")
                    }
                    if (r != Reception.GOOD && now - diagAt >= 1000) {
                        diagAt = now
                        events.i(TAG, "rx sig=$sig bytes=$diagBytes sf=${dec.superframes - diag.get(0)} rsFail=${dec.rsFail - diag.get(1)} " +
                            "${if (framer != null) "frames" else "au"}=${good() - diag.get(2)}/${bad() - diag.get(3)}")
                        diag = intArrayOf(dec.superframes, dec.rsFail, good(), bad()); diagBytes = 0
                    }
                    val wanted = Announcement.ALARM or (if (trafficAnnouncements()) Announcement.TRAFFIC else 0)
                    val ta = watcher.supports(ficLive, base.key.sid, Announcement.TRAFFIC)
                    if (ta != _state.value.taSupported) _state.update { it.copy(taSupported = ta) }
                    val act = watcher.update(now, ficLive, base.key.sid, base.service.subchannel, wanted)
                    if (taReturn == null && act != null) announcementStation(base, act.subchannel)?.let { src ->
                        events.i(TAG, "announcement (flags ${act.flags}) in cluster ${act.cluster}: ${base.label} -> ${src.label}")
                        pauseStream()
                        taReturn = base; taCluster = act.cluster
                        _state.update { it.copy(announcement = AnnouncementInfo(act.flags, src.label, base.key)) }
                        return src
                    }
                    if (taReturn != null && act?.cluster != taCluster) return endAnnouncement("over")
                    if (r == Reception.LOST && followStation() && monitor.lostSince >= 0 &&
                        now - monitor.lostSince >= timings.followAfterMs && now >= nextFollowAt) {
                        nextFollowAt = now + timings.followRetryMs
                        follow(st)?.let { return it }
                    }
                }
                if (now - ficAt >= 50 && monitor.state != Reception.LOST) {
                    ficAt = now
                    d.ficRead()?.let { f ->
                        guarded("FIC") { ficLive.feed(f) }
                        val k = "${ficLive.otherEnsembleServices.values.sumOf { it.size }}/${ficLive.frequencyInfo.size}"
                        if (k != learnedKey && now - learnedAt >= timings.learnEveryMs) { learnedKey = k; learnedAt = now; learnAlternatives(ficLive, st) }
                    }
                }
                val t0 = System.nanoTime()
                val data = d.mscRead()
                diagBytes += data.size
                val ms = (System.nanoTime() - t0) / 1_000_000
                if (ms > 150) events.w(TAG, "slow MSC read: $ms ms")
                if (data.isEmpty()) { Thread.sleep(5); continue }
                if (framer != null) {
                    guarded("MP2") {
                        framer.feed(data) { frame, h ->
                            if (Mp2Decoder.crcOk(frame)) mp2Frames++ else mp2Bad++
                            guarded("PAD") { DabMp2Pad.split(frame, h)?.let { (x, f) -> pad.feedPad(x, f, exact = false) } }
                            player.feedMp2(frame)
                        }
                    }
                    continue
                }
                guarded("DAB+") { dec.feed(data, lost = { n -> dec.format?.let { f -> player.feedSilence(n * 120 / f.ausPerSuperframe) } }) { au ->
