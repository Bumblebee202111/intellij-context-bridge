package com.github.bumblebee202111.intellijcontextbridge.server

import com.github.bumblebee202111.intellijcontextbridge.commands.SyncCommand
import com.github.bumblebee202111.intellijcontextbridge.context.core.AiPayload
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.util.Disposer
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.*
import io.ktor.server.cio.*
import io.ktor.server.engine.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

data class BrowserTab(
    val id: String,
    val pathname: String,
    val title: String,
    val isConnected: Boolean = true
) {
    override fun toString(): String = if (isConnected) title else "$title (Disconnected)"
}

@Service(Service.Level.APP)
class ContextBridgeServer(private val scope: CoroutineScope) : Disposable {

    companion object {
        private const val ALLOWED_WS_ORIGIN = "https://aistudio.google.com"
        private const val MAX_WS_FRAME_SIZE_BYTES = 64L * 1024L * 1024L
    }

    private data class TabBinding(
        val ownerId: String,
        val onRevoked: () -> Unit
    )

    private val started = AtomicBoolean(false)
    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    private val json = Json { ignoreUnknownKeys = true }

    private val activeTabs = ConcurrentHashMap<String, BrowserTab>()
    private val tabSessions = ConcurrentHashMap<String, DefaultWebSocketServerSession>()
    private val tabOwners = ConcurrentHashMap<String, TabBinding>()

    private val tabsListeners = CopyOnWriteArrayList<(List<BrowserTab>) -> Unit>()
    private val messageListeners = CopyOnWriteArrayList<(String, String) -> Unit>()
    private val handshakeListeners = CopyOnWriteArrayList<(BrowserTab) -> Unit>()
    private val diagnosticListeners = CopyOnWriteArrayList<(String, String) -> Unit>()

    fun addTabsListener(parentDisposable: Disposable, listener: (List<BrowserTab>) -> Unit) {
        tabsListeners.add(listener)
        Disposer.register(parentDisposable) { tabsListeners.remove(listener) }
    }

    fun addMessageListener(parentDisposable: Disposable, listener: (String, String) -> Unit) {
        messageListeners.add(listener)
        Disposer.register(parentDisposable) { messageListeners.remove(listener) }
    }

    fun addHandshakeListener(parentDisposable: Disposable, listener: (BrowserTab) -> Unit) {
        handshakeListeners.add(listener)
        Disposer.register(parentDisposable) { handshakeListeners.remove(listener) }
    }

    fun addDiagnosticListener(parentDisposable: Disposable, listener: (String, String) -> Unit) {
        diagnosticListeners.add(listener)
        Disposer.register(parentDisposable) { diagnosticListeners.remove(listener) }
    }

    fun sendDiagnosticRun(tabId: String) {
        sendEnvelope(tabId, buildJsonObject { put("type", "diagnostic_run") })
    }

    fun sendPayload(tabId: String, payload: AiPayload) {
        sendEnvelope(tabId, buildJsonObject {
            put("type", "payload")
            put("payload", json.encodeToJsonElement(payload))
        })
    }

    fun sendCommands(tabId: String, commands: List<SyncCommand>) {
        sendEnvelope(tabId, buildJsonObject {
            put("type", "commands")
            put("commands", json.encodeToJsonElement(commands))
        })
    }

    fun getActiveTabs(): List<BrowserTab> = activeTabs.values.toList()

    fun isTabConnected(tabId: String?): Boolean = tabId != null && activeTabs.containsKey(tabId)

    fun isTabOwned(tabId: String): Boolean = tabOwners.containsKey(tabId)

    fun isTabOwnedBy(tabId: String?, ownerId: String): Boolean {
        return tabId != null && tabOwners[tabId]?.ownerId == ownerId
    }

    fun claimTab(tabId: String, ownerId: String, projectName: String, onRevoked: () -> Unit) {
        val previous = tabOwners.put(tabId, TabBinding(ownerId, onRevoked))
        if (previous != null && previous.ownerId != ownerId) {
            previous.onRevoked()
        }
        sendEnvelope(tabId, buildJsonObject {
            put("type", "bound")
            put("projectName", projectName)
        })
    }

    fun releaseTab(tabId: String, ownerId: String) {
        var released = false
        tabOwners.computeIfPresent(tabId) { _, existing ->
            if (existing.ownerId == ownerId) {
                released = true
                null
            } else {
                existing
            }
        }
        if (released) {
            sendEnvelope(tabId, buildJsonObject { put("type", "unbound") })
        }
    }

    fun start() {
        if (!started.compareAndSet(false, true)) return

        scope.launch {
            var assignedPort: Int? = null

            for (port in 37373..37382) {
                try {
                    ServerSocket(port, 50, InetAddress.getLoopbackAddress()).use { }
                    assignedPort = port
                    break
                } catch (e: Exception) {
                    // Port is in use, try the next one
                }
            }

            if (assignedPort == null) {
                thisLogger().error("Failed to start ContextBridgeServer: All ports 37373-37382 are in use.")
                started.set(false)
                return@launch
            }

            try {
                server = embeddedServer(CIO, port = assignedPort, host = "127.0.0.1") {
                    install(WebSockets) {
                        pingPeriod = 15.seconds
                        timeout = 15.seconds
                        maxFrameSize = MAX_WS_FRAME_SIZE_BYTES
                        masking = false
                    }

                    routing {
                        post("/mcp") {
                            McpHandler.handlePost(call)
                        }
                        get("/mcp") {
                            call.respond(HttpStatusCode.MethodNotAllowed)
                        }
                        delete("/mcp") {
                            call.respond(HttpStatusCode.MethodNotAllowed)
                        }

                        route("/ai-bridge") {
                            intercept(ApplicationCallPipeline.Plugins) {
                                val origin = call.request.headers[HttpHeaders.Origin]
                                if (origin == null || !origin.equals(ALLOWED_WS_ORIGIN, ignoreCase = true)) {
                                    call.respond(HttpStatusCode.Forbidden)
                                    finish()
                                    return@intercept
                                }
                            }

                            webSocket {
                                var currentTabId: String? = null
                                try {
                                    for (frame in incoming) {
                                        if (frame is Frame.Text) {
                                            val text = frame.readText()
                                            val envelope = runCatching {
                                                json.parseToJsonElement(text) as? JsonObject
                                            }.getOrNull() ?: continue

                                            when (envelope["type"]?.jsonPrimitive?.contentOrNull) {
                                                "handshake" -> {
                                                    val tabId = envelope["tabId"]?.jsonPrimitive?.contentOrNull ?: continue
                                                    val pathname = envelope["pathname"]?.jsonPrimitive?.contentOrNull ?: continue
                                                    val title = envelope["title"]?.jsonPrimitive?.contentOrNull ?: continue
                                                    currentTabId = tabId
                                                    val tab = BrowserTab(tabId, pathname, title)
                                                    activeTabs[tabId] = tab
                                                    tabSessions[tabId] = this@webSocket
                                                    notifyTabsChanged()

                                                    handshakeListeners.forEach { it.invoke(tab) }
                                                }
                                                "diagnostic_result" -> {
                                                    val reportJson = envelope["report"]?.toString() ?: continue
                                                    currentTabId?.let { tabId ->
                                                        diagnosticListeners.forEach { it.invoke(tabId, reportJson) }
                                                    }
                                                }
                                                "response" -> {
                                                    val markdown = envelope["markdown"]?.jsonPrimitive?.contentOrNull ?: continue
                                                    currentTabId?.let { tabId ->
                                                        messageListeners.forEach { it.invoke(tabId, markdown) }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                } finally {
                                    currentTabId?.let { id ->
                                        if (tabSessions.remove(id, this@webSocket)) {
                                            activeTabs.remove(id)
                                            tabOwners.remove(id)
                                        }
                                    }
                                    notifyTabsChanged()
                                }
                            }
                        }
                    }
                }
                server?.start(wait = false)
                thisLogger().info("ContextBridgeServer successfully bound to port $assignedPort")

            } catch (e: Exception) {
                thisLogger().error("ContextBridgeServer crashed during startup on port $assignedPort: ${e.message}")
                server = null
                started.set(false)
            }
        }
    }

    private fun notifyTabsChanged() {
        val tabs = getActiveTabs()
        tabsListeners.forEach { it.invoke(tabs) }
    }

    private fun sendEnvelope(tabId: String, envelope: JsonObject) {
        val session = tabSessions[tabId]
        if (session != null) {
            val payload = envelope.toString()
            scope.launch {
                try {
                    session.send(payload)
                } catch (e: Exception) {
                    thisLogger().warn("Failed to send message to tab $tabId")
                }
            }
        }
    }

    override fun dispose() {
        server?.stop(1000, 2000)
        server = null
        started.set(false)
        activeTabs.clear()
        tabSessions.clear()
        tabOwners.clear()
        notifyTabsChanged()
    }
}