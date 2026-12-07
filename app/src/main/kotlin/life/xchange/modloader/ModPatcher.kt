package life.xchange.modloader

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.UUID
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/**
 * Port of the desktop Mod Loader's HTMLFileBuilder / twee parsing, without Swing, H2, Exposed or Koin.
 * Deliberately uses NO regular expressions: Android's regex engine (ICU) differs from desktop Java's
 * and a bad pattern in a top-level val crashes the whole class at load time.
 */
class ModInput(val fileName: String, val file: File)

private class Splice(val start: Long, val end: Long, val write: () -> Unit)

data class ModSummary(val name: String, val version: String, val author: String)

private const val OPEN = "<tw-passagedata"
private const val TAG = "tw-passagedata"
private const val END_TAG = "</tw-passagedata>"
private const val XLOWE_AROUND_MIN = "4.5.1"

private fun baseGameFor(ifid: String?): Pair<String, String> = when (ifid) {
    "6B3CE620-DAF8-4A67-AD60-75258CB4C3C9" -> "The Goblin's Pet" to "Aphrodite"
    else -> "X-Change™ Life" to "Aphrodite"
}

private fun htmlEscape(s: String): String =
    if (s.none { it == '&' || it == '<' || it == '>' || it == '"' || it == '\'' }) s
    else buildString(s.length + 16) {
        for (c in s) {
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(c)
            }
        }
    }

private fun textEscape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

private fun versionParts(v: String): List<String> {
    val out = ArrayList<String>()
    var i = 0
    while (i < v.length) {
        val c = v[i]
        if (c in '0'..'9') {
            var j = i
            while (j < v.length && v[j] in '0'..'9') j++
            out.add(v.substring(i, j)); i = j
        } else if (c in 'a'..'z' || c in 'A'..'Z') {
            var j = i
            while (j < v.length && (v[j] in 'a'..'z' || v[j] in 'A'..'Z')) j++
            out.add(v.substring(i, j)); i = j
        } else i++
    }
    return out
}

private fun compareVersions(a: String, b: String): Int {
    val x = versionParts(a)
    val y = versionParts(b)
    for (k in 0 until maxOf(x.size, y.size)) {
        val m = x.getOrElse(k) { "0" }
        val t = y.getOrElse(k) { "0" }
        val c = if (m.all { it in '0'..'9' } && t.all { it in '0'..'9' }) m.toBigInteger().compareTo(t.toBigInteger())
        else m.lowercase().compareTo(t.lowercase())
        if (c != 0) return c
    }
    return 0
}

private fun decode(bytes: ByteArray): String {
    var start = 0
    if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) start = 3
    val buf = ByteBuffer.wrap(bytes, start, bytes.size - start)
    val charsets = ArrayList<Charset>()
    charsets.add(Charsets.UTF_8)
    try { charsets.add(Charset.forName("windows-1252")) } catch (_: Exception) {}
    charsets.add(Charsets.ISO_8859_1)
    for (cs in charsets) {
        try {
            return cs.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(buf.duplicate()).toString()
        } catch (_: CharacterCodingException) {
        }
    }
    return String(bytes, start, bytes.size - start, Charsets.ISO_8859_1)
}

/** Parses key="value" pairs out of the inside of an HTML tag, keeping their order. */
private fun parseAttrs(s: String): LinkedHashMap<String, String> {
    val m = LinkedHashMap<String, String>()
    var i = 0
    val n = s.length
    while (i < n) {
        while (i < n && (s[i].isWhitespace() || s[i] == '/')) i++
        val ks = i
        while (i < n && s[i] != '=' && !s[i].isWhitespace()) i++
        if (i >= n) break
        if (s[i] != '=') continue
        val key = s.substring(ks, i)
        i++
        if (i >= n || s[i] != '"') continue
        val ve = s.indexOf('"', i + 1)
        if (ve < 0) break
        if (key.isNotEmpty()) m[key] = s.substring(i + 1, ve)
        i = ve + 1
    }
    return m
}

private fun buildTag(attrs: Map<String, String>) =
    "<$TAG ${attrs.entries.joinToString(" ") { (k, v) -> "$k=\"$v\"" }}>"

private val OPEN_B = OPEN.toByteArray(Charsets.UTF_8)
private val END_B = END_TAG.toByteArray(Charsets.UTF_8)
private val STORY_B = "<tw-storydata".toByteArray(Charsets.UTF_8)
private val ID_B = "id=\"twine-user-script\"".toByteArray(Charsets.UTF_8)
private val SCRIPT_B = "<script".toByteArray(Charsets.UTF_8)
private val SCRIPT_END_B = "</script>".toByteArray(Charsets.UTF_8)
private const val GT: Byte = 62 // '>'

/** Random-access reader over the game file using 64-bit offsets, so files over 2 GB work and nothing big is held in memory. */
class GameSource(private val ch: FileChannel, private val onClose: () -> Unit) : java.io.Closeable {
    val size: Long = ch.size()
    private val chunk = ByteArray(1 shl 22)
    private val bb = ByteBuffer.wrap(chunk)

    private fun fill(pos: Long, want: Long): Int {
        val len = minOf(want, chunk.size.toLong(), size - pos).toInt()
        if (len <= 0) return 0
        bb.clear()
        bb.limit(len)
        var total = 0
        while (bb.hasRemaining()) {
            val n = ch.read(bb, pos + total)
            if (n < 0) break
            total += n
        }
        return total
    }

    private fun find(pat: ByteArray, n: Int): Int {
        val first = pat[0]
        val last = n - pat.size
        var i = 0
        while (i <= last) {
            if (chunk[i] == first) {
                var j = 1
                while (j < pat.size && chunk[i + j] == pat[j]) j++
                if (j == pat.size) return i
            }
            i++
        }
        return -1
    }

    fun indexOf(pat: ByteArray, from: Long): Long {
        var pos = from
        val keep = pat.size - 1
        while (pos <= size - pat.size) {
            val n = fill(pos, chunk.size.toLong())
            if (n < pat.size) return -1L
            val idx = find(pat, n)
            if (idx >= 0) return pos + idx
            pos += (n - keep).toLong()
        }
        return -1L
    }

    fun indexOfByte(b: Byte, from: Long): Long {
        var pos = from
        while (pos < size) {
            val n = fill(pos, chunk.size.toLong())
            if (n <= 0) return -1L
            for (i in 0 until n) if (chunk[i] == b) return pos + i
            pos += n.toLong()
        }
        return -1L
    }

    fun lastIndexOf(pat: ByteArray, from: Long, window: Int): Long {
        val start = maxOf(0L, from - window)
        val n = fill(start, from - start)
        var i = n - pat.size
        while (i >= 0) {
            var j = 0
            while (j < pat.size && chunk[i + j] == pat[j]) j++
            if (j == pat.size) return start + i
            i--
        }
        return -1L
    }

    fun readString(a: Long, b: Long): String {
        val len = (b - a)
        if (len < 0 || len > Int.MAX_VALUE / 2) error("Section too large to read as text (${len / (1024 * 1024)} MB)")
        val arr = ByteArray(len.toInt())
        val buf = ByteBuffer.wrap(arr)
        var total = 0
        while (buf.hasRemaining()) {
            val n = ch.read(buf, a + total)
            if (n < 0) break
            total += n
        }
        return String(arr, 0, total, Charsets.UTF_8)
    }

    fun copyTo(out: java.io.OutputStream, a: Long, b: Long) {
        var pos = a
        while (pos < b) {
            val n = fill(pos, b - pos)
            if (n <= 0) error("Unexpected end of game file at $pos")
            out.write(chunk, 0, n)
            pos += n.toLong()
        }
    }

    override fun close() = onClose()
}

/** Contents are either an in-memory string (mod passages) or a byte range of the game file (never loaded unless needed). */
private class HtmlPassage(
    val attrs: Map<String, String>,
    val text: String?,
    val src: GameSource? = null,
    val start: Long = 0L,
    val end: Long = 0L,
) {
    val name: String get() = attrs["name"] ?: error("Passage has no name")
    val tags: List<String> get() = attrs["tags"]?.split(' ', '\t')?.filter { it.isNotBlank() } ?: emptyList()
    val contents: String get() = text ?: src!!.readString(start, end)
    fun withContent(c: String) = HtmlPassage(attrs, c)
    fun withAttrs(a: Map<String, String>) = HtmlPassage(a, text, src, start, end)
}

private class TweePassage(val name: String, val attrs: Map<String, String>, var contents: String = "") {
    val tags: List<String> get() = attrs["tags"]?.split(' ', '\t')?.filter { it.isNotBlank() } ?: emptyList()
    fun withTags(t: List<String>) = TweePassage(name, attrs + ("tags" to t.joinToString(" ")), contents)
    fun withName(n: String) = TweePassage(n, attrs + ("name" to n), contents)
    fun toHtml() = HtmlPassage(attrs + ("name" to name), contents)
}

private fun stripHtmlComments(s: String): String {
    val sb = StringBuilder(s.length)
    var i = 0
    while (true) {
        val a = s.indexOf("<!--", i)
        if (a < 0) { sb.append(s, i, s.length); break }
        sb.append(s, i, a)
        val b = s.indexOf("-->", a + 4)
        if (b < 0) break
        sb.append('\n')   // a comment splits the line it sits in, like the desktop loader
        i = b + 3
    }
    return sb.toString()
}

/** Naive "key":"value" reader, same idea as the desktop loader's twee metadata parse. */
private fun jsonPairs(s: String): Map<String, String> {
    val m = LinkedHashMap<String, String>()
    var i = 0
    while (true) {
        val k1 = s.indexOf('"', i); if (k1 < 0) break
        val k2 = s.indexOf('"', k1 + 1); if (k2 < 0) break
        var j = k2 + 1
        while (j < s.length && s[j].isWhitespace()) j++
        if (j >= s.length || s[j] != ':') { i = k2 + 1; continue }
        j++
        while (j < s.length && s[j].isWhitespace()) j++
        if (j >= s.length || s[j] != '"') { i = k2 + 1; continue }
        val v2 = s.indexOf('"', j + 1); if (v2 < 0) break
        m[s.substring(k1 + 1, k2)] = s.substring(j + 1, v2)
        i = v2 + 1
    }
    return m
}

private fun tweePassages(raw: String): List<TweePassage> {
    val seen = HashSet<String>()
    val out = ArrayList<TweePassage>()
    var current: TweePassage? = null
    var body = StringBuilder()
    fun flush() {
        current?.let { it.contents = body.toString().trim() }
        body = StringBuilder()
    }
    for (line in stripHtmlComments(raw).lines()) {
        if (line.startsWith(":: ")) {
            flush()
            var rest = line.substring(2).trim()
            var meta = ""
            var tags = ""
            if (rest.endsWith("}")) {
                val i = rest.indexOf('{')
                if (i >= 0) { meta = rest.substring(i + 1, rest.length - 1); rest = rest.substring(0, i).trimEnd() }
            }
            if (rest.endsWith("]")) {
                val j = rest.indexOf('[')
                if (j >= 0) { tags = rest.substring(j + 1, rest.length - 1); rest = rest.substring(0, j).trimEnd() }
            }
            val attrs = LinkedHashMap<String, String>()
            attrs["name"] = rest
            attrs["tags"] = tags
            for ((k, v) in jsonPairs(meta)) attrs[k] = v
            val p = TweePassage(rest, attrs)
            if (seen.add(rest)) out.add(p)   // first definition of a name wins, like the desktop loader
            current = p
        } else {
            if (current != null) body.append(htmlEscape(line)).append('\n')
        }
    }
    flush()
    return out
}

private class ModFile(val path: String, val isTwee: Boolean, val text: String)
private class LoadedMod(val summary: ModSummary, val files: List<ModFile>)

private fun yamlField(meta: String, key: String): String? {
    for (line in meta.lineSequence()) {
        if (line.startsWith("$key:")) {
            val v = line.substring(key.length + 1).trim().trim('"', '\'')
            return if (v.isEmpty()) null else v
        }
    }
    return null
}

private fun summarize(fileName: String, meta: String?) = ModSummary(
    name = meta?.let { yamlField(it, "name") } ?: fileName,
    version = meta?.let { yamlField(it, "version") } ?: "null",
    author = meta?.let { yamlField(it, "author") } ?: "null",
)

private fun wantedEntry(name: String): String? {
    if (name.endsWith("/")) return null
    val base = name.substringAfterLast('/')
    if (name.startsWith("__MACOSX") || base.startsWith("._")) return null
    val ext = base.substringAfterLast('.', "").lowercase()
    return if (ext == "twee" || ext == "js" || ext == "meta") ext else null
}

/**
 * Preferred path: ZipFile reads the central directory and jumps straight to the few .twee/.js/.meta entries,
 * so the huge image/video entries are never decompressed. ZipInputStream has to inflate every entry in order
 * to skip it, which is what produced "invalid stored block lengths" on the big Hazel Moore mods.
 */
private fun readZipRandomAccess(input: ModInput, log: (String) -> Unit): Pair<List<ModFile>, String?> {
    val files = ArrayList<ModFile>()
    var meta: String? = null
    ZipFile(input.file).use { zf ->
        val entries = zf.entries()
        var total = 0
        var skipped = 0L
        while (entries.hasMoreElements()) {
            val e = entries.nextElement()
            total++
            val ext = wantedEntry(e.name)
            if (ext == null) { if (!e.isDirectory) skipped += e.size.coerceAtLeast(0); continue }
            try {
                val bytes = zf.getInputStream(e).use { it.readBytes() }
                if (ext == "meta") { if (meta == null) meta = decode(bytes) }
                else files.add(ModFile(e.name, ext == "twee", decode(bytes)))
            } catch (t: Throwable) {
                throw IllegalStateException("Bad entry '${e.name}' inside ${input.fileName}: ${t::class.simpleName}: ${t.message}", t)
            }
        }
        log("  ${input.fileName}: $total entries, ${files.size} script/passage file(s), ${skipped / (1024 * 1024)} MB of assets left untouched")
    }
    return files to meta
}

/** Fallback: sequential read. Each entry is guarded so one bad entry names itself instead of killing the whole mod. */
private fun readZipSequential(input: ModInput, log: (String) -> Unit): Pair<List<ModFile>, String?> {
    val files = ArrayList<ModFile>()
    var meta: String? = null
    ZipInputStream(BufferedInputStream(FileInputStream(input.file), 1 shl 16)).use { zis ->
        while (true) {
            val e = try { zis.nextEntry } catch (t: Throwable) {
                log("  Stopped reading ${input.fileName} after ${files.size} file(s): ${t::class.simpleName}: ${t.message}")
                null
            } ?: break
            val ext = wantedEntry(e.name) ?: continue
            try {
                val bytes = zis.readBytes()
                if (ext == "meta") { if (meta == null) meta = decode(bytes) }
                else files.add(ModFile(e.name, ext == "twee", decode(bytes)))
            } catch (t: Throwable) {
                log("  Skipped bad entry '${e.name}': ${t::class.simpleName}: ${t.message}")
            }
        }
    }
    return files to meta
}

private fun loadMod(input: ModInput, log: (String) -> Unit): LoadedMod {
    val ext = input.fileName.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "zip", "xcl" -> {
            val (files, meta) = try {
                readZipRandomAccess(input, log)
            } catch (t: Throwable) {
                log("  Random-access read failed (${t.message}); trying sequential read...")
                readZipSequential(input, log)
            }
            if (files.isEmpty()) log("  WARNING: no .twee/.js files found in ${input.fileName}")
            LoadedMod(summarize(input.fileName, meta), files.sortedBy { it.path })
        }
        "twee" -> {
            val text = decode(input.file.readBytes())
            val comment = text.lineSequence()
                .dropWhile { !it.startsWith(":: ") && !it.startsWith("# meta") }
                .takeWhile { !it.startsWith(":: ") && !it.startsWith("# /meta") }
                .joinToString("\n")
            LoadedMod(summarize(input.fileName, comment), listOf(ModFile(input.fileName, true, text)))
        }
        "js" -> LoadedMod(summarize(input.fileName, null), listOf(ModFile(input.fileName, false, decode(input.file.readBytes()))))
        else -> error("Unsupported mod type: ${input.fileName} (use .zip, .xcl, .twee or .js)")
    }
}

private val INIT_CHARACTER_RE = Regex("""init_character\(\s*["'](\w+)["']\s*,\s*\{[^}]*\}\s*\)\s*;?""")

object ModPatcher {
    fun patch(src: GameSource, mods: List<ModInput>, out: OutputStream, log: (String) -> Unit = {}) {
        log("Reading game HTML...")
        val sdAt = src.indexOf(STORY_B, 0L)
        if (sdAt < 0) error("No <tw-storydata> found. This doesn't look like a Twine / X-Lowe game HTML file.")
        val sdEnd = src.indexOfByte(GT, sdAt)
        val story = parseAttrs(src.readString(sdAt + STORY_B.size, sdEnd))
        val isXLowe = story["format"] == "X-Lowe"
        val supportsAround = isXLowe && compareVersions(story["format-version"] ?: "0", XLOWE_AROUND_MIN) >= 0

        val passages = LinkedHashMap<String, HtmlPassage>()
        var firstStart = -1L
        var lastEnd = -1L
        var i = src.indexOf(OPEN_B, 0L)
        while (i >= 0) {
            val gt = src.indexOfByte(GT, i)
            val end = if (gt >= 0) src.indexOf(END_B, gt) else -1L
            if (gt < 0 || end < 0) break
            if (firstStart < 0) firstStart = i
            val p = HtmlPassage(parseAttrs(src.readString(i + OPEN_B.size, gt)), null, src, gt + 1, end)
            passages[p.name] = p
            lastEnd = end + END_B.size
            i = src.indexOf(OPEN_B, lastEnd)
        }
        if (passages.isEmpty()) error("No passages found in the game HTML.")
        log("Parsed ${passages.size} passages.")

        val (baseName, baseAuthor) = baseGameFor(story["ifid"])
        val baseVersion = passages["InitVersion"]?.contents
            ?: passages["Game Version"]?.contents?.lines()
                ?.firstNotNullOfOrNull { l -> if (l.startsWith("Version ")) l.substring(8) else null }
            ?: "null"

        val around = HashMap<String, String>()
        val scripts = LinkedHashSet<String>()
        val loadOrder = ArrayList<ModSummary>()
        loadOrder.add(ModSummary(baseName, baseVersion, baseAuthor))

        fun processTwee(text: String) {
            for (tp in tweePassages(text)) {
                var passage = tp
                if ("around" in passage.tags) {
                    val existing = passages[passage.name] ?: continue
                    val dest = existing.withAttrs(
                        existing.attrs + ("name" to existing.name + "-aop-" + UUID.randomUUID()) + ("tags" to "")
                    )
                    if (around[existing.name] == null) around[existing.name] = dest.name
                    passages[dest.name] = dest
                    val wrapper = passage.withTags(passage.tags.filter { it != "around" } + existing.tags)
                    val wrapperHtml = if (supportsAround) {
                        val h = wrapper.toHtml()
                        HtmlPassage(h.attrs + ("xlowe-around" to dest.name), h.contents)
                    } else {
                        wrapper.contents = "(set:const-type _around to &quot;${dest.name}&quot;)" + wrapper.contents
                        wrapper.toHtml()
                    }
                    passages[wrapper.name] = wrapperHtml
                } else {
                    around[passage.name]?.let { passage = passage.withName(it) }
                    passages[passage.name] = passage.toHtml()
                }
            }
        }

        for (input in mods) {
            log("Reading ${input.fileName}...")
            val mod = try { loadMod(input, log) } catch (t: Throwable) {
                throw IllegalStateException("${input.fileName}: ${t.message}", t)
            }
            log("Applying ${mod.summary.name}...")
            loadOrder.add(mod.summary)
            for (f in mod.files) {
                if (f.isTwee) processTwee(f.text)
                else scripts.add(";\n/* ${mod.summary.name} - ${f.path} */\n${f.text};")
            }
        }

        // Load-order fix: add-on mods (BLACKED, ANAL, Media...) may sit before their base mod, whose
        // init_character("x", {...}) registers the character. Copy the first registration of every
        // character to the top of the mod scripts; init_character ignores repeats, so nothing else changes.
        val charInits = LinkedHashMap<String, String>()
        for (sc in scripts) {
            for (m in INIT_CHARACTER_RE.findAll(sc)) charInits.putIfAbsent(m.groupValues[1], m.value.trimEnd(';') + ";")
        }
        if (charInits.isNotEmpty()) {
            log("Registered ${charInits.size} character(s) up front so add-on mods load in any order.")
            val prelude = ";\n/* XCL load-order fix: register characters before add-on mods use them */\n" +
                charInits.values.joinToString("\n") + "\n;"
            val rest = ArrayList(scripts)
            scripts.clear()
            scripts.add(prelude)
            scripts.addAll(rest)
        }

        passages["__mods__"]?.let { passages["__mods__"] = it.withContent(textEscape(loadOrder.joinToString("\n") { m -> m.name })) }
        passages["__modsenabled__"]?.let { passages["__modsenabled__"] = it.withContent("(MODDED)") }
        passages["__modbutton__"]?.let { passages["__modbutton__"] = it.withContent("(display:\"mod list\")") }

        val modsDm = loadOrder.joinToString(",") {
            "\"${it.name}\",(dm:\"name\",\"${it.name}\",\"version\",\"${it.version}\",\"author\",\"${it.author}\")"
        }
        val varText = "(set:\$enabled_mods to (dm:$modsDm))" +
            "(set:\$mod_enabled to (macro:str-type _name, ...codehook-type _hooks, " +
            "[(set:_enabled to 1st of _hooks)(set:_not_enabled to 2nd of (_hooks + (a:[])))" +
            "(out:)[(if:(dmnames:\$enabled_mods) contains _name)[_enabled](else:)[_not_enabled]]]))" +
            "(set:\$mod_not_enabled to (macro:str-type _name, codehook-type _hook, " +
            "[(out:)[(\$mod_enabled:_name, [], _hook)]]))"
        val varAttrs = LinkedHashMap<String, String>()
        varAttrs["name"] = "__modsvariable__"
        varAttrs["tags"] = "header"
        passages["__modsvariable__"] = HtmlPassage(varAttrs, htmlEscape(varText))

        log("Putting it all together...")
        // existing user-script element, if any
        var scriptStart = -1L
        var scriptEnd = -1L
        var scriptOpen = ""
        var bodyStart = 0L
        var bodyEnd = 0L
        val idAt = src.indexOf(ID_B, 0L)
        if (idAt >= 0) {
            val ss = src.lastIndexOf(SCRIPT_B, idAt, 4096)
            val te = if (ss >= 0) src.indexOfByte(GT, ss) else -1L
            val ce = if (te >= 0) src.indexOf(SCRIPT_END_B, te) else -1L
            if (ss >= 0 && te > idAt && ce >= 0) {
                scriptStart = ss
                scriptEnd = ce + SCRIPT_END_B.size
                scriptOpen = src.readString(ss, te + 1)
                bodyStart = te + 1
                bodyEnd = ce
            }
        }
        if (scriptStart < 0) {
            scriptOpen = "<script role=\"script\" id=\"twine-user-script\" type=\"text/twine-javascript\">"
        }

        // Everything is streamed from the (memory-mapped) game file straight to the output file.
        fun wr(t: String) = out.write(t.toByteArray(Charsets.UTF_8))
        fun copyRange(a: Long, b: Long) = src.copyTo(out, a, b)
        fun writeScript() {
            wr(scriptOpen)
            wr("\n")
            if (bodyEnd > bodyStart) copyRange(bodyStart, bodyEnd)
            for (sc in scripts) { wr("\n"); wr(sc) }
            wr("\n</script>")
        }
        fun writePassages() {
            var first = true
            for (p in passages.values) {
                if (!first) wr("\n")
                first = false
                wr(buildTag(p.attrs))
                val t = p.text
                if (t != null) wr(t) else copyRange(p.start, p.end)
                wr(END_TAG)
            }
        }

        val ops = ArrayList<Splice>()
        if (scriptStart >= 0) {
            ops.add(Splice(scriptStart, scriptEnd) { writeScript() })
            ops.add(Splice(firstStart, lastEnd) { writePassages() })
        } else {
            ops.add(Splice(firstStart, lastEnd) { writeScript(); wr("\n"); writePassages() })
        }
        var pos = 0L
        for (op in ops.sortedBy { it.start }) {
            copyRange(pos, op.start)
            op.write()
            pos = op.end
        }
        copyRange(pos, src.size)
        out.flush()
        log("Done building HTML (${loadOrder.size - 1} mod(s)).")
    }
}
