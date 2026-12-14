package app.absentmotion.library

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import app.absentmotion.globalState
import app.absentmotion.model.Easing
import app.absentmotion.platform.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class SavedCurve(
    val id: String,
    val name: String,
    val easing: String,
    val builtIn: Boolean = false,
) {
    fun parsed(): Easing = Easing.parse(easing)
}

object CustomCurveStore {
    private const val FILE_NAME = "custom_curves.json"

    var revision by globalState { mutableLongStateOf(0L) }
        private set

    val builtInPresets: List<SavedCurve> = listOf(
        SavedCurve("builtin_snappy_out", "Snappy Out", "cubicBezier 0.12 0.92 0.22 1.0", builtIn = true),
        SavedCurve("builtin_smooth_tween", "Smooth Tween", "cubicBezier 0.42 0.0 0.18 1.0", builtIn = true),
        SavedCurve("builtin_whip_snap", "Whip Snap", "cubicBezier 0.85 0.0 0.15 1.0", builtIn = true),
        SavedCurve("builtin_expo_out", "Expo Out", "cubicBezier 0.08 0.96 0.12 1.0", builtIn = true),
        SavedCurve("builtin_heavy_in", "Heavy Ease In", "cubicBezier 0.72 0.0 0.92 0.25", builtIn = true),
        SavedCurve("builtin_overshoot_pop", "Overshoot Pop", "cubicBezier 0.28 1.48 0.45 1.0", builtIn = true),
        SavedCurve("builtin_anticipation", "Anticipation", "cubicBezier 0.55 -0.45 0.35 1.0", builtIn = true),
        SavedCurve("builtin_elastic_snap", "Elastic Snap", "elastic 0.15 0.5 0.25 0.8", builtIn = true),
        SavedCurve("builtin_bounce_out", "Bounce Out", "bounce 0.35 0.4", builtIn = true),
    )

    private fun storeFile(context: Context): File = File(context.filesDir, FILE_NAME)

    fun listCustom(context: Context): List<SavedCurve> = loadFromFile(storeFile(context))

    fun listAll(context: Context): List<SavedCurve> = listCustom(context) + builtInPresets

    fun loadFromFile(file: File): List<SavedCurve> {
        if (!file.isFile) return emptyList()
        return runCatching { decodeJson(file.readText(Charsets.UTF_8)) }.getOrDefault(emptyList())
    }

    fun saveCustom(context: Context, name: String, easing: Easing): SavedCurve {
        val file = storeFile(context)
        val current = loadFromFile(file).toMutableList()
        val cleanName = name.trim().take(48).ifEmpty { "Curve ${current.size + 1}" }
        val entry = SavedCurve(
            id = "curve_${UUID.randomUUID().toString().take(8)}",
            name = cleanName,
            easing = easing.toString(),
            builtIn = false,
        )
        current.add(0, entry)
        writeToFile(file, current)
        revision++
        return entry
    }

    fun deleteCustom(context: Context, id: String): Boolean {
        val file = storeFile(context)
        val current = loadFromFile(file)
        val updated = current.filterNot { it.id == id }
        if (updated.size == current.size) return false
        writeToFile(file, updated)
        revision++
        return true
    }

    fun renameCustom(context: Context, id: String, newName: String): Boolean {
        val clean = newName.trim().take(48)
        if (clean.isEmpty()) return false
        val file = storeFile(context)
        val current = loadFromFile(file)
        var changed = false
        val updated = current.map { c ->
            if (c.id == id) { changed = true; c.copy(name = clean) } else c
        }
        if (!changed) return false
        writeToFile(file, updated)
        revision++
        return true
    }

    fun exportJson(curves: List<SavedCurve>): String {
        val root = JSONObject()
        root.put("format", "unbalancedmotion-curves")
        root.put("version", 1)
        val array = JSONArray()
        for (c in curves) {
            array.put(
                JSONObject()
                    .put("id", c.id)
                    .put("name", c.name)
                    .put("easing", c.easing),
            )
        }
        root.put("curves", array)
        return root.toString(2)
    }

    fun decodeJson(text: String): List<SavedCurve> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return emptyList()
        val array = if (trimmed.startsWith("[")) {
            JSONArray(trimmed)
        } else {
            JSONObject(trimmed).optJSONArray("curves") ?: return emptyList()
        }
        val out = ArrayList<SavedCurve>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val name = obj.optString("name", "").trim().take(48)
            val rawEasing = obj.optString("easing", "").trim()
            if (name.isEmpty() || rawEasing.isEmpty()) continue
            val normalized = Easing.parse(rawEasing).toString()
            val id = obj.optString("id", "").trim().ifEmpty { "curve_${UUID.randomUUID().toString().take(8)}" }
            out += SavedCurve(id = id, name = name, easing = normalized, builtIn = false)
        }
        return out
    }

    fun importJson(context: Context, jsonText: String): Int {
        val incoming = runCatching { decodeJson(jsonText) }.getOrDefault(emptyList())
        if (incoming.isEmpty()) return 0
        val file = storeFile(context)
        val existing = loadFromFile(file).toMutableList()
        val seen = existing.map { "${it.name.lowercase()}|${it.easing}" }.toHashSet()
        var added = 0
        for (item in incoming) {
            val key = "${item.name.lowercase()}|${item.easing}"
            if (seen.add(key)) {
                existing.add(0, item.copy(id = "curve_${UUID.randomUUID().toString().take(8)}", builtIn = false))
                added++
            }
        }
        if (added > 0) {
            writeToFile(file, existing)
            revision++
        }
        return added
    }

    private fun writeToFile(file: File, curves: List<SavedCurve>) {
        file.parentFile?.mkdirs()
        file.writeText(exportJson(curves), Charsets.UTF_8)
    }
}
