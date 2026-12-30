package app.absentmotion.editor

import app.absentmotion.model.Keyframe
import app.absentmotion.model.Layer
import app.absentmotion.model.PropRef
import app.absentmotion.model.Scene
import app.absentmotion.model.XmlNode
import app.absentmotion.model.floats
import app.absentmotion.model.formatFloats
import app.absentmotion.model.isKeyframed
import app.absentmotion.model.keyframes
import app.absentmotion.model.valueAt
import app.absentmotion.model.withKeyframes
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

enum class Physics2DMode { ParentFollowThrough, SelfSpring }

enum class Physics2DTarget { Rotation, Position, SquashStretch }

enum class Physics2DPreset(
    val stiffness: Float,
    val damping: Float,
    val strength: Float,
    val delayMs: Int,
) {
    SoftHair(65f, 5.5f, 1.2f, 60),
    BouncyRibbon(120f, 4.0f, 1.6f, 40),
    HeavyCloth(40f, 7.5f, 0.9f, 100),
    SnappyOvershoot(180f, 8.0f, 1.0f, 20),
}

data class Physics2DSettings(
    val mode: Physics2DMode = Physics2DMode.ParentFollowThrough,
    val target: Physics2DTarget = Physics2DTarget.Rotation,
    val stiffness: Float = 65f,
    val damping: Float = 5.5f,
    val strength: Float = 1.2f,
    val delayMs: Int = 60,
)

data class Ik2Solution(
    val upperWorldDeg: Float,
    val lowerLocalDeg: Float,
)

data class Ik2Binding(
    val targetId: Long,
    val upperId: Long,
    val lowerId: Long,
    val endId: Long?,
    val l1: Float,
    val l2: Float,
    val restUpperAngleDeg: Float,
    val restLowerAngleDeg: Float,
    val upperRestRotDeg: Float,
    val lowerRestRotDeg: Float,
    val flipBend: Boolean,
)

object Rig2D {
    private const val BACKUP_TAG = "rig2dBackup"
    private const val RIG_TAG = "rig2d"

    fun solveTwoBoneIk(
        rootX: Float,
        rootY: Float,
        targetX: Float,
        targetY: Float,
        l1Input: Float,
        l2Input: Float,
        flipBend: Boolean = false,
    ): Ik2Solution {
        val l1 = l1Input.toDouble().coerceAtLeast(1.0)
        val l2 = l2Input.toDouble().coerceAtLeast(1.0)
        val dx = (targetX - rootX).toDouble()
        val dy = (targetY - rootY).toDouble()
        val rawDist = hypot(dx, dy)
        val minDist = abs(l1 - l2) + 1e-3
        val maxDist = (l1 + l2) - 1e-3
        val d = rawDist.coerceIn(minDist, maxDist)
        val baseAngle = if (rawDist > 1e-6) atan2(dy, dx) else 0.0
        val cosAlpha = ((l1 * l1 + d * d - l2 * l2) / (2.0 * l1 * d)).coerceIn(-1.0, 1.0)
        val alpha = acos(cosAlpha)
        val cosBeta = ((l1 * l1 + l2 * l2 - d * d) / (2.0 * l1 * l2)).coerceIn(-1.0, 1.0)
        val beta = acos(cosBeta)
        val sign = if (flipBend) -1.0 else 1.0
        val upperRad = baseAngle - sign * alpha
        val lowerLocalRad = sign * (PI - beta)
        return Ik2Solution(
            upperWorldDeg = Math.toDegrees(upperRad).toFloat(),
            lowerLocalDeg = Math.toDegrees(lowerLocalRad).toFloat(),
        )
    }

    private fun unwrapAngle(nextDeg: Float, prevDeg: Float?): Float {
        if (prevDeg == null) return nextDeg
        var delta = (nextDeg - prevDeg) % 360f
        if (delta > 180f) delta -= 360f
        if (delta < -180f) delta += 360f
        return prevDeg + delta
    }

    private fun propRefFor(target: Physics2DTarget): PropRef = when (target) {
        Physics2DTarget.Rotation -> PropRef.Rotation
        Physics2DTarget.Position -> PropRef.Location
        Physics2DTarget.SquashStretch -> PropRef.Scale
    }

    fun hasPhysicsBackup(layer: Layer, target: Physics2DTarget? = null): Boolean {
        val prop = target?.let { propRefFor(it).name }
        return layer.node.children.any { it.name == BACKUP_TAG && (prop == null || it["property"] == prop) }
    }

    private fun Layer.backupNode(ref: PropRef): XmlNode? =
        node.children.firstOrNull { it.name == BACKUP_TAG && it["property"] == ref.name }

    private fun Layer.ensureBackup(ref: PropRef): Layer {
        if (backupNode(ref) != null) return this
        val current = element(ref)
        val backup = XmlNode(
            BACKUP_TAG,
            mapOf("property" to ref.name),
            listOfNotNull(current),
        )
        return copy(node = node.copy(children = node.children + backup))
    }

    fun removePhysics(layer: Layer, target: Physics2DTarget? = null): Layer {
        val targets = if (target != null) listOf(propRefFor(target)) else listOf(PropRef.Rotation, PropRef.Location, PropRef.Scale)
        var out = layer
        for (ref in targets) {
            val backup = out.backupNode(ref) ?: continue
            val restored = backup.children.firstOrNull()
            out = if (restored != null) {
                out.withElement(ref, restored)
            } else {
                val transform = out.node.child("transform")
                if (transform != null) {
                    out.copy(node = out.node.withChild("transform", transform.copy(children = transform.children.filterNot { it.name == ref.name })))
                } else out
            }
            out = out.copy(node = out.node.copy(children = out.node.children.filterNot { it.name == BACKUP_TAG && it["property"] == ref.name }))
        }
        return out
    }

    private fun sampleBaseProperty(layer: Layer, ref: PropRef, defaultValue: FloatArray, t: Float): FloatArray {
        val backup = layer.backupNode(ref)?.children?.firstOrNull()
        val node = backup ?: layer.element(ref)
        return floats(node?.valueAt(t), defaultValue).let { arr ->
            FloatArray(defaultValue.size) { i -> arr.getOrElse(i) { defaultValue[i] } }
        }
    }

    fun applySecondaryPhysics(scene: Scene, layerId: Long, settings: Physics2DSettings): Scene {
        val rawLayer = scene.layer(layerId) ?: return scene
        val ref = propRefFor(settings.target)
        val lengthMs = (rawLayer.endTime - rawLayer.startTime).coerceAtLeast(1)
        val fps = scene.fps.coerceIn(10, 120)
        val sampleFps = if (lengthMs > 5000) minOf(fps, 30) else fps
        val dt = 1.0 / sampleFps
        val frameCount = ((lengthMs.toDouble() * sampleFps) / 1000.0).roundToInt().coerceIn(2, 1800)
        val stiffness = settings.stiffness.toDouble().coerceIn(5.0, 400.0)
        val damping = settings.damping.toDouble().coerceIn(0.5, 60.0)
        val strength = settings.strength.toDouble().coerceIn(0.05, 5.0)
        val delayFrames = ((settings.delayMs.coerceIn(0, 500) / 1000.0) * sampleFps).roundToInt()
        val substeps = 8
        val subDt = dt / substeps

        val layer = rawLayer.ensureBackup(ref)
        val parent = rawLayer.node["parent"]?.toLongOrNull()?.let { scene.layer(it) }

        val keys = ArrayList<Keyframe>(frameCount + 1)

        if (settings.mode == Physics2DMode.ParentFollowThrough && parent != null) {
            // Sample parent world trajectory
            val pX = DoubleArray(frameCount + 1)
            val pY = DoubleArray(frameCount + 1)
            val pRot = DoubleArray(frameCount + 1)
            for (f in 0..frameCount) {
                val ms = rawLayer.startTime + (f * 1000.0 / sampleFps).roundToInt()
                val pl = scene.place(parent, ms)
                pX[f] = pl.x.toDouble()
                pY[f] = pl.y.toDouble()
                pRot[f] = pl.rot.toDouble()
            }
            val invDt2 = 1.0 / (dt * dt)
            val ax = DoubleArray(frameCount + 1)
            val ay = DoubleArray(frameCount + 1)
            val aRot = DoubleArray(frameCount + 1)
            for (f in 1 until frameCount) {
                ax[f] = (pX[f + 1] - 2.0 * pX[f] + pX[f - 1]) * invDt2
                ay[f] = (pY[f + 1] - 2.0 * pY[f] + pY[f - 1]) * invDt2
                aRot[f] = (pRot[f + 1] - 2.0 * pRot[f] + pRot[f - 1]) * invDt2
            }

            // Simulate 2D spring state (x, y, rot)
            var sx = 0.0
            var vx = 0.0
            var sy = 0.0
            var vy = 0.0
            var sr = 0.0
            var vr = 0.0

            for (f in 0..frameCount) {
                val src = (f - delayFrames).coerceIn(0, frameCount)
                val t = (f.toFloat() / frameCount.toFloat()).coerceIn(0f, 1f)
                val parentRad = Math.toRadians(pRot[src])
                // Inertial torque from parent linear acceleration + angular acceleration
                val driveRot = ((-ax[src] * cos(parentRad) - ay[src] * sin(parentRad)) * 0.015 - aRot[src] * 0.12) * strength
                val driveX = (-ax[src] * 0.018) * strength
                val driveY = (-ay[src] * 0.018) * strength

                repeat(substeps) {
                    val fRot = -stiffness * sr - damping * vr + driveRot
                    vr += fRot * subDt
                    sr = (sr + vr * subDt).coerceIn(-120.0, 120.0)

                    val fx = -stiffness * sx - damping * vx + driveX
                    vx += fx * subDt
                    sx = (sx + vx * subDt).coerceIn(-400.0, 400.0)

                    val fy = -stiffness * sy - damping * vy + driveY
                    vy += fy * subDt
                    sy = (sy + vy * subDt).coerceIn(-400.0, 400.0)
                }

                when (settings.target) {
                    Physics2DTarget.Rotation -> {
                        val base = sampleBaseProperty(layer, PropRef.Rotation, floatArrayOf(0f), t)
                        keys += Keyframe(t, formatFloats(floatArrayOf(base[0] + sr.toFloat())))
                    }
                    Physics2DTarget.Position -> {
                        val base = sampleBaseProperty(layer, PropRef.Location, floatArrayOf(0f, 0f, 0f), t)
                        keys += Keyframe(t, formatFloats(floatArrayOf(base[0] + sx.toFloat(), base[1] + sy.toFloat(), base[2])))
                    }
                    Physics2DTarget.SquashStretch -> {
                        val base = sampleBaseProperty(layer, PropRef.Scale, floatArrayOf(1f, 1f), t)
                        val stretch = (hypot(sx, sy) * 0.004).coerceIn(0.0, 0.45)
                        val factorX = (1.0 + stretch).toFloat()
                        val factorY = (1.0 / (1.0 + stretch)).toFloat()
                        keys += Keyframe(t, formatFloats(floatArrayOf(base[0] * factorX, base[1] * factorY)))
                    }
                }
            }
        } else {
            // SelfSpring: critically/under-damped spring tracking layer's own base animation
            val defaults = when (settings.target) {
                Physics2DTarget.Rotation -> floatArrayOf(0f)
                Physics2DTarget.Position -> if (parent != null) floatArrayOf(0f, 0f, 0f) else floatArrayOf(scene.width / 2f, scene.height / 2f, 0f)
                Physics2DTarget.SquashStretch -> floatArrayOf(1f, 1f)
            }
            val dims = defaults.size
            val baseSamples = Array(frameCount + 1) { f ->
                val t = (f.toFloat() / frameCount.toFloat()).coerceIn(0f, 1f)
                sampleBaseProperty(layer, ref, defaults, t)
            }
            val pos = DoubleArray(dims) { baseSamples[0][it].toDouble() }
            val vel = DoubleArray(dims) { 0.0 }

            for (f in 0..frameCount) {
                val src = (f - delayFrames).coerceIn(0, frameCount)
                val t = (f.toFloat() / frameCount.toFloat()).coerceIn(0f, 1f)
                repeat(substeps) {
                    for (c in 0 until dims) {
                        val targetVal = baseSamples[src][c].toDouble()
                        val acc = stiffness * (targetVal - pos[c]) - damping * vel[c]
                        vel[c] += acc * subDt
                        pos[c] += vel[c] * subDt
                    }
                }
                val out = FloatArray(dims) { c ->
                    val b = baseSamples[f][c].toDouble()
                    (b + (pos[c] - b) * strength).toFloat()
                }
                keys += Keyframe(t, formatFloats(out))
            }
        }

        val updatedElement = (layer.element(ref) ?: XmlNode(ref.name)).withKeyframes(keys)
        val updatedLayer = layer.withElement(ref, updatedElement)
        return scene.update(layerId) { updatedLayer }
    }

    fun readIkBinding(layer: Layer): Ik2Binding? {
        val n = layer.node.child(RIG_TAG)?.takeIf { it["type"] == "ik2" } ?: return null
        val upper = n["upper"]?.toLongOrNull() ?: return null
        val lower = n["lower"]?.toLongOrNull() ?: return null
        return Ik2Binding(
            targetId = layer.id,
            upperId = upper,
            lowerId = lower,
            endId = n["end"]?.toLongOrNull(),
            l1 = n["l1"]?.toFloatOrNull() ?: return null,
            l2 = n["l2"]?.toFloatOrNull() ?: return null,
            restUpperAngleDeg = n["restUpperAngle"]?.toFloatOrNull() ?: 0f,
            restLowerAngleDeg = n["restLowerAngle"]?.toFloatOrNull() ?: 0f,
            upperRestRotDeg = n["upperRestRot"]?.toFloatOrNull() ?: 0f,
            lowerRestRotDeg = n["lowerRestRot"]?.toFloatOrNull() ?: 0f,
            flipBend = n["flip"] == "true",
        )
    }

    fun findIkBindingForLayer(scene: Scene, layerId: Long): Ik2Binding? {
        scene.layer(layerId)?.let { readIkBinding(it) }?.let { return it }
        return scene.layers.firstNotNullOfOrNull { l ->
            readIkBinding(l)?.takeIf { it.upperId == layerId || it.lowerId == layerId || it.endId == layerId }
        }
    }

    fun createTwoBoneIkRig(
        scene: Scene,
        upperId: Long,
        lowerId: Long,
        endId: Long?,
        atMs: Int,
        flipBend: Boolean,
        targetLabel: String,
    ): Pair<Scene, Long>? {
        val upper = scene.layer(upperId) ?: return null
        val lower = scene.layer(lowerId) ?: return null
        if (upperId == lowerId || endId == upperId || endId == lowerId) return null

        // Ensure parent-child hierarchy without shifting world positions
        var next = if (lower.node["parent"]?.toLongOrNull() != upperId) {
            scene.update(lowerId) { scene.rebased(it, upperId, atMs) ?: it }
        } else scene
        if (endId != null && next.layer(endId)?.node["parent"]?.toLongOrNull() != lowerId) {
            next = next.update(endId) { next.rebased(it, lowerId, atMs) ?: it }
        }

        val uPlace = next.place(next.layer(upperId)!!, atMs)
        val lPlace = next.place(next.layer(lowerId)!!, atMs)
        val ePlace = endId?.let { next.layer(it)?.let { el -> next.place(el, atMs) } }

        val l1 = hypot((lPlace.x - uPlace.x).toDouble(), (lPlace.y - uPlace.y).toDouble()).toFloat().coerceAtLeast(10f)
        val endX: Float
        val endY: Float
        val l2: Float
        if (ePlace != null) {
            endX = ePlace.x
            endY = ePlace.y
            l2 = hypot((ePlace.x - lPlace.x).toDouble(), (ePlace.y - lPlace.y).toDouble()).toFloat().coerceAtLeast(10f)
        } else {
            val dirAngle = atan2((lPlace.y - uPlace.y).toDouble(), (lPlace.x - uPlace.x).toDouble())
            l2 = l1
            endX = lPlace.x + (cos(dirAngle) * l2).toFloat()
            endY = lPlace.y + (sin(dirAngle) * l2).toFloat()
        }

        val restUpperAngleDeg = Math.toDegrees(atan2((lPlace.y - uPlace.y).toDouble(), (lPlace.x - uPlace.x).toDouble())).toFloat()
        val restLowerAngleDeg = Math.toDegrees(atan2((endY - lPlace.y).toDouble(), (endX - lPlace.x).toDouble())).toFloat()

        val targetId = next.freeLayerId()
        val rigNode = XmlNode(
            RIG_TAG,
            linkedMapOf(
                "type" to "ik2",
                "upper" to "$upperId",
                "lower" to "$lowerId",
                "l1" to formatFloats(floatArrayOf(l1)),
                "l2" to formatFloats(floatArrayOf(l2)),
                "restUpperAngle" to formatFloats(floatArrayOf(restUpperAngleDeg)),
                "restLowerAngle" to formatFloats(floatArrayOf(restLowerAngleDeg)),
                "upperRestRot" to formatFloats(floatArrayOf(uPlace.rot)),
                "lowerRestRot" to formatFloats(floatArrayOf(lPlace.rot)),
                "flip" to flipBend.toString(),
            ).also { if (endId != null) it["end"] = "$endId" },
        )

        val targetStart = minOf(upper.startTime, lower.startTime)
        val targetEnd = maxOf(upper.endTime, lower.endTime)
        val targetNull = Layer(
            XmlNode(
                "nullobj",
                linkedMapOf(
                    "id" to "$targetId",
                    "label" to targetLabel,
                    "startTime" to "$targetStart",
                    "endTime" to "$targetEnd",
                ),
                listOf(
                    XmlNode("transform", children = listOf(XmlNode("location", mapOf("value" to formatFloats(floatArrayOf(endX, endY, 0f)))))),
                    rigNode,
                ),
            ),
        )
        next = next.add(targetNull)
        return next to targetId
    }

    fun solveAndBakeIk(scene: Scene, targetId: Long, flipBendOverride: Boolean? = null): Scene {
        val targetLayer = scene.layer(targetId) ?: return scene
        val rawBinding = readIkBinding(targetLayer) ?: return scene
        val binding = if (flipBendOverride != null) rawBinding.copy(flipBend = flipBendOverride) else rawBinding
        val upper = scene.layer(binding.upperId) ?: return scene
        val lower = scene.layer(binding.lowerId) ?: return scene

        val startMs = maxOf(minOf(upper.startTime, lower.startTime), targetLayer.startTime)
        val endMs = minOf(maxOf(upper.endTime, lower.endTime), targetLayer.endTime).coerceAtLeast(startMs + 1)
        val fps = scene.fps.coerceIn(10, 120)
        val sampleFps = if (endMs - startMs > 5000) minOf(fps, 30) else fps
        val frameCount = (((endMs - startMs).toDouble() * sampleFps) / 1000.0).roundToInt().coerceIn(1, 1800)

        val upperParent = upper.node["parent"]?.toLongOrNull()?.let { scene.layer(it) }
        val upperKeys = ArrayList<Keyframe>(frameCount + 1)
        val lowerKeys = ArrayList<Keyframe>(frameCount + 1)

        // Rest orientation offset between bone vector and sprite rotation
        val upperSpriteOffset = binding.upperRestRotDeg - binding.restUpperAngleDeg
        val lowerSpriteOffset = (binding.lowerRestRotDeg - binding.upperRestRotDeg) - (binding.restLowerAngleDeg - binding.restUpperAngleDeg)

        var prevUpper: Float? = null
        var prevLower: Float? = null
        val upperLen = (upper.endTime - upper.startTime).coerceAtLeast(1).toFloat()
        val lowerLen = (lower.endTime - lower.startTime).coerceAtLeast(1).toFloat()

        for (f in 0..frameCount) {
            val ms = startMs + (f * 1000.0 / sampleFps).roundToInt()
            val uPlace = scene.place(upper, ms)
            val tPlace = scene.place(targetLayer, ms)
            val parentWorldRot = upperParent?.let { scene.place(it, ms).rot } ?: 0f

            val sol = solveTwoBoneIk(uPlace.x, uPlace.y, tPlace.x, tPlace.y, binding.l1, binding.l2, binding.flipBend)
            val desiredUpperWorldRot = sol.upperWorldDeg + upperSpriteOffset
            val localUpperRot = unwrapAngle(desiredUpperWorldRot - parentWorldRot, prevUpper)
            val localLowerRot = unwrapAngle(sol.lowerLocalDeg + lowerSpriteOffset, prevLower)
            prevUpper = localUpperRot
            prevLower = localLowerRot

            val tU = ((ms - upper.startTime) / upperLen).coerceIn(0f, 1f)
            val tL = ((ms - lower.startTime) / lowerLen).coerceIn(0f, 1f)
            upperKeys += Keyframe(tU, formatFloats(floatArrayOf(localUpperRot)))
            lowerKeys += Keyframe(tL, formatFloats(floatArrayOf(localLowerRot)))
        }

        var out = scene
        if (flipBendOverride != null) {
            out = out.update(targetId) { l ->
                val updatedRig = l.node.child(RIG_TAG)?.with("flip", flipBendOverride.toString())
                if (updatedRig != null) l.copy(node = l.node.withChild(RIG_TAG, updatedRig)) else l
            }
        }
        out = out.update(binding.upperId) { l ->
            val elem = (l.element(PropRef.Rotation) ?: XmlNode("rotation")).withKeyframes(upperKeys)
            l.withElement(PropRef.Rotation, elem)
        }
        out = out.update(binding.lowerId) { l ->
            val elem = (l.element(PropRef.Rotation) ?: XmlNode("rotation")).withKeyframes(lowerKeys)
            l.withElement(PropRef.Rotation, elem)
        }
        return out
    }

    fun applyAimConstraint(scene: Scene, layerId: Long, targetId: Long, angleOffsetDeg: Float = 0f): Scene {
        if (layerId == targetId) return scene
        val layer = scene.layer(layerId) ?: return scene
        val target = scene.layer(targetId) ?: return scene
        val lengthMs = (layer.endTime - layer.startTime).coerceAtLeast(1)
        val fps = scene.fps.coerceIn(10, 120)
        val sampleFps = if (lengthMs > 5000) minOf(fps, 30) else fps
        val frameCount = ((lengthMs.toDouble() * sampleFps) / 1000.0).roundToInt().coerceIn(1, 1800)
        val parent = layer.node["parent"]?.toLongOrNull()?.let { scene.layer(it) }

        val keys = ArrayList<Keyframe>(frameCount + 1)
        var prevRot: Float? = null
        for (f in 0..frameCount) {
            val ms = layer.startTime + (f * 1000.0 / sampleFps).roundToInt()
            val lp = scene.place(layer, ms)
            val tp = scene.place(target, ms)
            val parentRot = parent?.let { scene.place(it, ms).rot } ?: 0f
            val aimDeg = Math.toDegrees(atan2((tp.y - lp.y).toDouble(), (tp.x - lp.x).toDouble())).toFloat() + angleOffsetDeg
            val localRot = unwrapAngle(aimDeg - parentRot, prevRot)
            prevRot = localRot
            val t = (f.toFloat() / frameCount.toFloat()).coerceIn(0f, 1f)
            keys += Keyframe(t, formatFloats(floatArrayOf(localRot)))
        }
        val backed = layer.ensureBackup(PropRef.Rotation)
        val elem = (backed.element(PropRef.Rotation) ?: XmlNode("rotation")).withKeyframes(keys)
        return scene.update(layerId) { backed.withElement(PropRef.Rotation, elem) }
    }
}
