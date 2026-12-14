package app.absentmotion.pc.mcp

import android.content.Desk
import app.absentmotion.pc.platform.DesktopPlatform
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.PrintStream
import java.util.Base64

/**
 * Standard Model Context Protocol (MCP) JSON-RPC 2.0 server over stdio.
 * Compatible with Antigravity, Claude Desktop, Cursor, Windsurf, and any MCP client.
 */
class McpStdioServer(
    private val tools: MotionMcpTools,
) : AutoCloseable {
    companion object {
        private const val SERVER_NAME = "unbalanced-motion"
        private const val SERVER_VERSION = "5.6.3"
        private val SUPPORTED_VERSIONS = setOf("2025-06-18", "2025-03-26", "2024-11-05")

        fun runStdio() {
            // Isolate protocol stdout immediately so no stray logs from JVM/Skiko/Vulkan corrupt JSON-RPC
            val protocolOut = PrintStream(FileOutputStream(FileDescriptor.out), true, Charsets.UTF_8)
            val protocolIn = BufferedReader(InputStreamReader(FileInputStream(FileDescriptor.`in`), Charsets.UTF_8))
            System.setOut(System.err)

            val tools = MotionMcpTools(
                context = Desk.context,
                assetsDir = DesktopPlatform.assets(),
                dataDir = DesktopPlatform.dataDir,
            )
            McpStdioServer(tools).use { server ->
                while (true) {
                    val line = protocolIn.readLine() ?: break
                    val trimmed = line.trim()
                    if (trimmed.isEmpty()) continue
                    val reply = server.handleMessage(trimmed)
                    if (reply != null) {
                        synchronized(protocolOut) {
                            protocolOut.println(reply)
                            protocolOut.flush()
                        }
                    }
                }
            }
        }
    }

    fun handleMessage(rawJson: String): String? {
        val req = try {
            JSONObject(rawJson)
        } catch (e: Exception) {
            return errorResponse(JSONObject.NULL, -32700, "Parse error: ${e.message}").toString()
        }
        val hasId = req.has("id") && !req.isNull("id")
        val id: Any = if (hasId) req.get("id") else JSONObject.NULL
        val method = req.optString("method", "")

        // JSON-RPC notifications (no id) must not receive a response
        if (!hasId) {
            return null
        }

        return try {
            val result = when (method) {
                "initialize" -> handleInitialize(req.optJSONObject("params"))
                "ping" -> JSONObject()
                "tools/list" -> JSONObject().put("tools", tools.toolDefinitions())
                "tools/call" -> handleToolCall(req.optJSONObject("params"))
                "resources/list" -> JSONObject().put("resources", JSONArray())
                "prompts/list" -> JSONObject().put("prompts", JSONArray())
                else -> return errorResponse(id, -32601, "Method not found: $method").toString()
            }
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", id)
                .put("result", result)
                .toString()
        } catch (e: IllegalArgumentException) {
            errorResponse(id, -32602, e.message ?: "Invalid params").toString()
        } catch (e: Exception) {
            errorResponse(id, -32603, e.message ?: e.javaClass.simpleName).toString()
        }
    }

    private fun handleInitialize(params: JSONObject?): JSONObject {
        val requested = params?.optString("protocolVersion", "").orEmpty()
        val chosen = if (requested in SUPPORTED_VERSIONS) requested else "2025-03-26"
        return JSONObject()
            .put("protocolVersion", chosen)
            .put(
                "capabilities",
                JSONObject()
                    .put("tools", JSONObject().put("listChanged", false)),
            )
            .put(
                "serverInfo",
                JSONObject()
                    .put("name", SERVER_NAME)
                    .put("version", SERVER_VERSION),
            )
            .put(
                "instructions",
                "Unbalanced Motion MCP Server: create and animate motion graphics projects programmatically " +
                    "(text, shapes, 3D cameras, 243 GPU shader effects, keyframes, pro easing presets, expressions, " +
                    "2D rigging/physics, PSD & 3D GLB import), visually verify results via GPU render_frame / " +
                    "render_storyboard, sync edits live into the open Unbalanced Motion desktop editor, and export MP4/MOV/WebM/GIF videos.",
            )
    }

    private fun handleToolCall(params: JSONObject?): JSONObject {
        require(params != null) { "Missing params" }
        val name = params.optString("name", "")
        require(name.isNotEmpty()) { "Missing tool name" }
        val args = params.optJSONObject("arguments") ?: JSONObject()
        val res = tools.call(name, args)
        val content = JSONArray()
        content.put(JSONObject().put("type", "text").put("text", res.text))
        for ((mime, bytes) in res.images) {
            content.put(
                JSONObject()
                    .put("type", "image")
                    .put("data", Base64.getEncoder().encodeToString(bytes))
                    .put("mimeType", mime),
            )
        }
        return JSONObject()
            .put("content", content)
            .put("isError", res.isError)
    }

    private fun errorResponse(id: Any, code: Int, message: String): JSONObject =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("error", JSONObject().put("code", code).put("message", message))

    override fun close() {
        tools.close()
    }
}
