package app.absentmotion.editor

import app.absentmotion.model.Easing
import app.absentmotion.model.Keyframe
import app.absentmotion.model.Layer
import app.absentmotion.model.PropRef
import app.absentmotion.model.XmlNode
import app.absentmotion.model.effects
import app.absentmotion.model.floats
import app.absentmotion.model.formatFloats
import app.absentmotion.model.keyframes
import app.absentmotion.model.withKeyframes
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

enum class GraphMode { Value, Speed }

data class GraphTrack(
    val ref: PropRef,
    val component: Int,
    val label: String,
    val unit: String,
    val keyCount: Int,
)

data class GraphKeyframe(
    val index: Int,
    val t: Float,
    val timeSec: Float,
    val value: Float,
    val easing: Easing,
)

data class GraphPoint(val t: Float, val y: Float)

data class SegmentSpeedHandles(
    val outInfluence: Float,
    val outSpeed: Float,
    val inInfluence: Float,
    val inSpeed: Float,
    val avgSpeed: Float,
)

object KeyframeGraph {
    fun tracksOf(layer: Layer): List<GraphTrack> {
        val out = ArrayList<GraphTrack>()
        fun addTransform(ref: PropRef, names: List<String>, unit: String) {
            val kfs = layer.element(ref)?.keyframes.orEmpty()
            if (kfs.size < 2) return
            for (c in names.indices) {
                out += GraphTrack(ref, c, names[c], unit, kfs.size)
            }
        }
        addTransform(PropRef.Location, listOf("Pos X", "Pos Y", "Pos Z"), "px")
        addTransform(PropRef.Rotation, listOf("Rotation"), "°")
        addTransform(PropRef.Scale, listOf("Scale X", "Scale Y"), "x")
        addTransform(PropRef.Opacity, listOf("Opacity"), "")
        addTransform(PropRef.Pivot, listOf("Pivot X", "Pivot Y"), "px")
        addTransform(PropRef.Skew, listOf("Skew X", "Skew Y"), "°")
        addTransform(PropRef.Tilt, listOf("Tilt X", "Tilt Y"), "°")

        layer.effects.forEachIndexed { fxIdx, fx ->
            fx.children.filter { it.name == "property" }.forEach { prop ->
                val name = prop["name"] ?: return@forEach
                val type = prop["type"] ?: "float"
                if (type in setOf("color", "bool", "string")) return@forEach
                val kfs = prop.keyframes
                if (kfs.size < 2) return@forEach
                val ref = PropRef.effect(fxIdx, name)
                val dims = when (type) {
                    "vec2" -> listOf("$name X", "$name Y")
                    "vec3" -> listOf("$name X", "$name Y", "$name Z")
                    else -> listOf(name)
                }
                for (c in dims.indices) {
                    out += GraphTrack(ref, c, "FX${fxIdx + 1} · ${dims[c]}", "", kfs.size)
                }
            }
        }
        return out
    }

    fun durationSec(layer: Layer): Float = ((layer.endTime - layer.startTime).coerceAtLeast(1)) / 1000f

    fun extractKeyframes(layer: Layer, ref: PropRef, component: Int): List<GraphKeyframe> {
        val kfs = layer.element(ref)?.keyframes.orEmpty()
        if (kfs.isEmpty()) return emptyList()
        val dur = durationSec(layer)
        return kfs.mapIndexed { idx, kf ->
            val arr = floats(kf.v, FloatArray(component + 1))
            val v = arr.getOrElse(component) { 0f }
            val easing = if (idx == 0) Easing.Linear else Easing.parse(kf.e)
            GraphKeyframe(idx, kf.t, kf.t * dur, v, easing)
        }
    }

    fun sampleValueCurve(keys: List<GraphKeyframe>, samplesPerSegment: Int = 48): List<GraphPoint> {
        if (keys.isEmpty()) return emptyList()
        if (keys.size == 1) return listOf(GraphPoint(keys[0].t, keys[0].value))
        val out = ArrayList<GraphPoint>((keys.size - 1) * samplesPerSegment + 1)
        for (seg in 0 until keys.lastIndex) {
            val a = keys[seg]
            val b = keys[seg + 1]
            val steps = samplesPerSegment.coerceAtLeast(8)
            val startStep = if (seg == 0) 0 else 1
            for (s in startStep..steps) {
                val u = s.toFloat() / steps.toFloat()
                val f = b.easing.at(u)
                val t = a.t + (b.t - a.t) * u
                val v = a.value + (b.value - a.value) * f
                out += GraphPoint(t, if (v.isFinite()) v else a.value)
            }
        }
        return out
    }

    fun easingDerivative(easing: Easing, u: Float): Float {
        if (easing.isLinear) return 1f
        val eps = 0.0025f
        val clamped = u.coerceIn(0f, 1f)
        val slope = when {
            clamped <= eps -> (easing.at(clamped + eps) - easing.at(clamped)) / eps
            clamped >= 1f - eps -> (easing.at(clamped) - easing.at(clamped - eps)) / eps
            else -> (easing.at(clamped + eps) - easing.at(clamped - eps)) / (2f * eps)
        }
        return if (slope.isFinite()) slope else 1f
    }

    fun sampleSpeedCurve(keys: List<GraphKeyframe>, durationSec: Float, samplesPerSegment: Int = 48): List<List<GraphPoint>> {
        if (keys.size < 2) return emptyList()
        val dur = durationSec.coerceAtLeast(1e-3f)
        val segments = ArrayList<List<GraphPoint>>(keys.size - 1)
        for (seg in 0 until keys.lastIndex) {
            val a = keys[seg]
            val b = keys[seg + 1]
            val dtSec = ((b.t - a.t) * dur).coerceAtLeast(1e-4f)
            val avgSpeed = abs((b.value - a.value) / dtSec)
            val steps = samplesPerSegment.coerceAtLeast(8)
            val pts = ArrayList<GraphPoint>(steps + 1)
            for (s in 0..steps) {
                val u = s.toFloat() / steps.toFloat()
                val t = a.t + (b.t - a.t) * u
                val speed = abs(easingDerivative(b.easing, u)) * avgSpeed
                pts += GraphPoint(t, if (speed.isFinite()) speed else avgSpeed)
            }
            segments += pts
        }
        return segments
    }

    fun bezierParamsOf(easing: Easing): FloatArray = when {
        easing.type == "cubicBezier" && easing.p.size >= 4 -> floatArrayOf(easing.p[0], easing.p[1], easing.p[2], easing.p[3])
        else -> floatArrayOf(0.33f, 0.33f, 0.67f, 0.67f)
    }

    fun speedHandlesOf(a: GraphKeyframe, b: GraphKeyframe, durationSec: Float): SegmentSpeedHandles {
        val dtSec = ((b.t - a.t) * durationSec.coerceAtLeast(1e-3f)).coerceAtLeast(1e-4f)
        val avgSpeed = abs((b.value - a.value) / dtSec)
        val bez = if (b.easing.type == "cubicBezier" && b.easing.p.size >= 4) {
            floatArrayOf(b.easing.p[0], b.easing.p[1], b.easing.p[2], b.easing.p[3])
        } else if (b.easing.isLinear) {
            floatArrayOf(0.33f, 0.33f, 0.67f, 0.67f)
        } else {
            floatArrayOf(0.4f, 0f, 0.6f, 1f)
        }
        val outInf = bez[0].coerceIn(0.02f, 0.98f)
        val inInf = (1f - bez[2]).coerceIn(0.02f, 0.98f)
        val outSlope = (bez[1] / outInf).coerceIn(0f, 4f)
        val inSlope = ((1f - bez[3]) / inInf).coerceIn(0f, 4f)
        return SegmentSpeedHandles(
            outInfluence = outInf,
            outSpeed = outSlope * avgSpeed,
            inInfluence = inInf,
            inSpeed = inSlope * avgSpeed,
            avgSpeed = avgSpeed,
        )
    }

    fun easingFromSpeedHandles(
        outInfluence: Float,
        outSpeed: Float,
        inInfluence: Float,
        inSpeed: Float,
        avgSpeed: Float,
    ): Easing {
        val x1 = outInfluence.coerceIn(0.02f, 0.98f)
        val x2 = (1f - inInfluence.coerceIn(0.02f, 0.98f)).coerceIn(0.02f, 0.98f)
        val safeAvg = max(avgSpeed, 1e-4f)
        val y1 = ((outSpeed.coerceAtLeast(0f) / safeAvg) * x1).coerceIn(0f, 2.5f)
        val y2 = (1f - (inSpeed.coerceAtLeast(0f) / safeAvg) * (1f - x2)).coerceIn(-1.5f, 1f)
        return Easing("cubicBezier", listOf(x1, y1, x2, y2))
    }

    fun valueBounds(keys: List<GraphKeyframe>, curve: List<GraphPoint>): Pair<Float, Float> {
        var lo = Float.POSITIVE_INFINITY
        var hi = Float.NEGATIVE_INFINITY
        for (k in keys) { lo = min(lo, k.value); hi = max(hi, k.value) }
        for (p in curve) { lo = min(lo, p.y); hi = max(hi, p.y) }
        if (!lo.isFinite() || !hi.isFinite()) return 0f to 1f
        val span = (hi - lo).let { if (it < 1e-3f) max(abs(lo) * 0.25f, 10f) else it }
        val pad = span * 0.16f
        return (lo - pad) to (hi + pad)
    }

    fun updateKeyframe(
        layer: Layer,
        ref: PropRef,
        component: Int,
        keyIndex: Int,
        newT: Float,
        newValue: Float,
    ): Layer {
        val elem = layer.element(ref) ?: return layer
        val kfs = elem.keyframes
        if (keyIndex !in kfs.indices) return layer
        val minT = if (keyIndex > 0) kfs[keyIndex - 1].t + 0.002f else 0f
        val maxT = if (keyIndex < kfs.lastIndex) kfs[keyIndex + 1].t - 0.002f else 1f
        val clampedT = newT.coerceIn(minT, max(minT, maxT))
        val target = kfs[keyIndex]
        val existingVec = floats(target.v, FloatArray(component + 1))
        val outVec = FloatArray(max(existingVec.size, component + 1)) { i -> existingVec.getOrElse(i) { 0f } }
        outVec[component] = if (ref == PropRef.Opacity) newValue.coerceIn(0f, 1f) else newValue
        val updated = kfs.toMutableList()
        updated[keyIndex] = target.copy(t = clampedT, v = formatFloats(outVec))
        return layer.withElement(ref, elem.withKeyframes(updated))
    }

    fun updateSegmentEasing(layer: Layer, ref: PropRef, segmentIndex: Int, easing: Easing): Layer {
        val elem = layer.element(ref) ?: return layer
        val kfs = elem.keyframes
        val targetIdx = segmentIndex + 1
        if (targetIdx !in 1..kfs.lastIndex) return layer
        val updated = kfs.toMutableList()
        updated[targetIdx] = updated[targetIdx].copy(e = if (easing.isLinear) null else easing.toString())
        return layer.withElement(ref, elem.withKeyframes(updated))
    }

    fun applyEasingToAllSegments(layer: Layer, ref: PropRef, easing: Easing): Layer {
        val elem = layer.element(ref) ?: return layer
        val kfs = elem.keyframes
        if (kfs.size < 2) return layer
        val eStr = if (easing.isLinear) null else easing.toString()
        val updated = kfs.mapIndexed { idx, kf -> if (idx == 0) kf else kf.copy(e = eStr) }
        return layer.withElement(ref, elem.withKeyframes(updated))
    }
}
