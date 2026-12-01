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
)

internal object YouTubeTreeDumper {
    const val MAX_NODES = 3_000
    const val MAX_DEPTH = 60
    const val MAX_CHARS = 300_000
    const val MAX_FIELD = 60
    const val TIMEOUT_MS = 5_000L
    /** Mirrors YouTubeIdCollector's private limits for the header explanation only. */
    const val PRODUCTION_MAX_NODES = 128
    const val PRODUCTION_MAX_DEPTH = 8
    private const val MAX_LISTED_IDS = 40
    private const val ID_PREFIX = "$YOUTUBE_PACKAGE:id/"

    /** Takes ownership of [root] and recycles every node it obtains, on every exit path. */
    fun dump(root: DebugTreeNode?, now: () -> Long): YouTubeTreeDump {
        val body = StringBuilder()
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
        )
    }

    private fun recycle(node: DebugTreeNode) { try { node.recycle() } catch (_: RuntimeException) { } }

    fun clip(value: CharSequence?): String {
        if (value == null) return ""
        val out = StringBuilder()
        for (c in value) {
            if (out.length >= MAX_FIELD) return out.append("...").toString()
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
)

internal object YouTubeCaptureFormatter {
    fun verdict(report: YouTubeIdReport): String =
        "${if (report.complete) "complete" else "INCOMPLETE"}, player=${yes(report.player)}, shelf=${yes(report.shelf)}" +
            " -> ${if (YouTubeShortsClassifier.isPlayer(report)) "SHORTS" else "not Shorts"}"

    fun format(context: YouTubeCaptureContext, dump: YouTubeTreeDump): YouTubeCapture {
        val c = context.collector
        val header = buildString {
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
            append("verdict: ").append(verdict(c)).append('\n')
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
            append("line format: class id=... n=childCount [l,t][r,b] V=visible C=clickable S=scrollable text/desc<=60\n")
            append("--- tree ---\n")
        }
        return YouTubeCapture(context.number, context.timestamp, verdict(c), dump.nodes, header + dump.body)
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
