package com.codeside.app.agent

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.codeside.app.CodeSideApplication
import com.codeside.app.terminal.TerminalEnvironment
import java.io.File
import java.util.concurrent.TimeUnit

data class ToolResult(val ok: Boolean, val output: String)

class AgentTools(context: Context) {
    private val appContext = context.applicationContext
    private val env = TerminalEnvironment(appContext)
    val workspace = Workspace(File(appContext.filesDir, "workspace"))

    fun listDir(path: String = "."): ToolResult = runCatching {
        val dir = workspace.resolve(path)
        if (!dir.exists()) return ToolResult(false, "Not found: $path")
        if (!dir.isDirectory) return ToolResult(false, "Not a directory: $path")
        val items = dir.listFiles()?.sortedBy { it.name }?.joinToString("\n") {
            val suffix = if (it.isDirectory) "/" else ""
            "${it.name}$suffix"
        }.orEmpty()
        ToolResult(true, items.ifBlank { "(empty)" })
    }.getOrElse { ToolResult(false, it.message ?: "list_dir failed") }

    fun readFile(path: String): ToolResult = runCatching {
        val file = workspace.resolve(path)
        if (!file.exists() || !file.isFile) return ToolResult(false, "File not found: $path")
        val text = file.readText()
        val limit = 200_000
        if (text.length > limit) ToolResult(true, text.take(limit) + "\n...[truncated]") else ToolResult(true, text)
    }.getOrElse { ToolResult(false, it.message ?: "read_file failed") }

    fun writeFile(path: String, content: String): ToolResult = runCatching {
        val file = workspace.resolve(path)
        file.parentFile?.mkdirs()
        file.writeText(content)
        ToolResult(true, "Wrote ${workspace.relative(file)}")
    }.getOrElse { ToolResult(false, it.message ?: "write_file failed") }

    fun editFile(path: String, oldString: String, newString: String): ToolResult = runCatching {
        val file = workspace.resolve(path)
        if (!file.exists() || !file.isFile) return ToolResult(false, "File not found: $path")
        val text = file.readText()
        val first = text.indexOf(oldString)
        if (first < 0) return ToolResult(false, "oldString not found in $path")
        val second = text.indexOf(oldString, first + oldString.length)
        if (second >= 0) return ToolResult(false, "oldString matches multiple locations in $path; provide a more specific match")
        val updated = text.substring(0, first) + newString + text.substring(first + oldString.length)
        file.writeText(updated)
        ToolResult(true, "Edited ${workspace.relative(file)}")
    }.getOrElse { ToolResult(false, it.message ?: "edit_file failed") }

    fun search(query: String, path: String = "."): ToolResult = runCatching {
        val root = workspace.resolve(path)
        if (!root.exists()) return ToolResult(false, "Not found: $path")
        val q = query.lowercase()
        val hits = mutableListOf<String>()
        root.walkTopDown().take(2000).forEach { f ->
            if (hits.size >= 100) return@forEach
            if (f.isFile) {
                val rel = workspace.relative(f)
                val text = runCatching { f.readText() }.getOrNull() ?: return@forEach
                text.lineSequence().forEachIndexed { i, line ->
                    if (hits.size >= 100) return@forEachIndexed
                    if (line.lowercase().contains(q)) hits += "$rel:${i + 1}: ${line.trim().take(200)}"
                }
            }
        }
        ToolResult(true, hits.joinToString("\n").ifBlank { "No matches" })
    }.getOrElse { ToolResult(false, it.message ?: "search failed") }

    fun runCommand(command: String, timeoutSeconds: Long = 30, cwd: String = "."): ToolResult = runCatching {
        if (command.isBlank()) return ToolResult(false, "command is required")
        env.ensureDirectories()
        val workDir = workspace.resolve(cwd.ifBlank { "." })
        if (!workDir.exists() || !workDir.isDirectory) return ToolResult(false, "Invalid cwd: $cwd")

        val pb = ProcessBuilder(env.shellPath(), "-c", command)
        pb.directory(workDir)
        pb.redirectErrorStream(true)
        val envMap = pb.environment()
        env.buildEnv().forEach { entry ->
            val idx = entry.indexOf('=')
            if (idx > 0) envMap[entry.substring(0, idx)] = entry.substring(idx + 1)
        }
        val proc = pb.start()
        val outBuf = StringBuilder()
        val limit = 200_000
        val readerThread = Thread {
            try {
                proc.inputStream.bufferedReader().use { reader ->
                    val chunk = CharArray(4096)
                    while (true) {
                        val n = reader.read(chunk)
                        if (n < 0) break
                        if (outBuf.length < limit) {
                            outBuf.append(chunk, 0, minOf(n, limit - outBuf.length))
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }.apply { isDaemon = true; start() }

        val finished = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroy()
            if (!proc.waitFor(2, TimeUnit.SECONDS)) proc.destroyForcibly()
            readerThread.join(1000)
            val out = outBuf.toString()
            val text = if (out.isBlank()) "(no output)" else out + "\n...[timed out after ${timeoutSeconds}s]"
            return ToolResult(false, text.take(200_000))
        }
        readerThread.join(2000)
        val out = outBuf.toString()
        val code = proc.exitValue()
        val text = if (out.isBlank()) "(no output)" else out.take(200_000)
        if (code == 0) ToolResult(true, text) else ToolResult(false, "exit $code\n$text")
    }.getOrElse { ToolResult(false, it.message ?: "run_command failed") }

    fun listGrantedFolders(): ToolResult = runCatching {
        val store = (appContext as? CodeSideApplication)?.settingsStore ?: return ToolResult(false, "Settings unavailable")
        val granted = store.state.value.grantedFolders
        if (granted.isEmpty()) ToolResult(true, "(no granted folders)")
        else ToolResult(true, granted.joinToString("\n"))
    }.getOrElse { ToolResult(false, it.message ?: "list_granted_folders failed") }

    fun readGrantedUri(uriString: String): ToolResult = runCatching {
        val uri = Uri.parse(uriString)
        val resolver = appContext.contentResolver
        val text = resolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            ?: return ToolResult(false, "Could not open URI")
        val limit = 200_000
        if (text.length > limit) ToolResult(true, text.take(limit) + "\n...[truncated]") else ToolResult(true, text)
    }.getOrElse { ToolResult(false, it.message ?: "read_granted_uri failed") }
}
