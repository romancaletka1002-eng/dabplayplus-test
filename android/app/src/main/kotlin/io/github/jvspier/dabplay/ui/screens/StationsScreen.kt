package io.github.jvspier.dabplay.ui.screens

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.adamglin.PhosphorIcons
import com.adamglin.phosphoricons.Fill
import com.adamglin.phosphoricons.fill.Broadcast
import com.adamglin.phosphoricons.fill.CaretDown
import com.adamglin.phosphoricons.fill.CaretRight
import com.adamglin.phosphoricons.fill.CircleNotch
import io.github.jvspier.dabplay.data.Snapshot
import io.github.jvspier.dabplay.data.Station
import io.github.jvspier.dabplay.data.StoredEnsemble
import io.github.jvspier.dabplay.engine.EngineState
import io.github.jvspier.dabplay.ui.EmptyHint
import io.github.jvspier.dabplay.ui.NOT_RESPONDING
import io.github.jvspier.dabplay.ui.RadioActions
import io.github.jvspier.dabplay.ui.ScreenTitle
import io.github.jvspier.dabplay.ui.UNSUPPORTED_DONGLE
import io.github.jvspier.dabplay.ui.components.HeartIcon
import io.github.jvspier.dabplay.ui.components.StationLogo
import io.github.jvspier.dabplay.ui.components.Waveform
import io.github.jvspier.dabplay.ui.components.pressable
import io.github.jvspier.dabplay.ui.theme.LocalDabColors

private data class MuxGroup(
    val id: String,
    val ensemble: StoredEnsemble,
    val stations: List<Station>,
)

@Composable
fun StationsScreen(e: EngineState, db: Snapshot, a: RadioActions, compactTitle: Boolean) {
    val stations = db.stations
    val muxGroups = remember(stations) {
        stations.groupBy { "${it.ensemble.eid}/${it.ensemble.channel}" }
            .map { (id, list) ->
                MuxGroup(
                    id = id,
                    ensemble = list.first().ensemble,
                    stations = list.sortedBy { it.label.lowercase() },
                )
            }
            .sortedBy { it.ensemble.freqKhz }
    }
    var expandedMuxId by rememberSaveable { mutableStateOf<String?>(null) }
    val favSet = remember(db.favourites) { db.favourites.toSet() }

    Column(Modifier.fillMaxSize()) {
        ScreenTitle(
            "Stations by MUX",
            compactTitle,
            extra = if (muxGroups.isNotEmpty()) "${muxGroups.size} MUX · ${stations.size}" else null,
            trailing = { ScanButton(e, a) },
        )
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (stations.isEmpty()) {
                EmptyHint(
                    if (e.unsupportedDongle) UNSUPPORTED_DONGLE
                    else if (!e.dongle && e.notResponding) NOT_RESPONDING
                    else if (!e.dongle) "Connect the DAB dongle, then tap Auto scan"
                    else if (e.scan != null) "Looking for stations…"
                    else "Tap Auto scan to find stations"
                )
                return@Box
            }
            LazyColumn(
                Modifier.fillMaxSize().fadeEdges(),
                contentPadding = PaddingValues(vertical = 12.dp),
            ) {
                muxGroups.forEach { group ->
                    val isExpanded = expandedMuxId == group.id
                    item(key = "mux_${group.id}", contentType = "mux") {
                        MuxHeader(
                            ensemble = group.ensemble,
                            count = group.stations.size,
                            expanded = isExpanded,
                            onToggle = {
                                expandedMuxId = if (isExpanded) null else group.id
                            },
                        )
                    }
                    if (isExpanded) {
                        items(group.stations, key = { it.key.toString() }, contentType = { "station" }) { st ->
                            StationRow(
                                st = st,
                                isCurrent = st.key == e.current?.key,
                                audio = e.playing,
                                fav = st.key in favSet,
                                a = a,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun Modifier.fadeEdges() = this.graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen).drawWithContent {
    drawContent()
    val f = 28.dp.toPx() / size.height
    drawRect(
        Brush.verticalGradient(0f to Color.Transparent, f to Color.Black, 1f - f to Color.Black, 1f to Color.Transparent),
        blendMode = BlendMode.DstIn,
    )
}

@Composable
private fun ScanButton(e: EngineState, a: RadioActions) {
    val scanning = e.scan != null
    Row(
        Modifier.height(64.dp).clip(RoundedCornerShape(14.dp)).background(Color.White)
            .pressable(a.scan, enabled = e.dongle && !scanning).padding(horizontal = 22.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val ink = Color.Black
        if (scanning) {
            val t = rememberInfiniteTransition(label = "scan")
            val angle = t.animateFloat(0f, 360f, infiniteRepeatable(tween(900, easing = LinearEasing)), label = "angle")
            Icon(PhosphorIcons.Fill.CircleNotch, null, tint = ink, modifier = Modifier.size(28.dp).graphicsLayer { rotationZ = angle.value })
        } else {
            Icon(PhosphorIcons.Fill.Broadcast, null, tint = ink, modifier = Modifier.size(28.dp))
        }
        Text(
            if (scanning) "Scanning ${e.scan!!.channel}…" else "Auto scan",
            color = ink,
            fontSize = 20.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(start = 10.dp),
        )
    }
}

@Composable
private fun MuxHeader(ensemble: StoredEnsemble, count: Int, expanded: Boolean, onToggle: () -> Unit) {
    val c = LocalDabColors.current
    Row(
        Modifier.fillMaxWidth().padding(bottom = 8.dp).height(64.dp).clip(RoundedCornerShape(12.dp))
            .background(if (expanded) c.liveTileFrom else c.surface)
            .pressable(onToggle).padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            if (expanded) PhosphorIcons.Fill.CaretDown else PhosphorIcons.Fill.CaretRight,
            contentDescription = if (expanded) "Collapse" else "Expand",
            tint = Color.White,
            modifier = Modifier.size(24.dp),
        )
        Spacer(Modifier.width(14.dp))
        Text(
            ensemble.label,
            color = Color.White,
            fontSize = 22.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        Spacer(Modifier.width(12.dp))
        Text(
            "${ensemble.channel} · $count",
            color = Color.White.copy(alpha = 0.7f),
            fontSize = 18.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun StationRow(st: Station, isCurrent: Boolean, audio: Boolean, fav: Boolean, a: RadioActions) {
    val c = LocalDabColors.current
    val key = st.key
    Row(
        Modifier.fillMaxWidth().height(80.dp).padding(start = 16.dp).pressable({ a.play(key) }),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StationLogo(st.label, key, 56.dp)
        Column(Modifier.weight(1f).fillMaxHeight().padding(start = 16.dp)) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        st.label,
                        color = Color.White,
                        fontSize = 23.sp,
                        fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (isCurrent) {
                        Spacer(Modifier.width(14.dp))
                        Waveform(audio, 24.dp)
                    }
                }
                Box(
                    Modifier.size(64.dp).pressable({ a.toggleFavourite(key) }),
                    contentAlignment = Alignment.Center,
                ) {
                    HeartIcon(fav, 30.dp)
                }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(c.neutral800.copy(alpha = 0.6f)))
        }
    }
}
