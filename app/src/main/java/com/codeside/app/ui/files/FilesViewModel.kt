package com.codeside.app.ui.files

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.codeside.app.CodeSideApplication
import com.codeside.app.agent.Workspace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class FilesUiState(
    val files: List<String> = emptyList(),
    val grantedFolders: List<String> = emptyList(),
    val status: String? = null,
)

class FilesViewModel(app: Application) : AndroidViewModel(app) {
    private val workspace = Workspace(File(app.applicationContext.filesDir, "workspace"))
    private val settingsStore = (app as CodeSideApplication).settingsStore
    private val _uiState = MutableStateFlow(FilesUiState(grantedFolders = settingsStore.state.value.grantedFolders))
    val uiState: StateFlow<FilesUiState> = _uiState.asStateFlow()

    init { refresh() }

    fun refresh() {
        viewModelScope.launch(Dispatchers.IO) {
            val root = workspace.root
            root.mkdirs()
            val files = root.walkTopDown()
                .filter { it.isFile }
                .map { workspace.relative(it) }
                .sorted()
                .toList()
            val granted = settingsStore.state.value.grantedFolders
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                _uiState.value = _uiState.value.copy(files = files, grantedFolders = granted)
            }
        }
    }

    fun grantFolder(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                getApplication<Application>().contentResolver.takePersistableUriPermission(uri, flags)
                settingsStore.addGrantedFolder(uri.toString())
            }
            val files = listWorkspaceFiles()
            val granted = settingsStore.state.value.grantedFolders
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                _uiState.value = _uiState.value.copy(
                    files = files,
                    grantedFolders = granted,
                    status = result.fold(onSuccess = { "Folder granted" }, onFailure = { "Grant failed: ${it.message}" }),
                )
            }
        }
    }

    fun removeGrantedFolder(uri: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching {
                getApplication<Application>().contentResolver.releasePersistableUriPermission(
                    Uri.parse(uri),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
                settingsStore.removeGrantedFolder(uri)
            }
            val files = listWorkspaceFiles()
            val granted = settingsStore.state.value.grantedFolders
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                _uiState.value = _uiState.value.copy(
                    files = files,
                    grantedFolders = granted,
                    status = result.fold(onSuccess = { "Folder removed" }, onFailure = { "Remove failed: ${it.message}" }),
                )
            }
        }
    }

    private fun listWorkspaceFiles(): List<String> {
        val root = workspace.root
        root.mkdirs()
        return root.walkTopDown()
            .filter { it.isFile }
            .map { workspace.relative(it) }
            .sorted()
            .toList()
    }

    fun importUri(uri: Uri, name: String?) {
        viewModelScope.launch(Dispatchers.IO) {
            val status = runCatching {
                val resolver = getApplication<Application>().contentResolver
                val targetName = (name?.takeIf { it.isNotBlank() } ?: "import-${System.currentTimeMillis()}").replace("/", "_")
                val target = workspace.resolve(targetName)
                resolver.openInputStream(uri).use { input ->
                    requireNotNull(input) { "Could not open selected file" }
                    target.outputStream().use { out -> input.copyTo(out) }
                }
                "Imported $targetName"
            }.fold(onSuccess = { it }, onFailure = { "Import failed: ${it.message}" })
            val files = listWorkspaceFiles()
            val granted = settingsStore.state.value.grantedFolders
            withContext(Dispatchers.Main) {
                _uiState.value = _uiState.value.copy(files = files, grantedFolders = granted, status = status)
            }
        }
    }

    fun exportFile(path: String, uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val status = runCatching {
                val src = workspace.resolve(path)
                val resolver = getApplication<Application>().contentResolver
                resolver.openOutputStream(uri).use { out ->
                    requireNotNull(out) { "Could not open destination" }
                    src.inputStream().use { input -> input.copyTo(out) }
                }
                "Exported $path"
            }.fold(onSuccess = { it }, onFailure = { "Export failed: ${it.message}" })
            withContext(Dispatchers.Main) {
                _uiState.value = _uiState.value.copy(status = status)
            }
        }
    }

    fun deleteFile(path: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val status = runCatching {
                val f = workspace.resolve(path)
                if (f.exists()) f.delete()
                "Deleted $path"
            }.fold(onSuccess = { it }, onFailure = { "Delete failed: ${it.message}" })
            val files = listWorkspaceFiles()
            val granted = settingsStore.state.value.grantedFolders
            withContext(Dispatchers.Main) {
                _uiState.value = _uiState.value.copy(files = files, grantedFolders = granted, status = status)
            }
        }
    }

    fun renameFile(oldPath: String, newName: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val status = runCatching {
                val src = workspace.resolve(oldPath)
                val clean = newName.trim().replace("/", "_")
                require(clean.isNotBlank()) { "Name cannot be empty" }
                val dst = src.parentFile?.resolve(clean) ?: workspace.resolve(clean)
                val resolvedDst = dst.canonicalFile
                val root = workspace.root.canonicalFile
                require(resolvedDst.path == root.path || resolvedDst.path.startsWith(root.path + File.separator)) { "Invalid name" }
                if (!src.renameTo(resolvedDst)) error("Rename failed")
                "Renamed to ${resolvedDst.name}"
            }.fold(onSuccess = { it }, onFailure = { "Rename failed: ${it.message}" })
            val files = listWorkspaceFiles()
            val granted = settingsStore.state.value.grantedFolders
            withContext(Dispatchers.Main) {
                _uiState.value = _uiState.value.copy(files = files, grantedFolders = granted, status = status)
            }
        }
    }

    fun clearStatus() { _uiState.value = _uiState.value.copy(status = null) }
}
