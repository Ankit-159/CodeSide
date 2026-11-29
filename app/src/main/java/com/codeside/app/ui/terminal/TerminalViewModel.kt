package com.codeside.app.ui.terminal

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import com.codeside.app.CodeSideApplication
import com.codeside.app.terminal.TerminalManagerState
import com.termux.terminal.TerminalSessionClient
import kotlinx.coroutines.flow.StateFlow

class TerminalViewModel(app: Application) : AndroidViewModel(app) {
    private val terminal = (app as CodeSideApplication).terminalManager
    private val settingsStore = (app as CodeSideApplication).settingsStore

    val uiState: StateFlow<TerminalManagerState> = terminal.state

    fun environment() = terminal.environment()
    fun ensureActiveTab(): String = terminal.ensureActiveTab()
    fun newTab(): String = terminal.newTab()
    fun switchTab(id: String) = terminal.switchTab(id)
    fun closeTab(id: String) = terminal.closeTab(id)
    fun onInputChange(value: String) = terminal.onInputChange(value)
    fun startLegacy(tabId: String? = null) = if (tabId == null) terminal.startLegacy() else terminal.startLegacy(tabId)
    fun sendInput() = terminal.sendInput()
    fun sendRaw(text: String) = terminal.sendRaw(text)
    fun stopLegacy(tabId: String? = null) = if (tabId == null) terminal.stopLegacy() else terminal.stopLegacy(tabId)
    fun clearLegacy(tabId: String? = null) = if (tabId == null) terminal.clearLegacy() else terminal.clearLegacy(tabId)
    fun clearSystemLog() = terminal.clearSystemLog()
    fun bootstrap() = terminal.bootstrap()
    fun installBootstrap(url: String) = terminal.installBootstrap(url)
    fun installDeb(url: String) = terminal.installDeb(url)
    fun installTermuxPackage(name: String) = terminal.installTermuxPackage(name)
    fun setAllowSystemShell(allow: Boolean) = terminal.setAllowSystemShell(allow)
    fun refreshBootstrapState() = terminal.refreshBootstrapState()
    fun createTermuxSession(tabId: String, client: TerminalSessionClient) = terminal.createTermuxSession(tabId, client)
    fun onTermuxSessionFinished(tabId: String) = terminal.onTermuxSessionFinished(tabId)
    fun getTermuxSession(tabId: String) = terminal.getTermuxSession(tabId)
    fun clearStatus() = terminal.clearStatus()

    fun currentBootstrapUrl(): String =
        settingsStore.state.value.bootstrapUrl.ifBlank { com.codeside.app.terminal.BootstrapManager.defaultBootstrapUrl() }
}
