package app.absentmotion.pc.mcp

import android.content.Context
import android.net.Uri
import app.absentmotion.editor.ExpressionEngine
import app.absentmotion.editor.KeyframeGraph
import app.absentmotion.editor.Physics2DMode
import app.absentmotion.editor.Physics2DPreset
import app.absentmotion.editor.Physics2DSettings
import app.absentmotion.editor.Physics2DTarget
import app.absentmotion.editor.Rig2D
import app.absentmotion.editor.cameraZoom
import app.absentmotion.editor.keyframedRefs
import app.absentmotion.effects.EffectDefinition
import app.absentmotion.effects.EffectParam
import app.absentmotion.engine.EngineThread
import app.absentmotion.export.Codec
import app.absentmotion.export.Container
import app.absentmotion.export.ExportKind
import app.absentmotion.export.ExportSettings
import app.absentmotion.export.Exporter
import app.absentmotion.export.MediaStoreExport
import app.absentmotion.library.CustomCurveStore
import app.absentmotion.library.ProjectStore
import app.absentmotion.media.MODEL_SKIN_POSE
import app.absentmotion.media.mediaDeclaration
import app.absentmotion.model.Easing
import app.absentmotion.model.Keyframe
import app.absentmotion.model.Layer
import app.absentmotion.model.MediaDeclaration
import app.absentmotion.model.NumberRef
import app.absentmotion.model.PropRef
import app.absentmotion.model.Scene
import app.absentmotion.model.XmlNode
import app.absentmotion.model.addEffect
import app.absentmotion.model.effects
import app.absentmotion.model.formatColor
import app.absentmotion.model.formatFloats
import app.absentmotion.model.importPsdToScene
import app.absentmotion.model.parseColor
import app.absentmotion.model.withBlend
import app.absentmotion.model.withContent
import app.absentmotion.model.withKeyframes
import app.absentmotion.pc.engine.DesktopEngine
import app.absentmotion.pc.platform.DesktopPlatform
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import javax.imageio.ImageIO
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class McpToolResult(
    val text: String,
    val images: List<Pair<String, ByteArray>> = emptyList(),
    val isError: Boolean = false,
)

class MotionMcpTools(
    private val context: Context,
    private val assetsDir: File = DesktopPlatform.assets(),
    private val dataDir: File = DesktopPlatform.dataDir,
    private val repoDir: File? = System.getProperty("am.repo")?.let(::File),
) : AutoCloseable {
    val store: ProjectStore = ProjectStore(context)

    private val effectDefs: List<EffectDefinition> by lazy { loadEffectDefinitions() }
    private val effectMap: Map<String, EffectDefinition> by lazy {
        val map = LinkedHashMap<String, EffectDefinition>()
        for (d in effectDefs) {
            map[d.id.lowercase(Locale.US)] = d
            map[d.key.lowercase(Locale.US)] = d
            for (alias in d.aliases) map[alias.lowercase(Locale.US)] = d
        }
        map
    }

    private var engine: DesktopEngine? = null
    private var loadedSceneKey: String? = null

    @Synchronized
    private fun ensureEngine(): DesktopEngine {
        return engine ?: DesktopEngine(assetsDir, repoDir).also { engine = it }
    }

    @Synchronized
    private fun renderToBufferedImage(projectId: String, scene: Scene, timeMs: Int, maxSide: Int): BufferedImage {
        val eng = ensureEngine()
        val xml = scene.toXml()
        val key = "$projectId:${xml.hashCode()}:${xml.length}"
        if (loadedSceneKey != key) {
            eng.setScene(scene, store.mediaDir(projectId))
            loadedSceneKey = key
        }
        val clampedSide = maxSide.coerceIn(128, 2160)
        val scale = min(1.0, clampedSide.toDouble() / max(scene.width, scene.height).coerceAtLeast(1))
        val rw = (scene.width * scale).roundToInt().coerceAtLeast(2)
        val rh = (scene.height * scale).roundToInt().coerceAtLeast(2)
        val rendered = eng.render(timeMs.coerceAtLeast(0), rw, rh)
        // Copy pixels because DesktopEngine reuses frameImage across render() calls
        val copy = BufferedImage(rw, rh, BufferedImage.TYPE_INT_ARGB)
        val g = copy.createGraphics()
        g.drawImage(rendered, 0, 0, null)
        g.dispose()
        return copy
    }

    override fun close() {
        runCatching { engine?.close() }
        engine = null
        loadedSceneKey = null
    }

    private fun loadEffectDefinitions(): List<EffectDefinition> {
        val effectsDir = assetsDir.resolve("effects")
        val indexFile = effectsDir.resolve("index.json")
        if (!indexFile.isFile) return emptyList()
        val keys = JSONArray(indexFile.readText(Charsets.UTF_8))
        return (0 until keys.length()).mapNotNull { i ->
            val key = keys.getString(i)
            runCatching {
                val json = JSONObject(effectsDir.resolve("$key.json").readText(Charsets.UTF_8))
                EffectDefinition.parse(json) { effectsDir.resolve(it).inputStream() }
            }.getOrNull()
        }
    }

    private fun findEffect(idOrKey: String): EffectDefinition? {
        val k = idOrKey.trim().lowercase(Locale.US)
        return effectMap[k]
            ?: effectMap["absent.$k"]
            ?: effectMap[k.removePrefix("absent.")]
            ?: effectDefs.firstOrNull { it.name.equals(idOrKey.trim(), ignoreCase = true) }
    }

    private fun loadProject(projectId: String): Scene {
        // If live GUI has this exact project open with unsaved edits, read live XML first!
        val active = LiveBridge.Client.getActive(dataDir)
        if (active?.optBoolean("active") == true && active.optString("projectId") == projectId) {
            val xml = active.optString("xml", "")
            if (xml.isNotEmpty()) {
                runCatching { return Scene.parse(xml) }
            }
        }
        return store.load(projectId) ?: throw IllegalArgumentException("Project not found: $projectId")
    }

    private fun saveAndSync(projectId: String, scene: Scene, timeMs: Int? = null): Boolean {
        store.save(projectId, scene)
        loadedSceneKey = null
        return LiveBridge.Client.syncProject(dataDir, projectId, scene.toXml(), timeMs)
    }

    private fun normalizeColor(raw: String): Int {
        val clean = raw.trim().removePrefix("0x").removePrefix("0X").removePrefix("#")
        val argbHex = when (clean.length) {
            6 -> "ff$clean"
            8 -> clean
            else -> throw IllegalArgumentException("Invalid hex color '$raw'. Use #RRGGBB or #AARRGGBB.")
        }
        return parseColor("#${argbHex.lowercase(Locale.US)}")
            ?: throw IllegalArgumentException("Invalid hex color '$raw'.")
    }

    private fun resolveEasing(raw: String?): Easing {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty() || s.equals("linear", ignoreCase = true)) return Easing.Linear
        val norm = s.lowercase(Locale.US).replace("_", "").replace("-", "").replace(" ", "")
        when (norm) {
            "easein" -> return Easing("cubicBezier", listOf(0.42f, 0f, 1f, 1f))
            "easeout" -> return Easing("cubicBezier", listOf(0f, 0f, 0.58f, 1f))
            "easeinout" -> return Easing("cubicBezier", listOf(0.42f, 0f, 0.58f, 1f))
        }
        val allPresets = CustomCurveStore.listAll(context)
        val matched = allPresets.firstOrNull {
            it.name.lowercase(Locale.US).replace("_", "").replace("-", "").replace(" ", "") == norm ||
                it.id.equals(s, ignoreCase = true)
        }
        if (matched != null) return matched.parsed()
        return Easing.parse(s)
    }

    private fun parsePropRef(spec: String): PropRef {
        val s = spec.trim()
        if (s.startsWith("effect:", ignoreCase = true)) {
            val parts = s.split(":")
            require(parts.size == 3) { "Effect property must be 'effect:<effectIndex>:<paramName>' (got '$spec')" }
            val fxIdx = parts[1].toIntOrNull() ?: throw IllegalArgumentException("Invalid effect index in '$spec'")
            return PropRef.effect(fxIdx, parts[2])
        }
        return when (s.lowercase(Locale.US)) {
            "location", "position", "pos" -> PropRef.Location
            "rotation", "rot" -> PropRef.Rotation
            "scale" -> PropRef.Scale
            "opacity", "alpha" -> PropRef.Opacity
            "pivot", "anchor" -> PropRef.Pivot
            "skew" -> PropRef.Skew
            "tilt" -> PropRef.Tilt
            "fov" -> PropRef(PropRef.Kind.Child, "fov")
            "fillcolor", "color" -> PropRef.FillColor
            "size" -> PropRef.shape("size")
            else -> PropRef.shape(s)
        }
    }

    private fun jsonToFloatArray(value: Any?): FloatArray = when (value) {
        is Number -> floatArrayOf(value.toFloat())
        is JSONArray -> FloatArray(value.length()) { value.getDouble(it).toFloat() }
        is String -> value.split(",").mapNotNull { it.trim().toFloatOrNull() }.toFloatArray()
        else -> throw IllegalArgumentException("Expected number, number array, or comma-separated string, got: $value")
    }

    fun toolDefinitions(): JSONArray {
        fun prop(type: String, desc: String, extra: JSONObject.() -> Unit = {}): JSONObject =
            JSONObject().put("type", type).put("description", desc).apply(extra)

        fun tool(name: String, desc: String, required: List<String> = emptyList(), props: JSONObject.() -> Unit): JSONObject {
            val properties = JSONObject().apply(props)
            val schema = JSONObject().put("type", "object").put("properties", properties)
            if (required.isNotEmpty()) schema.put("required", JSONArray(required))
            return JSONObject().put("name", name).put("description", desc).put("inputSchema", schema)
        }

        return JSONArray().apply {
            put(tool("get_status", "Get Unbalanced Motion engine status, live GUI editor connection, active project, available fonts/effects/presets counts.") {})
            put(tool("list_projects", "List all Unbalanced Motion projects in the user's library with IDs, titles, resolutions, FPS, and durations.") {})
            put(tool("list_effects", "Search the 243 built-in GPU shader effects by keyword or category.") {
                put("query", prop("string", "Optional search substring matching effect id, name, or description"))
                put("category", prop("string", "Optional category filter (e.g. blur, color, distortion, move, matte, opacity, procedural, repeat, text, 3d)"))
                put("limit", prop("integer", "Max results to return (default 40)"))
            })
            put(tool("get_effect_schema", "Inspect exact parameter names, types, defaults, ranges, and choice options for a GPU effect before calling add_effect.", listOf("effectId")) {
                put("effectId", prop("string", "Effect ID or key (e.g. 'absent.gaussianblur', 'glow', 'oscillate', 'tiles', 'slidercontrol')"))
            })
            put(tool("list_fonts", "List available bundled & user-imported fonts for text layers.") {
                put("query", prop("string", "Optional substring filter"))
            })
            put(tool("list_curve_presets", "List all 9 built-in pro tweening easing presets and user-saved custom curves.") {})

            put(tool("create_project", "Create a new motion graphics project in Unbalanced Motion and return its projectId.", listOf("title")) {
                put("title", prop("string", "Project title"))
                put("width", prop("integer", "Canvas width in pixels (default 1080)"))
                put("height", prop("integer", "Canvas height in pixels (default 1920)"))
                put("fps", prop("integer", "Frame rate, e.g. 30 or 60 (default 60)"))
                put("durationMs", prop("integer", "Initial timeline duration in milliseconds (default 5000)"))
                put("bgColor", prop("string", "Background hex color #RRGGBB or #AARRGGBB (default #ff0b0d14)"))
            })
            put(tool("get_project", "Inspect a project's scene settings and full layer tree (IDs, timing, transforms, effects, keyframed properties). Optionally include raw XML.", listOf("projectId")) {
                put("projectId", prop("string", "Project ID from list_projects or create_project"))
                put("includeXml", prop("boolean", "Include full scene XML string (default false)"))
            })
            put(tool("update_scene_settings", "Update resolution, FPS, title, background color, or 3D depth sorting of a project.", listOf("projectId")) {
                put("projectId", prop("string", "Project ID"))
                put("title", prop("string", "New title"))
                put("width", prop("integer", "New width"))
                put("height", prop("integer", "New height"))
                put("fps", prop("integer", "New FPS"))
                put("bgColor", prop("string", "Background hex color #RRGGBB or #AARRGGBB"))
                put("depthOrder", prop("boolean", "Enable 3D camera depth sorting"))
            })
            put(tool("set_project_xml", "Replace a project's full scene XML atomically (validated via Scene.parse) and push live to the open editor. Ideal for fast Remotion-style bulk scene generation.", listOf("projectId", "xml")) {
                put("projectId", prop("string", "Project ID"))
                put("xml", prop("string", "Complete valid <scene ...>...</scene> XML"))
                put("timeMs", prop("integer", "Optional playhead timestamp in ms to jump to in live editor"))
            })
            put(tool("open_in_editor", "Open a project in the running Unbalanced Motion GUI window and optionally jump the playhead to timeMs.", listOf("projectId")) {
                put("projectId", prop("string", "Project ID"))
                put("timeMs", prop("integer", "Optional timestamp in ms to seek playhead"))
            })

            put(tool("add_text_layer", "Add a styled text layer to a project.", listOf("projectId", "text")) {
                put("projectId", prop("string", "Project ID"))
                put("text", prop("string", "Text content (supports newlines)"))
                put("label", prop("string", "Optional timeline layer name"))
                put("startTime", prop("integer", "Start time in ms (default 0)"))
                put("endTime", prop("integer", "End time in ms (default scene duration or 3000)"))
                put("x", prop("number", "X position in canvas pixels (default center)"))
                put("y", prop("number", "Y position in canvas pixels (default center)"))
                put("z", prop("number", "Z depth in pixels (default 0)"))
                put("font", prop("string", "Font family name from list_fonts (default 'Montserrat')"))
                put("weight", prop("integer", "Font weight 100-900 (default 700)"))
                put("italic", prop("boolean", "Italic style (default false)"))
                put("fontSize", prop("number", "Text size (default 48)"))
                put("color", prop("string", "Fill hex color #RRGGBB or #AARRGGBB (default #ffffffff)"))
                put("align", prop("string", "Text alignment: left, center, or right (default 'center')"))
                put("wrapWidth", prop("integer", "Wrap width in px (default 80% of canvas width)"))
                put("parent", prop("integer", "Optional parent layer ID"))
            })
            put(tool("add_shape_layer", "Add a vector shape layer (.rect, .circle, .roundrect, .triangle, .star, .polygon, .line).", listOf("projectId")) {
                put("projectId", prop("string", "Project ID"))
                put("shape", prop("string", "Shape type: .rect, .circle, .roundrect, .triangle, .star, .polygon, .line (default '.rect')"))
                put("label", prop("string", "Optional timeline label"))
                put("startTime", prop("integer", "Start time in ms (default 0)"))
                put("endTime", prop("integer", "End time in ms (default scene duration or 3000)"))
                put("x", prop("number", "Center X in pixels (default canvas center)"))
                put("y", prop("number", "Center Y in pixels (default canvas center)"))
                put("z", prop("number", "Z depth (default 0)"))
                put("width", prop("number", "Shape full width in pixels (default 400)"))
                put("height", prop("number", "Shape full height in pixels (default 400)"))
                put("fillColor", prop("string", "Fill hex color #RRGGBB or #AARRGGBB, or 'none' for no fill (default #ff4f8cff)"))
                put("strokeColor", prop("string", "Optional stroke hex color"))
                put("strokeWidth", prop("number", "Optional stroke width in px"))
                put("cornerRadius", prop("number", "Corner radius for .roundrect (default 32)"))
                put("blending", prop("string", "Optional blend mode (normal, multiply, screen, overlay, add, darken, lighten, etc.)"))
                put("parent", prop("integer", "Optional parent layer ID"))
            })
            put(tool("add_media_layer", "Import a local image (PNG/JPG/WebP), video (MP4/MOV), audio (MP3/WAV), 3D model (GLB/GLTF/OBJ), or multi-layer PSD/PSB file into the project.", listOf("projectId", "filePath")) {
                put("projectId", prop("string", "Project ID"))
                put("filePath", prop("string", "Absolute local path to the file"))
                put("label", prop("string", "Optional layer label"))
                put("startTime", prop("integer", "Start time in ms (default 0)"))
                put("endTime", prop("integer", "End time in ms (default scene duration or media duration)"))
                put("x", prop("number", "Optional center X"))
                put("y", prop("number", "Optional center Y"))
                put("scale", prop("number", "Optional uniform scale multiplier (default 1.0)"))
            })
            put(tool("add_camera_layer", "Add a 3D perspective camera layer for cinematic zoom, pan, orbit, and parallax motion.", listOf("projectId")) {
                put("projectId", prop("string", "Project ID"))
                put("label", prop("string", "Optional label (default 'Camera')"))
                put("startTime", prop("integer", "Start time in ms (default 0)"))
                put("endTime", prop("integer", "End time in ms (default scene duration or 5000)"))
                put("x", prop("number", "Camera X (default canvas center)"))
                put("y", prop("number", "Camera Y (default canvas center)"))
                put("z", prop("number", "Camera Z (default standard perspective distance)"))
                put("fov", prop("number", "Field of view in degrees (default 60)"))
            })
            put(tool("add_utility_layer", "Add a Null control object, Adjustment Layer, Shake Layer (Tiles+Oscillate+Swing), or Master Slider Layer.", listOf("projectId", "kind")) {
                put("projectId", prop("string", "Project ID"))
                put("kind", prop("string", "One of: 'null', 'adjustment', 'shake', 'master_slider'"))
                put("label", prop("string", "Optional layer label"))
                put("startTime", prop("integer", "Start time in ms (default 0)"))
                put("endTime", prop("integer", "End time in ms (default scene duration or 5000)"))
            })
            put(tool("update_layer", "Update static properties, timing, transform, parent, blend mode, color, or text of an existing layer.", listOf("projectId", "layerId")) {
                put("projectId", prop("string", "Project ID"))
                put("layerId", prop("integer", "Layer ID"))
                put("label", prop("string", "New label"))
                put("startTime", prop("integer", "New startTime in ms"))
                put("endTime", prop("integer", "New endTime in ms"))
                put("parent", prop("integer", "Parent layer ID (pass 0 to unparent)"))
                put("blending", prop("string", "Blend mode"))
                put("hidden", prop("boolean", "Hide/show layer"))
                put("clippingMask", prop("boolean", "Use layer below as clipping mask"))
                put("text", prop("string", "New text content (for text layers)"))
                put("fillColor", prop("string", "New fill hex color"))
                put("x", prop("number", "Location X"))
                put("y", prop("number", "Location Y"))
                put("z", prop("number", "Location Z"))
                put("rotation", prop("number", "Rotation in degrees (clockwise positive)"))
                put("scaleX", prop("number", "Scale X"))
                put("scaleY", prop("number", "Scale Y"))
                put("opacity", prop("number", "Opacity 0.0 to 1.0"))
                put("pivotX", prop("number", "Pivot X"))
                put("pivotY", prop("number", "Pivot Y"))
                put("skewX", prop("number", "Skew X degrees"))
                put("skewY", prop("number", "Skew Y degrees"))
                put("tiltX", prop("number", "3D Tilt X degrees"))
                put("tiltY", prop("number", "3D Tilt Y degrees"))
            })
            put(tool("delete_layer", "Delete a layer from a project by layerId.", listOf("projectId", "layerId")) {
                put("projectId", prop("string", "Project ID"))
                put("layerId", prop("integer", "Layer ID to delete"))
            })
            put(tool("reorder_layer", "Move a layer to a specific stack index (0 = bottom/background, higher = on top).", listOf("projectId", "layerId", "index")) {
                put("projectId", prop("string", "Project ID"))
                put("layerId", prop("integer", "Layer ID"))
                put("index", prop("integer", "Target stack index"))
            })

            put(tool("set_keyframes", "Set keyframes and easing curves on any transform or effect property. Easing on keyframe[i+1] controls the curve from keyframe[i] to keyframe[i+1].", listOf("projectId", "layerId", "property", "keyframes")) {
                put("projectId", prop("string", "Project ID"))
                put("layerId", prop("integer", "Layer ID"))
                put("property", prop("string", "Property name: 'location', 'rotation', 'scale', 'opacity', 'pivot', 'skew', 'tilt', 'fov', 'size', or 'effect:<effectIndex>:<paramName>'"))
                put("keyframes", prop("array", "List of { timeMs, value, easing? }. Value is number or array [x,y] / [x,y,z] (or #hex for color). Easing accepts preset names like 'Whip Snap', 'Snappy Out', 'Smooth Tween', 'Overshoot Pop', 'Expo Out', 'Bounce Out', 'Elastic Snap', or raw 'cubicBezier x1 y1 x2 y2'.") {
                    put("items", JSONObject().put("type", "object").put("properties", JSONObject().apply {
                        put("timeMs", prop("integer", "Project timeline time in milliseconds"))
                        put("value", JSONObject().put("description", "Number, array of numbers, or string value"))
                        put("easing", prop("string", "Optional easing preset name or raw easing string"))
                    }).put("required", JSONArray(listOf("timeMs", "value"))))
                })
            })
            put(tool("add_effect", "Attach any of the 243 GPU shader effects to a layer with optional parameter overrides. Call get_effect_schema first if unsure of param names.", listOf("projectId", "layerId", "effectId")) {
                put("projectId", prop("string", "Project ID"))
                put("layerId", prop("integer", "Layer ID"))
                put("effectId", prop("string", "Effect ID or key (e.g. 'glow', 'gaussianblur', 'oscillate', 'tiles', 'motionblur', 'chromaticaberration')"))
                put("params", prop("object", "Optional map of parameter id -> value (numbers, booleans, [x,y] arrays, or #hex colors)"))
            })
            put(tool("apply_expression", "Apply a procedural expression formula (wiggle, loopOut, inertia, bounce, sin, slider, layer ref) to a layer property.", listOf("projectId", "layerId", "property", "formula")) {
                put("projectId", prop("string", "Project ID"))
                put("layerId", prop("integer", "Layer ID"))
                put("property", prop("string", "Transform property: 'location', 'rotation', 'scale', 'opacity'"))
                put("component", prop("integer", "Axis component index: 0=X/scalar, 1=Y, 2=Z (default 0)"))
                put("formula", prop("string", "Expression formula, e.g. 'wiggle(2.5, 18)', 'loopOut(\"pingpong\")', 'inertia(0.05, 3, 2)', 'sin(time * 4) * 20'"))
            })
            put(tool("link_master_slider", "Link a layer property live on GPU to a Master Slider Control layer channel (1-4) with multiply, add offset, and delay.", listOf("projectId", "layerId", "property", "sliderLayerId")) {
                put("projectId", prop("string", "Project ID"))
                put("layerId", prop("integer", "Target layer ID"))
                put("property", prop("string", "Target property: 'location', 'rotation', 'scale', 'opacity'"))
                put("component", prop("integer", "Axis index (0=X/scalar, 1=Y, default 0)"))
                put("sliderLayerId", prop("integer", "Master Slider Control layer ID"))
                put("sliderNumber", prop("integer", "Slider channel 1..4 (default 1)"))
                put("multiply", prop("number", "Multiplier (default 1.0)"))
                put("add", prop("number", "Base additive offset (default 0.0)"))
                put("delaySec", prop("number", "Time delay in seconds (default 0.0)"))
            })
            put(tool("apply_2d_physics", "Apply 2D Secondary Physics (Follow Parent or Self Spring) to hair, ribbons, cloth, or bouncy elements.", listOf("projectId", "layerId")) {
                put("projectId", prop("string", "Project ID"))
                put("layerId", prop("integer", "Layer ID"))
                put("mode", prop("string", "'parent' (Follow Parent) or 'self' (Self Spring). Default 'parent' if layer has parent else 'self'."))
                put("target", prop("string", "'rotation', 'position', or 'squash' (default 'rotation')"))
                put("preset", prop("string", "'soft_hair', 'bouncy_ribbon', 'heavy_cloth', or 'snappy' (default 'soft_hair')"))
                put("strength", prop("number", "Strength multiplier (default 1.0)"))
            })
            put(tool("create_2d_ik_rig", "Create and solve a 2-Bone Inverse Kinematics rig (Upper Bone -> Lower Bone -> optional End Layer) with an animated IK Target Null.", listOf("projectId", "upperLayerId", "lowerLayerId")) {
                put("projectId", prop("string", "Project ID"))
                put("upperLayerId", prop("integer", "Upper bone layer ID (e.g. Upper Arm)"))
                put("lowerLayerId", prop("integer", "Lower bone layer ID (e.g. Forearm)"))
                put("endLayerId", prop("integer", "Optional end effector layer ID (e.g. Hand)"))
                put("flipBend", prop("boolean", "Flip elbow/knee bend direction (default false)"))
                put("targetLabel", prop("string", "Optional label for the created IK Target Null"))
            })

            put(tool("render_frame", "Render a single frame using GPU Vulkan into a PNG file and return the image inline for visual inspection & self-correction.", listOf("projectId", "timeMs")) {
                put("projectId", prop("string", "Project ID"))
                put("timeMs", prop("integer", "Timestamp in milliseconds to render"))
                put("maxSide", prop("integer", "Max width/height in px (default 720, max 2160)"))
                put("outputPath", prop("string", "Optional absolute path to save the PNG"))
                put("returnImage", prop("boolean", "Return inline base64 PNG image block so the agent can visually inspect it (default true)"))
            })
            put(tool("render_storyboard", "Render up to 8 timestamps as a single labeled GPU contact-sheet PNG grid so you can verify an entire motion graphics sequence at once.", listOf("projectId", "timesMs")) {
                put("projectId", prop("string", "Project ID"))
                put("timesMs", prop("array", "List of 1..8 timestamps in milliseconds") {
                    put("items", JSONObject().put("type", "integer"))
                })
                put("tileMaxSide", prop("integer", "Max width/height per tile in px (default 420)"))
                put("outputPath", prop("string", "Optional absolute path to save the contact-sheet PNG"))
            })
            put(tool("export_video", "Export a full project to MP4, MOV, WebM, GIF, or XML using Unbalanced Motion's GPU Vulkan renderer & hardware encoder.", listOf("projectId", "outputPath")) {
                put("projectId", prop("string", "Project ID"))
                put("outputPath", prop("string", "Absolute destination file path (e.g. F:\\exports\\intro.mp4)"))
                put("format", prop("string", "Output format: 'mp4', 'mov', 'webm', 'gif', or 'xml' (default 'mp4')"))
                put("shortSide", prop("integer", "Resolution short side: 1080, 720, 540, 1440, 2160 (default 1080)"))
                put("fps", prop("integer", "Optional override FPS (default project FPS)"))
                put("codec", prop("string", "Video codec: 'h264', 'hevc', 'av1', 'vp9' (default 'h264')"))
            })
        }
    }

    fun call(name: String, args: JSONObject): McpToolResult {
        return try {
            when (name) {
                "get_status" -> getStatus()
                "list_projects" -> listProjects()
                "list_effects" -> listEffects(args)
                "get_effect_schema" -> getEffectSchema(args)
                "list_fonts" -> listFonts(args)
                "list_curve_presets" -> listCurvePresets()
                "create_project" -> createProject(args)
                "get_project" -> getProject(args)
                "update_scene_settings" -> updateSceneSettings(args)
                "set_project_xml" -> setProjectXml(args)
                "open_in_editor" -> openInEditor(args)
                "add_text_layer" -> addTextLayer(args)
                "add_shape_layer" -> addShapeLayer(args)
                "add_media_layer" -> addMediaLayer(args)
                "add_camera_layer" -> addCameraLayer(args)
                "add_utility_layer" -> addUtilityLayer(args)
                "update_layer" -> updateLayer(args)
                "delete_layer" -> deleteLayer(args)
                "reorder_layer" -> reorderLayer(args)
                "set_keyframes" -> setKeyframes(args)
                "add_effect" -> addEffect(args)
                "apply_expression" -> applyExpression(args)
                "link_master_slider" -> linkMasterSlider(args)
                "apply_2d_physics" -> apply2dPhysics(args)
                "create_2d_ik_rig" -> create2dIkRig(args)
                "render_frame" -> renderFrame(args)
                "render_storyboard" -> renderStoryboard(args)
                "export_video" -> exportVideo(args)
                else -> McpToolResult("Unknown tool: $name", isError = true)
            }
        } catch (e: Exception) {
            McpToolResult("Error in $name: ${e.message ?: e.javaClass.simpleName}", isError = true)
        }
    }

    private fun ok(json: JSONObject, images: List<Pair<String, ByteArray>> = emptyList()) =
        McpToolResult(json.toString(2), images = images, isError = false)

    private fun getStatus(): McpToolResult {
        val ping = LiveBridge.Client.ping(dataDir)
        val fonts = availableFontNames()
        val out = JSONObject()
            .put("app", "Unbalanced Motion")
            .put("dataDir", dataDir.absolutePath)
            .put("projectCount", store.list().size)
            .put("effectsCount", effectDefs.size)
            .put("fontsCount", fonts.size)
            .put("curvePresetsCount", CustomCurveStore.listAll(context).size)
            .put("liveEditorConnected", ping?.optBoolean("ok") == true)
        if (ping?.optBoolean("ok") == true) {
            out.put("openProjectId", ping.opt("openProjectId"))
            out.put("openTitle", ping.opt("openTitle"))
            out.put("playheadTimeMs", ping.optInt("timeMs", 0))
        }
        return ok(out)
    }

    private fun listProjects(): McpToolResult {
        val list = store.list().sortedByDescending { it.modified }
        val arr = JSONArray()
        for (p in list) {
            arr.put(
                JSONObject()
                    .put("id", p.id)
                    .put("title", p.title)
                    .put("width", p.width)
                    .put("height", p.height)
                    .put("fps", p.fps)
                    .put("durationMs", p.durationMs)
                    .put("isElement", p.isElement),
            )
        }
        return ok(JSONObject().put("count", arr.length()).put("projects", arr))
    }

    private fun listEffects(args: JSONObject): McpToolResult {
        val q = args.optString("query", "").trim().lowercase(Locale.US)
        val cat = args.optString("category", "").trim().lowercase(Locale.US)
        val limit = args.optInt("limit", 40).coerceIn(1, 300)
        val matched = effectDefs.filter { d ->
            val catOk = cat.isEmpty() || (d.category ?: "").equals(cat, ignoreCase = true) || d.alsoIn.any { it.equals(cat, ignoreCase = true) }
            val qOk = q.isEmpty() || d.id.lowercase(Locale.US).contains(q) || d.name.lowercase(Locale.US).contains(q) || d.description.lowercase(Locale.US).contains(q)
            catOk && qOk
        }.take(limit)
        val arr = JSONArray()
        for (d in matched) {
            arr.put(
                JSONObject()
                    .put("id", d.id)
                    .put("key", d.key)
                    .put("name", d.name)
                    .put("category", d.category ?: "")
                    .put("description", d.description),
            )
        }
        return ok(JSONObject().put("totalAvailable", effectDefs.size).put("returned", arr.length()).put("effects", arr))
    }

    private fun getEffectSchema(args: JSONObject): McpToolResult {
        val id = args.getString("effectId")
        val def = findEffect(id) ?: throw IllegalArgumentException("Effect not found: $id")
        val paramsArr = JSONArray()
        for (p in def.params) {
            val po = JSONObject()
                .put("id", p.id)
                .put("label", p.label)
                .put("kind", p.kind)
                .put("xmlType", p.type)
                .put("default", p.default)
            if (p.min > -Float.MAX_VALUE / 2) po.put("min", p.min.toDouble())
            if (p.max < Float.MAX_VALUE / 2) po.put("max", p.max.toDouble())
            if (p.unit.isNotEmpty()) po.put("unit", p.unit)
            if (p.options.isNotEmpty()) po.put("options", JSONArray(p.options))
            paramsArr.put(po)
        }
        return ok(
            JSONObject()
                .put("id", def.id)
                .put("key", def.key)
                .put("name", def.name)
                .put("category", def.category ?: "")
                .put("description", def.description)
                .put("params", paramsArr),
        )
    }

    private fun availableFontNames(): List<String> {
        val out = LinkedHashSet<String>()
        assetsDir.resolve("fonts").listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }?.forEach { out += it.name }
        dataDir.resolve("fonts/imported").listFiles()?.filter { it.isFile }?.sortedBy { it.name }?.forEach { out += it.nameWithoutExtension }
        return out.toList()
    }

    private fun listFonts(args: JSONObject): McpToolResult {
        val q = args.optString("query", "").trim().lowercase(Locale.US)
        val fonts = availableFontNames().filter { q.isEmpty() || it.lowercase(Locale.US).contains(q) }
        return ok(JSONObject().put("count", fonts.size).put("fonts", JSONArray(fonts)))
    }

    private fun listCurvePresets(): McpToolResult {
        val all = CustomCurveStore.listAll(context)
        val arr = JSONArray()
        for (c in all) {
            arr.put(JSONObject().put("id", c.id).put("name", c.name).put("easing", c.easing).put("builtIn", c.builtIn))
        }
        return ok(JSONObject().put("count", arr.length()).put("presets", arr))
    }

    private fun createProject(args: JSONObject): McpToolResult {
        val title = args.getString("title").ifBlank { "AI Motion Project" }
        val width = args.optInt("width", 1080).coerceIn(64, 4096)
        val height = args.optInt("height", 1920).coerceIn(64, 4096)
        val fps = args.optInt("fps", 60).coerceIn(10, 120)
        val durationMs = args.optInt("durationMs", 5000).coerceAtLeast(100)
        val bgColor = normalizeColor(args.optString("bgColor", "#ff0b0d14"))
        val base = Scene.create(title, width, height, fps, bgColor)
        val scene = Scene(base.node.with("totalTime", "$durationMs"))
        val id = store.create(scene)
        val synced = LiveBridge.Client.syncProject(dataDir, id, scene.toXml())
        return ok(
            JSONObject()
                .put("projectId", id)
                .put("title", title)
                .put("width", width)
                .put("height", height)
                .put("fps", fps)
                .put("durationMs", durationMs)
                .put("bgColor", formatColor(bgColor))
                .put("liveSynced", synced),
        )
    }

    private fun getProject(args: JSONObject): McpToolResult {
        val projectId = args.getString("projectId")
        val includeXml = args.optBoolean("includeXml", false)
        val scene = loadProject(projectId)
        val layersArr = JSONArray()
        scene.layers.forEachIndexed { idx, l ->
            val fxArr = JSONArray()
            l.effects.forEachIndexed { fxIdx, fx ->
                fxArr.put(JSONObject().put("index", fxIdx).put("id", fx["id"] ?: ""))
            }
            val kfRefs = l.keyframedRefs().map { ref ->
                if (ref.kind == PropRef.Kind.Effect) "effect:${ref.effectIndex}:${ref.name}" else ref.name
            }
            val lo = JSONObject()
                .put("index", idx)
                .put("id", l.id)
                .put("kind", l.kind)
                .put("label", l.label)
                .put("startTime", l.startTime)
                .put("endTime", l.endTime)
                .put("hidden", l.hidden)
                .put("location", JSONArray(l.location.map { it.toDouble() }))
                .put("rotation", l.rotation.toDouble())
                .put("scale", JSONArray(l.scale.map { it.toDouble() }))
                .put("opacity", l.opacity.toDouble())
                .put("effects", fxArr)
                .put("keyframed", JSONArray(kfRefs))
            l.node["parent"]?.toLongOrNull()?.let { lo.put("parent", it) }
            l.node["blending"]?.let { lo.put("blending", it) }
            if (l.kind == "text") lo.put("text", l.node.child("content")?.text ?: "")
            if (l.kind == "shape") lo.put("shape", l.shape)
            layersArr.put(lo)
        }
        val out = JSONObject()
            .put("projectId", projectId)
            .put("title", scene.title)
            .put("width", scene.width)
            .put("height", scene.height)
            .put("fps", scene.fps)
            .put("durationMs", scene.totalTime)
            .put("bgColor", formatColor(scene.bgColor))
            .put("depthOrder", scene.depthOrder)
            .put("layerCount", layersArr.length())
            .put("layers", layersArr)
        if (includeXml) out.put("xml", scene.toXml())
        return ok(out)
    }

    private fun updateSceneSettings(args: JSONObject): McpToolResult {
        val projectId = args.getString("projectId")
        var scene = loadProject(projectId)
        val width = if (args.has("width")) args.getInt("width").coerceIn(64, 4096) else scene.width
        val height = if (args.has("height")) args.getInt("height").coerceIn(64, 4096) else scene.height
        val fps = if (args.has("fps")) args.getInt("fps").coerceIn(10, 120) else scene.fps
        val bgColor = if (args.has("bgColor")) normalizeColor(args.getString("bgColor")) else scene.bgColor
        scene = scene.withSettings(width, height, fps, bgColor)
        if (args.has("title")) scene = scene.withTitle(args.getString("title"))
        if (args.has("depthOrder")) scene = scene.withDepthOrder(args.getBoolean("depthOrder"))
        val synced = saveAndSync(projectId, scene)
        return ok(JSONObject().put("projectId", projectId).put("width", scene.width).put("height", scene.height).put("fps", scene.fps).put("liveSynced", synced))
    }

    private fun setProjectXml(args: JSONObject): McpToolResult {
        val projectId = args.getString("projectId")
        val xml = args.getString("xml")
        val parsed = Scene.parse(xml)
        val timeMs = if (args.has("timeMs") && !args.isNull("timeMs")) args.getInt("timeMs") else null
        val synced = saveAndSync(projectId, parsed, timeMs)
        return ok(
            JSONObject()
                .put("projectId", projectId)
                .put("title", parsed.title)
                .put("layerCount", parsed.layers.size)
                .put("durationMs", parsed.totalTime)
                .put("liveSynced", synced),
        )
    }

    private fun openInEditor(args: JSONObject): McpToolResult {
        val projectId = args.getString("projectId")
        val timeMs = if (args.has("timeMs") && !args.isNull("timeMs")) args.getInt("timeMs") else null
        val res = LiveBridge.Client.openProject(dataDir, projectId, timeMs)
            ?: return ok(JSONObject().put("opened", false).put("note", "Unbalanced Motion GUI is not currently running. Project is saved in the library and will appear when you launch Unbalanced Motion."))
        return ok(JSONObject().put("opened", res.optBoolean("ok")).put("projectId", projectId).apply {
            if (res.has("error")) put("error", res.getString("error"))
        })
    }

    private fun defaultEnd(scene: Scene, startTime: Int, args: JSONObject): Int {
        if (args.has("endTime") && !args.isNull("endTime")) return args.getInt("endTime").coerceAtLeast(startTime + 1)
        val sceneEnd = if (scene.totalTime > startTime) scene.totalTime else startTime + 3000
        return sceneEnd.coerceAtLeast(startTime + 1)
    }

    private fun addTextLayer(args: JSONObject): McpToolResult {
        val projectId = args.getString("projectId")
        val scene = loadProject(projectId)
        val text = args.getString("text")
        val id = scene.freeLayerId()
        val startTime = args.optInt("startTime", 0).coerceAtLeast(0)
        val endTime = defaultEnd(scene, startTime, args)
        val x = args.optDouble("x", scene.width / 2.0).toFloat()
        val y = args.optDouble("y", scene.height / 2.0).toFloat()
        val z = args.optDouble("z", 0.0).toFloat()
        val fontFamily = args.optString("font", "Montserrat").ifBlank { "Roboto" }
        val weight = args.optInt("weight", 700).coerceIn(100, 900)
        val italic = args.optBoolean("italic", false)
        val fontSize = args.optDouble("fontSize", 48.0).toFloat().coerceIn(4f, 600f)
        val color = normalizeColor(args.optString("color", "#ffffffff"))
        val align = args.optString("align", "center").lowercase(Locale.US).takeIf { it in setOf("left", "center", "right") } ?: "center"
        val wrapWidth = args.optInt("wrapWidth", (scene.width * 0.85f).roundToInt()).coerceAtLeast(64)
        val label = args.optString("label", text.lineSequence().firstOrNull()?.take(32).orEmpty().ifBlank { "Text" })
        val fontSpec = buildString {
            append("googlefonts?name=").append(fontFamily).append("&weight=").append(weight)
            if (italic) append("&italic=true")
        }
        val attrs = linkedMapOf(
            "id" to "$id",
            "label" to label,
            "startTime" to "$startTime",
            "endTime" to "$endTime",
            "fillType" to "color",
            "mediaFillMode" to "fill",
            "size" to String.format(Locale.US, "%.6f", fontSize),
            "font" to fontSpec,
            "wrapWidth" to "$wrapWidth",
            "align" to align,
            "textMetrics" to "pixel",
        )
        if (args.has("parent") && args.optLong("parent", 0L) > 0L) attrs["parent"] = "${args.getLong("parent")}"
        val layer = Layer(XmlNode("text", attrs))
            .withTransform("location", x, y, z)
            .withFill("color", color)
            .withContent(text)
        val updated = scene.add(layer)
        val synced = saveAndSync(projectId, updated)
        return ok(JSONObject().put("projectId", projectId).put("layerId", id).put("label", label).put("liveSynced", synced))
    }

    private fun addShapeLayer(args: JSONObject): McpToolResult {
        val projectId = args.getString("projectId")
        val scene = loadProject(projectId)
        val id = scene.freeLayerId()
        val shape = args.optString("shape", ".rect").let { if (it.startsWith(".")) it else ".$it" }
        val startTime = args.optInt("startTime", 0).coerceAtLeast(0)
        val endTime = defaultEnd(scene, startTime, args)
        val x = args.optDouble("x", scene.width / 2.0).toFloat()
        val y = args.optDouble("y", scene.height / 2.0).toFloat()
        val z = args.optDouble("z", 0.0).toFloat()
        val width = args.optDouble("width", 400.0).toFloat().coerceAtLeast(2f)
        val height = args.optDouble("height", 400.0).toFloat().coerceAtLeast(2f)
        val fillRaw = args.optString("fillColor", "#ff4f8cff").trim()
        val hasFill = !fillRaw.equals("none", ignoreCase = true) && fillRaw.isNotEmpty()
        val label = args.optString("label", shape.removePrefix(".").replaceFirstChar { it.uppercase() })

        val attrs = linkedMapOf(
            "id" to "$id",
            "label" to label,
            "startTime" to "$startTime",
            "endTime" to "$endTime",
            "fillType" to if (hasFill) "color" else "none",
            "mediaFillMode" to "fill",
            "s" to shape,
        )
        if (args.has("parent") && args.optLong("parent", 0L) > 0L) attrs["parent"] = "${args.getLong("parent")}"

        val children = ArrayList<XmlNode>()
        children += XmlNode("transform", children = listOf(
            XmlNode("location", mapOf("value" to formatFloats(floatArrayOf(x, y, z)))),
        ))
        children += XmlNode("property", mapOf("name" to "size", "type" to "vec2", "value" to formatFloats(floatArrayOf(width / 2f, height / 2f))))
        if (shape == ".roundrect") {
            val radius = args.optDouble("cornerRadius", 32.0).toFloat().coerceAtLeast(0f)
            children += XmlNode("property", mapOf("name" to "cornerRadius", "type" to "float", "value" to formatFloats(floatArrayOf(radius))))
        }
        if (hasFill) {
            children += XmlNode("fillColor", mapOf("value" to formatColor(normalizeColor(fillRaw))))
        }
        if (args.has("strokeColor") && args.optString("strokeColor", "").isNotBlank()) {
            val sc = formatColor(normalizeColor(args.getString("strokeColor")))
            val sw = args.optDouble("strokeWidth", 6.0).toFloat().coerceAtLeast(0.5f)
            children += XmlNode("stroke", mapOf("direction" to "centered"), listOf(
                XmlNode("color", mapOf("value" to sc)),
                XmlNode("size", mapOf("value" to formatFloats(floatArrayOf(sw)))),
            ))
        }
        var layer = Layer(XmlNode("shape", attrs, children))
        if (args.has("blending") && args.optString("blending", "").isNotBlank()) {
            layer = layer.withBlend(args.getString("blending"))
        }
        val updated = scene.add(layer)
        val synced = saveAndSync(projectId, updated)
        return ok(JSONObject().put("projectId", projectId).put("layerId", id).put("label", label).put("liveSynced", synced))
    }

    private fun addMediaLayer(args: JSONObject): McpToolResult {
        val projectId = args.getString("projectId")
        val scene = loadProject(projectId)
        val source = File(args.getString("filePath"))
        require(source.isFile) { "Media file does not exist: ${source.absolutePath}" }
        val ext = source.extension.lowercase(Locale.US)
        val startTime = args.optInt("startTime", 0).coerceAtLeast(0)
        val endTime = defaultEnd(scene, startTime, args)
        val mediaFolder = store.mediaDir(projectId).apply { mkdirs() }

        // Multi-layer PSD / PSB import!
        if (ext == "psd" || ext == "psb") {
            val psdDir = File(mediaFolder, "psd-${System.currentTimeMillis()}").apply { mkdirs() }
            val result = importPsdToScene(source.readBytes(), psdDir, scene, startTime, endTime, preserveGroups = true)
            var next = result.media.fold(scene) { acc, m -> acc.withMedia(m) }
            val addedIds = JSONArray()
            for (node in result.layers) {
                next = next.add(Layer(node))
                next.layers.lastOrNull()?.id?.let { addedIds.put(it) }
            }
            val synced = saveAndSync(projectId, next)
            return ok(
                JSONObject()
                    .put("projectId", projectId)
                    .put("kind", "psd")
                    .put("importedLayerCount", result.layerCount)
                    .put("groupCount", result.groupCount)
                    .put("topLevelLayerIds", addedIds)
                    .put("liveSynced", synced),
            )
        }

        // 3D Model (.glb / .gltf / .obj)
        if (ext in setOf("glb", "gltf", "obj")) {
            val modelDir = File(mediaFolder, "model-${System.currentTimeMillis()}").apply { mkdirs() }
            val dest = File(modelDir, source.name)
            source.copyTo(dest, overwrite = true)
            // Copy sibling .bin / .mtl / textures for .gltf/.obj if in same directory
            if (ext == "gltf" || ext == "obj") {
                source.parentFile?.listFiles()?.filter { it.isFile && it != source && it.extension.lowercase(Locale.US) in setOf("bin", "mtl", "png", "jpg", "jpeg", "webp") }?.forEach { sib ->
                    runCatching { sib.copyTo(File(modelDir, sib.name), overwrite = true) }
                }
            }
            val id = scene.freeLayerId()
            val label = args.optString("label", source.nameWithoutExtension)
            val x = args.optDouble("x", scene.width / 2.0).toFloat()
            val y = args.optDouble("y", scene.height / 2.0).toFloat()
            fun fprop(n: String, v: Float) = XmlNode("property", mapOf("name" to n, "type" to "float", "value" to formatFloats(floatArrayOf(v))))
            val modelNode = XmlNode(
                "model",
                linkedMapOf("id" to "$id", "label" to label, "startTime" to "$startTime", "endTime" to "$endTime", "src" to dest.toURI().toString(), "pose" to MODEL_SKIN_POSE),
                listOf(
                    XmlNode("transform", children = listOf(XmlNode("location", mapOf("value" to formatFloats(floatArrayOf(x, y, 0f)))))),
                    fprop("size", min(scene.width, scene.height) * 0.35f * args.optDouble("scale", 1.0).toFloat()),
                    fprop("lightAngle", 135f),
                    fprop("ambient", 0.35f),
                    fprop("intensity", 1f),
                    fprop("spin", 0f),
                ),
            )
            val updated = scene.add(Layer(modelNode))
            val synced = saveAndSync(projectId, updated)
            return ok(JSONObject().put("projectId", projectId).put("layerId", id).put("kind", "model").put("label", label).put("liveSynced", synced))
        }

        // Copy image/video/audio into project media directory
        val copied = File(mediaFolder, "${System.currentTimeMillis()}-${source.name}")
        source.copyTo(copied, overwrite = true)
        val uriStr = copied.toURI().toString()
        val label = args.optString("label", source.nameWithoutExtension)

        if (ext in setOf("png", "jpg", "jpeg", "webp", "bmp")) {
            val img = ImageIO.read(copied) ?: throw IllegalArgumentException("Unreadable image: ${source.name}")
            val iw = img.width
            val ih = img.height
            val scaleFactor = min(scene.width.toFloat() / iw, scene.height.toFloat() / ih) * args.optDouble("scale", 1.0).toFloat()
            val w = iw * scaleFactor
            val h = ih * scaleFactor
            val id = scene.freeLayerId()
            val x = args.optDouble("x", scene.width / 2.0).toFloat()
            val y = args.optDouble("y", scene.height / 2.0).toFloat()
            val mime = when (ext) { "jpg", "jpeg" -> "image/jpeg"; "webp" -> "image/webp"; else -> "image/png" }
            val mediaDecl = MediaDeclaration(XmlNode("media", linkedMapOf("uri" to uriStr, "filename" to copied.name, "title" to label, "type" to mime, "width" to "$iw", "height" to "$ih")))
            val layer = Layer(
                XmlNode("shape", linkedMapOf("id" to "$id", "label" to label, "startTime" to "$startTime", "endTime" to "$endTime", "fillType" to "media", "fillImage" to uriStr, "mediaFillMode" to "fill", "s" to ".rect")),
            ).withTransform("location", x, y, 0f).withProp("size", "vec2", w / 2f, h / 2f)
            val updated = scene.add(layer, listOf(mediaDecl))
            val synced = saveAndSync(projectId, updated)
            return ok(JSONObject().put("projectId", projectId).put("layerId", id).put("kind", "image").put("width", iw).put("height", ih).put("liveSynced", synced))
        }

        // Video or audio via mediaDeclaration
        val decl = runBlocking { mediaDeclaration(context, Uri.fromFile(copied)) }
            ?: throw IllegalArgumentException("Unsupported or unreadable media file: ${source.name}")
        val id = scene.freeLayerId()
        val actualEnd = if (args.has("endTime")) endTime else (startTime + decl.duration.coerceAtLeast(1000))
        val updated = if (decl.type.startsWith("audio/")) {
            val audioLayer = Layer(XmlNode("audio", linkedMapOf("id" to "$id", "label" to label, "startTime" to "$startTime", "endTime" to "$actualEnd", "source" to uriStr, "inTime" to "0", "outTime" to "${decl.duration}")))
            scene.add(audioLayer, listOf(decl))
        } else {
            val iw = decl.width.coerceAtLeast(1)
            val ih = decl.height.coerceAtLeast(1)
            val scaleFactor = min(scene.width.toFloat() / iw, scene.height.toFloat() / ih) * args.optDouble("scale", 1.0).toFloat()
            val x = args.optDouble("x", scene.width / 2.0).toFloat()
            val y = args.optDouble("y", scene.height / 2.0).toFloat()
            val videoLayer = Layer(
                XmlNode("shape", linkedMapOf("id" to "$id", "label" to label, "startTime" to "$startTime", "endTime" to "$actualEnd", "fillType" to "media", "fillVideo" to uriStr, "mediaFillMode" to "fill", "s" to ".rect", "inTime" to "0", "outTime" to "${decl.duration}")),
            ).withTransform("location", x, y, 0f).withProp("size", "vec2", iw * scaleFactor / 2f, ih * scaleFactor / 2f)
            scene.add(videoLayer, listOf(decl))
        }
        val synced = saveAndSync(projectId, updated)
        return ok(JSONObject().put("projectId", projectId).put("layerId", id).put("kind", decl.type).put("durationMs", decl.duration).put("liveSynced", synced))
    }

    private fun addCameraLayer(args: JSONObject): McpToolResult {
        val projectId = args.getString("projectId")
        var scene = loadProject(projectId).withDepthOrder(true)
        val id = scene.freeLayerId()
        val startTime = args.optInt("startTime", 0).coerceAtLeast(0)
        val endTime = defaultEnd(scene, startTime, args)
        val zoom = scene.cameraZoom
        val x = args.optDouble("x", scene.width / 2.0).toFloat()
        val y = args.optDouble("y", scene.height / 2.0).toFloat()
        val z = args.optDouble("z", -zoom.toDouble()).toFloat()
        val fov = args.optDouble("fov", 60.0).toFloat().coerceIn(5f, 150f)
        val label = args.optString("label", "Camera")
        fun value(n: String, v: Float) = XmlNode(n, mapOf("value" to formatFloats(floatArrayOf(v))))
        val camNode = XmlNode(
            "camera",
            linkedMapOf("id" to "$id", "label" to label, "startTime" to "$startTime", "endTime" to "$endTime", "type" to "perspective"),
            listOf(
                XmlNode("transform", children = listOf(XmlNode("location", mapOf("value" to formatFloats(floatArrayOf(x, y, z)))))),
                value("fov", fov),
                XmlNode("focus-blur", mapOf("enabled" to "false"), listOf(value("strength", 0.5f), value("depth-of-field", zoom / 10f), value("distance", zoom))),
                XmlNode("fog", mapOf("enabled" to "false"), listOf(XmlNode("color", mapOf("value" to "#ffffffff")), value("near-z", zoom), value("far-z", zoom * 2f))),
            ),
        )
        scene = scene.add(Layer(camNode))
        val synced = saveAndSync(projectId, scene)
        return ok(JSONObject().put("projectId", projectId).put("layerId", id).put("label", label).put("defaultCameraZ", -zoom.toDouble()).put("liveSynced", synced))
    }

    private fun addUtilityLayer(args: JSONObject): McpToolResult {
        val projectId = args.getString("projectId")
        val scene = loadProject(projectId)
        val kind = args.getString("kind").lowercase(Locale.US)
        val id = scene.freeLayerId()
        val startTime = args.optInt("startTime", 0).coerceAtLeast(0)
        val endTime = defaultEnd(scene, startTime, args)
        val cx = scene.width / 2f
        val cy = scene.height / 2f

        fun fxInstance(key: String, overrides: Map<String, String> = emptyMap()): XmlNode {
            val base = findEffect(key)?.instance() ?: throw IllegalStateException("Missing effect definition: $key")
            if (overrides.isEmpty()) return base
            return base.copy(children = base.children.map { c ->
                val v = overrides[c["name"]]
                if (c.name == "property" && v != null) c.with("value", v) else c
            })
        }

        val node: XmlNode = when (kind) {
            "null" -> XmlNode(
                "nullobj",
                linkedMapOf("id" to "$id", "label" to args.optString("label", "Null"), "startTime" to "$startTime", "endTime" to "$endTime"),
                listOf(XmlNode("transform", children = listOf(XmlNode("location", mapOf("value" to formatFloats(floatArrayOf(cx, cy, 0f))))))),
            )
            "master_slider", "slider" -> XmlNode(
                "nullobj",
                linkedMapOf("id" to "$id", "label" to args.optString("label", "Slider Control"), "startTime" to "$startTime", "endTime" to "$endTime"),
                listOf(
                    XmlNode("transform", children = listOf(XmlNode("location", mapOf("value" to formatFloats(floatArrayOf(cx, cy, 0f)))))),
                    fxInstance(ExpressionEngine.SLIDER_EFFECT_ID),
                ),
            )
            "adjustment" -> XmlNode(
                "shape",
                linkedMapOf("id" to "$id", "label" to args.optString("label", "Adjustment Layer"), "startTime" to "$startTime", "endTime" to "$endTime", "fillType" to "color", "mediaFillMode" to "fill", "s" to ".rect"),
                listOf(
                    XmlNode("transform", children = listOf(XmlNode("location", mapOf("value" to formatFloats(floatArrayOf(cx, cy, 0f)))))),
                    XmlNode("property", mapOf("name" to "size", "type" to "vec2", "value" to formatFloats(floatArrayOf(cx, cy)))),
                    XmlNode("fillColor", mapOf("value" to "#ffffffff")),
                    fxInstance("backdrop"),
                ),
            )
            "shake" -> XmlNode(
                "shape",
                linkedMapOf("id" to "$id", "label" to args.optString("label", "Shake Layer"), "startTime" to "$startTime", "endTime" to "$endTime", "fillType" to "color", "mediaFillMode" to "fill", "s" to ".rect"),
                listOf(
                    XmlNode("transform", children = listOf(XmlNode("location", mapOf("value" to formatFloats(floatArrayOf(cx, cy, 0f)))))),
                    XmlNode("property", mapOf("name" to "size", "type" to "vec2", "value" to formatFloats(floatArrayOf(cx, cy)))),
                    XmlNode("fillColor", mapOf("value" to "#ffffffff")),
                    fxInstance("backdrop"),
                    fxInstance("tiles", mapOf("mirror" to "true")),
                    fxInstance("oscillate"),
                    fxInstance("swing", mapOf("freq" to "1.200000", "angle1" to "-3.000000", "angle2" to "3.000000")),
                ),
            )
            else -> throw IllegalArgumentException("Unknown utility kind '$kind'. Expected: null, adjustment, shake, master_slider.")
        }
        val updated = scene.add(Layer(node))
        val synced = saveAndSync(projectId, updated)
        return ok(JSONObject().put("projectId", projectId).put("layerId", id).put("kind", kind).put("liveSynced", synced))
    }

    private fun updateLayer(args: JSONObject): McpToolResult {
        val projectId = args.getString("projectId")
        val layerId = args.getLong("layerId")
        val scene = loadProject(projectId)
        require(scene.layer(layerId) != null) { "Layer not found: $layerId" }
        val updated = scene.update(layerId) { cur ->
            var l = cur
            if (args.has("label")) l = l.withLabel(args.getString("label"))
            if (args.has("startTime") || args.has("endTime")) {
                val st = if (args.has("startTime")) args.getInt("startTime").coerceAtLeast(0) else l.startTime
                val et = if (args.has("endTime")) args.getInt("endTime").coerceAtLeast(st + 1) else max(l.endTime, st + 1)
                l = l.withTimes(st, et)
            }
            if (args.has("parent")) {
                val pid = args.optLong("parent", 0L)
                l = l.copy(node = l.node.with("parent", if (pid > 0L) "$pid" else null))
            }
            if (args.has("blending")) l = l.withBlend(args.getString("blending"))
            if (args.has("hidden")) l = l.withHidden(args.getBoolean("hidden"))
            if (args.has("clippingMask")) l = l.copy(node = l.node.with("clippingMask", if (args.getBoolean("clippingMask")) "true" else null))
            if (args.has("text") && l.kind == "text") l = l.withContent(args.getString("text"))
            if (args.has("fillColor")) l = l.withFill("color", normalizeColor(args.getString("fillColor")))
            if (args.has("x") || args.has("y") || args.has("z")) {
                val loc = l.location
                val nx = if (args.has("x")) args.getDouble("x").toFloat() else loc[0]
                val ny = if (args.has("y")) args.getDouble("y").toFloat() else loc[1]
                val nz = if (args.has("z")) args.getDouble("z").toFloat() else loc.getOrElse(2) { 0f }
                l = l.withTransform("location", nx, ny, nz)
            }
            if (args.has("rotation")) l = l.withRotation(args.getDouble("rotation").toFloat())
            if (args.has("scaleX") || args.has("scaleY")) {
                val sc = l.scale
                val sx = if (args.has("scaleX")) args.getDouble("scaleX").toFloat() else sc[0]
                val sy = if (args.has("scaleY")) args.getDouble("scaleY").toFloat() else sc.getOrElse(1) { sx }
                l = l.withTransform("scale", sx, sy)
            }
            if (args.has("opacity")) l = l.withTransform("opacity", args.getDouble("opacity").toFloat().coerceIn(0f, 1f))
            if (args.has("pivotX") || args.has("pivotY")) {
                val pv = l.pivot
                val px = if (args.has("pivotX")) args.getDouble("pivotX").toFloat() else pv[0]
                val py = if (args.has("pivotY")) args.getDouble("pivotY").toFloat() else pv.getOrElse(1) { 0f }
                l = l.withTransform("pivot", px, py, pv.getOrElse(2) { 0f })
            }
            if (args.has("skewX") || args.has("skewY")) {
                val sk = l.skew
                l = l.withSkew(
                    if (args.has("skewX")) args.getDouble("skewX").toFloat() else sk[0],
                    if (args.has("skewY")) args.getDouble("skewY").toFloat() else sk[1],
                )
            }
            if (args.has("tiltX") || args.has("tiltY")) {
                val tl = l.tilt
                l = l.withTilt(
                    if (args.has("tiltX")) args.getDouble("tiltX").toFloat() else tl[0],
                    if (args.has("tiltY")) args.getDouble("tiltY").toFloat() else tl[1],
                )
            }
            l
        }
        val synced = saveAndSync(projectId, updated)
        return ok(JSONObject().put("projectId", projectId).put("layerId", layerId).put("liveSynced", synced))
    }

    private fun deleteLayer(args: JSONObject): McpToolResult {
        val projectId = args.getString("projectId")
        val layerId = args.getLong("layerId")
        val scene = loadProject(projectId)
        require(scene.layer(layerId) != null) { "Layer not found: $layerId" }
        val updated = scene.remove(layerId)
        val synced = saveAndSync(projectId, updated)
        return ok(JSONObject().put("projectId", projectId).put("deletedLayerId", layerId).put("liveSynced", synced))
    }

    private fun reorderLayer(args: JSONObject): McpToolResult {
        val projectId = args.getString("projectId")
        val layerId = args.getLong("layerId")
        val index = args.getInt("index")
        val scene = loadProject(projectId)
        require(scene.layer(layerId) != null) { "Layer not found: $layerId" }
        val updated = scene.reorder(layerId, index)
        val synced = saveAndSync(projectId, updated)
        return ok(JSONObject().put("projectId", projectId).put("layerId", layerId).put("index", index).put("liveSynced", synced))
    }

    private fun setKeyframes(args: JSONObject): McpToolResult {
        val projectId = args.getString("projectId")
        val layerId = args.getLong("layerId")
        val propName = args.getString("property")
        val ref = parsePropRef(propName)
        val kfsJson = args.getJSONArray("keyframes")
        require(kfsJson.length() >= 1) { "At least 1 keyframe is required" }

        val scene = loadProject(projectId)
        val layer = scene.layer(layerId) ?: throw IllegalArgumentException("Layer not found: $layerId")
        val span = (layer.endTime - layer.startTime).coerceAtLeast(1).toFloat()

        val rawList = ArrayList<Triple<Float, String, Easing?>>(kfsJson.length())
        for (i in 0 until kfsJson.length()) {
            val item = kfsJson.getJSONObject(i)
            val timeMs = item.getInt("timeMs")
            val t = ((timeMs - layer.startTime) / span).coerceIn(0f, 1f)
            val rawVal = item.get("value")
            val formattedVal = when {
                ref == PropRef.FillColor || (rawVal is String && rawVal.trim().startsWith("#")) ->
                    formatColor(normalizeColor(rawVal.toString()))
                ref == PropRef.Rotation -> {
                    val deg = jsonToFloatArray(rawVal).firstOrNull() ?: 0f
                    formatFloats(floatArrayOf(-deg)) // match Layer.rotation clockwise convention
                }
                ref == PropRef.Location -> {
                    val arr = jsonToFloatArray(rawVal)
                    formatFloats(floatArrayOf(arr.getOrElse(0) { 0f }, arr.getOrElse(1) { 0f }, arr.getOrElse(2) { 0f }))
                }
                ref == PropRef.Scale -> {
                    val arr = jsonToFloatArray(rawVal)
                    val sx = arr.getOrElse(0) { 1f }
                    formatFloats(floatArrayOf(sx, arr.getOrElse(1) { sx }))
                }
                ref == PropRef.Skew -> {
                    val arr = jsonToFloatArray(rawVal)
                    formatFloats(floatArrayOf(Math.toRadians(arr.getOrElse(0) { 0f }.toDouble()).toFloat(), Math.toRadians(arr.getOrElse(1) { 0f }.toDouble()).toFloat()))
                }
                ref == PropRef.Opacity -> {
                    val op = (jsonToFloatArray(rawVal).firstOrNull() ?: 1f).coerceIn(0f, 1f)
                    formatFloats(floatArrayOf(op))
                }
                else -> formatFloats(jsonToFloatArray(rawVal))
            }
            val easing = if (item.has("easing") && !item.isNull("easing")) resolveEasing(item.getString("easing")) else null
            rawList += Triple(t, formattedVal, easing)
        }
        rawList.sortBy { it.first }
        val builtKfs = rawList.mapIndexed { idx, (t, v, e) ->
            val eStr = if (idx == 0) null else e?.takeUnless { it.isLinear }?.toString()
            Keyframe(t, v, eStr)
        }

        val updated = scene.update(layerId) { cur ->
            val existing = cur.element(ref)
            val baseElem = existing ?: when (ref.kind) {
                PropRef.Kind.Property -> XmlNode("property", mapOf("name" to ref.name, "type" to if (builtKfs.first().v.contains(',')) "vec2" else "float"))
                else -> XmlNode(ref.name)
            }
            cur.withElement(ref, baseElem.withKeyframes(builtKfs))
        }
        val synced = saveAndSync(projectId, updated)
        return ok(
            JSONObject()
                .put("projectId", projectId)
                .put("layerId", layerId)
                .put("property", propName)
                .put("keyframeCount", builtKfs.size)
                .put("liveSynced", synced),
        )
    }

    private fun addEffect(args: JSONObject): McpToolResult {
        val projectId = args.getString("projectId")
        val layerId = args.getLong("layerId")
        val effectId = args.getString("effectId")
        val def = findEffect(effectId) ?: throw IllegalArgumentException("Effect not found: '$effectId'. Call list_effects to search.")
        val scene = loadProject(projectId)
        val layer = scene.layer(layerId) ?: throw IllegalArgumentException("Layer not found: $layerId")

        var fxNode = def.instance()
        val overrides = args.optJSONObject("params")
        if (overrides != null) {
            val paramById = def.params.associateBy { it.id }
            fxNode = fxNode.copy(children = fxNode.children.map { child ->
                val pName = child["name"]
                if (child.name == "property" && pName != null && overrides.has(pName)) {
                    val paramDef = paramById[pName]
                    val raw = overrides.get(pName)
                    val formatted = formatEffectParamOverride(paramDef, raw)
                    child.with("value", formatted)
                } else child
            })
        }
        val newIndex = layer.effects.size
        val updated = scene.update(layerId) { it.addEffect(fxNode) }
        val synced = saveAndSync(projectId, updated)
        return ok(
            JSONObject()
                .put("projectId", projectId)
                .put("layerId", layerId)
                .put("effectId", def.id)
                .put("effectIndex", newIndex)
                .put("liveSynced", synced),
        )
    }

    private fun formatEffectParamOverride(param: EffectParam?, raw: Any): String {
        if (param == null) return raw.toString()
        return when (param.kind) {
            "color" -> formatColor(normalizeColor(raw.toString()))
            "switch" -> (raw == true || raw.toString().equals("true", ignoreCase = true) || (raw as? Number)?.toInt() == 1).toString()
            "point" -> {
                val a = jsonToFloatArray(raw)
                formatFloats(floatArrayOf(a.getOrElse(0) { 0f }, a.getOrElse(1) { 0f }))
            }
            "wheel" -> {
                val a = jsonToFloatArray(raw)
                formatFloats(floatArrayOf(a.getOrElse(0) { 0f }, a.getOrElse(1) { 0f }, a.getOrElse(2) { 0f }))
            }
            "text" -> raw.toString()
            "choice" -> {
                val idx = (raw as? Number)?.toInt()
                    ?: param.options.indexOfFirst { it.equals(raw.toString(), ignoreCase = true) }.takeIf { it >= 0 }
                    ?: raw.toString().toIntOrNull()
                    ?: 0
                formatFloats(floatArrayOf(idx.toFloat()))
            }
            else -> formatFloats(floatArrayOf((raw as? Number)?.toFloat() ?: raw.toString().toFloat()))
        }
    }

    private fun applyExpression(args: JSONObject): McpToolResult {
        val projectId = args.getString("projectId")
        val layerId = args.getLong("layerId")
        val ref = parsePropRef(args.getString("property"))
        val component = args.optInt("component", 0).coerceAtLeast(0)
        val formula = args.getString("formula")
        val scene = loadProject(projectId)
        val updated = ExpressionEngine.applyExpression(scene, layerId, NumberRef(ref, component), formula).getOrThrow()
        val synced = saveAndSync(projectId, updated)
        return ok(JSONObject().put("projectId", projectId).put("layerId", layerId).put("formula", formula).put("liveSynced", synced))
    }

    private fun linkMasterSlider(args: JSONObject): McpToolResult {
        val projectId = args.getString("projectId")
        val layerId = args.getLong("layerId")
        val ref = parsePropRef(args.getString("property"))
        val component = args.optInt("component", 0).coerceAtLeast(0)
        val sliderLayerId = args.getLong("sliderLayerId")
        val sliderNumber = args.optInt("sliderNumber", 1).coerceIn(1, 4)
        val multiply = args.optDouble("multiply", 1.0).toFloat()
        val add = args.optDouble("add", 0.0).toFloat()
        val delaySec = args.optDouble("delaySec", 0.0).toFloat().coerceAtLeast(0f)
        val scene = loadProject(projectId)
        val updated = ExpressionEngine.linkToMasterSlider(scene, layerId, NumberRef(ref, component), sliderLayerId, sliderNumber, multiply, add, delaySec)
        val synced = saveAndSync(projectId, updated)
        return ok(JSONObject().put("projectId", projectId).put("layerId", layerId).put("sliderLayerId", sliderLayerId).put("sliderNumber", sliderNumber).put("liveSynced", synced))
    }

    private fun apply2dPhysics(args: JSONObject): McpToolResult {
        val projectId = args.getString("projectId")
        val layerId = args.getLong("layerId")
        val scene = loadProject(projectId)
        val layer = scene.layer(layerId) ?: throw IllegalArgumentException("Layer not found: $layerId")
        val hasParent = layer.node["parent"]?.toLongOrNull()?.let { scene.layer(it) } != null
        val mode = when (args.optString("mode", if (hasParent) "parent" else "self").lowercase(Locale.US)) {
            "self" -> Physics2DMode.SelfSpring
            else -> Physics2DMode.ParentFollowThrough
        }
        val target = when (args.optString("target", "rotation").lowercase(Locale.US)) {
            "position", "pos", "location" -> Physics2DTarget.Position
            "squash", "scale" -> Physics2DTarget.SquashStretch
            else -> Physics2DTarget.Rotation
        }
        val preset = when (args.optString("preset", "soft_hair").lowercase(Locale.US)) {
            "bouncy_ribbon", "ribbon" -> Physics2DPreset.BouncyRibbon
            "heavy_cloth", "cloth" -> Physics2DPreset.HeavyCloth
            "snappy", "snappy_overshoot" -> Physics2DPreset.SnappyOvershoot
            else -> Physics2DPreset.SoftHair
        }
        val strength = args.optDouble("strength", preset.strength.toDouble()).toFloat()
        val settings = Physics2DSettings(mode = mode, target = target, stiffness = preset.stiffness, damping = preset.damping, strength = strength, delayMs = preset.delayMs)
        val updated = Rig2D.applySecondaryPhysics(scene, layerId, settings)
        val synced = saveAndSync(projectId, updated)
        return ok(JSONObject().put("projectId", projectId).put("layerId", layerId).put("mode", mode.name).put("target", target.name).put("liveSynced", synced))
    }

    private fun create2dIkRig(args: JSONObject): McpToolResult {
        val projectId = args.getString("projectId")
        val upperId = args.getLong("upperLayerId")
        val lowerId = args.getLong("lowerLayerId")
        val endId = if (args.has("endLayerId") && !args.isNull("endLayerId")) args.getLong("endLayerId") else null
        val flipBend = args.optBoolean("flipBend", false)
        val targetLabel = args.optString("targetLabel", "IK Target")
        val scene = loadProject(projectId)
        val (rigged, targetId) = Rig2D.createTwoBoneIkRig(scene, upperId, lowerId, endId, 0, flipBend, targetLabel)
            ?: throw IllegalArgumentException("Could not create 2-Bone IK rig for layers $upperId -> $lowerId")
        val solved = Rig2D.solveAndBakeIk(rigged, targetId)
        val synced = saveAndSync(projectId, solved)
        return ok(JSONObject().put("projectId", projectId).put("ikTargetLayerId", targetId).put("liveSynced", synced))
    }

    private fun renderFrame(args: JSONObject): McpToolResult {
        val projectId = args.getString("projectId")
        val timeMs = args.getInt("timeMs").coerceAtLeast(0)
        val maxSide = args.optInt("maxSide", 720).coerceIn(128, 2160)
        val returnImage = args.optBoolean("returnImage", true)
        val scene = loadProject(projectId)
        val img = renderToBufferedImage(projectId, scene, timeMs, maxSide)

        val outFile = if (args.has("outputPath") && args.optString("outputPath", "").isNotBlank()) {
            File(args.getString("outputPath")).also { it.parentFile?.mkdirs() }
        } else {
            File(context.cacheDir, "mcp-renders").apply { mkdirs() }.resolve("$projectId-${timeMs}ms.png")
        }
        val baos = ByteArrayOutputStream()
        ImageIO.write(img, "png", baos)
        val pngBytes = baos.toByteArray()
        outFile.writeBytes(pngBytes)

        val meta = JSONObject()
            .put("projectId", projectId)
            .put("timeMs", timeMs)
            .put("width", img.width)
            .put("height", img.height)
            .put("filePath", outFile.absolutePath)
            .put("bytes", pngBytes.size)
        return ok(meta, images = if (returnImage) listOf("image/png" to pngBytes) else emptyList())
    }

    private fun renderStoryboard(args: JSONObject): McpToolResult {
        val projectId = args.getString("projectId")
        val timesArr = args.getJSONArray("timesMs")
        require(timesArr.length() in 1..8) { "timesMs must contain between 1 and 8 timestamps" }
        val times = List(timesArr.length()) { timesArr.getInt(it).coerceAtLeast(0) }
        val tileMax = args.optInt("tileMaxSide", 420).coerceIn(160, 720)
        val scene = loadProject(projectId)

        val tiles = times.map { t -> t to renderToBufferedImage(projectId, scene, t, tileMax) }
        val tw = tiles.first().second.width
        val th = tiles.first().second.height
        val cols = when {
            tiles.size <= 2 -> tiles.size
            tiles.size <= 4 -> 2
            tiles.size <= 6 -> 3
            else -> 4
        }
        val rows = ceil(tiles.size.toDouble() / cols).toInt()
        val gap = 10
        val sheetW = cols * tw + (cols + 1) * gap
        val sheetH = rows * th + (rows + 1) * gap
        val sheet = BufferedImage(sheetW, sheetH, BufferedImage.TYPE_INT_ARGB)
        val g = sheet.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        g.color = Color(0x14, 0x16, 0x1D)
        g.fillRect(0, 0, sheetW, sheetH)
        g.font = Font(Font.MONOSPACED, Font.BOLD, 14)

        tiles.forEachIndexed { idx, (tMs, img) ->
            val col = idx % cols
            val row = idx / cols
            val x = gap + col * (tw + gap)
            val y = gap + row * (th + gap)
            g.drawImage(img, x, y, null)
            val label = String.format(Locale.US, "%.2fs (%dms)", tMs / 1000.0, tMs)
            val fm = g.fontMetrics
            val bw = fm.stringWidth(label) + 12
            val bh = fm.height + 4
            g.color = Color(0, 0, 0, 185)
            g.fillRoundRect(x + 6, y + 6, bw, bh, 6, 6)
            g.color = Color(0xFF, 0xD1, 0x66)
            g.drawString(label, x + 12, y + 6 + fm.ascent + 2)
        }
        g.dispose()

        val outFile = if (args.has("outputPath") && args.optString("outputPath", "").isNotBlank()) {
            File(args.getString("outputPath")).also { it.parentFile?.mkdirs() }
        } else {
            File(context.cacheDir, "mcp-renders").apply { mkdirs() }.resolve("$projectId-storyboard.png")
        }
        val baos = ByteArrayOutputStream()
        ImageIO.write(sheet, "png", baos)
        val pngBytes = baos.toByteArray()
        outFile.writeBytes(pngBytes)

        val meta = JSONObject()
            .put("projectId", projectId)
            .put("frameCount", tiles.size)
            .put("timesMs", JSONArray(times))
            .put("width", sheetW)
            .put("height", sheetH)
            .put("filePath", outFile.absolutePath)
        return ok(meta, images = listOf("image/png" to pngBytes))
    }

    private fun exportVideo(args: JSONObject): McpToolResult {
        val projectId = args.getString("projectId")
        val outputPath = File(args.getString("outputPath"))
        outputPath.parentFile?.mkdirs()
        val format = args.optString("format", outputPath.extension.ifBlank { "mp4" }).lowercase(Locale.US)
        val scene = loadProject(projectId)

        if (format == "xml") {
            outputPath.writeText(scene.toXml(), Charsets.UTF_8)
            return ok(JSONObject().put("projectId", projectId).put("format", "xml").put("outputPath", outputPath.absolutePath).put("bytes", outputPath.length()))
        }

        val shortSide = args.optInt("shortSide", min(scene.width, scene.height)).coerceIn(180, 2160)
        val fps = args.optInt("fps", scene.fps).coerceIn(5, 60)
        val kind = if (format == "gif") ExportKind.Gif else ExportKind.Video
        val container = when (format) {
            "mov" -> Container.Mov
            "webm" -> Container.WebM
            "mkv" -> Container.Mkv
            else -> Container.Mp4
        }
        val codec = when (args.optString("codec", if (container == Container.WebM) "vp9" else "h264").lowercase(Locale.US)) {
            "hevc", "h265" -> Codec.Hevc
            "av1" -> Codec.Av1
            "vp9" -> Codec.Vp9
            else -> Codec.H264
        }

        val settings = ExportSettings(shortSide = shortSide, fps = fps, codec = codec, container = container)
        val started = System.currentTimeMillis()
        val engineThread = EngineThread(0xff000000.toInt(), context)
        try {
            val exporter = Exporter(context, engineThread, MediaStoreExport(context))
            val exportName = "mcp-${projectId}-${System.currentTimeMillis()}"
            val result = runBlocking { exporter.export(kind, scene, settings, 0, exportName) {} }
            val exportedFile = result.uris.firstOrNull()?.toFile()
                ?: throw IllegalStateException("Export produced no output file")
            exportedFile.copyTo(outputPath, overwrite = true)
            runCatching { exportedFile.delete() }
            val elapsedMs = System.currentTimeMillis() - started
            return ok(
                JSONObject()
                    .put("projectId", projectId)
                    .put("format", format)
                    .put("codec", codec.label)
                    .put("shortSide", shortSide)
                    .put("fps", fps)
                    .put("outputPath", outputPath.absolutePath)
                    .put("bytes", outputPath.length())
                    .put("elapsedMs", elapsedMs),
            )
        } finally {
            engineThread.close()
        }
    }
}
