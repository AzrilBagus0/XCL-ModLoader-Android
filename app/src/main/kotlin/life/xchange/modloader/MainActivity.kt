package life.xchange.modloader

import android.net.Uri
import android.util.Log
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import java.util.zip.ZipFile
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ModItem(val fileName: String, val file: File, enabled: Boolean = true) {
    var enabled by mutableStateOf(enabled)
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Save any crash to a file so the next launch can show the real reason.
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try { File(filesDir, "last_crash.txt").writeText(Log.getStackTraceString(e)) } catch (_: Throwable) {}
            previous?.uncaughtException(t, e)
        }
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) { ModLoaderScreen() }
            }
        }
    }

    fun takeLastCrash(): String? {
        val f = File(filesDir, "last_crash.txt")
        return try {
            if (f.exists()) f.readText().also { f.delete() } else null
        } catch (_: Throwable) { null }
    }

    /** Opens the game file for random access (up to 5 GB). Falls back to a temporary copy if the file can't be read in place. */
    fun openGame(uri: Uri): GameSource {
        val maxSize = 5L * 1024 * 1024 * 1024
        try {
            val pfd = contentResolver.openFileDescriptor(uri, "r")
            if (pfd != null) {
                try {
                    val ch = FileInputStream(pfd.fileDescriptor).channel
                    ch.read(ByteBuffer.allocate(1), 0L) // fails here if the file isn't seekable
                    if (ch.size() > maxSize) {
                        try { pfd.close() } catch (_: Throwable) {}
                        error("Game file is larger than 5 GB")
                    }
                    if (ch.size() > 0) {
                        return GameSource(ch) {
                            try { ch.close() } catch (_: Throwable) {}
                            try { pfd.close() } catch (_: Throwable) {}
                        }
                    }
                } catch (e: IllegalStateException) {
                    throw e
                } catch (_: Throwable) {
                    try { pfd.close() } catch (_: Throwable) {}
                }
            }
        } catch (e: IllegalStateException) {
            throw e
        } catch (_: Throwable) {
            // fall back to a temporary copy below
        }
        val tmp = File(cacheDir, "game_src.tmp")
        val input = contentResolver.openInputStream(uri) ?: error("Cannot open game file")
        input.use { i -> tmp.outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
        if (tmp.length() > maxSize) { tmp.delete(); error("Game file is larger than 5 GB") }
        val raf = RandomAccessFile(tmp, "r")
        return GameSource(raf.channel) {
            try { raf.close() } catch (_: Throwable) {}
            tmp.delete()
        }
    }


    /** Copy non-code resources from ZIP/XCL mods into the user-selected game folder.
     * Each archive entry is streamed directly to SAF storage; no asset is buffered in RAM.
     * Paths are preserved exactly as stored in the archive, matching the official desktop loader.
     */
    fun copyModAssets(mods: List<ModInput>, treeUri: Uri, log: (String) -> Unit) {
        val root = DocumentFile.fromTreeUri(this, treeUri) ?: error("Cannot access selected game folder")
        if (!root.isDirectory || !root.canWrite()) error("Selected game folder is not writable")
        var copied = 0
        var skipped = 0
        var failed = 0
        var copiedBytes = 0L
        val buffer = ByteArray(64 * 1024)
        val blocked = setOf("exe","msi","bat","com","cmd","pif","scr","ps1","reg","deb","rpm","sh","dmg","app")
        for (mod in mods) {
            val ext = mod.fileName.substringAfterLast('.', "").lowercase()
            if (ext != "zip" && ext != "xcl") {
                log("Assets: ${mod.fileName} is a standalone script/passage file; no archive assets.")
                continue
            }
            log("Scanning assets in ${mod.fileName}...")
            ZipFile(mod.file).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory) continue
                    val raw = entry.name.replace('\\', '/')
                    val parts = raw.split('/').filter { it.isNotEmpty() }
                    if (parts.isEmpty() || parts.any { it == "." || it == ".." } || raw.startsWith("/")) {
                        skipped++
                        log("  SKIP unsafe archive path: $raw")
                        continue
                    }
                    val suffix = parts.last().substringAfterLast('.', "").lowercase()
                    if (suffix in setOf("twee", "js", "meta", "zip", "xcl") || suffix in blocked) {
                        skipped++
                        continue
                    }
                    try {
                        var dir = root
                        for (part in parts.dropLast(1)) {
                            dir = dir.findFile(part)?.takeIf { it.isDirectory } ?: dir.createDirectory(part)
                                ?: error("Cannot create directory '$part' for $raw")
                        }
                        val fileName = parts.last()
                        dir.findFile(fileName)?.delete()
                        val mime = when (suffix) {
                            "png" -> "image/png"; "jpg", "jpeg" -> "image/jpeg"; "webp" -> "image/webp"
                            "gif" -> "image/gif"; "svg" -> "image/svg+xml"
                            "mp4", "m4v" -> "video/mp4"; "webm" -> "video/webm"; "mov" -> "video/quicktime"
                            "mp3" -> "audio/mpeg"; "ogg", "oga" -> "audio/ogg"; "wav" -> "audio/wav"; "m4a" -> "audio/mp4"
                            "ttf" -> "font/ttf"; "otf" -> "font/otf"; "woff" -> "font/woff"; "woff2" -> "font/woff2"
                            "css" -> "text/css"; "json" -> "application/json"; "js" -> "text/javascript"
                            else -> "application/octet-stream"
                        }
                        val target = dir.createFile(mime, fileName) ?: error("Cannot create destination file '$raw'")
                        zip.getInputStream(entry).use { input ->
                            contentResolver.openOutputStream(target.uri, "w")?.use { output ->
                                while (true) {
                                    val n = input.read(buffer)
                                    if (n < 0) break
                                    output.write(buffer, 0, n)
                                    copiedBytes += n
                                }
                            } ?: error("Cannot open destination stream for '$raw'")
                        }
                        copied++
                        if (copied % 25 == 0) log("  Copied $copied assets...")
                    } catch (t: Throwable) {
                        failed++
                        log("  FAILED asset '$raw' from ${mod.fileName}: ${t::class.simpleName}: ${t.message}")
                    }
                }
            }
        }
        log("Asset copy finished: $copied copied (${copiedBytes / (1024 * 1024)} MB), $skipped skipped, $failed failed.")
        if (failed > 0) log("WARNING: Some assets were not installed. See FAILED lines above.")
    }

    fun displayName(uri: Uri): String =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainActivity.ModLoaderScreen() {
    val scope = rememberCoroutineScope()
    var gameUri by remember { mutableStateOf<Uri?>(null) }
    var gameName by remember { mutableStateOf<String?>(null) }
    var gameFolderUri by remember { mutableStateOf<Uri?>(null) }
    var gameFolderName by remember { mutableStateOf<String?>(null) }
    val mods = remember { mutableStateListOf<ModItem>() }
    val log = remember {
        mutableStateListOf<String>().apply { takeLastCrash()?.let { add("Previous crash:\n" + it.take(1500)) } }
    }
    var busy by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf<String?>(null) }

    val pickGame = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            gameUri = uri
            gameName = displayName(uri)
        }
    }
    val pickGameFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            } catch (_: Throwable) {}
            gameFolderUri = uri
            gameFolderName = DocumentFile.fromTreeUri(this, uri)?.name ?: "Selected game folder"
        }
    }
    val pickMods = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            var ok = 0
            var failed = 0
            for ((n, uri) in uris.withIndex()) {
                val name = displayName(uri)
                adding = "Adding ${n + 1}/${uris.size}: $name"
                try {
                    // Copy to app storage instead of holding the bytes in memory.
                    val f = withContext(Dispatchers.IO) {
                        val dir = File(cacheDir, "mods").apply { mkdirs() }
                        val dest = File(dir, System.nanoTime().toString() + "_" + name.replace('/', '_'))
                        val input = contentResolver.openInputStream(uri) ?: error("Cannot open $name")
                        input.use { i -> dest.outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
                        dest
                    }
                    mods += ModItem(name, f)
                    ok++
                    log += "Added $name (${f.length() / 1024} KB)"
                } catch (e: Throwable) {
                    failed++
                    log += "Could not add $name: ${e::class.simpleName}: ${e.message}"
                }
            }
            adding = null
            log += "Done: $ok of ${uris.size} files added" + (if (failed > 0) ", $failed failed" else "") + ". Total mods: ${mods.size}"
        }
    }
    val saveOutput = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/html")) { out ->
        val src = gameUri
        if (out == null || src == null) return@rememberLauncherForActivityResult
        busy = true
        log.clear()
        scope.launch {
            try {
                val active = mods.filter { it.enabled }.map { ModInput(it.fileName, it.file) }
                withContext(Dispatchers.Default) {
                    log += "Opening game file..."
                    openGame(src).use { game ->
                        log += "Game size: ${game.size / (1024 * 1024)} MB"
                        val os = contentResolver.openOutputStream(out, "wt") ?: error("Cannot open output file")
                        BufferedOutputStream(os, 1 shl 16).use { w ->
                            ModPatcher.patch(game, active, w) { line -> log += line }
                        }
                    }
                }
                log += "Saved patched HTML."
                val folder = gameFolderUri
                if (folder != null) {
                    withContext(Dispatchers.IO) {
                        copyModAssets(active, folder) { line -> runOnUiThread { log += line } }
                    }
                    log += "Game assets copied. Keep the patched HTML in this same game folder."
                } else {
                    log += "WARNING: No game folder selected. HTML was patched, but mod images/audio/video were NOT copied."
                }
            } catch (e: Throwable) {
                var root: Throwable = e
                while (root.cause != null && root.cause !== root) root = root.cause!!
                log += "Failed: ${e::class.simpleName}: ${e.message}" +
                    (if (root !== e) " | cause: ${root::class.simpleName}: ${root.message}" else "")
            } finally {
                busy = false
            }
        }
    }

    Scaffold(topBar = { TopAppBar(title = { Text("XCL Mod Loader") }) }) { pad ->
        Column(Modifier.padding(pad).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("1. Base game", style = MaterialTheme.typography.titleMedium)
            OutlinedButton(onClick = { pickGame.launch(arrayOf("*/*")) }, enabled = !busy) {
                Text(gameName ?: "Choose game HTML file")
            }

            Text("2. Game folder for mod assets", style = MaterialTheme.typography.titleMedium)
            OutlinedButton(onClick = { pickGameFolder.launch(null) }, enabled = !busy) {
                Text(gameFolderName ?: "Choose folder containing the game HTML")
            }
            Text("Select the folder where the patched HTML and the game's characters/images/audio/video folders belong. Asset paths from each mod are preserved.", style = MaterialTheme.typography.bodySmall)

            Text("3. Mods (.zip / .xcl / .twee / .js)", style = MaterialTheme.typography.titleMedium)
            OutlinedButton(onClick = { pickMods.launch(arrayOf("*/*")) }, enabled = !busy && adding == null) {
                Text(adding ?: "Add mods (select as many as you want)")
            }
            val totalMb = mods.sumOf { it.file.length() } / (1024 * 1024)
            Text(
                "${mods.size} files added, ${mods.count { it.enabled }} enabled, $totalMb MB total",
                style = MaterialTheme.typography.bodyMedium,
            )
            LazyColumn(Modifier.weight(1f, fill = false).heightIn(max = 280.dp)) {
                itemsIndexed(mods) { i, mod ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(mod.enabled, { mod.enabled = it })
                        Text(mod.fileName, Modifier.weight(1f), maxLines = 2)
                        TextButton({ if (i > 0) mods.add(i - 1, mods.removeAt(i)) }, enabled = !busy && i > 0) { Text("↑") }
                        TextButton({ if (i < mods.lastIndex) mods.add(i + 1, mods.removeAt(i)) }, enabled = !busy && i < mods.lastIndex) { Text("↓") }
                        TextButton({ mods.removeAt(i).file.delete() }, enabled = !busy) { Text("✕") }
                    }
                }
            }
            if (mods.size > 1) Text("Mods load top to bottom.", style = MaterialTheme.typography.bodySmall)

            Text("4. Build", style = MaterialTheme.typography.titleMedium)
            Button(
                onClick = {
                    val base = (gameName ?: "game").substringBeforeLast('.')
                    saveOutput.launch("$base-modded.html")
                },
                enabled = gameUri != null && gameFolderUri != null && !busy && adding == null,
            ) { Text(if (busy) "Patching..." else "Patch HTML + install assets") }

            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                log.forEach { Text(it, fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
            }
        }
    }
}
