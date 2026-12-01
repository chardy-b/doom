package com.chardy.doom

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Debug-only raw adapter for the explicit YouTube capture button; never used for detection. */
@Suppress("DEPRECATION")
private class AndroidDebugTreeNode(private val node: AccessibilityNodeInfo) : DebugTreeNode {
    override fun packageName(): CharSequence? = node.packageName
    override fun className(): CharSequence? = node.className
    override fun resourceId(): CharSequence? = node.viewIdResourceName
    override fun text(): CharSequence? = node.text
    override fun description(): CharSequence? = node.contentDescription
    override fun bounds(): String {
        val r = Rect()
        node.getBoundsInScreen(r)
        return "[${r.left},${r.top}][${r.right},${r.bottom}]"
    }
    override fun visible() = node.isVisibleToUser
    override fun clickable() = node.isClickable
    override fun scrollable() = node.isScrollable
    override fun childCount() = node.childCount
    override fun child(index: Int): DebugTreeNode? = node.getChild(index)?.let(::AndroidDebugTreeNode)
    override fun recycle() = node.recycle()
}

/** Process-memory capture list shown on the Debug tab. Mutated on the main thread only. */
internal object YouTubeCaptures {
    private const val COPY_LIMIT = 100_000
    private const val AUTHORITY_SUFFIX = ".captures"
    val log = YouTubeCaptureLog()
    var items by mutableStateOf(emptyList<YouTubeCapture>())
        private set

    fun add(capture: YouTubeCapture) { log.add(capture); items = log.all() }
    fun clear() { log.clear(); items = emptyList() }

    fun copy(context: Context, capture: YouTubeCapture): String {
        val text = if (capture.text.length <= COPY_LIMIT) capture.text else capture.text.take(COPY_LIMIT) +
            "\n[COPY TRUNCATED at $COPY_LIMIT chars: use Share all for the full capture]\n"
        return if (putClip(context, "Doom YouTube capture #${capture.number}", text)) {
            "Copied capture #${capture.number}" + if (text.length < capture.text.length) " (truncated)" else ""
        } else "Copy failed. Use Share all instead."
    }

    /** Accessibility-button path: copies the paste-friendly compact variant (<= 12,000 chars). */
    fun copyCompact(context: Context, capture: YouTubeCapture): String =
        if (putClip(context, "Doom YouTube capture #${capture.number}", capture.compact)) {
            "Doom: capture #${capture.number} copied"
        } else "Doom: capture #${capture.number} saved, copy failed"

    /** The single clipboard write for YouTube captures; only ever reached from an explicit tap. */
    private fun putClip(context: Context, label: String, text: String): Boolean = try {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        true
    } catch (_: RuntimeException) { false }

    /** Writes one text file to Doom's cache and offers it through the system share sheet. */
    fun share(context: Context): String {
        val text = log.combined()
        if (text.isEmpty()) return "No captures to share."
        return try {
            val dir = File(context.cacheDir, "youtube-captures")
            dir.mkdirs()
            dir.listFiles()?.forEach { it.delete() }
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val file = File(dir, "doom-youtube-captures-$stamp.txt")
            file.writeText(text)
            val uri = FileProvider.getUriForFile(context, BuildConfig.APPLICATION_ID + AUTHORITY_SUFFIX, file)
            val send = Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .putExtra(Intent.EXTRA_SUBJECT, file.name)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            send.clipData = ClipData.newRawUri(file.name, uri)
            context.startActivity(Intent.createChooser(send, "Share YouTube captures"))
            "Sharing ${file.name}"
        } catch (failure: Exception) { "Share failed: ${failure.javaClass.simpleName}" }
    }
}

/**
 * Small floating "Capture" pill shown only while YouTube is the active window and the Debug
 * toggle is on. It is independent of every Instagram consent and of the Shorts reminder opt-in.
 */
internal class YouTubeCaptureButton(
    private val service: AccessibilityService,
    private val handler: Handler,
    private val enabled: () -> Boolean,
) {
    private companion object {
        const val LABEL = "Capture"
        const val CHECK_INTERVAL_MS = 500L
        const val FLASH_MS = 1_500L
    }

    private var view: TextView? = null
    private var manager: WindowManager? = null
    private var lastCheck = Long.MIN_VALUE / 2
    private var capturing = false
    private val resetLabel = Runnable { view?.text = LABEL }

    fun onEvent(packageName: CharSequence?, eventType: Int, className: CharSequence?) {
        try {
            if (!enabled()) { hide(); return }
            val stateChange = eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            if (YouTubeIdSanitizer.exact(packageName, BuildConfig.APPLICATION_ID)) {
                if (stateChange && YouTubeIdSanitizer.exact(className, MainActivity::class.java.name)) hide()
                return
            }
            val youtube = YouTubeIdSanitizer.exact(packageName, YOUTUBE_PACKAGE)
            if (youtube == (view != null)) return
            val now = SystemClock.elapsedRealtime()
            if (!stateChange && now - lastCheck < CHECK_INTERVAL_MS) return
            lastCheck = now
            when (activeWindowIsYouTube()) {
                true -> show()
                false -> hide()
                null -> Unit
            }
        } catch (_: RuntimeException) { hide() }
    }

    @Suppress("DEPRECATION")
    private fun activeWindowIsYouTube(): Boolean? {
        val root = service.rootInActiveWindow ?: return null
        return try { YouTubeIdSanitizer.exact(root.packageName, YOUTUBE_PACKAGE) } finally { root.recycle() }
    }

    private fun show() {
        if (view != null) return
        val windows = service.getSystemService(WindowManager::class.java) ?: return
        val density = service.resources.displayMetrics.density
        val pill = TextView(service).apply {
            text = LABEL
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setTextColor(BreathingVisuals.PAPER)
            gravity = Gravity.CENTER
            minHeight = (40 * density).toInt()
            setPadding((12 * density).toInt(), (6 * density).toInt(), (12 * density).toInt(), (6 * density).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 20 * density
                setColor(BreathingVisuals.INK)
                setStroke((1 * density).toInt().coerceAtLeast(1), BreathingVisuals.GOLD)
            }
            alpha = 0.85f
            contentDescription = "Capture YouTube screen tree"
            setOnClickListener { capture(copyToClipboard = false) }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = (4 * density).toInt()
            y = service.resources.displayMetrics.heightPixels / 3
        }
        try {
            windows.addView(pill, params)
            view = pill
            manager = windows
        } catch (_: RuntimeException) { }
    }

    fun hide() {
        val current = view ?: return
        view = null
        handler.removeCallbacks(resetLabel)
        try { manager?.removeViewImmediate(current) } catch (_: RuntimeException) { }
        manager = null
    }

    /**
     * Shared by the pill and the accessibility button. With [copyToClipboard] the compact variant
     * is copied and a short Toast confirms it; the capture always joins the last-10 list.
     */
    fun capture(copyToClipboard: Boolean) {
        if (capturing) {
            if (copyToClipboard) toast("Doom: capture already running")
            return
        }
        capturing = true
        val number = YouTubeCaptures.log.nextNumber()
        handler.removeCallbacks(resetLabel)
        view?.text = "..."
        val worker = Thread({
            val result = try { collect(number) } catch (failure: RuntimeException) {
                val stamp = timestamp()
                YouTubeCapture(number, stamp, "capture failed", 0,
                    "=== Doom YouTube capture #$number ===\ntime: $stamp\nFAILED: ${failure.javaClass.name}\n")
            }
            handler.post {
                capturing = false
                YouTubeCaptures.add(result)
                view?.let { it.text = "Saved #$number"; handler.postDelayed(resetLabel, FLASH_MS) }
                if (copyToClipboard) toast(YouTubeCaptures.copyCompact(service, result))
            }
        }, "doom-youtube-capture")
        worker.start()
    }

    private fun toast(message: String) {
        try { Toast.makeText(service, message, Toast.LENGTH_SHORT).show() } catch (_: RuntimeException) { }
    }

    /** Runs the production collector first (so its 100 ms budget is not skewed), then the dump. */
    @Suppress("DEPRECATION")
    private fun collect(number: Int): YouTubeCapture {
        val clock = { SystemClock.elapsedRealtime() }
        val collectorRoot = service.rootInActiveWindow
        val collectorPackage = collectorRoot?.packageName?.toString()
        // Any other active window is recorded by package name only: no collector pass, no dump.
        val collectorInput = if (collectorRoot == null || collectorPackage == YOUTUBE_PACKAGE) collectorRoot
            else { collectorRoot.recycle(); null }
        val started = clock()
        val report = YouTubeIdCollector.collect(collectorInput?.let(::AndroidYouTubeIdNode), clock)
        val collectorMs = clock() - started
        val dumpRoot = service.rootInActiveWindow
        val dumpPackage = dumpRoot?.packageName?.toString()
        // Only YouTube's own window is ever dumped; any other active window is recorded by package only.
        val dump = if (dumpRoot == null || dumpPackage == YOUTUBE_PACKAGE) {
            YouTubeTreeDumper.dump(dumpRoot?.let(::AndroidDebugTreeNode), clock)
        } else {
            dumpRoot.recycle()
            val skipped = "[not dumped: active window is $dumpPackage, not YouTube]\n"
            YouTubeTreeDumper.dump(null, clock).copy(body = skipped, compactBody = skipped)
        }
        val context = YouTubeCaptureContext(
            number = number,
            timestamp = timestamp(),
            android = "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            device = "${Build.MANUFACTURER} ${Build.MODEL}",
            doomVersion = "versionCode ${BuildConfig.VERSION_CODE} (${BuildConfig.VERSION_NAME})",
            youtubeVersion = youtubeVersion(),
            serviceFlags = serviceFlags(),
            collectorRootPackage = collectorPackage,
            dumpRootPackage = dumpPackage,
            collector = report,
            collectorMs = collectorMs,
        )
        return YouTubeCaptureFormatter.format(context, dump)
    }

    private fun timestamp() = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS zzz", Locale.US).format(Date())

    @Suppress("DEPRECATION")
    private fun youtubeVersion(): String = try {
        val info = service.packageManager.getPackageInfo(YOUTUBE_PACKAGE, 0)
        val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        "${info.versionName} ($code)"
    } catch (failure: Exception) { "unavailable (${failure.javaClass.simpleName})" }

    private fun serviceFlags(): String = try {
        val flags = service.serviceInfo?.flags ?: 0
        "reportViewIds=${flags and AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS != 0} " +
            "includeNotImportantViews=${flags and AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS != 0} " +
            "retrieveInteractiveWindows=${flags and AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS != 0}"
    } catch (failure: RuntimeException) { "unavailable (${failure.javaClass.simpleName})" }
}
