package com.codeside.app.ui.terminal

import android.os.Build
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient

@Composable
fun TerminalScreen(onOpenDrawer: () -> Unit = {}, vm: TerminalViewModel = viewModel()) {
    if (Build.VERSION.SDK_INT >= 24) {
        TermuxTerminal(onOpenDrawer = onOpenDrawer, vm = vm)
    } else {
        LegacyTerminal(onOpenDrawer = onOpenDrawer, vm = vm)
    }
}

@Composable
private fun TermuxTerminal(onOpenDrawer: () -> Unit = {}, vm: TerminalViewModel = viewModel()) {
    val state by vm.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var terminalView by remember { mutableStateOf<TerminalView?>(null) }
    var showInstall by remember { mutableStateOf(false) }
    var bootstrapUrl by remember { mutableStateOf("") }
    var showMenu by remember { mutableStateOf(false) }
    var showLog by remember { mutableStateOf(false) }
    var ctrlOn by remember { mutableStateOf(false) }
    var altOn by remember { mutableStateOf(false) }
    var userStopped by remember { mutableStateOf(false) }

    val activeTabId = state.activeTabId ?: state.tabs.firstOrNull()?.id
    val activeTab = state.tabs.firstOrNull { it.id == activeTabId }
    val activeSession = activeTabId?.let { vm.getTermuxSession(it) }

    LaunchedEffect(Unit) {
        vm.ensureActiveTab()
        vm.refreshBootstrapState()
    }

    fun createClient(tabId: String, view: TerminalView): TerminalSessionClient {
        return object : TerminalSessionClient {
            override fun onTextChanged(changedSession: TerminalSession) { view.onScreenUpdated() }
            override fun onTitleChanged(changedSession: TerminalSession) {}
            override fun onSessionFinished(finishedSession: TerminalSession) {
                view.post { vm.onTermuxSessionFinished(tabId) }
            }
            override fun onCopyTextToClipboard(session: TerminalSession, text: String?) {
                if (text.isNullOrEmpty()) return
                val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("terminal", text))
            }
            override fun onPasteTextFromClipboard(session: TerminalSession) {
                val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                val clip = clipboard?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                if (!clip.isNullOrEmpty()) session.write(clip)
            }
            override fun onBell(session: TerminalSession) {}
            override fun onColorsChanged(session: TerminalSession) {}
            override fun onTerminalCursorStateChange(state: Boolean) {}
            override fun getTerminalCursorStyle(): Int? = null
            override fun logError(tag: String?, message: String?) {}
            override fun logWarn(tag: String?, message: String?) {}
            override fun logInfo(tag: String?, message: String?) {}
            override fun logDebug(tag: String?, message: String?) {}
            override fun logVerbose(tag: String?, message: String?) {}
            override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {}
            override fun logStackTrace(tag: String?, e: Exception?) {}
        }
    }

    fun ensureSession(view: TerminalView, tabId: String) {
        val existing = vm.getTermuxSession(tabId)
        if (existing != null) {
            view.attachSession(existing)
            return
        }
        val session = vm.createTermuxSession(tabId, createClient(tabId, view)) ?: return
        view.attachSession(session)
        view.requestFocus()
    }

    LaunchedEffect(terminalView, activeTabId, userStopped, state.bootstrapped, state.allowSystemShell, state.tabs.size) {
        val view = terminalView ?: return@LaunchedEffect
        val tabId = activeTabId ?: vm.ensureActiveTab()
        if (userStopped) return@LaunchedEffect
        if (!state.bootstrapped && !state.allowSystemShell) return@LaunchedEffect
        val session = vm.getTermuxSession(tabId)
        if (session == null) ensureSession(view, tabId) else view.attachSession(session)
    }

    if (showInstall) {
        AlertDialog(
            onDismissRequest = { showInstall = false },
            title = { Text("Install") },
            text = {
                OutlinedTextField(
                    value = bootstrapUrl,
                    onValueChange = { bootstrapUrl = it },
                    placeholder = { Text("URL or Termux package name") },
                    singleLine = true,
                )
            },
            confirmButton = {
                Row {
                    TextButton(onClick = { vm.installBootstrap(bootstrapUrl); showInstall = false }) { Text("ZIP") }
                    TextButton(onClick = { vm.installDeb(bootstrapUrl); showInstall = false }) { Text("DEB") }
                    TextButton(onClick = { vm.installTermuxPackage(bootstrapUrl); showInstall = false }) { Text("Repo") }
                }
            },
            dismissButton = { TextButton(onClick = { showInstall = false }) { Text("Cancel") } },
        )
    }

    if (showLog) {
        AlertDialog(
            onDismissRequest = { showLog = false },
            title = { Text("System log") },
            text = {
                LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                    items(state.systemLines.takeLast(200)) { line ->
                        Text(line, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showLog = false }) { Text("Close") } },
        )
    }

    Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).imePadding()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onOpenDrawer) { Icon(Icons.Default.Menu, contentDescription = "Menu") }
            Text(
                if (state.tabs.size > 1) "Terminal · ${activeTab?.title ?: ""}" else "Terminal",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            Box {
                IconButton(onClick = { showMenu = true }) { Icon(Icons.Default.MoreVert, contentDescription = "More") }
                DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                    DropdownMenuItem(text = { Text("New session") }, onClick = {
                        showMenu = false
                        userStopped = false
                        val id = vm.newTab()
                        vm.switchTab(id)
                        terminalView?.let { ensureSession(it, id) }
                    })
                    if (state.tabs.size > 1) {
                        DropdownMenuItem(text = { Text("Next session") }, onClick = {
                            showMenu = false
                            val idx = state.tabs.indexOfFirst { it.id == activeTabId }.coerceAtLeast(0)
                            val next = state.tabs[(idx + 1) % state.tabs.size]
                            vm.switchTab(next.id)
                            terminalView?.let { ensureSession(it, next.id) }
                        })
                        DropdownMenuItem(text = { Text("Close session") }, onClick = {
                            showMenu = false
                            val id = activeTabId ?: return@DropdownMenuItem
                            vm.closeTab(id)
                            val next = vm.uiState.value.activeTabId ?: vm.ensureActiveTab()
                            vm.switchTab(next)
                            terminalView?.let { ensureSession(it, next) }
                        })
                    }
                    DropdownMenuItem(text = { Text("Restart") }, onClick = {
                        showMenu = false
                        userStopped = false
                        val id = activeTabId ?: vm.ensureActiveTab()
                        runCatching { vm.getTermuxSession(id)?.finishIfRunning() }
                        vm.onTermuxSessionFinished(id)
                        terminalView?.let { ensureSession(it, id) }
                    })
                    DropdownMenuItem(text = { Text("Stop") }, onClick = {
                        showMenu = false
                        userStopped = true
                        val id = activeTabId ?: return@DropdownMenuItem
                        runCatching { vm.getTermuxSession(id)?.finishIfRunning() }
                        vm.onTermuxSessionFinished(id)
                    })
                    DropdownMenuItem(text = { Text("Bootstrap") }, onClick = { showMenu = false; vm.bootstrap() })
                    DropdownMenuItem(text = { Text("Install") }, onClick = {
                        showMenu = false
                        if (bootstrapUrl.isBlank()) bootstrapUrl = vm.currentBootstrapUrl()
                        showInstall = true
                    })
                    DropdownMenuItem(text = { Text("System log") }, onClick = { showMenu = false; showLog = true })
                }
            }
        }

        val error = state.status
        if (error != null) {
            Text(
                "Terminal error: $error",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            )
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth().background(MaterialTheme.colorScheme.surface)) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    val container = SafeTerminalView(ctx, null)
                    container.terminalView.apply {
                        setBackgroundColor(android.graphics.Color.parseColor("#111827"))
                        setTerminalViewClient(object : TerminalViewClient {
                            override fun onScale(scale: Float): Float = scale
                            override fun onSingleTapUp(e: MotionEvent) {
                                requestFocus()
                                (ctx.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
                                    ?.showSoftInput(this@apply, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                            }
                            override fun shouldBackButtonBeMappedToEscape() = false
                            override fun shouldEnforceCharBasedInput() = false
                            override fun shouldUseCtrlSpaceWorkaround() = false
                            override fun isTerminalViewSelected() = true
                            override fun copyModeChanged(copyMode: Boolean) {}
                            override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession?) = false
                            override fun onKeyUp(keyCode: Int, e: KeyEvent) = false
                            override fun onLongPress(event: MotionEvent) = false
                            override fun readControlKey(): Boolean { val v = ctrlOn; if (v) ctrlOn = false; return v }
                            override fun readAltKey(): Boolean { val v = altOn; if (v) altOn = false; return v }
                            override fun readShiftKey() = false
                            override fun readFnKey() = false
                            override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession?) = false
                            override fun onEmulatorSet() {}
                            override fun logError(tag: String?, message: String?) {}
                            override fun logWarn(tag: String?, message: String?) {}
                            override fun logInfo(tag: String?, message: String?) {}
                            override fun logDebug(tag: String?, message: String?) {}
                            override fun logVerbose(tag: String?, message: String?) {}
                            override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {}
                            override fun logStackTrace(tag: String?, e: Exception?) {}
                        })
                        isFocusable = true
                        isFocusableInTouchMode = true
                        terminalView = this
                    }
                    container
                },
                update = { view -> terminalView = view.terminalView },
            )

            if (activeSession == null) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (!state.bootstrapped && !state.allowSystemShell) {
                        Text("Bootstrap required", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                        Text(
                            "Install a bootstrap ZIP to get pkg/apt and a working environment. Without it, many commands may be missing or fail with permission errors.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                        Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            androidx.compose.material3.Button(onClick = {
                                if (bootstrapUrl.isBlank()) bootstrapUrl = vm.currentBootstrapUrl()
                                showInstall = true
                            }) { Text("Install bootstrap") }
                            androidx.compose.material3.OutlinedButton(onClick = {
                                vm.setAllowSystemShell(true)
                                userStopped = false
                            }) { Text("Use system shell") }
                        }
                    } else {
                        Text(
                            if (userStopped) "Terminal stopped" else "Starting terminal...",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            if (userStopped) "Use the menu to restart the terminal." else "Launching the in-app terminal. If it fails, the error will appear above.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            }
        }

        TerminalExtraKeys(
            ctrlOn = ctrlOn,
            altOn = altOn,
            onCtrl = { ctrlOn = !ctrlOn },
            onAlt = { altOn = !altOn },
            onKey = { seq -> vm.sendRaw(seq) },
        )
    }

    DisposableEffect(Unit) {
        onDispose { terminalView?.let { it.onScreenUpdated() } }
    }
}

@Composable
private fun LegacyTerminal(onOpenDrawer: () -> Unit = {}, vm: TerminalViewModel = viewModel()) {
    val state by vm.uiState.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    var showInstall by remember { mutableStateOf(false) }
    var bootstrapUrl by remember { mutableStateOf("") }
    var showMenu by remember { mutableStateOf(false) }
    var showLog by remember { mutableStateOf(false) }
    var ctrlOn by remember { mutableStateOf(false) }
    var altOn by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { vm.ensureActiveTab() }

    LaunchedEffect(state.legacyLines.size) {
        if (state.legacyLines.isNotEmpty()) listState.animateScrollToItem(state.legacyLines.lastIndex)
    }

    val activeTabId = state.activeTabId
    val activeRunning = state.tabs.firstOrNull { it.id == activeTabId }?.running == true

    if (showInstall) {
        AlertDialog(
            onDismissRequest = { showInstall = false },
            title = { Text("Install") },
            text = {
                OutlinedTextField(
                    value = bootstrapUrl,
                    onValueChange = { bootstrapUrl = it },
                    placeholder = { Text("URL or Termux package name") },
                    singleLine = true,
                )
            },
            confirmButton = {
                Row {
                    TextButton(onClick = { vm.installBootstrap(bootstrapUrl); showInstall = false }) { Text("ZIP") }
                    TextButton(onClick = { vm.installDeb(bootstrapUrl); showInstall = false }) { Text("DEB") }
                    TextButton(onClick = { vm.installTermuxPackage(bootstrapUrl); showInstall = false }) { Text("Repo") }
                }
            },
            dismissButton = { TextButton(onClick = { showInstall = false }) { Text("Cancel") } },
        )
    }

    if (showLog) {
        AlertDialog(
            onDismissRequest = { showLog = false },
            title = { Text("System log") },
            text = {
                LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                    items(state.systemLines.takeLast(200)) { line ->
                        Text(line, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showLog = false }) { Text("Close") } },
        )
    }

    Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).imePadding()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onOpenDrawer) { Icon(Icons.Default.Menu, contentDescription = "Menu") }
            Text("Terminal", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            Box {
                IconButton(onClick = { showMenu = true }) { Icon(Icons.Default.MoreVert, contentDescription = "More") }
                DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                    DropdownMenuItem(text = { Text(if (activeRunning) "Stop" else "Start") }, onClick = {
                        showMenu = false
                        if (activeRunning) vm.stopLegacy() else vm.startLegacy()
                    })
                    DropdownMenuItem(text = { Text("New session") }, onClick = {
                        showMenu = false
                        val id = vm.newTab()
                        vm.switchTab(id)
                        vm.startLegacy(id)
                    })
                    DropdownMenuItem(text = { Text("Bootstrap") }, onClick = { showMenu = false; vm.bootstrap() })
                    DropdownMenuItem(text = { Text("Install") }, onClick = {
                        showMenu = false
                        if (bootstrapUrl.isBlank()) bootstrapUrl = vm.currentBootstrapUrl()
                        showInstall = true
                    })
                    DropdownMenuItem(text = { Text("Clear") }, onClick = { showMenu = false; vm.clearLegacy() })
                    DropdownMenuItem(text = { Text("System log") }, onClick = { showMenu = false; showLog = true })
                }
            }
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 8.dp),
        ) {
            items(state.legacyLines) { line ->
                Text(
                    text = line,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onBackground,
                )
            }
        }
        Row(modifier = Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = state.legacyInput,
                onValueChange = vm::onInputChange,
                modifier = Modifier.weight(1f),
                placeholder = { Text("Command") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { vm.sendInput() }),
            )
            TextButton(onClick = { vm.sendInput() }, enabled = activeRunning) { Text("Send") }
        }
        TerminalExtraKeys(
            ctrlOn = ctrlOn,
            altOn = altOn,
            onCtrl = { ctrlOn = !ctrlOn },
            onAlt = { altOn = !altOn },
            onKey = { seq -> vm.sendRaw(seq) },
        )
    }
}

@Composable
private fun TerminalExtraKeys(
    ctrlOn: Boolean,
    altOn: Boolean,
    onCtrl: () -> Unit,
    onAlt: () -> Unit,
    onKey: (String) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 4.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ExtraKey("ESC", active = false) { onKey("\u001B") }
        ExtraKey("TAB", active = false) { onKey("\t") }
        ExtraKey("CTRL", active = ctrlOn) { onCtrl() }
        ExtraKey("ALT", active = altOn) { onAlt() }
        ExtraKey("-", active = false) { onKey("-") }
        ExtraKey("/", active = false) { onKey("/") }
        ExtraKey("|", active = false) { onKey("|") }
        ExtraKey("←", active = false) { onKey("\u001B[D") }
        ExtraKey("↑", active = false) { onKey("\u001B[A") }
        ExtraKey("↓", active = false) { onKey("\u001B[B") }
        ExtraKey("→", active = false) { onKey("\u001B[C") }
        ExtraKey("HOME", active = false) { onKey("\u001B[H") }
        ExtraKey("END", active = false) { onKey("\u001B[F") }
        ExtraKey("PGUP", active = false) { onKey("\u001B[5~") }
        ExtraKey("PGDN", active = false) { onKey("\u001B[6~") }
    }
}

@Composable
private fun ExtraKey(label: String, active: Boolean, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        modifier = Modifier.heightIn(min = 32.dp),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
