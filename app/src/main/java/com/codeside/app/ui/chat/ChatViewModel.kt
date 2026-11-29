package com.codeside.app.ui.chat

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.codeside.app.CodeSideApplication
import com.codeside.app.agent.AgentTools
import com.codeside.app.data.model.ChatMessage
import com.codeside.app.data.model.ChatRole
import com.codeside.app.data.model.ToolCard
import com.codeside.app.data.model.ToolCardState
import com.codeside.app.data.provider.Cancellable
import com.codeside.app.data.provider.ProviderEvent
import com.codeside.app.data.provider.ProviderFactory
import com.codeside.app.data.store.ChatSessionMeta
import com.codeside.app.data.store.ChatStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private fun buildSystemPrompt(workspacePath: String, homePath: String, prefixPath: String): String = """You are CodeSide, an AI coding agent running inside an Android app.
Help the user with coding, debugging, terminal commands, and file tasks in their workspace.
Be clear, concise, and practical. When actions are needed, use available tools.
Available tools: run_command, read_file, write_file, edit_file, list_dir, search, list_granted_folders, read_granted_uri.
Workspace path (file tools and default run_command cwd): $workspacePath
Terminal home: $homePath
Terminal prefix: $prefixPath
For destructive or sensitive actions, be careful and explain what you are doing.
When showing code or commands, use markdown formatting."""

data class PendingToolApproval(
    val call: ProviderEvent.ToolCall,
)

data class ChatUiState(
    val messages: List<ChatMessage> = emptyList(),
    val input: String = "",
    val isStreaming: Boolean = false,
    val error: String? = null,
    val pendingApproval: PendingToolApproval? = null,
    val sessions: List<ChatSessionMeta> = emptyList(),
    val activeSessionId: String? = null,
)

class ChatViewModel(app: Application) : AndroidViewModel(app) {
    private val settingsStore = (app as CodeSideApplication).settingsStore
    private val agentTools = AgentTools(app.applicationContext)
    private val chatStore = ChatStore(app.applicationContext)
    private val json = Json { ignoreUnknownKeys = true }
    private val _uiState = MutableStateFlow(ChatUiState())
    val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()

    private var currentCall: Cancellable? = null
    private var toolJob: kotlinx.coroutines.Job? = null
    private var streamGeneration: Long = 0L

    private val pendingToolCalls = mutableListOf<ProviderEvent.ToolCall>()
    private var pendingExecution: MutableList<ProviderEvent.ToolCall> = mutableListOf()
    private val completedToolMessages = mutableListOf<ChatMessage>()
    private var toolStepCount: Int = 0
    private val maxToolSteps: Int = 12
    private var toolLoopActive: Boolean = false

    init {
        viewModelScope.launch(Dispatchers.IO) {
            val sessions = chatStore.loadSessions()
            val active = sessions.firstOrNull()
            val messages = active?.let { chatStore.loadSession(it.id)?.messages }.orEmpty()
            viewModelScope.launch(Dispatchers.Main) {
                _uiState.update { state ->
                    if (state.messages.isEmpty() && !state.isStreaming) {
                        state.copy(messages = messages, sessions = sessions, activeSessionId = active?.id)
                    } else state.copy(sessions = sessions, activeSessionId = state.activeSessionId ?: active?.id)
                }
            }
        }
    }

    fun onInputChange(value: String) {
        _uiState.update { it.copy(input = value) }
    }

    fun clearError() {
        _uiState.update { it.copy(error = null) }
    }

    fun retry() {
        if (_uiState.value.isStreaming) return
        toolStepCount = 0
        _uiState.update { state ->
            val msgs = state.messages.toMutableList()
            val last = msgs.lastOrNull()
            if (last != null && last.role == ChatRole.ASSISTANT && (last.content.startsWith("Error:") || last.content.isBlank())) {
                msgs.removeAt(msgs.lastIndex)
            }
            state.copy(messages = msgs, error = null)
        }
        startAssistantResponse()
    }

    fun regenerate() {
        if (_uiState.value.isStreaming) return
        toolStepCount = 0
        val msgs = _uiState.value.messages.toMutableList()
        val lastUserIdx = msgs.indexOfLast { it.role == ChatRole.USER }
        if (lastUserIdx < 0) return
        while (msgs.size > lastUserIdx + 1) msgs.removeAt(msgs.lastIndex)
        _uiState.update { it.copy(messages = msgs, error = null) }
        startAssistantResponse()
    }

    fun newChat() {
        stop()
        viewModelScope.launch(Dispatchers.IO) {
            val session = chatStore.createSession()
            val sessions = chatStore.loadSessions()
            viewModelScope.launch(Dispatchers.Main) {
                _uiState.update { it.copy(messages = emptyList(), input = "", error = null, pendingApproval = null, isStreaming = false, sessions = sessions, activeSessionId = session.id) }
            }
        }
    }

    fun switchSession(id: String) {
        if (id == _uiState.value.activeSessionId || _uiState.value.isStreaming) return
        viewModelScope.launch(Dispatchers.IO) {
            val session = chatStore.loadSession(id) ?: return@launch
            val sessions = chatStore.loadSessions()
            viewModelScope.launch(Dispatchers.Main) {
                _uiState.update { it.copy(messages = session.messages, sessions = sessions, activeSessionId = id, error = null, pendingApproval = null, input = it.input) }
            }
        }
    }

    fun deleteSession(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            chatStore.deleteSession(id)
            var sessions = chatStore.loadSessions()
            if (sessions.isEmpty()) {
                chatStore.createSession()
                sessions = chatStore.loadSessions()
            }
            val activeId = if (_uiState.value.activeSessionId == id) sessions.firstOrNull()?.id else _uiState.value.activeSessionId
            val messages = activeId?.let { chatStore.loadSession(it)?.messages }.orEmpty()
            viewModelScope.launch(Dispatchers.Main) {
                _uiState.update { it.copy(sessions = sessions, activeSessionId = activeId, messages = if (it.activeSessionId == id) messages else it.messages) }
            }
        }
    }

    fun renameSession(id: String, title: String) {
        viewModelScope.launch(Dispatchers.IO) {
            chatStore.renameSession(id, title)
            val sessions = chatStore.loadSessions()
            viewModelScope.launch(Dispatchers.Main) { _uiState.update { it.copy(sessions = sessions) } }
        }
    }

    fun exportSessionMarkdown(id: String, onResult: (String) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val session = chatStore.loadSession(id) ?: return@launch
            val md = buildString {
                appendLine("# ${session.title}")
                appendLine()
                session.messages.forEach { m ->
                    val role = when (m.role) {
                        ChatRole.USER -> "User"
                        ChatRole.ASSISTANT -> "Assistant"
                        ChatRole.TOOL -> "Tool"
                        ChatRole.SYSTEM -> "System"
                    }
                    appendLine("## $role")
                    if (m.content.isNotBlank()) appendLine(m.content)
                    if (m.thinking.isNotBlank()) { appendLine(); appendLine("<thinking>"); appendLine(m.thinking); appendLine("</thinking>") }
                    appendLine()
                }
            }
            viewModelScope.launch(Dispatchers.Main) { onResult(md) }
        }
    }

    private fun persist() {
        val snapshot = _uiState.value.messages
        val sessionId = _uiState.value.activeSessionId
        viewModelScope.launch(Dispatchers.IO) {
            val sessions = chatStore.loadSessions()
            val id = sessionId ?: sessions.firstOrNull()?.id ?: chatStore.createSession().id
            val existing = chatStore.loadSession(id)
            val title = existing?.title?.takeIf { it != "New chat" } ?: snapshot.firstOrNull { it.role == ChatRole.USER }?.content?.trim()?.replace("\n", " ")?.take(48).orEmpty().ifBlank { "New chat" }
            val now = System.currentTimeMillis()
            chatStore.saveSession(
                com.codeside.app.data.model.ChatSession(
                    id = id,
                    title = title,
                    createdAt = existing?.createdAt ?: now,
                    updatedAt = now,
                    messages = snapshot,
                )
            )
            val updatedSessions = chatStore.loadSessions()
            viewModelScope.launch(Dispatchers.Main) {
                _uiState.update { it.copy(sessions = updatedSessions, activeSessionId = id) }
            }
        }
    }

    private fun maybeGenerateTitle() {
        if (!settingsStore.state.value.autoGenerateChatTitles) return
        val state = _uiState.value
        val sessionId = state.activeSessionId ?: return
        val session = state.sessions.firstOrNull { it.id == sessionId } ?: return
        if (session.title != "New chat") return
        val userMsg = state.messages.firstOrNull { it.role == ChatRole.USER }?.content.orEmpty()
        val assistantMsg = state.messages.lastOrNull { it.role == ChatRole.ASSISTANT }?.content.orEmpty()
        if (userMsg.isBlank() || assistantMsg.isBlank()) return
        val profile = settingsStore.activeProfile() ?: return
        if (profile.apiKey.isBlank() && profile.type != com.codeside.app.data.model.ProviderType.CUSTOM) return

        viewModelScope.launch(Dispatchers.IO) {
            val prompt = listOf(
                ChatMessage(role = ChatRole.SYSTEM, content = "Generate a very short chat title (3-6 words). Return only the title, no quotes."),
                ChatMessage(role = ChatRole.USER, content = "User: ${userMsg.take(500)}\nAssistant: ${assistantMsg.take(500)}"),
            )
            val sb = StringBuilder()
            val client = ProviderFactory.get(profile.type)
            client.streamChat(profile, prompt) { event ->
                if (event is ProviderEvent.TextDelta) sb.append(event.text)
                if (event is ProviderEvent.Done || event is ProviderEvent.Error) {
                    val title = sb.toString().trim().replace("\n", " ").trim('"', '\'').take(60)
                    if (title.isNotBlank()) {
                        viewModelScope.launch(Dispatchers.IO) {
                            chatStore.renameSession(sessionId, title)
                            val sessions = chatStore.loadSessions()
                            viewModelScope.launch(Dispatchers.Main) {
                                _uiState.update { it.copy(sessions = sessions) }
                            }
                        }
                    }
                }
            }
        }
    }

    fun send() {
        val text = _uiState.value.input.trim()
        if (text.isBlank() || _uiState.value.isStreaming) return
        toolStepCount = 0
        val userMsg = ChatMessage(role = ChatRole.USER, content = text)
        _uiState.update { it.copy(messages = it.messages + userMsg, input = "", error = null) }
        persist()
        startAssistantResponse()
    }

    private fun startAssistantResponse() {
        val profile = settingsStore.activeProfile()
        if (profile == null) {
            _uiState.update { it.copy(error = "No active provider profile. Add one in Settings.") }
            return
        }
        if (profile.apiKey.isBlank() && profile.type != com.codeside.app.data.model.ProviderType.CUSTOM) {
            _uiState.update { it.copy(error = "API key missing for ${profile.name}.") }
            return
        }
        if (profile.baseUrl.isBlank() || profile.model.isBlank()) {
            _uiState.update { it.copy(error = "Profile is incomplete: base URL and model are required.") }
            return
        }

        val assistantMsg = ChatMessage(role = ChatRole.ASSISTANT, content = "", isStreaming = true, model = profile.model)
        pendingToolCalls.clear()
        val generation = ++streamGeneration
        _uiState.update { state ->
            state.copy(
                messages = state.messages.map { if (it.isStreaming) it.copy(isStreaming = false) else it } + assistantMsg,
                isStreaming = true,
                error = null,
            )
        }

        val filesDir = getApplication<Application>().filesDir
        val system = ChatMessage(
            role = ChatRole.SYSTEM,
            content = buildSystemPrompt(
                workspacePath = agentTools.workspace.root.absolutePath,
                homePath = java.io.File(filesDir, "home").absolutePath,
                prefixPath = java.io.File(filesDir, "usr").absolutePath,
            ),
        )
        val messagesForApi = listOf(system) + _uiState.value.messages.filter { !it.isStreaming && it.role != ChatRole.SYSTEM }
        val client = ProviderFactory.get(profile.type)
        currentCall = client.streamChat(profile, messagesForApi) { event ->
            viewModelScope.launch(Dispatchers.Main) {
                if (generation == streamGeneration) handleEvent(event)
            }
        }
    }

    fun stop() {
        streamGeneration++
        toolLoopActive = false
        currentCall?.cancel()
        currentCall = null
        toolJob?.cancel()
        toolJob = null
        pendingToolCalls.clear()
        pendingExecution.clear()
        completedToolMessages.clear()
        toolStepCount = 0
        _uiState.update { state ->
            state.copy(
                isStreaming = false,
                pendingApproval = null,
                messages = state.messages.map { if (it.isStreaming) it.copy(isStreaming = false) else it },
            )
        }
    }

    private fun handleEvent(event: ProviderEvent) {
        when (event) {
            is ProviderEvent.TextDelta -> updateStreaming { it.copy(content = it.content + event.text) }
            is ProviderEvent.ThinkingDelta -> updateStreaming { it.copy(thinking = it.thinking + event.text) }
            is ProviderEvent.ToolCall -> {
                pendingToolCalls += event
                updateStreaming {
                    it.copy(
                        toolCards = it.toolCards + ToolCard(
                            toolCallId = event.id,
                            title = event.name,
                            detail = event.arguments,
                            state = ToolCardState.RUNNING,
                        )
                    )
                }
            }
            is ProviderEvent.Error -> {
                currentCall = null
                toolLoopActive = false
                toolJob?.cancel()
                toolJob = null
                pendingToolCalls.clear()
                pendingExecution.clear()
                completedToolMessages.clear()
                _uiState.update { state ->
                    state.copy(
                        isStreaming = false,
                        pendingApproval = null,
                        error = event.message,
                        messages = state.messages.map { msg ->
                            if (msg.isStreaming) msg.copy(isStreaming = false, content = msg.content.ifBlank { "Error: ${event.message}" }) else msg
                        },
                    )
                }
            }
            ProviderEvent.Done -> {
                currentCall = null
                val calls = pendingToolCalls.toList()
                pendingToolCalls.clear()
                _uiState.update { state ->
                    state.copy(
                        isStreaming = calls.isNotEmpty(),
                        messages = state.messages.map { if (it.isStreaming) it.copy(isStreaming = false) else it },
                    )
                }
                if (calls.isNotEmpty()) {
                    executeToolCalls(calls)
                } else {
                    persist()
                    maybeGenerateTitle()
                }
            }
        }
    }

    private fun executeToolCalls(calls: List<ProviderEvent.ToolCall>) {
        if (toolStepCount >= maxToolSteps) {
            _uiState.update { state ->
                state.copy(
                    isStreaming = false,
                    error = "Tool step limit reached ($maxToolSteps). Stopping to prevent an infinite loop.",
                )
            }
            persist()
            return
        }
        toolStepCount++
        toolLoopActive = true
        val toolInfos = calls.map {
            com.codeside.app.data.model.ToolCallInfo(
                id = it.id,
                name = it.name,
                arguments = it.arguments,
                thoughtSignature = it.thoughtSignature,
            )
        }
        _uiState.update { state ->
            val idx = state.messages.indexOfLast { it.role == ChatRole.ASSISTANT }
            if (idx < 0) return@update state
            val updated = state.messages.toMutableList()
            updated[idx] = updated[idx].copy(toolCalls = toolInfos)
            state.copy(messages = updated, isStreaming = true)
        }
        pendingExecution = calls.toMutableList()
        completedToolMessages.clear()
        processNextTool()
    }

    private fun needsApproval(name: String): Boolean {
        if (settingsStore.state.value.allowedTools.contains(name)) return false
        return name == "run_command" || name == "write_file" || name == "edit_file" || name == "read_granted_uri"
    }

    fun allowToolAlways(name: String) {
        settingsStore.allowTool(name)
        approvePendingTool()
    }

    private fun processNextTool() {
        if (!toolLoopActive) return
        val next = pendingExecution.firstOrNull() ?: run {
            val msgs = completedToolMessages.toList()
            completedToolMessages.clear()
            toolLoopActive = false
            _uiState.update { state ->
                state.copy(
                    messages = (state.messages + msgs).map { if (it.isStreaming) it.copy(isStreaming = false) else it },
                    isStreaming = false,
                )
            }
            persist()
            if (toolStepCount >= maxToolSteps) {
                _uiState.update { it.copy(error = "Tool step limit reached ($maxToolSteps). Stopping to prevent an infinite loop.") }
                return
            }
            startAssistantResponse()
            return
        }
        if (needsApproval(next.name)) {
            _uiState.update { it.copy(pendingApproval = PendingToolApproval(next)) }
            return
        }
        executeApprovedTool(next)
    }

    fun approvePendingTool() {
        val pending = _uiState.value.pendingApproval ?: return
        _uiState.update { it.copy(pendingApproval = null) }
        executeApprovedTool(pending.call)
    }

    fun denyPendingTool() {
        val pending = _uiState.value.pendingApproval ?: return
        _uiState.update { it.copy(pendingApproval = null) }
        if (!toolLoopActive) return
        pendingExecution.removeAll { it.id == pending.call.id }
        completedToolMessages += ChatMessage(
            role = ChatRole.TOOL,
            content = "Denied by user.",
            toolCallId = pending.call.id,
            toolName = pending.call.name,
            toolArgs = pending.call.arguments,
        )
        markToolCard(pending.call.id, pending.call.name, ToolCardState.ERROR, "Denied by user.")
        processNextTool()
    }

    private fun executeApprovedTool(call: ProviderEvent.ToolCall) {
        pendingExecution.removeAll { it.id == call.id }
        toolJob?.cancel()
        toolJob = viewModelScope.launch(Dispatchers.Default) {
            val result = runTool(call.name, call.arguments)
            if (!toolLoopActive) return@launch
            val status = if (result.ok) ToolCardState.DONE else ToolCardState.ERROR
            completedToolMessages += ChatMessage(
                role = ChatRole.TOOL,
                content = result.output,
                toolCallId = call.id,
                toolName = call.name,
                toolArgs = call.arguments,
            )
            launch(Dispatchers.Main) {
                if (!toolLoopActive) return@launch
                markToolCard(call.id, call.name, status, result.output.take(4000))
                processNextTool()
            }
        }
    }

    private fun markToolCard(toolCallId: String, name: String, status: ToolCardState, detail: String) {
        _uiState.update { state ->
            val idx = state.messages.indexOfLast { it.role == ChatRole.ASSISTANT && it.toolCards.isNotEmpty() }
            if (idx < 0) return@update state
            val updated = state.messages.toMutableList()
            val msg = updated[idx]
            var marked = false
            val cards = msg.toolCards.map { c ->
                val idMatch = toolCallId.isNotBlank() && c.toolCallId == toolCallId
                val fallbackMatch = toolCallId.isBlank() && c.toolCallId.isBlank() && c.title == name && c.state == ToolCardState.RUNNING
                if (!marked && (idMatch || fallbackMatch) && c.state == ToolCardState.RUNNING) {
                    marked = true
                    c.copy(state = status, detail = detail)
                } else c
            }
            updated[idx] = msg.copy(toolCards = cards)
            state.copy(messages = updated)
        }
    }

    private fun runTool(name: String, argsJson: String): com.codeside.app.agent.ToolResult {
        val args = runCatching { json.parseToJsonElement(argsJson).jsonObject }.getOrElse {
            return com.codeside.app.agent.ToolResult(false, "Invalid tool arguments JSON: ${it.message}")
        }
        fun s(key: String) = args[key]?.jsonPrimitive?.contentOrNull ?: ""
        return when (name) {
            "run_command" -> {
                val command = s("command")
                if (command.isBlank()) return com.codeside.app.agent.ToolResult(false, "run_command requires 'command'")
                agentTools.runCommand(command = command, cwd = s("cwd").ifBlank { "." })
            }
            "read_file" -> {
                val path = s("path")
                if (path.isBlank()) return com.codeside.app.agent.ToolResult(false, "read_file requires 'path'")
                agentTools.readFile(path)
            }
            "write_file" -> {
                val path = s("path")
                if (path.isBlank()) return com.codeside.app.agent.ToolResult(false, "write_file requires 'path'")
                if (!args.containsKey("content")) return com.codeside.app.agent.ToolResult(false, "write_file requires 'content'")
                agentTools.writeFile(path, s("content"))
            }
            "edit_file" -> {
                val path = s("path")
                if (path.isBlank()) return com.codeside.app.agent.ToolResult(false, "edit_file requires 'path'")
                if (!args.containsKey("oldString") || !args.containsKey("newString")) {
                    return com.codeside.app.agent.ToolResult(false, "edit_file requires 'oldString' and 'newString'")
                }
                agentTools.editFile(path, s("oldString"), s("newString"))
            }
            "list_dir" -> agentTools.listDir(s("path").ifBlank { "." })
            "search" -> {
                val query = s("query")
                if (query.isBlank()) return com.codeside.app.agent.ToolResult(false, "search requires 'query'")
                agentTools.search(query, s("path").ifBlank { "." })
            }
            "list_granted_folders" -> agentTools.listGrantedFolders()
            "read_granted_uri" -> {
                val uri = s("uri")
                if (uri.isBlank()) return com.codeside.app.agent.ToolResult(false, "read_granted_uri requires 'uri'")
                agentTools.readGrantedUri(uri)
            }
            else -> com.codeside.app.agent.ToolResult(false, "Unknown tool: $name")
        }
    }

    private fun updateStreaming(transform: (ChatMessage) -> ChatMessage) {
        _uiState.update { state ->
            val idx = state.messages.indexOfLast { it.isStreaming }
            if (idx < 0) return@update state
            val updated = state.messages.toMutableList()
            updated[idx] = transform(updated[idx])
            state.copy(messages = updated)
        }
    }
}
