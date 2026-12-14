package app.absentmotion.pc

import android.content.Context
import app.absentmotion.desk.DeskAppState
import app.absentmotion.model.Scene
import app.absentmotion.pc.mcp.LiveBridge
import app.absentmotion.pc.mcp.McpStdioServer
import app.absentmotion.pc.mcp.MotionMcpTools
import app.absentmotion.pc.platform.DesktopPlatform
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64
import javax.imageio.ImageIO

class McpServerTest {

    private fun rpc(server: McpStdioServer, id: Int, method: String, params: JSONObject = JSONObject()): JSONObject {
        val req = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("method", method)
            .put("params", params)
        val raw = server.handleMessage(req.toString())
        assertNotNull("Expected JSON-RPC response for $method", raw)
        return JSONObject(raw!!)
    }

    private fun callTool(server: McpStdioServer, id: Int, name: String, args: JSONObject = JSONObject()): Pair<JSONObject, JSONArray> {
        val resp = rpc(server, id, "tools/call", JSONObject().put("name", name).put("arguments", args))
        assertFalse("Unexpected JSON-RPC error: $resp", resp.has("error"))
        val result = resp.getJSONObject("result")
        assertFalse("Tool $name returned error: ${result.toString(2)}", result.optBoolean("isError"))
        val content = result.getJSONArray("content")
        val text = content.getJSONObject(0).getString("text")
        return JSONObject(text) to content
    }

    @Test
    fun mcpProtocolInitializeListToolsAndCatalogQueriesWork() {
        val tempDir = Files.createTempDirectory("um-mcp-catalog").toFile()
        val ctx = object : Context() {
            override val filesDir: File = File(tempDir, "files").apply { mkdirs() }
            override val cacheDir: File = File(tempDir, "cache").apply { mkdirs() }
        }
        val tools = MotionMcpTools(ctx, DesktopPlatform.assets(), tempDir, File("..").canonicalFile)
        McpStdioServer(tools).use { server ->
            val init = rpc(server, 1, "initialize", JSONObject().put("protocolVersion", "2025-03-26"))
            val res = init.getJSONObject("result")
            assertEquals("2025-03-26", res.getString("protocolVersion"))
            assertEquals("unbalanced-motion", res.getJSONObject("serverInfo").getString("name"))

            // Notification must produce null reply
            val notif = server.handleMessage(JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized").toString())
            assertNull(notif)

            val listResp = rpc(server, 2, "tools/list")
            val listedTools = listResp.getJSONObject("result").getJSONArray("tools")
            assertTrue("Expected >= 25 MCP tools, got ${listedTools.length()}", listedTools.length() >= 25)

            val (status, _) = callTool(server, 3, "get_status")
            assertTrue("Expected >= 240 effects loaded", status.getInt("effectsCount") >= 240)
            assertTrue("Expected bundled fonts > 10", status.getInt("fontsCount") > 10)
            assertTrue("Expected >= 9 curve presets", status.getInt("curvePresetsCount") >= 9)

            val (fxList, _) = callTool(server, 4, "list_effects", JSONObject().put("query", "glow"))
            assertTrue(fxList.getInt("returned") >= 1)

            val (oscSchema, _) = callTool(server, 5, "get_effect_schema", JSONObject().put("effectId", "oscillate"))
            assertEquals("absent.oscillate", oscSchema.getString("id"))
            assertTrue(oscSchema.getJSONArray("params").length() >= 4)

            val (fonts, _) = callTool(server, 6, "list_fonts", JSONObject().put("query", "Montserrat"))
            assertTrue(fonts.getInt("count") >= 1)

            val (presets, _) = callTool(server, 7, "list_curve_presets")
            assertTrue(presets.getInt("count") >= 9)
        }
        tempDir.deleteRecursively()
    }

    @Test
    fun mcpRemotionWorkflowCreatesMotionGraphicsRendersGpuFramesStoryboardAndExportsMp4() {
        val tempDir = Files.createTempDirectory("um-mcp-motion").toFile()
        val exportsDir = File(tempDir, "exports").apply { mkdirs() }
        System.setProperty("am.data", tempDir.absolutePath)
        System.setProperty("am.exports", exportsDir.absolutePath)
        val ctx = object : Context() {
            override val filesDir: File = File(tempDir, "files").apply { mkdirs() }
            override val cacheDir: File = File(tempDir, "cache").apply { mkdirs() }
        }
        val tools = MotionMcpTools(ctx, DesktopPlatform.assets(), tempDir, File("..").canonicalFile)
        McpStdioServer(tools).use { server ->
            // 1. Create project
            val (created, _) = callTool(
                server, 10, "create_project",
                JSONObject()
                    .put("title", "AI Kinetic Intro")
                    .put("width", 720)
                    .put("height", 720)
                    .put("fps", 30)
                    .put("durationMs", 1200)
                    .put("bgColor", "#ff0b0d14"),
            )
            val pid = created.getString("projectId")

            // 2. Add animated rounded card shape
            val (card, _) = callTool(
                server, 11, "add_shape_layer",
                JSONObject()
                    .put("projectId", pid)
                    .put("shape", ".roundrect")
                    .put("label", "Accent Card")
                    .put("width", 420)
                    .put("height", 180)
                    .put("fillColor", "#ff4f8cff")
                    .put("strokeColor", "#ffffffff")
                    .put("strokeWidth", 6)
                    .put("cornerRadius", 28),
            )
            val cardId = card.getLong("layerId")

            // 3. Animate card with Whip Snap & Overshoot Pop presets
            callTool(
                server, 12, "set_keyframes",
                JSONObject()
                    .put("projectId", pid)
                    .put("layerId", cardId)
                    .put("property", "location")
                    .put(
                        "keyframes",
                        JSONArray()
                            .put(JSONObject().put("timeMs", 0).put("value", JSONArray(listOf(120, 360, 0))))
                            .put(JSONObject().put("timeMs", 600).put("value", JSONArray(listOf(360, 360, 0))).put("easing", "Whip Snap"))
                            .put(JSONObject().put("timeMs", 1200).put("value", JSONArray(listOf(560, 360, 0))).put("easing", "Overshoot Pop")),
                    ),
            )
            callTool(
                server, 13, "set_keyframes",
                JSONObject()
                    .put("projectId", pid)
                    .put("layerId", cardId)
                    .put("property", "scale")
                    .put(
                        "keyframes",
                        JSONArray()
                            .put(JSONObject().put("timeMs", 0).put("value", JSONArray(listOf(0.4, 0.4))))
                            .put(JSONObject().put("timeMs", 600).put("value", JSONArray(listOf(1.0, 1.0))).put("easing", "Snappy Out")),
                    ),
            )

            // 4. Add title text + GPU Glow effect + wiggle expression
            val (title, _) = callTool(
                server, 14, "add_text_layer",
                JSONObject()
                    .put("projectId", pid)
                    .put("text", "UNBALANCED\nMOTION")
                    .put("font", "Montserrat")
                    .put("weight", 800)
                    .put("fontSize", 46)
                    .put("color", "#ffffffff")
                    .put("align", "center"),
            )
            val titleId = title.getLong("layerId")

            callTool(
                server, 15, "add_effect",
                JSONObject()
                    .put("projectId", pid)
                    .put("layerId", titleId)
                    .put("effectId", "warmglow"),
            )
            callTool(
                server, 16, "apply_expression",
                JSONObject()
                    .put("projectId", pid)
                    .put("layerId", titleId)
                    .put("property", "rotation")
                    .put("formula", "sin(time * 6) * 8"),
            )

            // 5. Inspect structured project summary
            val (summary, _) = callTool(server, 17, "get_project", JSONObject().put("projectId", pid))
            assertEquals(2, summary.getInt("layerCount"))

            // 6. Render GPU frames at 0ms & 600ms and verify inline MCP image blocks + real motion diff!
            val (frame0Meta, frame0Content) = callTool(
                server, 18, "render_frame",
                JSONObject().put("projectId", pid).put("timeMs", 0).put("maxSide", 360),
            )
            val (frameMidMeta, frameMidContent) = callTool(
                server, 19, "render_frame",
                JSONObject().put("projectId", pid).put("timeMs", 600).put("maxSide", 360),
            )
            assertEquals(2, frame0Content.length())
            assertEquals("image", frame0Content.getJSONObject(1).getString("type"))
            assertEquals("image/png", frame0Content.getJSONObject(1).getString("mimeType"))
            val pngBytes0 = Base64.getDecoder().decode(frame0Content.getJSONObject(1).getString("data"))
            val pngBytesMid = Base64.getDecoder().decode(frameMidContent.getJSONObject(1).getString("data"))
            val img0 = ImageIO.read(pngBytes0.inputStream())
            val imgMid = ImageIO.read(pngBytesMid.inputStream())
            assertEquals(360, img0.width)
            assertEquals(360, imgMid.width)
            assertTrue(File(frame0Meta.getString("filePath")).isFile)
            assertTrue(File(frameMidMeta.getString("filePath")).isFile)

            var diffPixels = 0
            for (y in 0 until img0.height) {
                for (x in 0 until img0.width) {
                    if (img0.getRGB(x, y) != imgMid.getRGB(x, y)) diffPixels++
                }
            }
            assertTrue("Expected animated scene to change pixels between 0ms and 600ms, diff=$diffPixels", diffPixels > 1000)

            // 7. Render 4-frame storyboard contact sheet
            val (sbMeta, sbContent) = callTool(
                server, 20, "render_storyboard",
                JSONObject()
                    .put("projectId", pid)
                    .put("timesMs", JSONArray(listOf(0, 400, 800, 1150)))
                    .put("tileMaxSide", 240),
            )
            assertEquals(4, sbMeta.getInt("frameCount"))
            assertEquals("image", sbContent.getJSONObject(1).getString("type"))
            assertTrue(File(sbMeta.getString("filePath")).isFile)

            // 8. Export real MP4 video via GPU + hardware/software encoder
            val mp4File = File(tempDir, "out/ai-intro.mp4")
            val (expMeta, _) = callTool(
                server, 21, "export_video",
                JSONObject()
                    .put("projectId", pid)
                    .put("outputPath", mp4File.absolutePath)
                    .put("format", "mp4")
                    .put("shortSide", 360)
                    .put("fps", 30),
            )
            assertTrue("Expected exported MP4 file to exist and be non-empty", mp4File.isFile && mp4File.length() > 4096)
            assertEquals(mp4File.absolutePath, expMeta.getString("outputPath"))
        }
        tempDir.deleteRecursively()
    }

    @Test
    fun liveBridgeSyncsEditsAndReadsActiveEditorStateOverLoopbackSocket() {
        val tempDir = Files.createTempDirectory("um-live-bridge-test").toFile()
        System.setProperty("am.data", tempDir.absolutePath)
        val app = DeskAppState()
        val id = app.store.create(
            Scene.parse(
                """
                <scene title="BridgeInit" width="640" height="360" fps="30" totalTime="1000" bgcolor="#ff000000">
                  <shape id="1" label="OldBox" startTime="0" endTime="1000" s=".rect" fillType="color">
                    <transform><location value="320,180,0"/></transform>
                    <property name="size" type="vec2" value="60,60"/>
                    <fillColor value="#ffff0000"/>
                  </shape>
                </scene>
                """.trimIndent(),
            ),
        )
        val state = runBlocking { app.openNow(id)!! }
        val bridge = LiveBridge.Server(app, tempDir)
        try {
            val ping = LiveBridge.Client.ping(tempDir)
            assertNotNull(ping)
            assertTrue(ping!!.getBoolean("ok"))
            assertEquals(id, ping.getString("openProjectId"))

            val active = LiveBridge.Client.getActive(tempDir)
            assertNotNull(active)
            assertTrue(active!!.getBoolean("active"))
            assertTrue(active.getString("xml").contains("OldBox"))

            val updatedXml = """
                <scene title="BridgeUpdated" width="640" height="360" fps="30" totalTime="1000" bgcolor="#ff112233">
                  <shape id="1" label="NewAiBox" startTime="0" endTime="1000" s=".circle" fillType="color">
                    <transform><location value="200,150,0"/></transform>
                    <property name="size" type="vec2" value="80,80"/>
                    <fillColor value="#ff00ffaa"/>
                  </shape>
                </scene>
            """.trimIndent()
            assertTrue(LiveBridge.Client.syncProject(tempDir, id, updatedXml, timeMs = 500))

            assertEquals("BridgeUpdated", state.project.title)
            assertEquals("NewAiBox", state.scene.layer(1L)!!.label)
            assertTrue("Expected live sync to remain undoable", state.canUndo)
            assertEquals(state.scene.frameAt(500), state.frame)
        } finally {
            bridge.close()
            runBlocking { app.closeEditor() }
            app.engine.close()
            tempDir.deleteRecursively()
        }
    }
}
