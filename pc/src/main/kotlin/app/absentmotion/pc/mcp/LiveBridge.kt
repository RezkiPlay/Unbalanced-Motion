package app.absentmotion.pc.mcp

import app.absentmotion.desk.DeskAppState
import app.absentmotion.desk.DeskOpen
import app.absentmotion.model.Scene
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlin.concurrent.thread

/**
 * Localhost-only loopback JSON bridge between the running Unbalanced Motion GUI
 * and headless MCP server processes (`--mcp`). Allows AI agents to push edits
 * live into the active editor canvas (with full Undo/Redo) and open projects.
 */
object LiveBridge {
    private const val INFO_FILE = "live-bridge.json"

    fun infoFile(dataDir: File): File = File(dataDir, INFO_FILE)

    class Server(
        private val desk: DeskAppState,
        private val dataDir: File,
    ) : AutoCloseable {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        private val token: String = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        private val socket: ServerSocket = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        @Volatile private var running = true
        private val info = infoFile(dataDir)

        val port: Int get() = socket.localPort

        init {
            dataDir.mkdirs()
            val meta = JSONObject()
                .put("port", port)
                .put("token", token)
                .put("pid", ProcessHandle.current().pid())
            info.writeText(meta.toString(), Charsets.UTF_8)
            thread(name = "um-live-bridge", isDaemon = true) { acceptLoop() }
        }

        private fun acceptLoop() {
            while (running) {
                val client = try {
                    socket.accept()
                } catch (_: Exception) {
                    break
                }
                thread(name = "um-live-bridge-req", isDaemon = true) {
                    handle(client)
                }
            }
        }

        private fun handle(client: Socket) {
            client.use { s ->
                s.soTimeout = 10_000
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                val writer = BufferedWriter(OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8))
                val line = reader.readLine() ?: return
                val response = try {
                    val req = JSONObject(line)
                    if (req.optString("token") != token) {
                        JSONObject().put("ok", false).put("error", "unauthorized")
                    } else {
                        dispatch(req)
                    }
                } catch (e: Exception) {
                    JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
                }
                writer.write(response.toString())
                writer.newLine()
                writer.flush()
            }
        }

        private fun dispatch(req: JSONObject): JSONObject {
            return when (val cmd = req.optString("cmd")) {
                "ping" -> onUi {
                    val ed = desk.editor
                    JSONObject()
                        .put("ok", true)
                        .put("openProjectId", ed?.projectId ?: JSONObject.NULL)
                        .put("openTitle", ed?.project?.title ?: JSONObject.NULL)
                        .put("frame", ed?.frame ?: 0)
                        .put("timeMs", ed?.timeMs ?: 0)
                }
                "get_active" -> onUi {
                    val ed = desk.editor
                    if (ed == null) {
                        JSONObject().put("ok", true).put("active", false)
                    } else {
                        JSONObject()
                            .put("ok", true)
                            .put("active", true)
                            .put("projectId", ed.projectId)
                            .put("title", ed.project.title)
                            .put("frame", ed.frame)
                            .put("timeMs", ed.timeMs)
                            .put("selectedLayerId", ed.selectedId ?: JSONObject.NULL)
                            .put("xml", ed.project.toXml())
                    }
                }
                "sync_project" -> {
                    val projectId = req.getString("projectId")
                    val xml = req.optString("xml", "")
                    val parsed = if (xml.isNotEmpty()) Scene.parse(xml) else null
                    val hasTime = req.has("timeMs") && !req.isNull("timeMs")
                    val timeMs = if (hasTime) req.optInt("timeMs", 0) else null
                    onUi {
                        desk.projectsChanged++
                        val ed = desk.editor
                        var updatedLive = false
                        if (ed != null && ed.projectId == projectId && parsed != null) {
                            ed.playing = false
                            ed.leaveGroups()
                            ed.edit { parsed }
                            if (timeMs != null) ed.frame = ed.scene.frameAt(timeMs)
                            updatedLive = true
                        }
                        JSONObject().put("ok", true).put("updatedLive", updatedLive)
                    }
                }
                "open_project" -> {
                    val projectId = req.getString("projectId")
                    val hasTime = req.has("timeMs") && !req.isNull("timeMs")
                    val timeMs = if (hasTime) req.optInt("timeMs", 0) else null
                    val latch = CountDownLatch(1)
                    var opened = false
                    var err: String? = null
                    scope.launch {
                        try {
                            desk.projectsChanged++
                            val current = desk.editor
                            val ed = if (current != null && current.projectId == projectId) {
                                current
                            } else {
                                if (current != null) desk.closeEditor()
                                desk.openNow(projectId)
                            }
                            if (ed != null) {
                                ed.playing = false
                                if (timeMs != null) ed.frame = ed.scene.frameAt(timeMs)
                                DeskOpen.raise()
                                opened = true
                            } else {
                                err = "Project $projectId could not be opened"
                            }
                        } catch (e: Exception) {
                            err = e.message ?: e.javaClass.simpleName
                        } finally {
                            latch.countDown()
                        }
                    }
                    latch.await(15, TimeUnit.SECONDS)
                    JSONObject().put("ok", opened).apply { if (err != null) put("error", err) }
                }
                else -> JSONObject().put("ok", false).put("error", "Unknown command: $cmd")
            }
        }

        private fun onUi(block: () -> JSONObject): JSONObject {
            if (SwingUtilities.isEventDispatchThread()) return block()
            var result: JSONObject? = null
            var error: Throwable? = null
            SwingUtilities.invokeAndWait {
                try { result = block() } catch (t: Throwable) { error = t }
            }
            error?.let { throw it }
            return result ?: JSONObject().put("ok", false)
        }

        override fun close() {
            running = false
            runCatching { socket.close() }
            runCatching {
                if (info.isFile) {
                    val cur = runCatching { JSONObject(info.readText(Charsets.UTF_8)) }.getOrNull()
                    if (cur?.optInt("port") == port) info.delete()
                }
            }
        }
    }

    object Client {
        private fun request(dataDir: File, payload: JSONObject, timeoutMs: Int = 3_000): JSONObject? {
            val file = infoFile(dataDir)
            if (!file.isFile) return null
            val meta = runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull() ?: return null
            val port = meta.optInt("port", -1)
            val token = meta.optString("token", "")
            if (port !in 1..65535 || token.isEmpty()) return null
            payload.put("token", token)
            return runCatching {
                Socket().use { s ->
                    s.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 400)
                    s.soTimeout = timeoutMs
                    val writer = BufferedWriter(OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8))
                    writer.write(payload.toString())
                    writer.newLine()
                    writer.flush()
                    val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                    val line = reader.readLine() ?: return@runCatching null
                    JSONObject(line)
                }
            }.getOrNull()
        }

        fun ping(dataDir: File): JSONObject? = request(dataDir, JSONObject().put("cmd", "ping"), 1_000)

        fun getActive(dataDir: File): JSONObject? = request(dataDir, JSONObject().put("cmd", "get_active"), 2_000)

        fun syncProject(dataDir: File, projectId: String, xml: String, timeMs: Int? = null): Boolean {
            val req = JSONObject().put("cmd", "sync_project").put("projectId", projectId).put("xml", xml)
            if (timeMs != null) req.put("timeMs", timeMs)
            return request(dataDir, req, 3_000)?.optBoolean("ok") == true
        }

        fun openProject(dataDir: File, projectId: String, timeMs: Int? = null): JSONObject? {
            val req = JSONObject().put("cmd", "open_project").put("projectId", projectId)
            if (timeMs != null) req.put("timeMs", timeMs)
            return request(dataDir, req, 15_000)
        }
    }
}
