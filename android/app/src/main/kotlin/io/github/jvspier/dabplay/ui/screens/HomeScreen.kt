package io.github.jvspier.dabplay.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.adamglin.PhosphorIcons
import com.adamglin.phosphoricons.Fill
import com.adamglin.phosphoricons.Regular
import com.adamglin.phosphoricons.fill.Broadcast
import com.adamglin.phosphoricons.fill.GearSix
import com.adamglin.phosphoricons.fill.Radio
import com.adamglin.phosphoricons.fill.SkipBack
import com.adamglin.phosphoricons.fill.SkipForward
import com.adamglin.phosphoricons.regular.Plus
import io.github.jvspier.dabplay.data.Snapshot
import io.github.jvspier.dabplay.data.Station
import io.github.jvspier.dabplay.data.StationStore
import io.github.jvspier.dabplay.engine.EngineState
import io.github.jvspier.dabplay.ui.Artwork
import io.github.jvspier.dabplay.ui.NOT_RESPONDING
import io.github.jvspier.dabplay.ui.RadioActions
import io.github.jvspier.dabplay.ui.Tab
import io.github.jvspier.dabplay.ui.UNSUPPORTED_DONGLE
import io.github.jvspier.dabplay.ui.components.SignalBars
import io.github.jvspier.dabplay.ui.components.SquareButton
import io.github.jvspier.dabplay.ui.components.StationLogo
import io.github.jvspier.dabplay.ui.components.Waveform
import io.github.jvspier.dabplay.ui.components.pressable
import io.github.jvspier.dabplay.ui.nowLines
import io.github.jvspier.dabplay.ui.theme.LocalDabColors

private const val TILE_COLS = 3
private const val TILE_ROWS = 2
private const val SLOTS_PER_PAGE = TILE_COLS * TILE_ROWS
private const val MAX_PAGES = StationStore.MAX_FAVOURITES / SLOTS_PER_PAGE

@Composable
fun HomeScreen(e: EngineState, db: Snapshot, a: RadioActions, onOpen: (Tab) -> Unit, onSlide: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        NowPanel(e, db, a, onSlide, Modifier.weight(1f).fillMaxWidth())
        Column(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            FavouritePager(db.favouriteStations, e, a, onBrowse = { onOpen(Tab.STATIONS) }, Modifier.weight(1f).fillMaxWidth())
            MenuRow(e, a, onOpen)
        }
    }
}

private fun emptyHint(e: EngineState, db: Snapshot): String? = when {
    db.stations.isNotEmpty() -> null
    e.unsupportedDongle -> UNSUPPORTED_DONGLE
    !e.dongle && e.notResponding -> NOT_RESPONDING
    !e.dongle -> "Connect the DAB dongle to find stations"
    else -> e.scan?.let { "Scanning ${it.channel}…" } ?: "No stations yet: tap Auto scan"
}

/** Top half: slideshow (4:3, left), station + RDS/DLS text + Prev/Next station buttons from Autoscan (right). */
@Composable
private fun NowPanel(e: EngineState, db: Snapshot, a: RadioActions, onSlide: () -> Unit, modifier: Modifier) {
    val c = LocalDabColors.current
    val lines = nowLines(e)
    val st = e.current
    val scanning = e.scan?.let { "Scanning ${it.channel}…" }
    val text = emptyHint(e, db) ?: scanning ?: lines.subtitle
    BoxWithConstraints(modifier.clip(RoundedCornerShape(18.dp)).background(c.surface).padding(16.dp)) {
        val w = minOf(maxHeight * 4 / 3, maxWidth * 0.45f)
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(w, w * 3 / 4).pressable(onSlide)) {
                Artwork(e.slide, st?.label ?: "", st?.key, w, w * 3 / 4)
            }
            Column(Modifier.weight(1f).fillMaxHeight().padding(start = 24.dp), verticalArrangement = Arrangement.SpaceBetween) {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            lines.title,
                            color = Color.White,
                            fontSize = 36.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (st != null && e.playing) SignalBars(e.signalBars, 20.dp, Modifier.padding(start = 16.dp))
                    }
                    if (st != null) {
                        Text(
                            "${st.ensemble.label} · ${st.ensemble.channel}",
                            color = Color.White.copy(alpha = 0.7f),
                            fontSize = 20.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                    text?.let {
                        Text(
                            it,
                            color = Color.White,
                            fontSize = 24.sp,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            lineHeight = 30.sp,
                            modifier = Modifier.padding(top = 12.dp),
                        )
                    }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SquareButton(PhosphorIcons.Fill.SkipBack, "Previous station", 64.dp, { a.skip(-1) }, background = c.bg)
                    Spacer(Modifier.width(12.dp))
                    SquareButton(PhosphorIcons.Fill.SkipForward, "Next station", 64.dp, { a.skip(+1) }, background = c.bg)
                }
            }
        }
    }
}

@Composable
private fun FavouritePager(favs: List<Station>, e: EngineState, a: RadioActions, onBrowse: () -> Unit, modifier: Modifier) {
    val pages = (favs.size / SLOTS_PER_PAGE + 1).coerceIn(1, MAX_PAGES)
    val pager = rememberPagerState(pageCount = { pages })

    Column(modifier) {
        HorizontalPager(state = pager, modifier = Modifier.weight(1f).fillMaxWidth(), pageSpacing = 16.dp) { page ->
            TilePage(page, favs, e, a, onBrowse)
        }
        if (pages > 1) PageDots(pager.currentPage, pages)
    }
}

@Composable
private fun TilePage(page: Int, favs: List<Station>, e: EngineState, a: RadioActions, onBrowse: () -> Unit) {
    val gap = 14.dp
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val tileW = (maxWidth - gap * (TILE_COLS - 1)) / TILE_COLS
        val tileH = (maxHeight - gap * (TILE_ROWS - 1)) / TILE_ROWS
        Column(verticalArrangement = Arrangement.spacedBy(gap)) {
            for (row in 0 until TILE_ROWS) Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                for (col in 0 until TILE_COLS) {
                    val slot = page * SLOTS_PER_PAGE + row * TILE_COLS + col
                    val st = favs.getOrNull(slot)
                    when {
                        st != null -> FavTile(st, slot + 1, st.key == e.current?.key, e.playing, tileW, tileH, onPlay = { a.play(st.key) })
                        slot == favs.size && slot < StationStore.MAX_FAVOURITES -> AddTile(tileW, tileH, onBrowse)
                        else -> Spacer(Modifier.size(tileW, tileH))
                    }
                }
            }
        }
    }
}

@Composable
private fun PageDots(current: Int, count: Int) {
    val c = LocalDabColors.current
    Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        for (i in 0 until count) Box(
            Modifier.padding(horizontal = 5.dp).size(if (i == current) 10.dp else 8.dp).clip(CircleShape)
                .background(if (i == current) Color.White else c.neutral700)
        )
    }
}

@Composable
private fun Modifier.tileBackground(playing: Boolean): Modifier {
    val c = LocalDabColors.current
    val shape = RoundedCornerShape(14.dp)
    return if (playing) this.clip(shape).background(c.liveTileFrom).border(1.5.dp, Color.White, shape)
    else this.clip(shape).background(c.surface).border(1.dp, c.neutral800.copy(alpha = 0.6f), shape)
}

/** One preset tile without heart icon: number, logo, station name, and waveform when playing. */
@Composable
private fun FavTile(st: Station, number: Int, isCurrent: Boolean, audio: Boolean, w: Dp, h: Dp, onPlay: () -> Unit) {
    val logo = (h - 28.dp).coerceIn(32.dp, 72.dp)
    Row(
        Modifier.size(w, h).tileBackground(isCurrent).pressable(onPlay).padding(14.dp),
