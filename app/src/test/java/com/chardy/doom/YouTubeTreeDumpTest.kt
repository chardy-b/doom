package com.chardy.doom

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class YouTubeTreeDumpTest {
    private class Fake(
        val id: String? = null,
        val kids: MutableList<Fake?> = mutableListOf(),
        val pkg: String? = YOUTUBE_PACKAGE,
        val txt: String? = null,
        val desc: String? = null,
        val log: MutableList<Fake> = mutableListOf(),
    ) : DebugTreeNode {
        var recycled = 0
        override fun packageName() = pkg
        override fun className() = "android.widget.FrameLayout"
        override fun resourceId() = id
        override fun text() = txt
        override fun description() = desc
        override fun bounds() = "[0,0][10,10]"
        override fun visible() = true
        override fun clickable() = false
        override fun scrollable() = id == "$YOUTUBE_PACKAGE:id/reel_recycler"
        override fun childCount() = kids.size
        override fun child(index: Int): DebugTreeNode? = kids[index]?.also { log += it }
        override fun recycle() { recycled++ }
    }

    private val clock = { 0L }
    private fun yt(name: String) = "$YOUTUBE_PACKAGE:id/$name"

    @Test fun formatsIndentedLinesFlagsAndMarkers() {
        val player = Fake(yt("reel_watch_player"), txt = "Hello\nworld", desc = "x".repeat(100))
        val root = Fake(yt("root"), mutableListOf(Fake(yt("reel_recycler"), mutableListOf(player)), Fake(yt("shorts_pivot"))))
        val dump = YouTubeTreeDumper.dump(root, clock)
        val lines = dump.body.lines()
        assertTrue(lines[0].startsWith("android.widget.FrameLayout id=${yt("root")} n=2 [0,0][10,10] V"))
        assertTrue(lines[1].startsWith("  android.widget.FrameLayout id=${yt("reel_recycler")} n=1"))
        assertTrue(lines[1].contains(" V S  <<PLAYER-ID"))
        assertTrue(lines[2].startsWith("    "))
        assertTrue(lines[2].contains("text=\"Hello world\""))
        assertTrue(lines[2].contains("desc=\"" + "x".repeat(60) + "...\""))
        assertEquals(4, dump.nodes)
        assertEquals(2, dump.maxDepth)
        assertEquals(listOf("reel_recycler@1", "reel_watch_player@2"), dump.knownIds)
        assertEquals(listOf("shorts_pivot@1"), dump.shortsLikeIds)
        assertTrue(dump.truncation.isEmpty())
        assertFalse(dump.body.contains("TRUNCATED"))
        assertEquals(1, root.recycled)
    }

    @Test fun capsNodesAndRecyclesEveryAcquiredNode() {
        val acquired = mutableListOf<Fake>()
        val root = Fake(log = acquired, kids = MutableList(YouTubeTreeDumper.MAX_NODES + 50) { Fake() })
        val dump = YouTubeTreeDumper.dump(root, clock)
        assertEquals(YouTubeTreeDumper.MAX_NODES, dump.nodes)
        assertTrue(dump.truncation.contains("nodes>${YouTubeTreeDumper.MAX_NODES}"))
        assertTrue(dump.body.endsWith("[TRUNCATED: nodes>${YouTubeTreeDumper.MAX_NODES}]\n"))
        assertEquals(1, root.recycled)
        assertTrue(acquired.all { it.recycled == 1 })
        assertTrue(root.kids.drop(acquired.size).all { it!!.recycled == 0 })
    }

    @Test fun capsDepthAndCountsProductionLimitFacts() {
        val acquired = mutableListOf<Fake>()
        var leaf = Fake(yt("deep"), log = acquired)
        repeat(YouTubeTreeDumper.MAX_DEPTH + 5) { leaf = Fake(kids = mutableListOf(leaf), log = acquired) }
        val root = Fake(kids = mutableListOf(leaf, null, Fake(pkg = "com.android.systemui"), Fake("bad id")), log = acquired)
        val dump = YouTubeTreeDumper.dump(root, clock)
        assertEquals(YouTubeTreeDumper.MAX_DEPTH, dump.maxDepth)
        assertTrue(dump.truncation.contains("depth>${YouTubeTreeDumper.MAX_DEPTH}"))
        assertTrue(dump.body.contains("[1 children omitted: depth cap]"))
        assertEquals(1, dump.nullChildren)
        assertEquals(1, dump.foreignNodes)
        assertEquals("com.android.systemui", dump.firstForeignPackage)
        assertEquals(1, dump.invalidIds)
        assertTrue(dump.body.contains("<<INVALID-ID"))
        assertEquals(YouTubeTreeDumper.PRODUCTION_MAX_DEPTH + 1 + 2, dump.nodesWithinProductionDepth)
        assertTrue(dump.nodesDeeperThanProduction > 0)
        assertTrue(acquired.all { it.recycled == 1 })
    }

    @Test fun capsSizeAndTime() {
        val big = Fake(kids = MutableList(2_500) { Fake(txt = "t".repeat(60), desc = "d".repeat(60)) })
        val dump = YouTubeTreeDumper.dump(big, clock)
        assertTrue(dump.body.length <= YouTubeTreeDumper.MAX_CHARS + 100)
        assertTrue(dump.truncation.contains("size>${YouTubeTreeDumper.MAX_CHARS}chars"))
        var now = 0L
        val slow = YouTubeTreeDumper.dump(Fake(kids = MutableList(10) { Fake() })) { now.also { now += 2_000L } }
        assertTrue(slow.truncation.any { it.startsWith("time>") })
        assertTrue(slow.nodes < 11)
    }

    @Test fun nullRootAndHeaderIncludeCollectorVerdict() {
        val empty = YouTubeTreeDumper.dump(null, clock)
        assertEquals(0, empty.nodes)
        assertTrue(empty.body.contains("rootInActiveWindow returned null"))
        val context = YouTubeCaptureContext(3, "2026-12-01 10:00:00", "15 (API 35)", "Google Pixel",
            "versionCode 130", "19.45 (1)", "reportViewIds=true", YOUTUBE_PACKAGE, YOUTUBE_PACKAGE,
            YouTubeIdReport(complete = false, player = true, shelf = false), 7)
        val root = Fake(yt("reel_watch_player"))
        val capture = YouTubeCaptureFormatter.format(context, YouTubeTreeDumper.dump(root, clock))
        assertEquals(3, capture.number)
        assertEquals("INCOMPLETE, player=yes, shelf=no -> not Shorts", capture.verdict)
        assertTrue(capture.text.startsWith("=== Doom YouTube capture #3 ===\n"))
        assertTrue(capture.text.contains("complete=false player=true shelf=false isPlayer=false (7 ms)"))
        assertTrue(capture.text.contains("known player/shelf IDs (name@depth): reel_watch_player@0"))
        assertTrue(capture.text.contains("--- tree ---\nandroid.widget.FrameLayout id="))
        assertFalse(capture.text.contains("WARNING"))
    }

    @Test fun logKeepsLastTenNewestFirst() {
        val log = YouTubeCaptureLog()
        repeat(12) { val n = log.nextNumber(); log.add(YouTubeCapture(n, "t", "v", 1, "capture $n")) }
        assertEquals((12 downTo 3).toList(), log.all().map { it.number })
        assertTrue(log.combined().startsWith("capture 3\n\ncapture 4"))
        log.clear()
        assertTrue(log.all().isEmpty())
        assertEquals(13, log.nextNumber())
    }
}
