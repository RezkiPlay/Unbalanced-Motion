package app.absentmotion.pc

import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runSkikoComposeUiTest
import androidx.compose.ui.unit.dp
import app.absentmotion.R
import app.absentmotion.desk.DeskAppState
import app.absentmotion.desk.DeskScale
import app.absentmotion.desk.Strings
import app.absentmotion.editor.KeyTarget
import app.absentmotion.editor.addShakeLayer
import app.absentmotion.editor.keysAtFrames
import app.absentmotion.editor.withClipEdgesAt
import app.absentmotion.editor.withEndsAt
import app.absentmotion.editor.withKeysPasted
import app.absentmotion.engine.PreviewImageCache
import app.absentmotion.model.KeyScope
import app.absentmotion.model.MediaDeclaration
import app.absentmotion.model.PropRef
import app.absentmotion.model.Scene
import app.absentmotion.model.XmlNode
import app.absentmotion.model.effects
import app.absentmotion.model.keyframes
import app.absentmotion.model.replaceLayerMedia
import app.absentmotion.model.withKeyframesRemoved
import app.absentmotion.model.withKeyframesShifted
import app.absentmotion.ui.editor.panels.EasingPanel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class UnbalancedMotionFeaturesTest {

    @Test
    fun replaceLayerMediaPreservesEffectsKeyframesAndOtherLayers() {
        val scene = Scene.parse(
            """
            <scene width="1080" height="1920" fps="30" totalTime="3000" bgcolor="#ff000000">
                <media uri="file:///old.mp4" filename="old.mp4" title="old" type="video/mp4" duration="3000000" width="1080" height="1920"/>
                <shape id="1" label="Hero Clip" startTime="100" endTime="2000" fillType="media" fillVideo="file:///old.mp4" inTime="200" outTime="2200" mediaFillMode="fill" blending="screen" s=".rect">
                    <transform>
                        <location>
                            <kf t="0.000000" v="540,960,0"/>
                            <kf t="1.000000" v="640,960,0"/>
                        </location>
                    </transform>
                    <effect id="absent.glow" hidden="false">
                        <property name="radius" type="float" value="12.0"/>
                    </effect>
                    <speedMap value="1.5"/>
                </shape>
                <shape id="2" label="Second Clip" startTime="0" endTime="1000" fillType="media" fillVideo="file:///old.mp4" s=".rect"/>
            </scene>
            """.trimIndent(),
        )
        val newImage = MediaDeclaration(
            XmlNode(
                "media",
                mapOf(
                    "uri" to "file:///new.png",
                    "filename" to "new.png",
                    "title" to "new",
                    "type" to "image/png",
                    "duration" to "0",
                    "width" to "1080",
                    "height" to "1920",
                ),
            ),
        )

        val updated = scene.replaceLayerMedia(1L, newImage)
        val hero = updated.layer(1L)!!
        val second = updated.layer(2L)!!

        // Layer 1 uses the new image, keeps label/timing/blending/effects/keyframes, and drops stale video speedMap.
        assertEquals("file:///new.png", hero.node["fillImage"])
        assertNull(hero.node["fillVideo"])
        assertNull(hero.node["inTime"])
        assertNull(hero.node["outTime"])
        assertNull(hero.node.child("speedMap"))
        assertEquals("Hero Clip", hero.label)
        assertEquals(100, hero.startTime)
        assertEquals(2000, hero.endTime)
        assertEquals("screen", hero.node["blending"])
        assertEquals(1, hero.effects.size)
        assertEquals("absent.glow", hero.effects.first()["id"])
        assertEquals(2, hero.element(PropRef.Location)!!.keyframes.size)

        // Layer 2 still points to the original video untouched.
        assertEquals("file:///old.mp4", second.node["fillVideo"])
        assertNotNull(updated.media("file:///new.png"))
        assertNotNull(updated.media("file:///old.mp4"))
    }

    @Test
    fun shiftCopyPasteAndRemoveSelectedKeyframes() {
        val scene = Scene.parse(
            """
            <scene width="1080" height="1920" fps="30" totalTime="3000" bgcolor="#ff000000">
                <shape id="1" label="Animated" startTime="0" endTime="1000" fillType="color" s=".rect">
                    <transform>
                        <location>
                            <kf t="0.000000" v="100,200,0"/>
                            <kf t="0.500000" v="300,400,0"/>
                        </location>
                    </transform>
                </shape>
                <shape id="2" label="Target" startTime="0" endTime="1000" fillType="color" s=".rect">
                    <transform>
                        <location value="540,960,0"/>
                    </transform>
                </shape>
            </scene>
            """.trimIndent(),
        )
        val layer1 = scene.layerAt(1L, 0)!!
        val scope = KeyScope(PropRef.Location)
        val allFrames = layer1.keyframeTimes(scope).map { scene.frameAt(it) }.toSet()
        assertEquals(2, allFrames.size)

        // Shift both selected keyframes forward by 5 frames together.
        val shifted = layer1.withKeyframesShifted(allFrames, 5, scene, scope)
        val shiftedFrames = shifted.keyframeTimes(scope).map { scene.frameAt(it) }
        assertEquals(allFrames.sorted().map { it + 5 }, shiftedFrames)

        // Copy all selected keyframes and paste onto layer 2 at t = 0.25 preserving relative spacing (~0.5).
        val copied = layer1.keysAtFrames(allFrames, scene, scope)
        assertEquals(2, copied.size)
        val targetAt250 = scene.layerAt(2L, 250)!!
        val pasted = targetAt250.withKeysPasted(copied)
        val pastedKfs = pasted.element(PropRef.Location)!!.keyframes
        assertEquals(2, pastedKfs.size)
        assertEquals(0.25f, pastedKfs[0].t, 0.02f)
        assertEquals(0.75f, pastedKfs[1].t, 0.02f)

        // Removing all selected keyframes keeps a static evaluated value instead of dropping value.
        val cleared = layer1.withKeyframesRemoved(allFrames, scene, scope)
        val loc = cleared.element(PropRef.Location)!!
        assertTrue(loc.keyframes.isEmpty())
        assertFalse(loc["value"].isNullOrBlank())
    }

    @Test
    fun extendSingleLayerEndToPlayhead() {
        val scene = Scene.parse(
            """
            <scene width="1080" height="1920" fps="30" totalTime="3000" bgcolor="#ff000000">
                <shape id="10" label="Clip" startTime="0" endTime="500" fillType="color" s=".rect"/>
            </scene>
            """.trimIndent(),
        )
        val playheadFrame = 45 // ~1500ms at 30fps
        val extended = scene.withClipEdgesAt(listOf(10L), playheadFrame, end = true, extend = true)
        val layer = extended.layer(10L)!!
        assertEquals(0, layer.startTime)
        assertTrue("Expected endTime > 1400, got ${layer.endTime}", layer.endTime >= 1500)

        // withEndsAt also extends cleanly for single layer.
        val viaEndsAt = scene.withEndsAt(listOf(10L), playheadFrame, scene.frameStart(playheadFrame))
        assertEquals(layer.endTime, viaEndsAt.layer(10L)!!.endTime)
    }

    @Test
    fun previewImageCachePlansWithinVramBudgetAndKeepsSmallImagesUntouched() {
        val twelve4k = (1..12).associate { "file:///img$it.png" to PreviewImageCache.Size(4096, 4096) }
        val planned = PreviewImageCache.plan(twelve4k)
        assertEquals(12, planned.size)
        val totalBytes = planned.values.sumOf { it.width.toLong() * it.height * 4L }
        assertTrue("Expected total bytes <= 100 MiB, got ${totalBytes / (1024 * 1024)} MiB", totalBytes <= (100L shl 20))
        planned.values.forEach { sz ->
            assertEquals(sz.width, sz.height)
            assertTrue("Expected crisp resolution >= 1200px, got ${sz.width}", sz.width >= 1200)
        }

        val normalProject = mapOf(
            "file:///a.png" to PreviewImageCache.Size(1080, 1080),
            "file:///b.png" to PreviewImageCache.Size(512, 512),
        )
        assertTrue(PreviewImageCache.plan(normalProject).isEmpty())
    }

    @Test
    fun discordDefaultDoesNotBroadcastAbsentMotionAndScaleSupports125To150() {
        assertEquals("", DiscordPresence.APP_ID)
        assertFalse(DiscordClient.validId(DiscordPresence.APP_ID))
        assertTrue(DiscordClient.validId("123456789012345678"))

        val before = DeskScale.percent
        try {
            DeskScale.set(125)
            assertEquals(125, DeskScale.percent)
            DeskScale.set(150)
            assertEquals(150, DeskScale.percent)
            DeskScale.set(180)
            assertEquals(DeskScale.MAX, DeskScale.percent)
        } finally {
            DeskScale.set(before)
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun cyclicRepeatAndPingPongButtonsStayCompactAndShakeLayerHasExpectedEffects() {
        System.setProperty("am.data", File("build/um-features-test-data").also { it.deleteRecursively(); it.mkdirs() }.absolutePath)
        val app = DeskAppState()
        val id = app.store.create(
            Scene.parse(
                """
                <scene title="TweenTest" width="1080" height="1080" fps="60" totalTime="2000">
                  <shape id="1" startTime="0" endTime="2000" s=".rect" fillType="color">
                    <transform><location><kf t="0" v="540,540,0"/><kf t="1" v="740,540,0" e="cyclic 0.2857143 0 0.5 0 0"/></location></transform>
                    <fillColor value="#ffffffff"/><property name="size" type="vec2" value="100,100"/>
                  </shape>
                </scene>
                """.trimIndent(),
            ),
        )
        val state = runBlocking { app.openNow(id)!! }
        try {
            state.selectedId = 1
            state.keyTarget = KeyTarget(PropRef.Location, "0,0,0")
            state.frame = 30
            val repeatLabel = Strings.get(R.string.loop_repeat)
            val pingPongLabel = Strings.get(R.string.loop_ping_pong)
            runSkikoComposeUiTest(size = Size(1150f, 400f)) {
                setContent { EasingPanel(state, Modifier.size(1150.dp, 400.dp)) }
                waitForIdle()
                // Collapsed CyclicRow shows current mode ("Ping-pong") compactly without covering the curve;
                // tapping it expands CyclicBar showing compact Repeat / Ping-pong / Alternating chips.
                val collapsedRowBounds = onNodeWithText(pingPongLabel, ignoreCase = true).getUnclippedBoundsInRoot()
                assertTrue("Collapsed cyclic row too tall", (collapsedRowBounds.bottom - collapsedRowBounds.top) <= 32.dp)
                onNodeWithText(pingPongLabel, ignoreCase = true).performClick()
                waitForIdle()
                val repeatBounds = onNodeWithText(repeatLabel, ignoreCase = true).getUnclippedBoundsInRoot()
                val pingPongBounds = onNodeWithText(pingPongLabel, ignoreCase = true).getUnclippedBoundsInRoot()
                val repeatHeight = repeatBounds.bottom - repeatBounds.top
                val pingPongHeight = pingPongBounds.bottom - pingPongBounds.top
                assertTrue("Repeat button too tall: $repeatHeight", repeatHeight <= 32.dp)
                assertTrue("Ping-Pong button too tall: $pingPongHeight", pingPongHeight <= 32.dp)
            }

            state.addShakeLayer()
            val shake = state.scene.layer(state.selectedId!!)!!
            val ids = shake.effects.mapNotNull { it["id"] }
            assertEquals(listOf("absent.backdrop", "absent.tiles", "absent.oscillate", "absent.swing"), ids)
            val tiles = shake.effects.first { it["id"] == "absent.tiles" }
            assertEquals("true", tiles.children.first { it["name"] == "mirror" }["value"])
        } finally {
            runBlocking { app.closeEditor() }
            app.engine.close()
        }
    }
}
