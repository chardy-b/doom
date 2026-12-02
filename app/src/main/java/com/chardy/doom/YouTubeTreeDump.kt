package com.chardy.doom

/**
 * Debug-only YouTube tree capture (WIL-246). Rich explicitly opted into this raw dump to fix
 * Shorts detection; it is never used for detection, never persisted, and leaves Doom only by an
 * explicit Copy/Share tap. Pure Kotlin so the formatter and caps run as a JVM unit test.
 */
internal interface DebugTreeNode {
    fun packageName(): CharSequence?
    fun className(): CharSequence?
    fun resourceId(): CharSequence?
    fun text(): CharSequence?
    fun description(): CharSequence?
    fun bounds(): String
    fun visible(): Boolean
    fun clickable(): Boolean
    fun scrollable(): Boolean
    fun childCount(): Int
    fun child(index: Int): DebugTreeNode?
    fun recycle()
}

internal data class YouTubeTreeDump(
    val body: String,
    val nodes: Int,
    val maxDepth: Int,
    val truncation: List<String>,
    /** Known production player/shelf IDs as `name@depth`, in visit order. */
    val knownIds: List<String>,
    /** Any other YouTube ID containing reel/shorts, as `name@depth` (first occurrence). */
    val shortsLikeIds: List<String>,
    val nodesWithinProductionDepth: Int,
    val nodesDeeperThanProduction: Int,
    val foreignNodes: Int,
    val firstForeignPackage: String?,
    val invalidIds: Int,
    val firstInvalidId: String?,
    val nullChildren: Int,
    /** Paste-friendly variant: only nodes with an ID or children, short names, text/desc <= 30. */
    val compactBody: String = "",
    /** Leaf nodes without an ID left out of [compactBody]. */
    val compactSkipped: Int = 0,
    /** Compact lines dropped because [compactBody] reached [YouTubeTreeDumper.COMPACT_BODY_MAX]. */
    val compactDropped: Int = 0,
)

internal object YouTubeTreeDumper {
    const val MAX_NODES = 3_000
    const val MAX_DEPTH = 60
    const val MAX_CHARS = 300_000
    const val MAX_FIELD = 60
    const val COMPACT_FIELD = 30
    const val COMPACT_BODY_MAX = 12_000
    const val TIMEOUT_MS = 5_000L
    /** YouTubeIdCollector's limits, reused for the header explanation only. */
    const val PRODUCTION_MAX_NODES = YouTubeIdCollector.MAX_NODES
    const val PRODUCTION_MAX_DEPTH = YouTubeIdCollector.MAX_DEPTH
    private const val MAX_LISTED_IDS = 40
    private const val ID_PREFIX = "$YOUTUBE_PACKAGE:id/"

    /** Takes ownership of [root] and recycles every node it obtains, on every exit path. */
    fun dump(root: DebugTreeNode?, now: () -> Long): YouTubeTreeDump {
        val body = StringBuilder()
        val compact = StringBuilder()
        var compactSkipped = 0
        var compactDropped = 0
        val truncation = linkedSetOf<String>()
        val known = mutableListOf<String>()
        val shortsLike = linkedMapOf<String, Int>()
        var nodes = 0
        var maxDepth = 0
        var within = 0
        var deeper = 0
        var foreign = 0
        var firstForeign: String? = null
        var invalid = 0
        var firstInvalid: String? = null
        var nulls = 0
        val start = now()

        fun stopped(): Boolean {
            if (nodes >= MAX_NODES) truncation += "nodes>$MAX_NODES"
            if (now() - start > TIMEOUT_MS) truncation += "time>${TIMEOUT_MS}ms"
            return truncation.any { it.startsWith("nodes") || it.startsWith("time") || it.startsWith("size") }
        }

        fun emit(line: String): Boolean {
            if (body.length + line.length + 1 > MAX_CHARS) { truncation += "size>${MAX_CHARS}chars"; return false }
            body.append(line).append('\n')
            return true
        }

        fun visit(node: DebugTreeNode, depth: Int) {
            if (stopped()) return
            nodes++
            if (depth > maxDepth) maxDepth = depth
            if (depth <= PRODUCTION_MAX_DEPTH) within++ else deeper++
            val pkg = node.packageName()?.toString()
            if (pkg != YOUTUBE_PACKAGE) {
                foreign++
                if (firstForeign == null) firstForeign = pkg ?: "null"
            }
            val id = node.resourceId()?.toString()
            val marker = YouTubeIdSanitizer.marker(id)
            val shortId = id?.removePrefix(ID_PREFIX)
            when (marker) {
                YouTubeMarker.PLAYER, YouTubeMarker.SHELF ->
                    if (known.size < MAX_LISTED_IDS) known += "$shortId@$depth"
                YouTubeMarker.INVALID -> { invalid++; if (firstInvalid == null) firstInvalid = clip(id) }
                YouTubeMarker.OTHER -> if (id != null && shortId != null && id.startsWith(ID_PREFIX) &&
                    (shortId.contains("reel") || shortId.contains("short")) &&
                    shortId !in shortsLike && shortsLike.size < MAX_LISTED_IDS) shortsLike[shortId] = depth
            }
            val children = node.childCount()
            val line = buildString {
                repeat(depth) { append("  ") }
                append(node.className()?.toString() ?: "?")
                if (id != null) append(" id=").append(id)
                if (pkg != YOUTUBE_PACKAGE) append(" pkg=").append(pkg ?: "null")
                append(" n=").append(children)
                append(' ').append(node.bounds())
                if (node.visible()) append(" V")
                if (node.clickable()) append(" C")
                if (node.scrollable()) append(" S")
                node.text()?.let { append(" text=\"").append(clip(it)).append('"') }
                node.description()?.let { append(" desc=\"").append(clip(it)).append('"') }
                when (marker) {
                    YouTubeMarker.PLAYER -> append("  <<PLAYER-ID")
                    YouTubeMarker.SHELF -> append("  <<SHELF-ID")
                    YouTubeMarker.INVALID -> append("  <<INVALID-ID")
                    YouTubeMarker.OTHER -> Unit
                }
            }
            if (!emit(line)) return
            if (id == null && children <= 0) compactSkipped++ else {
                val compactLine = buildString {
                    repeat(depth) { append(' ') }
                    append(shortClass(node.className()))
                    if (shortId != null) append(" #").append(clip(shortId))
                    if (pkg != YOUTUBE_PACKAGE) append(" pkg=").append(clip(pkg ?: "null"))
                    append(' ').append(node.bounds())
                    node.text()?.let { append(" t=\"").append(clip(it, COMPACT_FIELD)).append('"') }
                    node.description()?.let { append(" d=\"").append(clip(it, COMPACT_FIELD)).append('"') }
                    when (marker) {
                        YouTubeMarker.PLAYER -> append(" <<PLAYER")
                        YouTubeMarker.SHELF -> append(" <<SHELF")
                        YouTubeMarker.INVALID -> append(" <<INVALID")
                        YouTubeMarker.OTHER -> Unit
                    }
                }
                if (compactDropped == 0 && compact.length + compactLine.length + 1 <= COMPACT_BODY_MAX) {
                    compact.append(compactLine).append('\n')
                } else compactDropped++
            }
            if (children <= 0) return
            if (depth >= MAX_DEPTH) {
                truncation += "depth>$MAX_DEPTH"
                emit("  ".repeat(depth + 1) + "[$children children omitted: depth cap]")
                return
            }
            for (index in 0 until children) {
                if (stopped()) return
                val child = try { node.child(index) } catch (_: RuntimeException) { null }
                if (child == null) {
                    nulls++
                    if (!emit("  ".repeat(depth + 1) + "[null child $index]")) return
                    continue
                }
                try { visit(child, depth + 1) } finally { recycle(child) }
            }
        }

        if (root == null) {
            body.append("[no root: rootInActiveWindow returned null]\n")
            compact.append("[no root: rootInActiveWindow returned null]\n")
        } else {
            try { visit(root, 0) }
            catch (failure: RuntimeException) { truncation += "error:${failure.javaClass.simpleName}" }
            finally { recycle(root) }
        }
        if (truncation.isNotEmpty()) body.append("[TRUNCATED: ").append(truncation.joinToString(", ")).append("]\n")
        return YouTubeTreeDump(
            body.toString(), nodes, maxDepth, truncation.toList(), known,
            shortsLike.map { (name, depth) -> "$name@$depth" }, within, deeper,
            foreign, firstForeign, invalid, firstInvalid, nulls,
            compact.toString(), compactSkipped, compactDropped,
        )
    }

    private fun recycle(node: DebugTreeNode) { try { node.recycle() } catch (_: RuntimeException) { } }

    /** Short class name after the last '.', e.g. `android.widget.FrameLayout` -> `FrameLayout`. */
    fun shortClass(value: CharSequence?): String {
        val name = value?.toString() ?: return "?"
        return clip(name.substringAfterLast('.').ifEmpty { name })
    }

    fun clip(value: CharSequence?, max: Int = MAX_FIELD): String {
        if (value == null) return ""
        val out = StringBuilder()
        for (c in value) {
            if (out.length >= max) return out.append("...").toString()
            out.append(if (c < ' ' || c == '"' || c == '\u007f') ' ' else c)
        }
        return out.toString()
    }
}

internal data class YouTubeCaptureContext(
    val number: Int,
    val timestamp: String,
    val android: String,
    val device: String,
    val doomVersion: String,
    val youtubeVersion: String,
    val serviceFlags: String,
    val collectorRootPackage: String?,
    val dumpRootPackage: String?,
    val collector: YouTubeIdReport,
    val collectorMs: Long,
)

internal data class YouTubeCapture(
    val number: Int,
    val time: String,
    val verdict: String,
    val nodes: Int,
    val text: String,
    /** Paste-friendly variant (<= [YouTubeCaptureFormatter.COMPACT_MAX] chars) for the accessibility button. */
    val compact: String = text,
)

internal object YouTubeCaptureFormatter {
    /** Fits about three Telegram messages (4,096 chars each). */
    const val COMPACT_MAX = 12_000
    private const val COMPACT_TRAILER_RESERVE = 200

    fun verdict(context: YouTubeCaptureContext): String =
        if (context.dumpRootPackage != null && context.dumpRootPackage != YOUTUBE_PACKAGE) "not YouTube"
        else verdict(context.collector)

    fun verdict(report: YouTubeIdReport): String =
        "${if (report.complete) "complete" else "INCOMPLETE"}, player=${yes(report.player)}, shelf=${yes(report.shelf)}" +
            " -> ${if (YouTubeShortsClassifier.isPlayer(report)) "SHORTS" else "not Shorts"}"

    fun format(context: YouTubeCaptureContext, dump: YouTubeTreeDump): YouTubeCapture {
        val full = header(context, dump) +
            "line format: class id=... n=childCount [l,t][r,b] V=visible C=clickable S=scrollable text/desc<=60\n" +
            "--- tree ---\n" + dump.body
        return YouTubeCapture(context.number, context.timestamp, verdict(context), dump.nodes, full, compact(context, dump))
    }

    /** Header + verdict + markers + limits, then the compact node list, hard-capped at [COMPACT_MAX]. */
    fun compact(context: YouTubeCaptureContext, dump: YouTubeTreeDump): String {
        val head = header(context, dump) +
            "compact: depth-indented Class #id [l,t][r,b] t/d=text/desc<=${YouTubeTreeDumper.COMPACT_FIELD}; " +
            "${dump.compactSkipped} leaf nodes without id omitted; full dump: Doom Debug > Share all\n" +
            "--- compact tree ---\n"
        val budget = (COMPACT_MAX - head.length - COMPACT_TRAILER_RESERVE).coerceAtLeast(0)
        val lines = dump.compactBody.lineSequence().filter { it.isNotEmpty() }.toList()
        val out = StringBuilder(head)
        var shown = 0
        for (line in lines) {
            if (out.length - head.length + line.length + 1 > budget) break
            out.append(line).append('\n')
            shown++
        }
        val omitted = lines.size - shown + dump.compactDropped
        if (omitted > 0) out.append("[COMPACT TRUNCATED: ").append(omitted)
            .append(" more lines; full dump: Doom Debug > Share all]\n")
        if (dump.truncation.isNotEmpty()) out.append("[TRUNCATED: ").append(dump.truncation.joinToString(", ")).append("]\n")
        val text = out.toString()
        if (text.length <= COMPACT_MAX) return text
        val marker = "\n[COMPACT TRUNCATED at $COMPACT_MAX chars]\n"
        return text.take(COMPACT_MAX - marker.length) + marker
    }

    private fun header(context: YouTubeCaptureContext, dump: YouTubeTreeDump): String {
        val c = context.collector
        return buildString {
            append("=== Doom YouTube capture #").append(context.number).append(" ===\n")
            append("time: ").append(context.timestamp).append('\n')
            append("android: ").append(context.android).append(", device: ").append(context.device).append('\n')
            append("doom: ").append(context.doomVersion).append('\n')
            append("youtube: ").append(context.youtubeVersion).append('\n')
            append("service flags: ").append(context.serviceFlags).append('\n')
            append("root package (collector / dump): ").append(context.collectorRootPackage ?: "null")
                .append(" / ").append(context.dumpRootPackage ?: "null").append('\n')
            if (context.dumpRootPackage != YOUTUBE_PACKAGE) append("WARNING: active window is not YouTube\n")
            append("production YouTubeIdCollector (max ").append(YouTubeTreeDumper.PRODUCTION_MAX_NODES)
                .append(" nodes, depth ").append(YouTubeTreeDumper.PRODUCTION_MAX_DEPTH).append(", 100 ms): complete=")
                .append(c.complete).append(" player=").append(c.player).append(" shelf=").append(c.shelf)
                .append(" isPlayer=").append(YouTubeShortsClassifier.isPlayer(c))
                .append(" (").append(context.collectorMs).append(" ms)\n")
            append("verdict: ").append(verdict(context)).append('\n')
            append("known player/shelf IDs (name@depth): ")
                .append(dump.knownIds.ifEmpty { listOf("none") }.joinToString(", ")).append('\n')
            append("other reel/shorts IDs (name@depth): ")
                .append(dump.shortsLikeIds.ifEmpty { listOf("none") }.joinToString(", ")).append('\n')
            append("tree: nodes=").append(dump.nodes).append(" maxDepth=").append(dump.maxDepth)
                .append(" truncated=").append(dump.truncation.ifEmpty { listOf("no") }.joinToString(",")).append('\n')
            append("vs production limits: nodes at depth<=").append(YouTubeTreeDumper.PRODUCTION_MAX_DEPTH).append('=')
                .append(dump.nodesWithinProductionDepth).append(" (budget ").append(YouTubeTreeDumper.PRODUCTION_MAX_NODES)
                .append(") deeper=").append(dump.nodesDeeperThanProduction)
                .append(" foreignPkg=").append(dump.foreignNodes).append(dump.firstForeignPackage?.let { " (first $it)" } ?: "")
                .append(" invalidIds=").append(dump.invalidIds).append(dump.firstInvalidId?.let { " (first $it)" } ?: "")
                .append(" nullChildren=").append(dump.nullChildren).append('\n')
        }
    }

    private fun yes(value: Boolean) = if (value) "yes" else "no"
}

/** Process-memory only: keeps the last [MAX] captures, newest first. */
internal class YouTubeCaptureLog {
    companion object { const val MAX = 10 }
    private var next = 1
    private val items = ArrayDeque<YouTubeCapture>()
    @Synchronized fun nextNumber(): Int = next++
    @Synchronized fun add(capture: YouTubeCapture) {
        items.addFirst(capture)
        while (items.size > MAX) items.removeLast()
    }
    @Synchronized fun all(): List<YouTubeCapture> = items.toList()
    @Synchronized fun clear() { items.clear() }
    fun combined(): String = all().reversed().joinToString("\n\n") { it.text }
}
