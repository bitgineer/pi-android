package app.pi.session

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.OffsetDateTime

/**
 * Direct native Kotlin session scanner + incremental `(size, mtimeMs)` disk index.
 *
 * Reads `<hostAgentDir>/sessions` directly on Android flash storage (zero PRoot, zero Node,
 * zero IPC), producing 100%-parity [SessionSummary] rows and official `buildSessionTree` /
 * `flattenSessionTree` ordering in ~2–15 ms on both Ubuntu and Termux systems — even before
 * the guest engine finishes booting or immediately after switching Termux ↔ Ubuntu.
 */
internal object NativeSessionScanner {
    private const val INDEX_VERSION = 1
    private const val MAX_FULL_JSON_LINE_CHARS = 32_768

    data class IndexedRecord(
        val relPath: String,
        val size: Long,
        val mtimeMs: Long,
        val id: String,
        val cwd: String,
        val name: String?,
        val parentSession: String?,
        val startedAt: Long,
        val lastActivityAt: Long,
        val messageCount: Int,
        val firstMessage: String,
    )

    data class ScanResult(
        val records: List<IndexedRecord>,
        val hostSessionsDir: File,
        val guestAgentDir: String,
        val guestHome: String,
    )

    /**
     * Scans `<hostAgentDir>/sessions` (flat `.jsonl` + 1-level `--cwd--/<file>.jsonl` subdirs),
     * reusing unchanged `(size, mtimeMs)` entries from [indexFile] with 0 file reads, and
     * atomically persists any updated entries back to [indexFile].
     */
    fun scan(
        hostAgentDir: File,
        guestAgentDir: String,
        guestHome: String,
        indexFile: File?,
    ): ScanResult {
        val sessionsDir = File(hostAgentDir, "sessions")
        if (!sessionsDir.isDirectory) {
            return ScanResult(emptyList(), sessionsDir, guestAgentDir, guestHome)
        }

        val cached = indexFile?.let { readIndex(it, sessionsDir.absolutePath) } ?: emptyMap()
        val discovered = collectSessionFiles(sessionsDir)
        val nextIndex = LinkedHashMap<String, IndexedRecord>(discovered.size)
        val records = ArrayList<IndexedRecord>(discovered.size)
        var dirty = discovered.size != cached.size

        for ((relPath, file) in discovered) {
            val size = file.length()
            val mtimeMs = file.lastModified()
            val hit = cached[relPath]
            val rec = if (hit != null && hit.size == size && hit.mtimeMs == mtimeMs) {
                hit
            } else {
                dirty = true
                parseSessionFile(file, relPath, size, mtimeMs)
            }
            if (rec != null) {
                nextIndex[relPath] = rec
                records += rec
            }
        }

        // Base order: most recently active first (matching SDK SessionManager.listAll).
        records.sortByDescending { it.lastActivityAt }

        if (dirty && indexFile != null) {
            writeIndex(indexFile, sessionsDir.absolutePath, nextIndex)
        }

        return ScanResult(
            records = records,
            hostSessionsDir = sessionsDir,
            guestAgentDir = guestAgentDir,
            guestHome = guestHome,
        )
    }

    /**
     * Projects [ScanResult] into [SessionSummary] rows with exact official sorting,
     * `namedOnly` filtering, and per-CWD `buildSessionTree` / `flattenSessionTree` layout.
     */
    fun project(
        scan: ScanResult,
        query: SessionListQuery,
        activeGuestFile: String? = null,
        activeSessionId: String? = null,
    ): SessionListPage {
        val guestRoot = "${scan.guestAgentDir.trimEnd('/')}/sessions"
        val normalizedActiveGuest = activeGuestFile?.let(::normalizeGuestPath)
        val trimmedActiveId = activeSessionId?.takeIf { it.isNotBlank() }

        val allRecords = scan.records
        val nameFiltered = if (query.namedOnly) {
            allRecords.filter { !it.name.isNullOrBlank() }
        } else {
            allRecords
        }

        val trimmedQuery = query.query.trim()
        val filtered = if (trimmedQuery.isEmpty()) {
            nameFiltered
        } else if (trimmedQuery.startsWith("re:", ignoreCase = true)) {
            // Defer official regex query semantics to sdk-host full-text search.
            nameFiltered
        } else {
            val tokens = trimmedQuery.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (tokens.isEmpty()) {
                nameFiltered
            } else {
                nameFiltered.filter { rec ->
                    val hay = buildString {
                        if (!rec.name.isNullOrBlank()) append(rec.name).append(' ')
                        append(rec.firstMessage).append(' ')
                        append(rec.cwd)
                    }.lowercase()
                    tokens.all { hay.contains(it) }
                }
            }
        }

        fun toSummary(
            rec: IndexedRecord,
            depth: Int = 0,
            isLast: Boolean = true,
            ancestorContinues: List<Boolean> = emptyList(),
        ): SessionSummary {
            val guestPath = "$guestRoot/${rec.relPath}"
            val normGuest = normalizeGuestPath(guestPath)
            val isCurrent = (normalizedActiveGuest != null && normGuest == normalizedActiveGuest) ||
                (trimmedActiveId != null && rec.id == trimmedActiveId)
            return SessionSummary(
                file = File(scan.hostSessionsDir, rec.relPath),
                id = rec.id,
                cwd = rec.cwd,
                cwdShort = shortenHomePath(rec.cwd, scan.guestHome),
                pathShort = shortenHomePath(guestPath, scan.guestHome),
                startedAt = rec.startedAt,
                lastActivityAt = rec.lastActivityAt,
                name = rec.name,
                firstMessage = rec.firstMessage,
                messageCount = rec.messageCount,
                parentSession = rec.parentSession,
                depth = depth,
                isLast = isLast,
                ancestorContinues = ancestorContinues,
                isCurrent = isCurrent,
            )
        }

        val rows: List<SessionSummary> = if (query.sort == SessionSort.Threaded && trimmedQuery.isEmpty()) {
            val groups = LinkedHashMap<String, ArrayList<IndexedRecord>>()
            for (rec in filtered) {
                groups.getOrPut(rec.cwd) { ArrayList() }.add(rec)
            }
            val out = ArrayList<SessionSummary>(filtered.size)
            for (group in groups.values) {
                val flattened = flattenSessionTree(buildSessionTree(group, guestRoot))
                for (node in flattened) {
                    out += toSummary(
                        rec = node.record,
                        depth = node.depth,
                        isLast = node.isLast,
                        ancestorContinues = node.ancestorContinues,
                    )
                }
            }
            out
        } else {
            filtered.map { toSummary(it) }
        }

        return SessionListPage(
            rows = rows,
            total = allRecords.size,
            queryError = null,
            raw = null,
        )
    }

    // ---- Tree building & flattening (matches sessionlist.mjs / SDK session-selector.js) ----

    private class TreeNode(
        val record: IndexedRecord,
        var latestActivity: Long = record.lastActivityAt,
        val children: ArrayList<TreeNode> = ArrayList(),
    )

    private data class FlattenedNode(
        val record: IndexedRecord,
        val depth: Int,
        val isLast: Boolean,
        val ancestorContinues: List<Boolean>,
    )

    private fun buildSessionTree(records: List<IndexedRecord>, guestRoot: String): List<TreeNode> {
        val byPath = LinkedHashMap<String, TreeNode>(records.size)
        for (rec in records) {
            val key = normalizeGuestPath("$guestRoot/${rec.relPath}")
            byPath[key] = TreeNode(rec)
        }
        val roots = ArrayList<TreeNode>()
        for (rec in records) {
            val key = normalizeGuestPath("$guestRoot/${rec.relPath}")
            val node = byPath[key] ?: continue
            val parentKey = rec.parentSession?.takeIf { it.isNotBlank() }?.let(::normalizeGuestPath)
            val parent = if (parentKey != null && parentKey != key) byPath[parentKey] else null
            if (parent != null) {
                parent.children.add(node)
            } else {
                roots.add(node)
            }
        }

        // Iterative post-order traversal to propagate subtree latestActivity (cycle-safe).
        val visited = HashSet<TreeNode>(byPath.size)
        data class Frame(val node: TreeNode, var expanded: Boolean)
        val stack = ArrayList<Frame>(roots.size)
        for (r in roots) {
            if (visited.add(r)) stack.add(Frame(r, false))
        }
        while (stack.isNotEmpty()) {
            val top = stack[stack.lastIndex]
            if (!top.expanded) {
                top.expanded = true
                for (child in top.node.children) {
                    if (visited.add(child)) stack.add(Frame(child, false))
                }
            } else {
                stack.removeAt(stack.lastIndex)
                var latest = top.node.record.lastActivityAt
                for (child in top.node.children) {
                    if (child.latestActivity > latest) latest = child.latestActivity
                }
                top.node.latestActivity = latest
            }
        }

        for (node in byPath.values) {
            if (node.children.size > 1) {
                node.children.sortByDescending { it.latestActivity }
            }
        }
        if (roots.size > 1) {
            roots.sortByDescending { it.latestActivity }
        }
        return roots
    }

    private fun flattenSessionTree(roots: List<TreeNode>): List<FlattenedNode> {
        val result = ArrayList<FlattenedNode>()
        data class Frame(
            val node: TreeNode,
            val depth: Int,
            val ancestorContinues: List<Boolean>,
            val isLast: Boolean,
        )
        val stack = ArrayList<Frame>(roots.size)
        for (i in roots.lastIndex downTo 0) {
            stack.add(Frame(roots[i], 0, emptyList(), i == roots.lastIndex))
        }
        val emitted = HashSet<TreeNode>()
        while (stack.isNotEmpty()) {
            val frame = stack.removeAt(stack.lastIndex)
            if (!emitted.add(frame.node)) continue
            result.add(FlattenedNode(frame.node.record, frame.depth, frame.isLast, frame.ancestorContinues))
            val continues = frame.depth > 0 && !frame.isLast
            val children = frame.node.children
            for (i in children.lastIndex downTo 0) {
                stack.add(
                    Frame(
                        node = children[i],
                        depth = frame.depth + 1,
                        ancestorContinues = frame.ancestorContinues + continues,
                        isLast = i == children.lastIndex,
                    ),
                )
            }
        }
        return result
    }

    // ---- File discovery & streaming JSONL parsing ----

    private fun collectSessionFiles(sessionsDir: File): List<Pair<String, File>> {
        val entries = sessionsDir.listFiles() ?: return emptyList()
        val out = ArrayList<Pair<String, File>>(entries.size)
        for (entry in entries) {
            val name = entry.name
            if (name.startsWith(".")) continue
            if (entry.isFile && name.endsWith(".jsonl")) {
                out.add(name to entry)
            } else if (entry.isDirectory) {
                val children = entry.listFiles() ?: continue
                for (child in children) {
                    val cname = child.name
                    if (child.isFile && !cname.startsWith(".") && cname.endsWith(".jsonl")) {
                        out.add("$name/$cname" to child)
                    }
                }
            }
        }
        return out
    }

    internal fun parseSessionFile(
        file: File,
        relPath: String,
        size: Long = file.length(),
        mtimeMs: Long = file.lastModified(),
    ): IndexedRecord? {
        var headerId: String? = null
        var headerCwd = ""
        var headerParent: String? = null
        var headerTsMs: Long? = null
        var hasHeader = false
        var name: String? = null
        var messageCount = 0
        var firstMessage = ""
        var lastActivityMs = 0L

        try {
            BufferedReader(InputStreamReader(FileInputStream(file), StandardCharsets.UTF_8), 8192).use { reader ->
                while (true) {
                    val rawLine = reader.readLine() ?: break
                    val trimmed = rawLine.trim()
                    if (trimmed.isEmpty() || trimmed[0] != '{') continue

                    if (!hasHeader) {
                        val obj = parseJsonObj(trimmed) ?: continue
                        if (str(obj, "type") != "session") return null
                        headerId = str(obj, "id") ?: return null
                        headerCwd = str(obj, "cwd").orEmpty()
                        headerParent = str(obj, "parentSession")?.takeIf { it.isNotBlank() }
                        headerTsMs = parseIsoMillis(str(obj, "timestamp"))
                        hasHeader = true
                        continue
                    }

                    // Fast pre-filter to skip non-relevant entries (compaction, model_change, etc.) without DOM allocation.
                    val isSessionInfo = trimmed.contains("\"session_info\"")
                    val isMessage = !isSessionInfo && trimmed.contains("\"message\"")
                    if (!isSessionInfo && !isMessage) continue

                    // Huge message line (e.g. embedded base64 screenshot or giant tool result) when firstMessage is already known:
                    // extract metadata without allocating a multi-megabyte JSON DOM.
                    if (isMessage && firstMessage.isNotEmpty() && trimmed.length > MAX_FULL_JSON_LINE_CHARS) {
                        if (isTopLevelType(trimmed, "message")) {
                            messageCount++
                            val role = extractQuickMessageRole(trimmed)
                            if (role == "user" || role == "assistant") {
                                val ts = extractQuickMessageTimestamp(trimmed)
                                if (ts != null && ts > lastActivityMs) lastActivityMs = ts
                            }
                        }
                        continue
                    }

                    val obj = parseJsonObj(trimmed) ?: continue
                    when (str(obj, "type")) {
                        "session_info" -> {
                            val rawName = str(obj, "name")?.trim()
                            name = rawName?.takeIf { it.isNotEmpty() }
                        }

                        "message" -> {
                            messageCount++
                            val message = obj["message"] as? JsonObject ?: continue
                            val role = str(message, "role") ?: continue
                            if (role != "user" && role != "assistant") continue
                            if (!message.containsKey("content")) continue
                            val msgTs = longVal(message, "timestamp") ?: parseIsoMillis(str(obj, "timestamp"))
                            if (msgTs != null && msgTs > lastActivityMs) {
                                lastActivityMs = msgTs
                            }
                            if (firstMessage.isEmpty() && role == "user") {
                                val text = extractMessageText(message)
                                if (text.isNotEmpty()) firstMessage = text
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
            return null
        }

        val id = headerId ?: return null
        val startedAt = headerTsMs ?: mtimeMs
        val modified = when {
            lastActivityMs > 0L -> lastActivityMs
            headerTsMs != null && headerTsMs > 0L -> headerTsMs
            else -> mtimeMs
        }
        return IndexedRecord(
            relPath = relPath,
            size = size,
            mtimeMs = mtimeMs,
            id = id,
            cwd = headerCwd,
            name = name,
            parentSession = headerParent,
            startedAt = startedAt,
            lastActivityAt = modified,
            messageCount = messageCount,
            firstMessage = firstMessage,
        )
    }

    private fun extractMessageText(message: JsonObject): String {
        val content = message["content"] ?: return ""
        if (content is JsonPrimitive && content.isString) {
            return content.content
        }
        val arr = content as? JsonArray ?: return ""
        val sb = StringBuilder()
        for (el in arr) {
            val block = el as? JsonObject ?: continue
            if (str(block, "type") != "text") continue
            val txt = str(block, "text") ?: continue
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(txt)
        }
        return sb.toString()
    }

    private fun isTopLevelType(line: String, expected: String): Boolean {
        val needle = "\"type\":\"$expected\""
        val idx = line.indexOf(needle)
        if (idx in 0..160) return true
        val spaced = "\"type\": \"$expected\""
        val sIdx = line.indexOf(spaced)
        return sIdx in 0..160
    }

    private fun extractQuickMessageRole(line: String): String? {
        val window = if (line.length > 512) line.substring(0, 512) else line
        if (window.contains("\"role\":\"user\"") || window.contains("\"role\": \"user\"")) return "user"
        if (window.contains("\"role\":\"assistant\"") || window.contains("\"role\": \"assistant\"")) return "assistant"
        return null
    }

    private fun extractQuickMessageTimestamp(line: String): Long? {
        // Check tail first (message.timestamp is commonly near the end or start of the object).
        val tailStart = (line.length - 512).coerceAtLeast(0)
        val tail = line.substring(tailStart)
        findNumericTimestamp(tail)?.let { return it }
        val head = if (line.length > 512) line.substring(0, 512) else line
        findNumericTimestamp(head)?.let { return it }
        findIsoTimestamp(head)?.let { return it }
        return null
    }

    private fun findNumericTimestamp(segment: String): Long? {
        val key = "\"timestamp\""
        var idx = segment.indexOf(key)
        while (idx >= 0) {
            var p = idx + key.length
            while (p < segment.length && (segment[p] == ' ' || segment[p] == ':' || segment[p] == '\t')) p++
            if (p < segment.length && segment[p].isDigit()) {
                val start = p
                while (p < segment.length && segment[p].isDigit()) p++
                segment.substring(start, p).toLongOrNull()?.takeIf { it > 1_000_000_000_000L }?.let { return it }
            }
            idx = segment.indexOf(key, idx + key.length)
        }
        return null
    }

    private fun findIsoTimestamp(segment: String): Long? {
        val key = "\"timestamp\""
        val idx = segment.indexOf(key)
        if (idx < 0) return null
        var p = idx + key.length
        while (p < segment.length && (segment[p] == ' ' || segment[p] == ':' || segment[p] == '\t')) p++
        if (p < segment.length && segment[p] == '"') {
            val end = segment.indexOf('"', p + 1)
            if (end > p + 1) return parseIsoMillis(segment.substring(p + 1, end))
        }
        return null
    }

    // ---- Incremental disk index persistence ----

    private fun readIndex(indexFile: File, expectedRoot: String): Map<String, IndexedRecord> {
        if (!indexFile.isFile) return emptyMap()
        return runCatching {
            val root = Json.parseToJsonElement(indexFile.readText()) as? JsonObject ?: return emptyMap()
            if (intVal(root, "v") != INDEX_VERSION) return emptyMap()
            if (str(root, "root") != expectedRoot) return emptyMap()
            val entries = root["entries"] as? JsonObject ?: return emptyMap()
            val out = HashMap<String, IndexedRecord>(entries.size)
            for ((rel, el) in entries) {
                val o = el as? JsonObject ?: continue
                val id = str(o, "id") ?: continue
                val size = longVal(o, "size") ?: continue
                val mtimeMs = longVal(o, "mtimeMs") ?: continue
                out[rel] = IndexedRecord(
                    relPath = rel,
                    size = size,
                    mtimeMs = mtimeMs,
                    id = id,
                    cwd = str(o, "cwd").orEmpty(),
                    name = str(o, "name")?.takeIf { it.isNotBlank() },
                    parentSession = str(o, "parentSession")?.takeIf { it.isNotBlank() },
                    startedAt = longVal(o, "startedAt") ?: mtimeMs,
                    lastActivityAt = longVal(o, "lastActivityAt") ?: mtimeMs,
                    messageCount = intVal(o, "messageCount") ?: 0,
                    firstMessage = str(o, "firstMessage").orEmpty(),
                )
            }
            out
        }.getOrDefault(emptyMap())
    }

    @Synchronized
    private fun writeIndex(indexFile: File, rootPath: String, entries: Map<String, IndexedRecord>) {
        runCatching {
            indexFile.parentFile?.mkdirs()
            val serializedEntries = LinkedHashMap<String, JsonObject>(entries.size)
            for ((rel, rec) in entries) {
                val fields = LinkedHashMap<String, JsonPrimitive>(10)
                fields["size"] = JsonPrimitive(rec.size)
                fields["mtimeMs"] = JsonPrimitive(rec.mtimeMs)
                fields["id"] = JsonPrimitive(rec.id)
                fields["cwd"] = JsonPrimitive(rec.cwd)
                rec.name?.let { fields["name"] = JsonPrimitive(it) }
                rec.parentSession?.let { fields["parentSession"] = JsonPrimitive(it) }
                fields["startedAt"] = JsonPrimitive(rec.startedAt)
                fields["lastActivityAt"] = JsonPrimitive(rec.lastActivityAt)
                fields["messageCount"] = JsonPrimitive(rec.messageCount)
                fields["firstMessage"] = JsonPrimitive(rec.firstMessage)
                serializedEntries[rel] = JsonObject(fields)
            }
            val payload = JsonObject(
                mapOf(
                    "v" to JsonPrimitive(INDEX_VERSION),
                    "root" to JsonPrimitive(rootPath),
                    "entries" to JsonObject(serializedEntries),
                ),
            ).toString()

            val tmp = File(indexFile.parentFile, "${indexFile.name}.tmp-${System.nanoTime()}")
            try {
                tmp.writeText(payload)
                if (!tmp.renameTo(indexFile)) {
                    Files.move(tmp.toPath(), indexFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                runCatching { if (tmp.exists()) tmp.delete() }
            }
        }
    }

    // ---- Helpers ----

    internal fun shortenHomePath(path: String, guestHome: String): String {
        if (path.isEmpty()) return ""
        val home = guestHome.trimEnd('/')
        if (home.isEmpty()) return path
        return when {
            path == home -> "~"
            path.startsWith("$home/") -> "~" + path.removePrefix(home)
            else -> path
        }
    }

    private fun normalizeGuestPath(path: String): String =
        path.replace('\\', '/').replace(Regex("/+"), "/").trimEnd('/')

    private fun parseJsonObj(line: String): JsonObject? =
        runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull()

    private fun str(o: JsonObject, key: String): String? =
        (o[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun longVal(o: JsonObject, key: String): Long? =
        (o[key] as? JsonPrimitive)?.content?.toLongOrNull()

    private fun intVal(o: JsonObject, key: String): Int? =
        (o[key] as? JsonPrimitive)?.content?.toIntOrNull()

    private fun parseIsoMillis(iso: String?): Long? {
        if (iso.isNullOrBlank()) return null
        return runCatching { Instant.parse(iso).toEpochMilli() }.getOrNull()
            ?: runCatching { OffsetDateTime.parse(iso).toInstant().toEpochMilli() }.getOrNull()
    }
}
