package io.github.jvspier.dabplay.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.adamglin.PhosphorIcons
import com.adamglin.phosphoricons.Fill
import com.adamglin.phosphoricons.fill.SkipBack
import com.adamglin.phosphoricons.fill.SkipForward
import io.github.jvspier.dabplay.engine.EngineState
import io.github.jvspier.dabplay.ui.RadioActions
import io.github.jvspier.dabplay.ui.ScreenTitle
import io.github.jvspier.dabplay.ui.components.SignalBars
import io.github.jvspier.dabplay.ui.components.SquareButton
import io.github.jvspier.dabplay.ui.theme.LocalDabColors

@Composable
fun ManualScanScreen(e: EngineState, a: RadioActions) {
    val c = LocalDabColors.current
    val st = e.current
    val scanning = e.scan != null
    val channel = e.scan?.channel?.takeIf { it.isNotEmpty() } ?: st?.ensemble?.channel ?: "-"
    val step = { dir: Int -> if (e.dongle && !scanning) a.scanStep(dir) }
    Column(Modifier.fillMaxSize()) {
        ScreenTitle("Manual scan", true)
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(40.dp)) {
                SquareButton(PhosphorIcons.Fill.SkipBack, "Previous channel", 140.dp, { step(-1) }, radius = 22.dp)
                Column(Modifier.padding(horizontal = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(channel, color = if (scanning) c.neutral400 else Color.White, fontSize = 88.sp, fontWeight = FontWeight.Medium)
                    val label = if (scanning) "Scanning..." else st?.ensemble?.label ?: ""
                    Text(label, color = Color.White.copy(alpha = 0.8f), fontSize = 28.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                    if (st != null && e.playing && !scanning) Column(Modifier.padding(top = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        SignalBars(e.signalBars, 24.dp)
                        Text(st.label, color = Color.White.copy(alpha = 0.7f), fontSize = 22.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 8.dp))
                    }
                }
                SquareButton(PhosphorIcons.Fill.SkipForward, "Next channel", 140.dp, { step(+1) }, radius = 22.dp)
            }
        }
        Text(
            if (!e.dongle) "Connect the DAB dongle to scan" else e.status,
            color = Color.White.copy(alpha = 0.7f),
            fontSize = 20.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().padding(bottom = 24.dp),
            textAlign = TextAlign.Center,
        )
    }
}
