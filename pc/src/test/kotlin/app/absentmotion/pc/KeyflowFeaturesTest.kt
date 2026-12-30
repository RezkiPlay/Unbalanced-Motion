package app.absentmotion.pc

import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runSkikoComposeUiTest
import androidx.compose.ui.unit.dp
import app.absentmotion.R
import app.absentmotion.desk.DeskAppState
import app.absentmotion.desk.Strings
import app.absentmotion.editor.ExpressionEngine
import app.absentmotion.editor.KeyTarget
import app.absentmotion.editor.KeyframeGraph
import app.absentmotion.editor.Physics2DMode
import app.absentmotion.editor.Physics2DSettings
import app.absentmotion.editor.Physics2DTarget
import app.absentmotion.editor.Rig2D
import app.absentmotion.library.CustomCurveStore
import app.absentmotion.model.Easing
import app.absentmotion.model.NumberRef
import app.absentmotion.model.PropRef
import app.absentmotion.model.PsdNode
import app.absentmotion.model.PsdParser
import app.absentmotion.model.Scene
import app.absentmotion.model.importPsdToScene
import app.absentmotion.model.keyframes
import app.absentmotion.model.valueLink
import app.absentmotion.pc.engine.DesktopEngine
import app.absentmotion.pc.platform.DesktopPlatform
import app.absentmotion.ui.editor.CurveLibrarySheet
import app.absentmotion.ui.editor.KeyframeGraphSheet
import app.absentmotion.ui.editor.panels.EasingPanel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class KeyflowFeaturesTest {

    // ----- Helper: build a real spec-compliant binary PSD with folders, RLE, Unicode name, blend, clipping -----

    private fun packBitsRow(row: ByteArray): ByteArray {
        // Simple valid PackBits literal run encoding (chunk <= 128 bytes)
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < row.size) {
            val len = minOf(128, row.size - i)
            out.write(len - 1)
            out.write(row, i, len)
            i += len
        }
        return out.toByteArray()
    }

    private fun buildSamplePsd(): ByteArray {
        val docW = 200
        val docH = 200

        data class SpecLayer(
            val name: String,
            val unicodeName: String? = null,
            val top: Int = 0,
            val left: Int = 0,
            val bottom: Int = 0,
            val right: Int = 0,
            val blend: String = "norm",
            val opacity: Int = 255,
            val clipping: Boolean = false,
            val visible: Boolean = true,
            val sectionType: Int = 0,
            val rle: Boolean = false,
            val r: Int = 0,
            val g: Int = 0,
            val b: Int = 0,
            val a: Int = 255,
        )

        // Bottom-to-top PSD order:
        // 0: Body (raw, normal)
        // 1: </Layer group> (sectionType=3)
        // 2: Face (RLE, visible)
        // 3: Hair (RLE, multiply, clippingMask, hidden, Unicode luni name)
        // 4: Head (folder header sectionType=1)
        val specs = listOf(
            SpecLayer("Body", top = 80, left = 50, bottom = 180, right = 150, r = 40, g = 120, b = 220, a = 255),
            SpecLayer("</Layer group>", sectionType = 3),
            SpecLayer("Face", top = 20, left = 60, bottom = 100, right = 140, opacity = 230, rle = true, r = 255, g = 210, b = 180, a = 255),
            SpecLayer("HairFallback", unicodeName = "Rambut Depan ✨", top = 10, left = 55, bottom = 90, right = 145, blend = "mul ", opacity = 200, clipping = true, visible = false, rle = true, r = 30, g = 30, b = 60, a = 255),
            SpecLayer("Head", sectionType = 1),
        )

        fun encodeChannel(spec: SpecLayer, value: Int): ByteArray {
            val w = (spec.right - spec.left).coerceAtLeast(0)
            val h = (spec.bottom - spec.top).coerceAtLeast(0)
            val baos = ByteArrayOutputStream()
            val d = DataOutputStream(baos)
            if (w == 0 || h == 0) {
                d.writeShort(0) // raw empty
                return baos.toByteArray()
            }
            if (!spec.rle) {
                d.writeShort(0)
                val data = ByteArray(w * h) { value.toByte() }
                d.write(data)
            } else {
                d.writeShort(1) // PackBits RLE
                val rows = List(h) { packBitsRow(ByteArray(w) { value.toByte() }) }
                for (row in rows) d.writeShort(row.size)
                for (row in rows) d.write(row)
            }
            return baos.toByteArray()
        }

        // Pre-encode channel payloads for each layer
        val channelPayloads = specs.map { spec ->
            if (spec.sectionType != 0) {
                listOf(-1 to encodeChannel(spec, 0), 0 to encodeChannel(spec, 0), 1 to encodeChannel(spec, 0), 2 to encodeChannel(spec, 0))
            } else {
                listOf(
                    -1 to encodeChannel(spec, spec.a),
                    0 to encodeChannel(spec, spec.r),
                    1 to encodeChannel(spec, spec.g),
                    2 to encodeChannel(spec, spec.b),
                )
            }
        }

        // Build Layer Info section
        val layerInfoBaos = ByteArrayOutputStream()
        val li = DataOutputStream(layerInfoBaos)
        li.writeShort(specs.size)
        for ((idx, spec) in specs.withIndex()) {
            li.writeInt(spec.top)
            li.writeInt(spec.left)
            li.writeInt(spec.bottom)
            li.writeInt(spec.right)
            val chs = channelPayloads[idx]
            li.writeShort(chs.size)
            for ((cid, payload) in chs) {
                li.writeShort(cid)
                li.writeInt(payload.size)
            }
            li.writeBytes("8BIM")
            li.writeBytes(spec.blend)
            li.writeByte(spec.opacity)
            li.writeByte(if (spec.clipping) 1 else 0)
            li.writeByte(if (spec.visible) 0 else 2)
            li.writeByte(0)

            val extraBaos = ByteArrayOutputStream()
            val ex = DataOutputStream(extraBaos)
            ex.writeInt(0) // mask data length
            ex.writeInt(0) // blending ranges length
            val nameBytes = spec.name.toByteArray(Charsets.ISO_8859_1)
            ex.writeByte(nameBytes.size)
            ex.write(nameBytes)
            val pad = (4 - ((1 + nameBytes.size) % 4)) % 4
            repeat(pad) { ex.writeByte(0) }

            // Unicode name block (luni)
            spec.unicodeName?.let { uni ->
                val u16 = uni.toByteArray(Charsets.UTF_16BE)
                val blockLen = 4 + u16.size
                ex.writeBytes("8BIM")
                ex.writeBytes("luni")
                ex.writeInt(blockLen)
                ex.writeInt(uni.length)
                ex.write(u16)
                if ((blockLen and 1) != 0) ex.writeByte(0)
            }

            // Section divider block (lsct)
            if (spec.sectionType != 0) {
                ex.writeBytes("8BIM")
                ex.writeBytes("lsct")
                ex.writeInt(4)
                ex.writeInt(spec.sectionType)
            }

            val extraBytes = extraBaos.toByteArray()
            li.writeInt(extraBytes.size)
            li.write(extraBytes)
        }
        for (chs in channelPayloads) {
            for ((_, payload) in chs) li.write(payload)
        }
        val layerInfoBytes = layerInfoBaos.toByteArray()
        val paddedLayerInfoLen = (layerInfoBytes.size + 1) and 1.inv()

        val psdBaos = ByteArrayOutputStream()
        val d = DataOutputStream(psdBaos)
        // Header (26 bytes)
        d.writeBytes("8BPS")
        d.writeShort(1) // PSD v1
        d.write(ByteArray(6))
        d.writeShort(4) // RGBA
        d.writeInt(docH)
        d.writeInt(docW)
        d.writeShort(8) // 8-bit
        d.writeShort(3) // RGB
        // Color mode data + Image resources
        d.writeInt(0)
        d.writeInt(0)
        // Layer & Mask Info
        d.writeInt(4 + paddedLayerInfoLen)
        d.writeInt(paddedLayerInfoLen)
        d.write(layerInfoBytes)
        if (paddedLayerInfoLen > layerInfoBytes.size) d.writeByte(0)
        // Empty merged image section
        d.writeShort(0)
        return psdBaos.toByteArray()
    }

    @Test
    fun psdImportPreservesLayersGroupsBlendingClippingMasksAndUnicodeNames() {
        val psdBytes = buildSamplePsd()
        val doc = PsdParser.parse(psdBytes)
        assertEquals(200, doc.width)
        assertEquals(200, doc.height)
        assertEquals(2, doc.nodes.size) // Body + Group("Head")

        val body = doc.nodes[0] as PsdNode.PixelLayer
        assertEquals("Body", body.name)
        assertEquals(100, body.width)
        assertEquals(100, body.height)
        assertEquals(40, body.rgba[0].toInt() and 0xff)
        assertEquals(120, body.rgba[1].toInt() and 0xff)
        assertEquals(220, body.rgba[2].toInt() and 0xff)
        assertEquals(255, body.rgba[3].toInt() and 0xff)

        val headGroup = doc.nodes[1] as PsdNode.Group
        assertEquals("Head", headGroup.name)
        assertEquals(2, headGroup.children.size)

        val face = headGroup.children[0] as PsdNode.PixelLayer
        assertEquals("Face", face.name)
        assertEquals(230, face.opacity)
        assertEquals(255, face.rgba[0].toInt() and 0xff)
        assertEquals(210, face.rgba[1].toInt() and 0xff)

        val hair = headGroup.children[1] as PsdNode.PixelLayer
        assertEquals("Rambut Depan ✨", hair.name)
        assertEquals("multiply", hair.blend)
        assertTrue(hair.clipping)
        assertFalse(hair.visible)

        // Convert to Unbalanced Motion Scene XML + PNG files
        val outDir = Files.createTempDirectory("um-psd-test").toFile()
        try {
            val host = Scene.create("Test", 1080, 1080, 60, 2000)
            val imported = importPsdToScene(psdBytes, outDir, host, 0, 2000, preserveGroups = true)
            assertEquals(3, imported.layerCount)
            assertEquals(1, imported.groupCount)
            assertEquals(3, imported.media.size)
            assertEquals(2, imported.layers.size)
            assertEquals("shape", imported.layers[0].name)
            assertEquals("embedScene", imported.layers[1].name)
            assertEquals("Head", imported.layers[1]["label"])

            // Verify all PNG files were written to disk
            for (m in imported.media) {
                val f = File(java.net.URI(m.uri))
                assertTrue("Expected PNG file ${f.path}", f.isFile && f.length() > 50)
            }

            // Verify nested hair layer preserved clippingMask, multiply blend, hidden flag
            val nestedScene = imported.layers[1].child("scene")!!
            val nestedHair = nestedScene.children[1]
            assertEquals("Rambut Depan ✨", nestedHair["label"])
            assertEquals("multiply", nestedHair["blending"])
            assertEquals("true", nestedHair["clippingMask"])
            assertEquals("true", nestedHair["hidden"])
        } finally {
            outDir.deleteRecursively()
        }
    }

    @Test
    fun twoBoneIkSolverAndSecondaryPhysicsWorkAccurately() {
        // 1. Verify exact 2-bone IK geometry for both bend directions
        val rootX = 100f
        val rootY = 200f
        val l1 = 120f
        val l2 = 100f
        val targetX = 240f
        val targetY = 260f

        for (flip in listOf(false, true)) {
            val sol = Rig2D.solveTwoBoneIk(rootX, rootY, targetX, targetY, l1, l2, flipBend = flip)
            val r1 = Math.toRadians(sol.upperWorldDeg.toDouble())
            val elbowX = rootX + (cos(r1) * l1).toFloat()
            val elbowY = rootY + (sin(r1) * l1).toFloat()
            val r2 = Math.toRadians((sol.upperWorldDeg + sol.lowerLocalDeg).toDouble())
            val handX = elbowX + (cos(r2) * l2).toFloat()
            val handY = elbowY + (sin(r2) * l2).toFloat()
            val err = hypot((handX - targetX).toDouble(), (handY - targetY).toDouble())
            assertTrue("IK end effector error too high (flip=$flip): $err", err < 0.5)
        }

        // 2. Test full scene 2-Bone IK rig creation & solve + Secondary Physics follow-through & reset
        val scene = Scene.parse(
            """
            <scene title="RigTest" width="1080" height="1080" fps="30" totalTime="1000">
              <shape id="1" label="Head" startTime="0" endTime="1000" s=".rect" fillType="color">
                <transform>
                  <location>
                    <kf t="0.0" v="400,400,0"/>
                    <kf t="0.5" v="680,400,0"/>
                    <kf t="1.0" v="400,400,0"/>
                  </location>
                  <rotation value="0"/>
                </transform>
                <property name="size" type="vec2" value="60,60"/>
              </shape>
              <shape id="2" label="Hair" parent="1" startTime="0" endTime="1000" s=".rect" fillType="color">
                <transform>
                  <location value="0,80,0"/>
                  <rotation value="0"/>
                </transform>
                <property name="size" type="vec2" value="40,80"/>
              </shape>
              <shape id="3" label="UpperArm" startTime="0" endTime="1000" s=".rect" fillType="color">
                <transform><location value="500,500,0"/><rotation value="0"/></transform>
                <property name="size" type="vec2" value="20,60"/>
              </shape>
              <shape id="4" label="Forearm" startTime="0" endTime="1000" s=".rect" fillType="color">
                <transform><location value="620,500,0"/><rotation value="0"/></transform>
                <property name="size" type="vec2" value="20,60"/>
              </shape>
              <shape id="5" label="Hand" startTime="0" endTime="1000" s=".rect" fillType="color">
                <transform><location value="720,500,0"/><rotation value="0"/></transform>
                <property name="size" type="vec2" value="20,20"/>
              </shape>
            </scene>
            """.trimIndent(),
        )

        // Apply Parent Follow-Through secondary physics to Hair (parented to moving Head)
        val withPhysics = Rig2D.applySecondaryPhysics(
            scene,
            2L,
            Physics2DSettings(mode = Physics2DMode.ParentFollowThrough, target = Physics2DTarget.Rotation, stiffness = 70f, damping = 5f, strength = 1.5f),
        )
        val hairAfter = withPhysics.layer(2L)!!
        assertTrue(Rig2D.hasPhysicsBackup(hairAfter, Physics2DTarget.Rotation))
        val rotKfs = hairAfter.element(PropRef.Rotation)!!.keyframes
        assertTrue("Expected physics rotation keyframes > 10, got ${rotKfs.size}", rotKfs.size > 10)
        val maxAbsRot = rotKfs.maxOf { abs(it.v.toFloatOrNull() ?: 0f) }
        assertTrue("Expected Hair to swing dynamically > 1 deg, got $maxAbsRot", maxAbsRot > 1f)

        // Reset physics restores original rotation cleanly
        val resetHair = Rig2D.removePhysics(hairAfter, Physics2DTarget.Rotation)
        assertFalse(Rig2D.hasPhysicsBackup(resetHair, Physics2DTarget.Rotation))
        assertTrue(resetHair.element(PropRef.Rotation)!!.keyframes.isEmpty())

        // Create 2-Bone IK rig for UpperArm -> Forearm -> Hand and solve
        val (rigged, targetId) = Rig2D.createTwoBoneIkRig(scene, 3L, 4L, 5L, 0, false, "IK Target · Hand")!!
        assertNotNull(Rig2D.readIkBinding(rigged.layer(targetId)!!))
        assertEquals("3", rigged.layer(4L)!!.node["parent"])
        assertEquals("4", rigged.layer(5L)!!.node["parent"])

        val solved = Rig2D.solveAndBakeIk(rigged, targetId)
        assertTrue(solved.layer(3L)!!.element(PropRef.Rotation)!!.keyframes.size > 5)
        assertTrue(solved.layer(4L)!!.element(PropRef.Rotation)!!.keyframes.size > 5)

        // Aim / Look-At constraint
        val aimed = Rig2D.applyAimConstraint(scene, 3L, 1L, 0f)
        assertTrue(aimed.layer(3L)!!.element(PropRef.Rotation)!!.keyframes.size > 5)
    }

    @Test
    fun expressionsEngineAndLiveMasterSliderWorkAndRenderInNativeEngine() {
        val scene = Scene.parse(
            """
            <scene title="ExprTest" width="640" height="360" fps="30" totalTime="1000" bgcolor="#ff000000">
              <nullobj id="10" label="Slider Control 1" startTime="0" endTime="1000">
                <transform><location value="320,180,0"/></transform>
                <effect id="absent.slidercontrol" hidden="false">
                  <property name="slider1" type="float">
                    <kf t="0.0" v="0"/>
                    <kf t="1.0" v="100"/>
                  </property>
                  <property name="slider2" type="float" value="0"/>
                  <property name="slider3" type="float" value="0"/>
                  <property name="slider4" type="float" value="0"/>
                </effect>
              </nullobj>
              <shape id="1" label="Box" startTime="0" endTime="1000" s=".rect" fillType="color">
                <transform>
                  <location value="320,180,0"/>
                  <rotation>
                    <kf t="0.0" v="0"/>
                    <kf t="0.25" v="45"/>
                  </rotation>
                </transform>
                <property name="size" type="vec2" value="60,60"/>
                <fillColor value="#ffff4444"/>
              </shape>
            </scene>
            """.trimIndent(),
        )

        // 1. Validate & apply wiggle expression
        assertNull(ExpressionEngine.validate("wiggle(3, 25)"))
        assertNotNull(ExpressionEngine.validate("wiggle(3, "))
        val wiggled = ExpressionEngine.applyExpression(scene, 1L, NumberRef(PropRef.Location, 0), "wiggle(3, 25)").getOrThrow()
        val locKfs = wiggled.layer(1L)!!.element(PropRef.Location)!!.keyframes
        assertTrue(locKfs.size >= 20)
        assertEquals("wiggle(3, 25)", ExpressionEngine.expressionFor(wiggled.layer(1L)!!, NumberRef(PropRef.Location, 0)))

        // 2. Apply loopOut("pingpong") on rotation
        val looped = ExpressionEngine.applyExpression(wiggled, 1L, NumberRef(PropRef.Rotation, 0), "loopOut(\"pingpong\")").getOrThrow()
        val rotKfs = looped.layer(1L)!!.element(PropRef.Rotation)!!.keyframes
        val midRot = rotKfs[rotKfs.size / 2].v.toFloat() // at t=0.5 (end of first pingpong return), should be near 0
        assertTrue("Expected pingpong return near 0 deg, got $midRot", abs(midRot) < 8f)

        // 3. Multi-component expression removal: add Y expression alongside X, remove X, verify X restores to 320 while Y stays animated!
        val wiggledXY = ExpressionEngine.applyExpression(wiggled, 1L, NumberRef(PropRef.Location, 1), "value + sin(time * 6) * 20").getOrThrow()
        val onlyY = ExpressionEngine.removeExpression(wiggledXY, 1L, NumberRef(PropRef.Location, 0))
        assertNull(ExpressionEngine.expressionFor(onlyY.layer(1L)!!, NumberRef(PropRef.Location, 0)))
        assertEquals("value + sin(time * 6) * 20", ExpressionEngine.expressionFor(onlyY.layer(1L)!!, NumberRef(PropRef.Location, 1)))
        val onlyYKfs = onlyY.layer(1L)!!.element(PropRef.Location)!!.keyframes
        assertTrue(onlyYKfs.all { abs(it.v.split(',')[0].toFloat() - 320f) < 0.01f })
        assertTrue(onlyYKfs.any { abs(it.v.split(',')[1].toFloat() - 180f) > 5f })

        // 3b. Remove last expression restores original location cleanly
        val restored = ExpressionEngine.removeExpression(looped, 1L, NumberRef(PropRef.Location, 0))
        assertNull(ExpressionEngine.expressionFor(restored.layer(1L)!!, NumberRef(PropRef.Location, 0)))
        assertTrue(restored.layer(1L)!!.element(PropRef.Location)!!.keyframes.isEmpty())

        // 4. Live GPU Master Slider ValueLink + real native DesktopEngine shader load & render verification!
        val linked = ExpressionEngine.linkToMasterSlider(scene, 1L, NumberRef(PropRef.Location, 0), 10L, 1, multiply = 2f, add = 100f, delaySec = 0f)
        val link = linked.layer(1L)!!.element(PropRef.Location)!!.valueLink(0)
        assertNotNull(link)
        assertEquals(10L, link!!.layer)
        assertEquals("slider1", link.source.ref.name)
        assertEquals(2f, link.multiply, 0.001f)

        DesktopEngine(DesktopPlatform.assets(), File("..").canonicalFile).use { engine ->
            assertNull("slidercontrol shader must load without error", engine.loadErrors["slidercontrol"])
            engine.setScene(linked)
            val f0 = engine.render(0, 160, 90).getRGB(0, 0, 160, 90, null, 0, 160)
            val fEnd = engine.render(900, 160, 90).getRGB(0, 0, 160, 90, null, 0, 160)
            // Verify the red box actually moved LIVE from X=100 to X=280 driven by Slider 1!
            var diffPixels = 0
            for (i in f0.indices) {
                if (f0[i] != fEnd[i]) diffPixels++
            }
            assertTrue("Expected live Master Slider <valueLink> to move Box across frames, diffPixels=$diffPixels", diffPixels > 100)
        }
    }

    @Test
    fun customCurveStoreSavesRenamesDeletesAndRoundTripsJsonPacks() {
        // Verify all 9 built-in pro presets parse cleanly and produce finite easing values
        assertTrue("Expected >= 9 built-in presets", CustomCurveStore.builtInPresets.size >= 9)
        for (preset in CustomCurveStore.builtInPresets) {
            val e = preset.parsed()
            for (u in listOf(0f, 0.25f, 0.5f, 0.75f, 1f)) {
                assertTrue("Non-finite value for ${preset.name} at $u", e.at(u).isFinite())
            }
        }

        val tempDir = Files.createTempDirectory("um-curve-store-test").toFile()
        try {
            val ctx = object : android.content.Context() { override val filesDir: File = tempDir }
            assertTrue(CustomCurveStore.listCustom(ctx).isEmpty())

            val whip = Easing("cubicBezier", listOf(0.88f, 0.0f, 0.12f, 1.0f))
            val saved = CustomCurveStore.saveCustom(ctx, "Turbo Whip", whip)
            assertEquals("Turbo Whip", saved.name)
            assertEquals(1, CustomCurveStore.listCustom(ctx).size)

            assertTrue(CustomCurveStore.renameCustom(ctx, saved.id, "Ultra Whip"))
            assertEquals("Ultra Whip", CustomCurveStore.listCustom(ctx).first().name)

            // Export JSON & import into a fresh context (and verify deduplication on re-import)
            val json = CustomCurveStore.exportJson(CustomCurveStore.listCustom(ctx))
            val decoded = CustomCurveStore.decodeJson(json)
            assertEquals(1, decoded.size)
            assertEquals("Ultra Whip", decoded.first().name)
            assertEquals(whip.toString(), decoded.first().easing)

            val tempDir2 = Files.createTempDirectory("um-curve-store-import").toFile()
            try {
                val ctx2 = object : android.content.Context() { override val filesDir: File = tempDir2 }
                assertEquals(1, CustomCurveStore.importJson(ctx2, json))
                assertEquals(0, CustomCurveStore.importJson(ctx2, json)) // dedup!
                assertEquals(1, CustomCurveStore.listCustom(ctx2).size)
                assertTrue(CustomCurveStore.deleteCustom(ctx2, CustomCurveStore.listCustom(ctx2).first().id))
                assertTrue(CustomCurveStore.listCustom(ctx2).isEmpty())
            } finally {
                tempDir2.deleteRecursively()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun valueGraphAndSpeedGraphComputeCurvesSpeedPeaksAndMutateKeyframesAccurately() {
        val scene = Scene.parse(
            """
            <scene title="GraphTest" width="1080" height="1080" fps="60" totalTime="2000">
              <shape id="1" label="Hero" startTime="0" endTime="2000" s=".rect" fillType="color">
                <transform>
                  <location>
                    <kf t="0.0" v="100,200,0"/>
                    <kf t="0.5" v="500,200,0" e="cubicBezier 0.85 0.0 0.15 1.0"/>
                    <kf t="1.0" v="900,400,0" e="cubicBezier 0.28 1.48 0.45 1.0"/>
                  </location>
                  <rotation>
                    <kf t="0.0" v="0"/>
                    <kf t="1.0" v="180"/>
                  </rotation>
                </transform>
                <effect id="absent.slidercontrol" hidden="false">
                  <property name="slider1" type="float">
                    <kf t="0.0" v="0"/>
                    <kf t="1.0" v="50"/>
                  </property>
                </effect>
                <property name="size" type="vec2" value="100,100"/>
              </shape>
            </scene>
            """.trimIndent(),
        )
        val layer = scene.layer(1L)!!
        val tracks = KeyframeGraph.tracksOf(layer)
        assertTrue("Expected Pos X, Pos Y, Pos Z, Rotation, FX1 · slider1 (>=5 tracks)", tracks.size >= 5)
        assertTrue(tracks.any { it.label == "Pos X" && it.keyCount == 3 })
        assertTrue(tracks.any { it.label == "Rotation" && it.keyCount == 2 })
        assertTrue(tracks.any { it.label.contains("slider1") })

        val posXKeys = KeyframeGraph.extractKeyframes(layer, PropRef.Location, 0)
        assertEquals(3, posXKeys.size)
        assertEquals(100f, posXKeys[0].value, 0.01f)
        assertEquals(500f, posXKeys[1].value, 0.01f)
        assertEquals(900f, posXKeys[2].value, 0.01f)

        // Value curve on segment 1 (Overshoot Pop) must exceed target value 900
        val valPts = KeyframeGraph.sampleValueCurve(posXKeys, 48)
        assertTrue("Expected overshoot > 910, got ${valPts.maxOf { it.y }}", valPts.maxOf { it.y } > 910f)

        // Speed curve on segment 0 (Whip Snap over 1s, dv=400px -> avg=400 px/s) must peak much higher than linear
        val speedSegs = KeyframeGraph.sampleSpeedCurve(posXKeys, 2.0f, 48)
        assertEquals(2, speedSegs.size)
        val whipPeak = speedSegs[0].maxOf { it.y }
        assertTrue("Expected Whip Snap peak > 1000 px/s (avg 400), got $whipPeak", whipPeak > 1000f)

        // Linear rotation speed should stay close to avg speed (180 deg / 2s = 90 deg/s)
        val rotKeys = KeyframeGraph.extractKeyframes(layer, PropRef.Rotation, 0)
        val rotSpeeds = KeyframeGraph.sampleSpeedCurve(rotKeys, 2.0f, 24).first()
        for (p in rotSpeeds) assertEquals(90f, p.y, 1.5f)

        // Speed handles round-trip
        val sh = KeyframeGraph.speedHandlesOf(posXKeys[0], posXKeys[1], 2.0f)
        assertEquals(0.85f, sh.outInfluence, 0.01f)
        assertEquals(0.85f, sh.inInfluence, 0.01f)
        val rebuilt = KeyframeGraph.easingFromSpeedHandles(sh.outInfluence, sh.outSpeed, sh.inInfluence, sh.inSpeed, sh.avgSpeed)
        assertEquals("cubicBezier", rebuilt.type)
        assertEquals(0.85f, rebuilt.p[0], 0.02f)
        assertEquals(0.15f, rebuilt.p[2], 0.02f)

        // Update middle keyframe: Pos X updated & clamped between neighbors, Pos Y preserved!
        val moved = KeyframeGraph.updateKeyframe(layer, PropRef.Location, 0, 1, newT = 1.5f, newValue = 620f)
        val movedX = KeyframeGraph.extractKeyframes(moved, PropRef.Location, 0)
        val movedY = KeyframeGraph.extractKeyframes(moved, PropRef.Location, 1)
        assertTrue("Expected clamped t < 1.0, got ${movedX[1].t}", movedX[1].t < 1.0f && movedX[1].t > 0.99f)
        assertEquals(620f, movedX[1].value, 0.01f)
        assertEquals(200f, movedY[1].value, 0.01f) // untouched!

        // Apply easing to all segments
        val snappy = CustomCurveStore.builtInPresets.first().parsed()
        val allSnappy = KeyframeGraph.applyEasingToAllSegments(layer, PropRef.Location, snappy)
        val updatedKfs = allSnappy.element(PropRef.Location)!!.keyframes
        assertNull(updatedKfs[0].e)
        assertEquals(snappy.toString(), updatedKfs[1].e)
        assertEquals(snappy.toString(), updatedKfs[2].e)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun easingPanelGraphAndCurveLibraryUiOpenAndRenderCleanly() {
        val dataDir = Files.createTempDirectory("um-graph-ui-test").toFile()
        System.setProperty("am.data", dataDir.absolutePath)
        val app = DeskAppState()
        val id = app.store.create(
            Scene.parse(
                """
                <scene title="GraphUi" width="640" height="360" fps="30" totalTime="2000">
                  <shape id="1" label="Box" startTime="0" endTime="2000" s=".rect" fillType="color">
                    <transform>
                      <location>
                        <kf t="0.0" v="100,100,0"/>
                        <kf t="0.5" v="300,180,0" e="cubicBezier 0.42 0.0 0.18 1.0"/>
                        <kf t="1.0" v="520,220,0" e="cubicBezier 0.85 0.0 0.15 1.0"/>
                      </location>
                    </transform>
                    <fillColor value="#ffffffff"/><property name="size" type="vec2" value="80,80"/>
                  </shape>
                </scene>
                """.trimIndent(),
            ),
        )
        val state = runBlocking { app.openNow(id)!! }
        try {
            state.selectedId = 1L
            state.keyTarget = KeyTarget(PropRef.Location, "0,0,0")
            state.frame = 15 // inside segment 0
            val graphBtn = Strings.get(R.string.graph_open_short)
            val presetsBtn = Strings.get(R.string.curve_library_short)

            runSkikoComposeUiTest(size = Size(1150f, 400f)) {
                setContent { EasingPanel(state, Modifier.size(1150.dp, 400.dp)) }
                waitForIdle()
                onNodeWithText(graphBtn).performClick()
                waitForIdle()
                assertTrue("Expected Graph button to set graphEditorOpen", state.graphEditorOpen)
                onNodeWithText(presetsBtn).performClick()
                waitForIdle()
                assertTrue("Expected Presets button to set curveLibraryOpen", state.curveLibraryOpen)
            }

            // Render KeyframeGraphSheet & switch Value -> Speed mode without crashing
            val speedLabel = Strings.get(R.string.graph_mode_speed)
            val layer = state.scene.layer(1L)!!
            runSkikoComposeUiTest(size = Size(1000f, 700f)) {
                setContent { KeyframeGraphSheet(state, layer) { state.graphEditorOpen = false } }
                waitForIdle()
                onNodeWithText(speedLabel).performClick()
                waitForIdle()
            }

            // Render CurveLibrarySheet & apply a built-in preset
            var applied: Easing? = null
            runSkikoComposeUiTest(size = Size(720f, 700f)) {
                setContent {
                    CurveLibrarySheet(
                        currentEasing = Easing.Linear,
                        onApply = { applied = it },
                        onApplyAll = {},
                        onClose = {},
                    )
                }
                waitForIdle()
                onNodeWithText("Whip Snap").performClick()
                waitForIdle()
            }
            assertNotNull("Expected clicking Whip Snap preset to invoke onApply", applied)
            assertEquals("cubicBezier 0.85 0.0 0.15 1.0", applied.toString())
        } finally {
            runBlocking { app.closeEditor() }
            app.engine.close()
            dataDir.deleteRecursively()
        }
    }
}
