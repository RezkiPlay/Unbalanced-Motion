package app.absentmotion.editor

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.absentmotion.globalState
import app.absentmotion.model.KeyScope
import app.absentmotion.model.Keyframe
import app.absentmotion.model.Layer
import app.absentmotion.model.PropRef
import app.absentmotion.model.Scene
import app.absentmotion.model.cropIndex
import app.absentmotion.model.onCropKeyframe
import app.absentmotion.model.XmlNode
import app.absentmotion.model.effects
import app.absentmotion.model.keyframes
import app.absentmotion.model.withKeyframes
import app.absentmotion.model.withKeyframesRemoved

object KeyframeSelect {
    var layerId by globalState { mutableStateOf<Long?>(null) }
    var scope by globalState { mutableStateOf<KeyScope?>(null) }
    var frames by globalState { mutableStateOf<Set<Int>>(emptySet()) }
    val active: Boolean get() = layerId != null && frames.isNotEmpty()

    fun clear() {
        layerId = null
        scope = null
        frames = emptySet()
    }
}

class CopiedKey(val path: List<Int>, val names: List<String>, val key: Keyframe, val leaf: XmlNode? = null, val dt: Float = 0f)

private val XmlNode.tag: String get() = listOfNotNull(name, this["name"], this["id"]).joinToString(":")

internal fun Layer.keysAtPlayhead(scope: KeyScope?): List<CopiedKey> {
    val only = scope?.let { s -> s.ref?.let(::element) ?: effects.getOrNull(s.effectIndex) ?: return emptyList() }
    val out = mutableListOf<CopiedKey>()
    fun walk(n: XmlNode, path: List<Int>, names: List<String>, inside: Boolean) {
        if (n.name == "speedMap" || n.name == "scene") return
        val here = inside || n === only
        if (here) n.keyframes.firstOrNull { it.t in snap }?.let { out += CopiedKey(path, names, it, XmlNode(n.name, n.attrs.filterKeys { k -> k == "name" || k == "type" || k == "id" })) }
        n.children.forEachIndexed { i, child -> if (child.name != "kf") walk(child, path + i, names + child.tag, here) }
    }
    walk(node, emptyList(), emptyList(), only == null)
    return out
}

internal fun Layer.keysAtFrames(frames: Set<Int>, scene: Scene, scope: KeyScope?): List<CopiedKey> {
    if (frames.isEmpty()) return emptyList()
    val only = scope?.let { s -> s.ref?.let(::element) ?: effects.getOrNull(s.effectIndex) ?: return emptyList() }
    val raw = mutableListOf<CopiedKey>()
    fun walk(n: XmlNode, path: List<Int>, names: List<String>, inside: Boolean) {
        if (n.name == "speedMap" || n.name == "scene") return
        val here = inside || n === only
        if (here) {
            val leaf = XmlNode(n.name, n.attrs.filterKeys { k -> k == "name" || k == "type" || k == "id" })
            n.keyframes.filter { scene.frameAt(timeOf(it.t)) in frames }.forEach { kf ->
                raw += CopiedKey(path, names, kf, leaf, kf.t)
            }
        }
        n.children.forEachIndexed { i, child -> if (child.name != "kf") walk(child, path + i, names + child.tag, here) }
    }
    walk(node, emptyList(), emptyList(), only == null)
    if (raw.isEmpty()) return emptyList()
    val origin = raw.minOf { it.dt }
    return raw.map { CopiedKey(it.path, it.names, it.key, it.leaf, it.dt - origin) }
}

internal fun Layer.withKeysPasted(keys: List<CopiedKey>): Layer {
    if (t < 0f || t > 1f) return this
    val halfSnap = ((snap.endInclusive - snap.start) / 2f).coerceAtLeast(0f)
    fun XmlNode.pasted(key: CopiedKey, depth: Int): XmlNode? {
        if (depth == key.path.size) {
            val at = (t + key.dt).coerceIn(0f, 1f)
            val window = (at - halfSnap)..(at + halfSnap)
            return withKeyframes(keyframes.filterNot { it.t in window } + key.key.copy(t = at))
        }
        val tag = key.names[depth]
        val index = key.path[depth].takeIf { children.getOrNull(it)?.tag == tag } ?: children.indexOfFirst { it.tag == tag }
        if (index < 0) return if (depth == key.path.lastIndex && key.leaf?.name != "timeRemap") key.leaf?.pasted(key, depth + 1)?.let { copy(children = children + it) } else null
        val next = children[index].pasted(key, depth + 1) ?: return null
        return copy(children = children.toMutableList().also { it[index] = next })
    }
    return copy(node = keys.fold(node) { n, key -> n.pasted(key, 0) ?: n })
}

private var copiedKeys: List<CopiedKey> = emptyList()

fun EditorState.selectAllKeyframes(): Int {
    val layer = selected ?: return 0
    val scope = keyScope
    val all = layer.keyframeTimes(scope).map { scene.frameAt(it) }.toSet()
    if (all.isEmpty()) {
        KeyframeSelect.clear()
        return 0
    }
    KeyframeSelect.layerId = layer.id
    KeyframeSelect.scope = scope
    KeyframeSelect.frames = all
    return all.size
}

fun EditorState.deselectKeyframes() {
    KeyframeSelect.clear()
}

fun EditorState.deleteSelectedKeyframes(): Int {
    val id = KeyframeSelect.layerId ?: return 0
    if (!KeyframeSelect.active || id != selectedId) return 0
    val frames = KeyframeSelect.frames
    val scope = KeyframeSelect.scope
    edit { s -> s.update(id, sampleMs) { layer -> layer.withKeyframesRemoved(frames, s, scope) } }
    KeyframeSelect.clear()
    return frames.size
}

fun EditorState.copyKeyframes(): Boolean {
    val layer = (selectedId ?: chosenLayers.firstOrNull()?.id)?.let { scene.layerAt(it, sampleMs) } ?: return false
    val keys = if (KeyframeSelect.active && KeyframeSelect.layerId == layer.id) {
        layer.keysAtFrames(KeyframeSelect.frames, scene, KeyframeSelect.scope)
    } else {
        layer.keysAtPlayhead(if (layer.id == selectedId) keyScope else null)
    }
    if (keys.isEmpty()) return false
    copiedKeys = keys
    return true
}

fun EditorState.pasteKeyframes(): Boolean {
    val ids = chosenLayers.map { it.id }.toSet()
    if (ids.isEmpty() || copiedKeys.isEmpty()) return false
    val keys = copiedKeys
    edit { it.updateAll(ids, sampleMs) { layer -> layer.withKeysPasted(keys) } }
    return true
}

fun EditorState.addKeyframe(): Boolean {
    val target = keyTarget ?: return false
    val crop = selected?.cropIndex ?: -1
    if (crop >= 0 && target.ref == PropRef.effect(crop, "left")) {
        if (selected?.onCropKeyframe(crop) != true) toggleCropKeyframes()
        return true
    }
    if (keyLayer?.onKeyframe(target.ref) != true) toggleKeyframe()
    return true
}
