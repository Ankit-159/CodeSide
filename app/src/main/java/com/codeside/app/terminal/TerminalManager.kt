package com.codeside.app.terminal

import android.content.Context
import android.os.Build
import com.codeside.app.util.AppLog
import com.termux.terminal.TerminalSessionClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

data class TerminalTabState(
    val id: String,
    val title: String,
    val running: Boolean,
    val usesTermuxSession: Boolean,
)

data class TerminalManagerState(
    val tabs: List<TerminalTabState> = emptyList(),
    val activeTabId: String? = null,
    val systemLines: List<String> = emptyList(),
    val legacyLines: List<String> = emptyList(),
    val legacyInput: String = "",
    val bootstrapped: Boolean = false,
    val allowSystemShell: Boolean = false,
    val status: String? = null,
)

private class LegacySessionState(
    val id: String,
    var title: String,
    var session: TerminalSession? = null,
    val completed: MutableList<String> = mutableListOf(),
    val tail: StringBuilder = StringBuilder(),
    var running: Boolean = false,
)

private class TermuxSessionState(
    val id: String,
    var title: String,
    var session: com.termux.terminal.TerminalSession? = null,
    var running: Boolean = false,
)

class TerminalManager(context: Context) {
    private val appContext = context.applicationContext
    private val envManager = TerminalEnvironment(appContext)
    private val bootstrapManager = BootstrapManager(appContext)
    private val debInstaller = DebInstaller(envManager)
    private val termuxRepo = TermuxRepo()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val systemLines = mutableListOf<String>()
    private val legacyTabs = mutableListOf<LegacySessionState>()
    private val termuxTabs = mutableListOf<TermuxSessionState>()

    private val _state = MutableStateFlow(
        TerminalManagerState(
            systemLines = listOf("CodeSide terminal. ${envManager.bootstrapStatus()}. Press Start."),
            bootstrapped = envManager.isPrefixBootstrapped(),
        )
    )
    val state: StateFlow<TerminalManagerState> = _state.asStateFlow()

    fun environment(): TerminalEnvironment = envManager

    fun setAllowSystemShell(allow: Boolean) {
        _state.update { it.copy(allowSystemShell = allow) }
    }

    fun clearStatus() { _state.update { it.copy(status = null) } }

    fun clearSystemLog() {
        systemLines.clear()
        publish()
    }

    fun newTab(): String {
        val id = UUID.randomUUID().toString()
        if (Build.VERSION.SDK_INT >= 24) {
            termuxTabs += TermuxSessionState(id = id, title = "Session ${termuxTabs.size + 1}")
        } else {
            legacyTabs += LegacySessionState(id = id, title = "Session ${legacyTabs.size + 1}")
        }
        _state.update { it.copy(activeTabId = id) }
        publish()
        return id
    }

    fun ensureActiveTab(): String {
        val active = _state.value.activeTabId
        if (active != null && hasTab(active)) return active
        return _state.value.tabs.firstOrNull()?.id ?: newTab()
    }

    fun switchTab(id: String) {
        if (!hasTab(id)) return
        _state.update { it.copy(activeTabId = id) }
        publish()
    }

    fun closeTab(id: String) {
        legacyTabs.firstOrNull { it.id == id }?.let { tab ->
            tab.session?.close()
            tab.session = null
            tab.running = false
            legacyTabs.remove(tab)
        }
        termuxTabs.firstOrNull { it.id == id }?.let { tab ->
            runCatching { tab.session?.finishIfRunning() }
            tab.session = null
            tab.running = false
            termuxTabs.remove(tab)
        }
        val next = _state.value.tabs.firstOrNull { it.id != id }?.id
        _state.update { it.copy(activeTabId = if (it.activeTabId == id) next else it.activeTabId) }
        publish()
    }

    fun onInputChange(value: String) {
        _state.update { it.copy(legacyInput = value) }
    }

    fun sendInput() {
        val text = _state.value.legacyInput
        if (text.isBlank()) return
        sendLine(text)
        _state.update { it.copy(legacyInput = "") }
    }

    fun sendRaw(text: String) {
        send(text)
    }

    fun send(text: String) {
        val active = _state.value.activeTabId ?: return
        legacyTabs.firstOrNull { it.id == active }?.session?.takeIf { it.isRunning() }?.write(text)
        termuxTabs.firstOrNull { it.id == active }?.session?.takeIf { it.isRunning }?.write(text)
    }

    fun sendLine(text: String) {
        send(text + "\n")
    }

    fun startLegacy(tabId: String = ensureActiveTab()) {
        val tab = legacyTabs.firstOrNull { it.id == tabId } ?: return
        if (tab.running) return
        envManager.ensureDirectories()
        tab.completed.clear()
        tab.tail.clear()
        tab.running = true
        publish()
        val s = TerminalSession(
            onOutput = { text -> scope.launch { appendLegacyOutput(tabId, text) } },
            onExit = { code -> scope.launch { onLegacyExit(tabId, code) } },
        )
        tab.session = s
        try {
            s.start(
                cmd = envManager.shellPath(),
                cwd = envManager.homeDir.absolutePath,
                env = envManager.buildEnv(),
            )
            publish()
        } catch (t: Throwable) {
            AppLog.logThrowable("TerminalManager", "start failed", t)
            tab.running = false
            tab.session = null
            tab.completed.add("[failed to start: ${t.message}]")
            publish(status = "Failed to start terminal: ${t.message}")
        }
    }

    fun stopLegacy(tabId: String = _state.value.activeTabId.orEmpty()) {
        val tab = legacyTabs.firstOrNull { it.id == tabId } ?: return
        tab.session?.close()
        tab.session = null
        tab.running = false
        publish()
    }

    fun clearLegacy(tabId: String = _state.value.activeTabId.orEmpty()) {
        val tab = legacyTabs.firstOrNull { it.id == tabId } ?: return
        tab.completed.clear()
        tab.tail.clear()
        publish()
    }

    fun resizeLegacy(rows: Int, cols: Int, tabId: String = _state.value.activeTabId.orEmpty()) {
        legacyTabs.firstOrNull { it.id == tabId }?.session?.resize(rows, cols)
    }

    fun createTermuxSession(tabId: String, client: TerminalSessionClient): com.termux.terminal.TerminalSession? {
        val tab = termuxTabs.firstOrNull { it.id == tabId } ?: return null
        runCatching { tab.session?.finishIfRunning() }
        envManager.ensureDirectories()
        return try {
            val session = com.termux.terminal.TerminalSession(
                envManager.shellPath(),
                envManager.homeDir.absolutePath,
                arrayOf<String>(),
                envManager.buildEnv(),
                2000,
                client,
            )
            tab.session = session
            tab.running = true
            publish(status = null)
            session
        } catch (t: Throwable) {
            AppLog.logThrowable("TerminalManager", "createTermuxSession failed", t)
            tab.session = null
            tab.running = false
            publish(status = "Failed to start terminal: ${t.message}")
            null
        }
    }

    fun onTermuxSessionFinished(tabId: String) {
        val tab = termuxTabs.firstOrNull { it.id == tabId } ?: return
        tab.running = false
        tab.session = null
        publish()
    }

    fun getTermuxSession(tabId: String): com.termux.terminal.TerminalSession? =
        termuxTabs.firstOrNull { it.id == tabId }?.session

    fun activeLegacyLines(): List<String> {
        val tab = legacyTabs.firstOrNull { it.id == _state.value.activeTabId } ?: return emptyList()
        return buildList {
            addAll(tab.completed.takeLast(800))
            if (tab.tail.isNotEmpty()) add(tab.tail.toString())
        }
    }

    fun bootstrap() {
        scope.launch {
            appendSystem("[bootstrap] installing basic prefix...")
            val result = bootstrapManager.ensureBasicBootstrap()
            result.onSuccess { AppLog.log("Bootstrap", it); appendSystem("[bootstrap] $it"); refreshBootstrapState() }
                .onFailure { AppLog.logThrowable("Bootstrap", "basic bootstrap failed", it); appendSystem("[bootstrap] failed: ${it.message}") }
        }
    }

    fun installBootstrap(url: String) {
        val trimmed = url.trim()
        if (trimmed.isBlank()) return
        scope.launch {
            appendSystem("[bootstrap] downloading $trimmed")
            val result = bootstrapManager.installBootstrapZip(trimmed)
            result.onSuccess { AppLog.log("Bootstrap", it); appendSystem("[bootstrap] $it"); refreshBootstrapState() }
                .onFailure { AppLog.logThrowable("Bootstrap", "zip install failed: $trimmed", it); appendSystem("[bootstrap] failed: ${it.message}") }
        }
    }

    fun installDeb(url: String) {
        val trimmed = url.trim()
        if (trimmed.isBlank()) return
        scope.launch {
            appendSystem("[pkg] installing $trimmed")
            val result = debInstaller.installFromUrl(trimmed)
            result.onSuccess { appendSystem("[pkg] $it"); refreshBootstrapState() }
                .onFailure { appendSystem("[pkg] failed: ${it.message}") }
        }
    }

    fun installTermuxPackage(name: String) {
        val pkg = name.trim()
        if (pkg.isBlank()) return
        scope.launch {
            appendSystem("[pkg] resolving $pkg from Termux repo...")
            val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
            val urlResult = termuxRepo.findPackageUrl(pkg, abi)
            urlResult.onFailure { appendSystem("[pkg] resolve failed: ${it.message}") }
                .onSuccess { url ->
                    appendSystem("[pkg] downloading $url")
                    val result = debInstaller.installFromUrl(url)
                    result.onSuccess { appendSystem("[pkg] $it"); refreshBootstrapState() }
                        .onFailure { appendSystem("[pkg] failed: ${it.message}") }
                }
        }
    }

    fun refreshBootstrapState() {
        _state.update { it.copy(bootstrapped = envManager.isPrefixBootstrapped()) }
    }

    private fun appendLegacyOutput(tabId: String, text: String) {
        val tab = legacyTabs.firstOrNull { it.id == tabId } ?: return
        val clean = stripAnsi(text).replace("\r", "")
        tab.tail.append(clean)
        val parts = tab.tail.toString().split('\n')
        tab.completed.addAll(parts.dropLast(1))
        tab.tail.clear()
        tab.tail.append(parts.last())
        publish()
    }

    private fun onLegacyExit(tabId: String, code: Int) {
        val tab = legacyTabs.firstOrNull { it.id == tabId } ?: return
        tab.session = null
        tab.running = false
        if (tab.tail.isNotEmpty()) {
            tab.completed.add(tab.tail.toString())
            tab.tail.clear()
        }
        tab.completed.add("[process exited: $code]")
        publish()
    }

    private fun appendSystem(line: String) {
        systemLines += line
        while (systemLines.size > 800) systemLines.removeAt(0)
        publish()
    }

    private fun hasTab(id: String): Boolean = legacyTabs.any { it.id == id } || termuxTabs.any { it.id == id }

    private fun publish(status: String? = _state.value.status) {
        val tabs = buildList {
            legacyTabs.forEach { add(TerminalTabState(it.id, it.title, it.running, usesTermuxSession = false)) }
            termuxTabs.forEach { add(TerminalTabState(it.id, it.title, it.running, usesTermuxSession = true)) }
        }
        val activeId = _state.value.activeTabId?.takeIf { id -> tabs.any { it.id == id } } ?: tabs.firstOrNull()?.id
        val legacyLines = legacyTabs.firstOrNull { it.id == activeId }?.let { tab ->
            buildList {
                addAll(tab.completed.takeLast(800))
                if (tab.tail.isNotEmpty()) add(tab.tail.toString())
            }
        } ?: emptyList()
        _state.update {
            it.copy(
                tabs = tabs,
                activeTabId = activeId,
                systemLines = systemLines.takeLast(800),
                legacyLines = legacyLines,
                bootstrapped = envManager.isPrefixBootstrapped(),
                status = status,
            )
        }
    }

    private fun stripAnsi(text: String): String {
        return text.replace(Regex("\u001B\\[[;?0-9]*[ -/]*[A-LN-Za-ln-z~]"), "")
    }
}
