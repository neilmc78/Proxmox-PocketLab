package dev.pocketlab.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketlab.ui.theme.LocalTones

/** Usage colour: calm until it matters. */
@Composable
fun usageColor(fraction: Float?): Color {
    val t = LocalTones.current
    return when {
        fraction == null -> t.textDim
        fraction > 0.92f -> t.bad
        fraction > 0.8f -> t.warn
        else -> t.ok
    }
}

@Composable
fun Health.color(): Color {
    val t = LocalTones.current
    return when (this) { Health.OK -> t.ok; Health.WARN, Health.PAUSED -> t.warn; Health.BAD -> t.bad; Health.OFF -> t.textDim }
}

/** A ring with the percentage inside, a label and a detail line under it. */
@Composable
fun RingGauge(label: String, fraction: Float?, detail: String, modifier: Modifier = Modifier, size: Dp = 76.dp) {
    val t = LocalTones.current
    val color = usageColor(fraction)
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(size), contentAlignment = Alignment.Center) {
            Canvas(Modifier.size(size)) {
                val stroke = 7.dp.toPx()
                val inset = stroke / 2
                val arc = Size(this.size.width - stroke, this.size.height - stroke)
                drawArc(t.surfaceHigh, 0f, 360f, false, Offset(inset, inset), arc, style = Stroke(stroke))
                val sweep = 360f * (fraction ?: 0f).coerceIn(0f, 1f)
                // A sliver even at 0-1%, so the ring reads as "measured, nearly empty", not "no data".
                if (fraction != null) drawArc(color, -90f, sweep.coerceAtLeast(4f), false, Offset(inset, inset), arc, style = Stroke(stroke, cap = StrokeCap.Round))
            }
            Text(fraction?.let { pctF(it) } ?: "–", fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.height(10.dp))
        Text(label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Text(detail, style = MaterialTheme.typography.bodySmall, color = t.textDim, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** "CPU ········· 12%" over a thin bar. */
@Composable
fun LabeledBar(label: String, fraction: Float?, modifier: Modifier = Modifier) {
    val t = LocalTones.current
    Column(modifier) {
        Row {
            Text(label, style = MaterialTheme.typography.labelMedium, color = t.textDim, modifier = Modifier.weight(1f))
            Text(fraction?.let { pctF(it) } ?: "–", style = MaterialTheme.typography.labelMedium, color = t.textDim)
        }
        Spacer(Modifier.height(6.dp))
        Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)).background(t.surfaceHigh)) {
            if (fraction != null) Box(Modifier.fillMaxWidth(fraction.coerceIn(0.03f, 1f)).height(4.dp).clip(RoundedCornerShape(2.dp)).background(usageColor(fraction)))
        }
    }
}

@Composable
fun StatusDot(color: Color, modifier: Modifier = Modifier) = Box(modifier.size(9.dp).clip(CircleShape).background(color))

/** One compact line: dot, title (and an optional second line), something short on the right. */
@Composable
fun DotRow(title: String, color: Color, trailing: String? = null, detail: String? = null, onClick: (() -> Unit)? = null) {
    val t = LocalTones.current
    Row(
        Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(horizontal = 18.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusDot(color)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall, color = t.textDim, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (trailing != null) {
            Spacer(Modifier.width(12.dp))
            Text(trailing, style = MaterialTheme.typography.bodySmall, color = t.textDim)
        }
    }
}

/** Section heading with a quiet fact on the right ("1 of 1 online") or a link. */
@Composable
fun DashHeader(text: String, fact: String? = null, link: String? = null, onLink: (() -> Unit)? = null) {
    val t = LocalTones.current
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 24.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        if (fact != null) Text(fact, style = MaterialTheme.typography.bodyMedium, color = t.textDim)
        if (link != null && onLink != null) Text(link, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary, modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onLink).padding(6.dp))
    }
}

/** A small rounded pill: "Cluster", "Standalone", "Offline". */
@Composable
fun Pill(text: String, color: Color = LocalTones.current.textDim) {
    val t = LocalTones.current
    Text(text, style = MaterialTheme.typography.labelLarge, color = color,
        modifier = Modifier.clip(RoundedCornerShape(50)).background(t.surfaceHigh).padding(horizontal = 12.dp, vertical = 6.dp))
}

/** A machine: icon tile, name and status, counts on the right, CPU and memory bars under. */
@Composable
fun MachineCard(
    name: String, status: String, statusColor: Color, icon: ImageVector,
    right1: String?, right1Color: Color, right2: String?,
    cpu: Float?, mem: Float?, onClick: () -> Unit,
) {
    val t = LocalTones.current
    LabCard(Modifier.padding(bottom = 10.dp), onClick = onClick) {
        Column(Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(44.dp).clip(RoundedCornerShape(14.dp)).background(t.surfaceHigh), contentAlignment = Alignment.Center) {
                    Icon(icon, null, tint = t.textDim)
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(status, style = MaterialTheme.typography.bodyMedium, color = statusColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Column(horizontalAlignment = Alignment.End) {
                    right1?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = right1Color) }
                    right2?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = t.textDim) }
                }
            }
            if (cpu != null || mem != null) {
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                    LabeledBar("CPU", cpu, Modifier.weight(1f))
                    LabeledBar("RAM", mem, Modifier.weight(1f))
                }
            }
        }
    }
}

/** "3.4 / 62.4 GiB": both in the total's unit, so they compare at a glance. */
fun usedOfTotal(used: Long, total: Long): String {
    if (total <= 0) return "–"
    val units = listOf("B", "KiB", "MiB", "GiB", "TiB", "PiB")
    var i = 0; var div = 1.0
    while (total / div >= 1024 && i < units.lastIndex) { div *= 1024; i++ }
    fun f(v: Double) = String.format(java.util.Locale.ROOT, if (v >= 100) "%.0f" else "%.1f", v)
    return "${f(used / div)} / ${f(total / div)} ${units[i]}"
}

@Composable
fun Chevron() = Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = LocalTones.current.textDim)

/** One ring in a [SummaryCard]. */
data class Ring(val label: String, val fraction: Float?, val detail: String)

/**
 * The big card at the top of a page: optional title, a line of facts, a pill on the right, and up
 * to three rings. Used for clusters, nodes, guests and SSH hosts so they all read the same way.
 */
@Composable
fun SummaryCard(
    title: String?, subtitle: String, rings: List<Ring>,
    pill: String? = null, pillColor: Color = LocalTones.current.textDim,
    subtitleColor: Color = LocalTones.current.textDim, extra: String? = null, onClick: (() -> Unit)? = null,
) {
    val t = LocalTones.current
    LabCard(onClick = onClick) {
        Column(Modifier.padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    if (title != null) Text(title, fontSize = 24.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(subtitle, color = subtitleColor, style = MaterialTheme.typography.bodyMedium)
                    if (extra != null) Text(extra, color = t.textDim, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (pill != null) { Spacer(Modifier.width(12.dp)); Pill(pill, pillColor) }
            }
            if (rings.isNotEmpty()) {
                Spacer(Modifier.height(22.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    rings.forEach { RingGauge(it.label, it.fraction, it.detail, Modifier.weight(1f)) }
                }
            }
        }
    }
}

/** A tab's title: big, but not shouting. */
@Composable
fun ScreenTitle(text: String) =
    Text(text, fontSize = 32.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 20.dp, bottom = 14.dp))

/** [pct] for a Float: 0.02f is 0.0199999… as a Double, which would truncate to 1%. */
fun pctF(f: Float) = pct(f.toDouble() + 1e-6)
