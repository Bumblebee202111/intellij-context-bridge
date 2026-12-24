package com.github.bumblebee202111.intellijcontextbridge.server

import com.github.bumblebee202111.intellijcontextbridge.commands.CommandRegistryService
import com.github.bumblebee202111.intellijcontextbridge.commands.SlashCommand
import com.github.bumblebee202111.intellijcontextbridge.commands.SyncCommand
import com.github.bumblebee202111.intellijcontextbridge.context.core.AiPayload
import com.github.bumblebee202111.intellijcontextbridge.diagnostics.DiagnosticReport
import com.github.bumblebee202111.intellijcontextbridge.parser.FillCommitMessageTool
import com.github.bumblebee202111.intellijcontextbridge.parser.ReadFileTool
import com.github.bumblebee202111.intellijcontextbridge.parser.ToolParser
import com.github.bumblebee202111.intellijcontextbridge.state.ContextState
import com.github.bumblebee202111.intellijcontextbridge.vcs.CommitBridgeService
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.CopyOnWriteArrayList

@Service(Service.Level.PROJECT)
class BridgeSessionService(private val project: Project) : Disposable {

    companion object {
        private val GENERIC_CHAT_TITLES = setOf("Playground", "New Chat", "Untitled prompt")
    }

    private val ownerId: String = project.locationHash
    private val server = ApplicationManager.getApplication().getService(ContextBridgeServer::class.java)
    private val contextState = project.service<ContextState>()
    private val commandRegistry = project.service<CommandRegistryService>()
    private val jsonParser = Json { ignoreUnknownKeys = true }

    private val stateListeners = CopyOnWriteArrayList<() -> Unit>()
    private val responseListeners = CopyOnWriteArrayList<() -> Unit>()

    var activeTabId: String? = null
        private set
    private var activeTabPathname: String? = null

    init {
        server.start()
        server.addTabsListener(this, ::handleTabsChanged)
        server.addHandshakeListener(this, ::handleTabHandshake)
        server.addMessageListener(this) { tabId, markdownText ->
            if (tabId == activeTabId && server.isTabOwnedBy(tabId, ownerId)) {
                processIncomingResponse(markdownText, fromWebSocket = true)
            }
        }
        commandRegistry.addChangeListener(this, ::handleCommandsChanged)
        handleTabsChanged(server.getActiveTabs())
    }

    fun addStateListener(parentDisposable: Disposable, listener: () -> Unit) {
        stateListeners.add(listener)
        Disposer.register(parentDisposable) { stateListeners.remove(listener) }
    }

    fun addResponseListener(parentDisposable: Disposable, listener: () -> Unit) {
        responseListeners.add(listener)
        Disposer.register(parentDisposable) { responseListeners.remove(listener) }
    }

    fun processIncomingResponse(markdownText: String, fromWebSocket: Boolean) {
        if (markdownText.isBlank()) return

        val tools = ToolParser.parse(markdownText)
        val commitTools = tools.filterIsInstance<FillCommitMessageTool>()
        commitTools.forEach {
            project.service<CommitBridgeService>().injectCommitMessage(it.message)
        }

        val nonCommitTools = tools.filterNot { it is FillCommitMessageTool }
        if (fromWebSocket && commitTools.isNotEmpty() && nonCommitTools.isEmpty()) {
            return
        }

        contextState.addModelTurn(markdownText)

        val readPaths = nonCommitTools.filterIsInstance<ReadFileTool>()
            .flatMap { it.paths }
            .distinct()

        if (readPaths.isNotEmpty()) {
            contextState.scope.launch {
                val resolved = contextState.resolvePathsRefreshing(readPaths)
                readAction {
                    contextState.addOrStageFiles(
                        files = resolved,
                        stage = true,
                        clearStaged = false,
                        promoteDirsToProjectRoot = true,
                        selectExternalDirs = true
                    )
                }
                notifyResponseProcessed()
            }
        } else {
            notifyResponseProcessed()
        }
    }

    fun isBoundTabConnected(): Boolean {
        return server.isTabConnected(activeTabId) && server.isTabOwnedBy(activeTabId, ownerId)
    }

    fun getDisplayTabs(): List<BrowserTab> {
        val activeTabs = server.getActiveTabs()
        val boundId = activeTabId
        if (boundId != null && activeTabs.none { it.id == boundId }) {
            val disconnectedTab = BrowserTab(
                id = boundId,
                pathname = activeTabPathname ?: contextState.state.boundTabPathname,
                title = contextState.state.boundTabTitle,
                isConnected = false
            )
            return activeTabs + disconnectedTab
        }
        return activeTabs
    }

    fun changeBinding(newId: String?, newPathname: String, newTitle: String) {
        val oldId = activeTabId
        if (oldId != null && oldId != newId) {
            server.releaseTab(oldId, ownerId)
        }
        if (newId.isNullOrEmpty()) {
            activeTabId = null
            activeTabPathname = null
            contextState.state.boundTabTitle = ""
            contextState.state.boundTabPathname = ""
        } else {
            val needsClaim = oldId != newId || !server.isTabOwnedBy(newId, ownerId)
            activeTabId = newId
            activeTabPathname = newPathname
            contextState.state.boundTabTitle = newTitle
            contextState.state.boundTabPathname = newPathname
            if (needsClaim) {
                server.claimTab(newId, ownerId, project.name, ::handleBindingRevoked)
                if (commandRegistry.isLoaded) {
                    sendCommandsToTab(newId, commandRegistry.getCommands())
                }
            }
        }
        notifyStateChanged()
    }

    private fun handleBindingRevoked() {
        activeTabId = null
        activeTabPathname = null
        contextState.state.boundTabTitle = ""
        contextState.state.boundTabPathname = ""
        notifyStateChanged()
    }

    fun sendPayload(payload: AiPayload): Boolean {
        val tabId = activeTabId ?: return false
        if (!isBoundTabConnected()) return false
        val jsonString = Json.encodeToString(payload)
        server.sendToTab(tabId, jsonString)
        return true
    }

    fun runDiagnostics(
        parentDisposable: Disposable,
        tabId: String? = activeTabId,
        onResult: (Result<DiagnosticReport>) -> Unit
    ) {
        val targetTabId = tabId ?: return
        server.addDiagnosticListener(parentDisposable) { incomingTabId, json ->
            if (incomingTabId == targetTabId) {
                val result = runCatching {
                    jsonParser.decodeFromString<DiagnosticReport>(json)
                }.recoverCatching { e ->
                    throw IllegalArgumentException(
                        "Failed to parse diagnostic report:\n${e.message}\n\nRaw JSON:\n$json",
                        e
                    )
                }
                onResult(result)
            }
        }
        server.sendDiagnosticRun(targetTabId)
    }

    private fun handleTabsChanged(tabs: List<BrowserTab>) {
        if (!isBoundTabConnected()) {
            val match = findAutoRebindCandidate(tabs)
            if (match != null) {
                changeBinding(match.id, match.pathname, match.title)
                return
            }
        }
        notifyStateChanged()
    }

    private fun handleTabHandshake(tab: BrowserTab) {
        if (tab.id == activeTabId) {
            val promotedNewChat = !isSavedChatPathname(activeTabPathname) && isSavedChatPathname(tab.pathname)
            if (tab.pathname == activeTabPathname || promotedNewChat) {
                changeBinding(tab.id, tab.pathname, tab.title)
            } else {
                changeBinding(null, "", "")
            }
        } else if (!isBoundTabConnected() && matchesPersistedSavedChat(tab) && !server.isTabOwned(tab.id)) {
            changeBinding(tab.id, tab.pathname, tab.title)
        }
    }

    private fun findAutoRebindCandidate(tabs: List<BrowserTab>): BrowserTab? {
        return tabs.firstOrNull { tab ->
            !server.isTabOwned(tab.id) && matchesPersistedSavedChat(tab)
        }
    }

    private fun matchesPersistedSavedChat(tab: BrowserTab): Boolean {
        if (!isSavedChatPathname(tab.pathname)) return false
        val state = contextState.state
        if (isSavedChatPathname(state.boundTabPathname)) {
            return tab.pathname == state.boundTabPathname
        }
        return state.boundTabPathname.isEmpty() &&
            state.boundTabTitle.isNotEmpty() &&
            state.boundTabTitle !in GENERIC_CHAT_TITLES &&
            tab.title == state.boundTabTitle
    }

    private fun isSavedChatPathname(pathname: String?): Boolean {
        return !pathname.isNullOrBlank() &&
            pathname.startsWith("/prompts/") &&
            !pathname.endsWith("/new_chat")
    }

    private fun handleCommandsChanged(commands: List<SlashCommand>) {
        val boundId = activeTabId
        if (boundId != null && isBoundTabConnected()) {
            sendCommandsToTab(boundId, commands)
        }
    }

    private fun sendCommandsToTab(tabId: String, commands: List<SlashCommand>) {
        val dtos = commands
            .filterNot { it.promptBody.contains("{{vcs_diff}}") }
            .map { SyncCommand(it.name, it.description, it.mode.name, it.promptBody) }
        val json = Json.encodeToString(dtos)
        server.sendToTab(tabId, "[COMMANDS]$json")
    }

    private fun notifyStateChanged() {
        stateListeners.forEach { it() }
    }

    private fun notifyResponseProcessed() {
        responseListeners.forEach { it() }
    }

    override fun dispose() {
        activeTabId?.let { server.releaseTab(it, ownerId) }
        stateListeners.clear()
        responseListeners.clear()
    }
}