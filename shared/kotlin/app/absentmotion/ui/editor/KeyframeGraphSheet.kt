package app.absentmotion.ui.editor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import app.absentmotion.R
import app.absentmotion.editor.EditorState
import app.absentmotion.editor.GraphKeyframe
import app.absentmotion.editor.GraphMode
import app.absentmotion.editor.KeyframeGraph
import app.absentmotion.library.CustomCurveStore
import app.absentmotion.model.Easing
import app.absentmotion.model.Layer
import app.absentmotion.model.shownName
import app.absentmotion.platform.sheetDialogProperties
import app.absentmotion.ui.adaptive.deskLayout
import app.absentmotion.ui.editor.panels.RampChip
import app.absentmotion.ui.theme.Am
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val GRAPH_DRAG_KEY = "keyframe-graph-drag"

private sealed interface DragKind {
    data class KeyframeDot(val keyIndex: Int) : DragKind
    data class ValueHandle(val segment: Int, val first: Boolean) : DragKind
    data class SpeedHandle(val segment: Int, val outgoing: Boolean) : DragKind
    data object Scrub : DragKind
}

@Composable
internal fun KeyframeGraphSheet(state: EditorState, layer: Layer, onClose: () -> Unit) {
    val tracks = remember(layer.node) { KeyframeGraph.tracksOf(layer) }
    var trackIndex by remember(layer.id) {
        val preferred = state.keyTarget?.ref?.let { ref -> tracks.indexOfFirst { it.ref == ref } } ?: -1
        mutableIntStateOf(if (preferred >= 0) preferred else 0)
    }
    if (tracks.isNotEmpty() && trackIndex !in tracks.indices) trackIndex = 0

    var mode by remember(layer.id) { mutableStateOf(GraphMode.Value) }
    var curveLibraryOpen by remember { mutableStateOf(false) }

    val activeTrack = tracks.getOrNull(trackIndex)
    val dur = remember(layer.startTime, layer.endTime) { KeyframeGraph.durationSec(layer) }
    val keys = remember(layer.node, activeTrack) {
        if (activeTrack == null) emptyList() else KeyframeGraph.extractKeyframes(layer, activeTrack.ref, activeTrack.component)
    }
    val playheadT = remember(state.sampleMs, layer.startTime, layer.endTime) {
        ((state.sampleMs - layer.startTime).toFloat() / (layer.endTime - layer.startTime).coerceAtLeast(1)).coerceIn(0f, 1f)
    }
    val segCount = (keys.size - 1).coerceAtLeast(0)
    var selectedSegment by remember(layer.id, activeTrack?.ref, activeTrack?.component) {
        val initial = if (segCount <= 0) 0 else {
            (0 until segCount).indexOfFirst { playheadT >= keys[it].t && playheadT <= keys[it + 1].t }.takeIf { it >= 0 } ?: 0
        }
        mutableIntStateOf(initial)
    }
    if (segCount > 0 && selectedSegment !in 0 until segCount) selectedSegment = segCount - 1
    var selectedKey by remember(layer.id, activeTrack?.ref, activeTrack?.component) { mutableIntStateOf(0) }
    if (keys.isNotEmpty() && selectedKey !in keys.indices) selectedKey = keys.lastIndex

    val currentSegmentEasing = if (segCount > 0) keys[selectedSegment + 1].easing else Easing.Linear

    fun applyEasingToSelected(easing: Easing, dragKey: Any? = null) {
        val track = activeTrack ?: return
        if (segCount <= 0) return
        val seg = selectedSegment
        state.edit(dragKey) { s ->
            s.update(layer.id) { cur -> KeyframeGraph.updateSegmentEasing(cur, track.ref, seg, easing) }
        }
    }

    fun applyEasingToAll(easing: Easing) {
        val track = activeTrack ?: return
        state.edit { s ->
            s.update(layer.id) { cur -> KeyframeGraph.applyEasingToAllSegments(cur, track.ref, easing) }
        }
    }

    Dialog(onClose, sheetDialogProperties()) {
        PhoneScreen(onDismiss = onClose) {
            Column(
                Modifier.fillMaxSize().background(Am.Panel).systemBarsPadding().padding(16.dp),
            ) {
                // Header row
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.graph_editor_title), color = Am.OnDark, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                        Text(layer.shownName(), color = Am.OnDarkDim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    // Mode toggle
                    Row(
                        Modifier.height(32.dp).clip(RoundedCornerShape(8.dp)).background(Am.Field).padding(2.dp),
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        ModePill(stringResource(R.string.graph_mode_value), mode == GraphMode.Value) { mode = GraphMode.Value }
                        ModePill(stringResource(R.string.graph_mode_speed), mode == GraphMode.Speed) { mode = GraphMode.Speed }
                    }
                    if (activeTrack != null) {
                        Box(
                            Modifier.height(32.dp).clip(RoundedCornerShape(8.dp)).background(Am.Button)
                                .clickable { curveLibraryOpen = true }.padding(horizontal = 10.dp),
                            Alignment.Center,
                        ) {
                            Text(stringResource(R.string.curve_library_short), color = Am.Gold, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        }
                    }
                    Box(
                        Modifier.size(32.dp).clip(RoundedCornerShape(6.dp)).clickable(onClick = onClose),
                        Alignment.Center,
                    ) {
                        Icon(ChromeIcons.Close, stringResource(R.string.action_close), Modifier.size(18.dp), tint = Am.OnDarkDim)
                    }
                }

                if (tracks.isEmpty() || activeTrack == null || keys.size < 2) {
                    Box(Modifier.weight(1f).fillMaxWidth(), Alignment.Center) {
                        Text(
                            stringResource(R.string.graph_no_keyframes),
                            color = Am.OnDarkDim, fontSize = 14.sp, lineHeight = 20.sp,
                            modifier = Modifier.padding(horizontal = 24.dp),
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        Action(stringResource(R.string.action_close), Modifier.width(120.dp), primary = true, onClick = onClose)
                    }
                    return@Column
                }

                // Track selector strip
                Row(
                    Modifier.fillMaxWidth().padding(top = 10.dp).height(32.dp).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    tracks.forEachIndexed { idx, track ->
                        RampChip("${track.label} (${track.keyCount})", true, idx == trackIndex) { trackIndex = idx }
                    }
                }

                // Interactive Graph Canvas
                val segmentCurves = remember(keys) {
                    if (keys.size < 2) emptyList()
                    else (0 until keys.lastIndex).map { seg -> KeyframeGraph.sampleValueCurve(listOf(keys[seg], keys[seg + 1]), 48) }
                }
                val curve = remember(segmentCurves) { segmentCurves.flatten() }
                val speedSegments = remember(keys, dur) { KeyframeGraph.sampleSpeedCurve(keys, dur, 48) }
                val activeSpeedHandles = remember(keys, selectedSegment, dur) {
                    KeyframeGraph.speedHandlesOf(keys[selectedSegment], keys[selectedSegment + 1], dur)
                }
                val peakSpeed = remember(speedSegments, selectedSegment) {
                    speedSegments.getOrNull(selectedSegment)?.maxOfOrNull { it.y } ?: 0f
                }

                var frozenValueBounds by remember { mutableStateOf<Pair<Float, Float>?>(null) }
                var frozenSpeedMax by remember { mutableStateOf<Float?>(null) }

                val computedValueBounds = remember(keys, curve, selectedSegment) {
                    val (lo0, hi0) = KeyframeGraph.valueBounds(keys, curve)
                    val a = keys[selectedSegment]
                    val b = keys[selectedSegment + 1]
                    if (b.easing.type == "cubicBezier" && b.easing.p.size >= 4) {
                        val dv = b.value - a.value
                        val h1 = a.value + dv * b.easing.p[1]
                        val h2 = a.value + dv * b.easing.p[3]
                        val lo = min(lo0, min(h1, h2) - abs(dv) * 0.1f)
                        val hi = max(hi0, max(h1, h2) + abs(dv) * 0.1f)
                        lo to hi
                    } else lo0 to hi0
                }
                val valueBounds = frozenValueBounds ?: computedValueBounds

                val computedSpeedMax = remember(speedSegments, activeSpeedHandles) {
                    val maxCurve = speedSegments.flatten().maxOfOrNull { it.y } ?: 0f
                    val maxHandle = max(activeSpeedHandles.outSpeed, activeSpeedHandles.inSpeed)
                    max(max(maxCurve, maxHandle), 1f) * 1.18f
                }
                val speedMax = frozenSpeedMax ?: computedSpeedMax

                val liveMode by rememberUpdatedState(mode)
                val liveKeys by rememberUpdatedState(keys)
                val liveSelectedSeg by rememberUpdatedState(selectedSegment)
                val liveValueBounds by rememberUpdatedState(valueBounds)
                val liveSpeedMax by rememberUpdatedState(speedMax)
                val liveDur by rememberUpdatedState(dur)
                val liveTrack by rememberUpdatedState(activeTrack)
                val liveLayer by rememberUpdatedState(layer)

                val textMeasurer = rememberTextMeasurer()
                val labelStyle = remember { TextStyle(color = Color(0xFF9EA5B5), fontSize = 10.sp, fontFamily = FontFamily.Monospace) }

                val canvasShape = RoundedCornerShape(10.dp)
                Box(
                    Modifier.fillMaxWidth().weight(1f).padding(top = 10.dp)
                        .clip(canvasShape).background(Am.Chosen)
                        .border(1.dp, Am.Line, canvasShape),
                ) {
                    Canvas(
                        Modifier.fillMaxSize().clipToBounds()
                            .pointerInput(layer.id, activeTrack.ref, activeTrack.component) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    val w = size.width.toFloat()
                                    val h = size.height.toFloat()
                                    val padL = 56.dp.toPx()
                                    val padR = 22.dp.toPx()
                                    val padT = 22.dp.toPx()
                                    val padB = 26.dp.toPx()
                                    val plotW = (w - padL - padR).coerceAtLeast(1f)
                                    val plotH = (h - padT - padB).coerceAtLeast(1f)
                                    val hitR = 18.dp.toPx()

                                    fun xOf(t: Float) = padL + t.coerceIn(0f, 1f) * plotW
                                    fun tOf(x: Float) = ((x - padL) / plotW).coerceIn(0f, 1f)

                                    val curKeys = liveKeys
                                    val curSeg = liveSelectedSeg.coerceIn(0, (curKeys.size - 2).coerceAtLeast(0))
                                    val curMode = liveMode

                                    var kind: DragKind = DragKind.Scrub
                                    if (curKeys.size >= 2) {
                                        val a = curKeys[curSeg]
                                        val b = curKeys[curSeg + 1]
                                        if (curMode == GraphMode.Value) {
                                            val (yMin, yMax) = liveValueBounds
                                            fun yOf(v: Float) = padT + plotH - ((v - yMin) / (yMax - yMin).coerceAtLeast(1e-4f)) * plotH
                                            val editableBezier = b.easing.isLinear || b.easing.type == "cubicBezier"
                                            if (editableBezier) {
                                                val bez = KeyframeGraph.bezierParamsOf(b.easing)
                                                val dt = (b.t - a.t).coerceAtLeast(1e-4f)
                                                val dv = b.value - a.value
                                                val p1 = Offset(xOf(a.t + dt * bez[0]), yOf(a.value + dv * bez[1]))
                                                val p2 = Offset(xOf(a.t + dt * bez[2]), yOf(a.value + dv * bez[3]))
                                                val d1 = hypot(down.position.x - p1.x, down.position.y - p1.y)
                                                val d2 = hypot(down.position.x - p2.x, down.position.y - p2.y)
                                                if (d1 <= hitR && d1 <= d2) kind = DragKind.ValueHandle(curSeg, true)
                                                else if (d2 <= hitR) kind = DragKind.ValueHandle(curSeg, false)
                                            }
                                            if (kind is DragKind.Scrub) {
                                                val hitKey = curKeys.indices.minByOrNull { idx ->
                                                    hypot(down.position.x - xOf(curKeys[idx].t), down.position.y - yOf(curKeys[idx].value))
                                                }?.takeIf { idx ->
                                                    hypot(down.position.x - xOf(curKeys[idx].t), down.position.y - yOf(curKeys[idx].value)) <= hitR
                                                }
                                                if (hitKey != null) {
                                                    selectedKey = hitKey
                                                    selectedSegment = min(hitKey, curKeys.lastIndex - 1).coerceAtLeast(0)
                                                    kind = DragKind.KeyframeDot(hitKey)
                                                }
                                            }
                                        } else {
                                            val maxS = liveSpeedMax.coerceAtLeast(1e-3f)
                                            fun yOfS(s: Float) = padT + plotH - (s.coerceAtLeast(0f) / maxS) * plotH
                                            val sh = KeyframeGraph.speedHandlesOf(a, b, liveDur)
                                            val dt = (b.t - a.t).coerceAtLeast(1e-4f)
                                            val outPt = Offset(xOf(a.t + dt * sh.outInfluence), yOfS(sh.outSpeed))
                                            val inPt = Offset(xOf(b.t - dt * sh.inInfluence), yOfS(sh.inSpeed))
                                            val dOut = hypot(down.position.x - outPt.x, down.position.y - outPt.y)
                                            val dIn = hypot(down.position.x - inPt.x, down.position.y - inPt.y)
                                            if (dOut <= hitR && dOut <= dIn) kind = DragKind.SpeedHandle(curSeg, true)
                                            else if (dIn <= hitR) kind = DragKind.SpeedHandle(curSeg, false)
                                        }
                                    }

                                    if (kind is DragKind.Scrub) {
                                        val tappedT = tOf(down.position.x)
                                        val hitSeg = (0 until (curKeys.size - 1)).indexOfFirst { i ->
                                            tappedT >= curKeys[i].t && tappedT <= curKeys[i + 1].t
                                        }
                                        if (hitSeg >= 0) selectedSegment = hitSeg
                                        state.frame = state.scene.frameAt(liveLayer.timeOf(tappedT))
                                    } else {
                                        if (curMode == GraphMode.Value) frozenValueBounds = liveValueBounds
                                        else frozenSpeedMax = liveSpeedMax
                                    }

                                    down.consume()
                                    try {
                                        drag(down.id) { change ->
                                            change.consume()
                                            val ks = liveKeys
                                            val tr = liveTrack
                                            val pos = change.position
                                            when (val k = kind) {
                                                is DragKind.Scrub -> {
                                                    val nt = tOf(pos.x)
                                                    state.frame = state.scene.frameAt(liveLayer.timeOf(nt))
                                                }
                                                is DragKind.KeyframeDot -> {
                                                    val (yMin, yMax) = frozenValueBounds ?: liveValueBounds
                                                    val nt = tOf(pos.x)
                                                    val nv = yMin + ((padT + plotH - pos.y) / plotH) * (yMax - yMin)
                                                    state.edit(GRAPH_DRAG_KEY) { s ->
                                                        s.update(liveLayer.id) { cur ->
                                                            KeyframeGraph.updateKeyframe(cur, tr.ref, tr.component, k.keyIndex, nt, nv)
                                                        }
                                                    }
                                                }
                                                is DragKind.ValueHandle -> {
                                                    if (k.segment + 1 >= ks.size) return@drag
                                                    val (yMin, yMax) = frozenValueBounds ?: liveValueBounds
                                                    val a = ks[k.segment]
                                                    val b = ks[k.segment + 1]
                                                    val dt = (b.t - a.t).coerceAtLeast(1e-4f)
                                                    val dv = b.value - a.value
                                                    val bez = KeyframeGraph.bezierParamsOf(b.easing)
                                                    val u = ((tOf(pos.x) - a.t) / dt).coerceIn(0.01f, 0.99f)
                                                    val vVal = yMin + ((padT + plotH - pos.y) / plotH) * (yMax - yMin)
                                                    val nextEasing = if (k.first) {
                                                        val y1 = if (abs(dv) > 1e-4f) ((vVal - a.value) / dv).coerceIn(-2.0f, 3.0f) else bez[1]
                                                        Easing("cubicBezier", listOf(u, y1, bez[2], bez[3]))
                                                    } else {
                                                        val y2 = if (abs(dv) > 1e-4f) ((vVal - a.value) / dv).coerceIn(-2.0f, 3.0f) else bez[3]
                                                        Easing("cubicBezier", listOf(bez[0], bez[1], u, y2))
                                                    }
                                                    state.edit(GRAPH_DRAG_KEY) { s ->
                                                        s.update(liveLayer.id) { cur ->
                                                            KeyframeGraph.updateSegmentEasing(cur, tr.ref, k.segment, nextEasing)
                                                        }
                                                    }
                                                }
                                                is DragKind.SpeedHandle -> {
                                                    if (k.segment + 1 >= ks.size) return@drag
                                                    val maxS = (frozenSpeedMax ?: liveSpeedMax).coerceAtLeast(1e-3f)
                                                    val a = ks[k.segment]
                                                    val b = ks[k.segment + 1]
                                                    val dt = (b.t - a.t).coerceAtLeast(1e-4f)
                                                    val sh = KeyframeGraph.speedHandlesOf(a, b, liveDur)
                                                    val speedVal = (((padT + plotH - pos.y) / plotH).coerceAtLeast(0f) * maxS)
                                                        .coerceIn(0f, max(sh.avgSpeed * 3.5f, 1f))
                                                    val tPos = tOf(pos.x)
                                                    val nextEasing = if (k.outgoing) {
                                                        val inf = ((tPos - a.t) / dt).coerceIn(0.02f, 0.98f)
                                                        KeyframeGraph.easingFromSpeedHandles(inf, speedVal, sh.inInfluence, sh.inSpeed, sh.avgSpeed)
                                                    } else {
                                                        val inf = ((b.t - tPos) / dt).coerceIn(0.02f, 0.98f)
                                                        KeyframeGraph.easingFromSpeedHandles(sh.outInfluence, sh.outSpeed, inf, speedVal, sh.avgSpeed)
                                                    }
                                                    state.edit(GRAPH_DRAG_KEY) { s ->
                                                        s.update(liveLayer.id) { cur ->
                                                            KeyframeGraph.updateSegmentEasing(cur, tr.ref, k.segment, nextEasing)
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    } finally {
                                        frozenValueBounds = null
                                        frozenSpeedMax = null
                                        state.endGesture()
                                    }
                                }
                            },
                    ) {
                        val padL = 56.dp.toPx()
                        val padR = 22.dp.toPx()
                        val padT = 22.dp.toPx()
                        val padB = 26.dp.toPx()
                        val plotW = (size.width - padL - padR).coerceAtLeast(1f)
                        val plotH = (size.height - padT - padB).coerceAtLeast(1f)
                        val plotR = padL + plotW
                        val plotB = padT + plotH

                        fun xOf(t: Float) = padL + t.coerceIn(0f, 1f) * plotW

                        // Horizontal grid + Y labels
                        val gridColor = Am.OnDark.copy(alpha = 0.09f)
                        val rows = 4
                        for (i in 0..rows) {
                            val frac = i / rows.toFloat()
                            val y = plotB - frac * plotH
                            drawLine(gridColor, Offset(padL, y), Offset(plotR, y), 1.dp.toPx())
                            val labelVal = if (mode == GraphMode.Value) {
                                valueBounds.first + frac * (valueBounds.second - valueBounds.first)
                            } else {
                                frac * speedMax
                            }
                            val text = formatAxisNumber(labelVal, if (mode == GraphMode.Value) valueBounds.second - valueBounds.first else speedMax)
                            val measured = textMeasurer.measure(text, labelStyle)
                            drawText(
                                measured,
                                topLeft = Offset((padL - measured.size.width - 6.dp.toPx()).coerceAtLeast(2f), y - measured.size.height / 2f),
                            )
                        }

                        // Vertical time grid + X labels
                        val cols = 4
                        for (i in 0..cols) {
                            val frac = i / cols.toFloat()
                            val x = xOf(frac)
                            drawLine(gridColor, Offset(x, padT), Offset(x, plotB), 1.dp.toPx())
                            val secText = String.format(Locale.US, "%.2fs", frac * dur)
                            val measured = textMeasurer.measure(secText, labelStyle)
                            drawText(
                                measured,
                                topLeft = Offset((x - measured.size.width / 2f).coerceIn(padL, size.width - measured.size.width - 2f), plotB + 6.dp.toPx()),
                            )
                        }

                        // Selected segment highlight background
                        if (selectedSegment + 1 < keys.size) {
                            val segL = xOf(keys[selectedSegment].t)
                            val segR = xOf(keys[selectedSegment + 1].t)
                            drawRect(Am.Accent.copy(alpha = 0.08f), Offset(segL, padT), Size((segR - segL).coerceAtLeast(1f), plotH))
                        }

                        // Playhead dashed vertical line
                        val px = xOf(playheadT)
                        drawLine(
                            Am.OnDark.copy(alpha = 0.55f),
                            Offset(px, padT),
                            Offset(px, plotB),
                            1.5.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx())),
                        )

                        if (mode == GraphMode.Value) {
                            val (yMin, yMax) = valueBounds
                            fun yOf(v: Float) = plotB - ((v - yMin) / (yMax - yMin).coerceAtLeast(1e-4f)) * plotH

                            // Draw each segment individually so selected segment shines in Am.Accent
                            segmentCurves.forEachIndexed { seg, pts ->
                                if (pts.size >= 2) {
                                    val path = Path()
                                    pts.forEachIndexed { idx, p ->
                                        val ox = xOf(p.t)
                                        val oy = yOf(p.y)
                                        if (idx == 0) path.moveTo(ox, oy) else path.lineTo(ox, oy)
                                    }
                                    val isSel = seg == selectedSegment
                                    drawPath(
                                        path,
                                        color = if (isSel) Am.Accent else Am.Cool.copy(alpha = 0.78f),
                                        style = Stroke(if (isSel) 3.dp.toPx() else 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                                    )
                                }
                            }

                            // Selected segment Bezier tangent handles
                            val a = keys[selectedSegment]
                            val b = keys[selectedSegment + 1]
                            if (b.easing.isLinear || b.easing.type == "cubicBezier") {
                                val bez = KeyframeGraph.bezierParamsOf(b.easing)
                                val dt = (b.t - a.t).coerceAtLeast(1e-4f)
                                val dv = b.value - a.value
                                val aPt = Offset(xOf(a.t), yOf(a.value))
                                val bPt = Offset(xOf(b.t), yOf(b.value))
                                val p1 = Offset(xOf(a.t + dt * bez[0]), yOf(a.value + dv * bez[1]))
                                val p2 = Offset(xOf(a.t + dt * bez[2]), yOf(a.value + dv * bez[3]))
                                drawLine(Am.Gold, aPt, p1, 2.dp.toPx(), StrokeCap.Round)
                                drawLine(Am.Gold, bPt, p2, 2.dp.toPx(), StrokeCap.Round)
                                for (hp in listOf(p1, p2)) {
                                    drawCircle(Am.Panel, 8.dp.toPx(), hp)
                                    drawCircle(Am.Gold, 6.5.dp.toPx(), hp)
                                }
                            }

                            // All keyframe dots
                            keys.forEachIndexed { idx, kf ->
                                val pt = Offset(xOf(kf.t), yOf(kf.value))
                                val sel = idx == selectedKey
                                if (sel) drawCircle(Am.Accent.copy(alpha = 0.35f), 11.dp.toPx(), pt)
                                drawCircle(Am.Panel, 7.dp.toPx(), pt)
                                drawCircle(if (sel) Am.Accent else Color.White, 5.dp.toPx(), pt)
                            }
                        } else {
                            // Speed Graph mode
                            val maxS = speedMax.coerceAtLeast(1e-3f)
                            fun yOfS(s: Float) = plotB - (s.coerceAtLeast(0f) / maxS) * plotH

                            // Vertical keyframe guides
                            for (kf in keys) {
                                val kx = xOf(kf.t)
                                drawLine(Am.OnDark.copy(alpha = 0.16f), Offset(kx, padT), Offset(kx, plotB), 1.dp.toPx())
                            }

                            // Filled speed mountains + crisp outlines
                            speedSegments.forEachIndexed { seg, pts ->
                                if (pts.size < 2) return@forEachIndexed
                                val isSel = seg == selectedSegment
                                val linePath = Path()
                                val fillPath = Path()
                                pts.forEachIndexed { idx, p ->
                                    val ox = xOf(p.t)
                                    val oy = yOfS(p.y).coerceIn(padT - 8.dp.toPx(), plotB)
                                    if (idx == 0) {
                                        linePath.moveTo(ox, oy)
                                        fillPath.moveTo(ox, plotB)
                                        fillPath.lineTo(ox, oy)
                                    } else {
                                        linePath.lineTo(ox, oy)
                                        fillPath.lineTo(ox, oy)
                                    }
                                }
                                fillPath.lineTo(xOf(pts.last().t), plotB)
                                fillPath.close()
                                drawPath(fillPath, color = if (isSel) Am.Accent.copy(alpha = 0.24f) else Am.Cool.copy(alpha = 0.11f))
                                drawPath(
                                    linePath,
                                    color = if (isSel) Am.Accent else Am.Cool.copy(alpha = 0.8f),
                                    style = Stroke(if (isSel) 3.dp.toPx() else 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                                )
                            }

                            // Keyframe diamonds along baseline
                            for (kf in keys) {
                                val pt = Offset(xOf(kf.t), plotB)
                                drawCircle(Am.Panel, 6.dp.toPx(), pt)
                                drawCircle(Color.White, 4.dp.toPx(), pt)
                            }

                            // Interactive Out & In Speed-Influence handles for selected segment
                            val a = keys[selectedSegment]
                            val b = keys[selectedSegment + 1]
                            val dt = (b.t - a.t).coerceAtLeast(1e-4f)
                            val outY = yOfS(activeSpeedHandles.outSpeed).coerceIn(padT, plotB)
                            val inY = yOfS(activeSpeedHandles.inSpeed).coerceIn(padT, plotB)
                            val outBase = Offset(xOf(a.t), outY)
                            val outKnob = Offset(xOf(a.t + dt * activeSpeedHandles.outInfluence), outY)
                            val inBase = Offset(xOf(b.t), inY)
                            val inKnob = Offset(xOf(b.t - dt * activeSpeedHandles.inInfluence), inY)
                            drawLine(Am.Gold, outBase, outKnob, 2.5.dp.toPx(), StrokeCap.Round)
                            drawLine(Am.Gold, inBase, inKnob, 2.5.dp.toPx(), StrokeCap.Round)
                            for (hp in listOf(outKnob, inKnob)) {
                                drawCircle(Am.Panel, 8.5.dp.toPx(), hp)
                                drawCircle(Am.Gold, 6.5.dp.toPx(), hp)
                            }
                        }
                    }

                    // Top-right badge for non-bezier curves in Value mode
                    if (mode == GraphMode.Value && !currentSegmentEasing.isLinear && currentSegmentEasing.type != "cubicBezier") {
                        Box(
                            Modifier.align(Alignment.TopEnd).padding(8.dp).clip(RoundedCornerShape(6.dp))
                                .background(Am.Panel.copy(alpha = 0.88f)).padding(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            Text(shortEasingSummary(currentSegmentEasing), color = Am.Gold, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                }

                // Segment switcher & live HUD
                Row(
                    Modifier.fillMaxWidth().padding(top = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    NavPill("◀", enabled = selectedSegment > 0) { selectedSegment = (selectedSegment - 1).coerceAtLeast(0) }
                    val segA = keys[selectedSegment]
                    val segB = keys[selectedSegment + 1]
                    val segLabel = stringResource(
                        R.string.graph_segment_label,
                        selectedSegment + 1,
                        segCount,
                        String.format(Locale.US, "%.2f", segA.timeSec),
                        String.format(Locale.US, "%.2f", segB.timeSec),
                    )
                    Text(segLabel, color = Am.OnDark, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    NavPill("▶", enabled = selectedSegment < segCount - 1) { selectedSegment = (selectedSegment + 1).coerceAtMost(segCount - 1) }

                    Spacer(Modifier.weight(1f))

                    val unitSuffix = if (activeTrack.unit.isNotEmpty()) "${activeTrack.unit}/s" else "/s"
                    val hudText = if (mode == GraphMode.Value) {
                        val kf = keys.getOrElse(selectedKey) { segA }
                        "KF #${kf.index + 1}: ${String.format(Locale.US, "%.2fs", kf.timeSec)} · ${formatAxisNumber(kf.value, valueBounds.second - valueBounds.first)}${activeTrack.unit} · ${shortEasingSummary(currentSegmentEasing)}"
                    } else {
                        val outPct = (activeSpeedHandles.outInfluence * 100f).roundToInt()
                        val inPct = (activeSpeedHandles.inInfluence * 100f).roundToInt()
                        "Out $outPct% · In $inPct% · ${stringResource(R.string.graph_peak_speed)} ${formatAxisNumber(peakSpeed, speedMax)}$unitSuffix"
                    }
                    Text(hudText, color = Am.OnDarkDim, fontSize = 11.sp, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }

                // Quick 1-click curve chips
                val quickCurves = remember {
                    listOf("Linear" to Easing.Linear) + CustomCurveStore.builtInPresets.map { it.name to it.parsed() }
                }
                val currentEasingKey = currentSegmentEasing.toString()
                Row(
                    Modifier.fillMaxWidth().padding(top = 8.dp).height(30.dp).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for ((label, presetEasing) in quickCurves) {
                        RampChip(label, true, presetEasing.toString() == currentEasingKey) {
                            applyEasingToSelected(presetEasing)
                        }
                    }
                }

                // Bottom actions
                Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Action(stringResource(R.string.curve_library_title), Modifier.weight(1f)) {
                        curveLibraryOpen = true
                    }
                    Action(stringResource(R.string.graph_apply_all), Modifier.weight(1f)) {
                        applyEasingToAll(currentSegmentEasing)
                    }
                    Action(stringResource(R.string.done), Modifier.weight(0.75f), primary = true, onClick = onClose)
                }
            }
        }
    }

    if (curveLibraryOpen) {
        CurveLibrarySheet(
            currentEasing = currentSegmentEasing,
            onApply = { applyEasingToSelected(it) },
            onApplyAll = { applyEasingToAll(it) },
            onClose = { curveLibraryOpen = false },
        )
    }
}

@Composable
private fun ModePill(label: String, active: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.height(28.dp).clip(RoundedCornerShape(6.dp))
            .background(if (active) Am.Accent else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        Alignment.Center,
    ) {
        Text(label, color = if (active) Am.OnAccent else Am.OnDarkDim, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
private fun NavPill(text: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.size(28.dp).clip(RoundedCornerShape(6.dp))
            .background(if (enabled) Am.Button else Am.Field)
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier),
        Alignment.Center,
    ) {
        Text(text, color = if (enabled) Am.OnDark else Am.OnDarkDim.copy(alpha = 0.35f), fontSize = 11.sp)
    }
}

private fun formatAxisNumber(value: Float, span: Float): String = when {
    !value.isFinite() -> "0"
    abs(span) < 5f -> String.format(Locale.US, "%.2f", value)
    abs(span) < 50f -> String.format(Locale.US, "%.1f", value)
    else -> value.roundToInt().toString()
}
