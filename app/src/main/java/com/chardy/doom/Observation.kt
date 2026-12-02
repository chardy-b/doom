package com.chardy.doom

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Main-thread state. Persist only explicit consent/preferences, never observations or clocks. */
object Observation {
    private const val CONSENT_KEY = "sanitized_structural_report_v2"
    private const val ENTRY_GATE_CONSENT_KEY = "instagram_diagnostic_entry_gate_v1"
    internal const val SESSION_TIMER_ENABLED_KEY = "instagram_session_timer_enabled_v1"
    internal const val YOUTUBE_SHORTS_ENABLED_KEY = "youtube_shorts_reminders_v1"
    var youtubeShortsEnabled by mutableStateOf(false)
    /** Debug-only YouTube capture pill; needs only the accessibility service, no other consent. */
    internal const val YOUTUBE_CAPTURE_BUTTON_KEY = "youtube_capture_button_v1"
    var youtubeCaptureButton by mutableStateOf(false)
        private set
    var gateConsent by mutableStateOf(false)
        private set
    var sessionTimerEnabled by mutableStateOf(true)
    var reminderSettings by mutableStateOf(ReminderSettings())
        private set
    var entryGateState by mutableStateOf(EntryGateState.OUTSIDE)
        internal set
    var connected by mutableStateOf(false)
        internal set
    var report by mutableStateOf<SanitizedStructuralReport?>(null)
        private set
    var revealed by mutableStateOf(false)
        private set
    var copied by mutableStateOf(false)
        private set
    var consent by mutableStateOf(false)
        private set
    val canReveal get() = consent && connected && report != null
    val canCopy get() = canReveal && revealed
    val shadowPrediction: InstagramSurface
        get() = InstagramSurfaceShadowClassifier.classify(report)

    internal fun overlayDiagnosticStatus(): OverlayDiagnosticStatus {
        val eligible = consent && connected && report != null
        return OverlayDiagnosticStatus(
            surface = when (shadowPrediction) {
                InstagramSurface.FEED -> EntryGateSurface.FEED
                InstagramSurface.REELS -> EntryGateSurface.REELS
                InstagramSurface.STORIES -> EntryGateSurface.STORIES
                InstagramSurface.MESSAGING -> EntryGateSurface.MESSAGING
                InstagramSurface.UNKNOWN -> EntryGateSurface.UNKNOWN
            },
            reportStatus = if (eligible) OverlayReportStatus.CAPTURED else OverlayReportStatus.UNAVAILABLE,
            canCopyCurrentReport = eligible
        )
    }

    fun load(context: Context) {
        reminderSettings = ReminderSettingsStore.read(context)
        val prefs = context.getSharedPreferences("consent", Context.MODE_PRIVATE)
        prefs.edit().remove("accepted").remove("structural_fingerprints_v1")
            .remove("sanitized_structural_report_v1").apply()
        consent = prefs.getBoolean(CONSENT_KEY, false)
        gateConsent = prefs.getBoolean(ENTRY_GATE_CONSENT_KEY, false)
        sessionTimerEnabled = prefs.getBoolean(SESSION_TIMER_ENABLED_KEY, true)
        youtubeShortsEnabled = prefs.getBoolean(YOUTUBE_SHORTS_ENABLED_KEY, false)
        youtubeCaptureButton = prefs.getBoolean(YOUTUBE_CAPTURE_BUTTON_KEY, false)
        if (!consent) clear()
    }

    fun setSessionTimerEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences("consent", Context.MODE_PRIVATE).edit()
            .putBoolean(SESSION_TIMER_ENABLED_KEY, enabled).apply()
        sessionTimerEnabled = enabled
        DoomAccessibilityService.sessionTimerPreferenceChanged(enabled)
    }

    fun updateReminderSettings(context: Context, settings: ReminderSettings) {
        val disableLiveReminder = reminderSettings.enabled && !settings.enabled
        ReminderSettingsStore.write(context, settings)
        reminderSettings = settings
        if (disableLiveReminder) {
            DoomAccessibilityService.cancelEntryGate()
            DoomAccessibilityService.cancelYouTubeReminder()
        }
    }

    fun setYouTubeShortsEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences("consent", Context.MODE_PRIVATE).edit()
            .putBoolean(YOUTUBE_SHORTS_ENABLED_KEY, enabled).apply()
        youtubeShortsEnabled = enabled
        if (!enabled) DoomAccessibilityService.cancelYouTubeReminder()
    }

    fun setYouTubeCaptureButton(context: Context, enabled: Boolean) {
        context.getSharedPreferences("consent", Context.MODE_PRIVATE).edit()
            .putBoolean(YOUTUBE_CAPTURE_BUTTON_KEY, enabled).apply()
        youtubeCaptureButton = enabled
        if (!enabled) DoomAccessibilityService.hideYouTubeCaptureButton()
    }

    fun setGateConsent(context: Context, accepted: Boolean) {
        context.getSharedPreferences("consent", Context.MODE_PRIVATE).edit()
            .putBoolean(ENTRY_GATE_CONSENT_KEY, accepted).apply()
        gateConsent = accepted
        if (!accepted) {
            RemovalTraceStore.process.clear()
            DoomAccessibilityService.cancelEntryGate()
        }
    }

    fun accept(context: Context, accepted: Boolean) {
        context.getSharedPreferences("consent", Context.MODE_PRIVATE).edit()
            .remove("accepted").remove("structural_fingerprints_v1")
            .remove("sanitized_structural_report_v1").putBoolean(CONSENT_KEY, accepted).apply()
        if (consent != accepted) clear()
        consent = accepted
        if (!accepted) {
            RemovalTraceStore.process.clear()
            DoomAccessibilityService.disableObservation()
        }
    }

    internal fun record(sample: SanitizedStructuralReport?) {
        if (!consent || !connected) return
        clear()
        report = sample
    }

    fun revealReport() {
        if (canReveal) revealed = true
    }

    /** A new Debug entry hides review state without discarding the current process-local report. */
    internal fun hideReport() {
        revealed = false
        copied = false
    }

    fun copyReport(context: Context) {
        if (!canCopy) return
        val current = report ?: return
        copied = false
        writeClipboard(context, current, markReviewedCopy = true)
    }

    internal enum class RemovalTraceCopyResult { COPIED, UNAVAILABLE }

    /** Explicit, typed trace copy. It does not require service connectivity. */
    internal fun copyRemovalTrace(context: Context): RemovalTraceCopyResult {
        if (!consent || !gateConsent) return RemovalTraceCopyResult.UNAVAILABLE
        val snapshot = RemovalTraceStore.process.snapshot() ?: return RemovalTraceCopyResult.UNAVAILABLE
        return if (writeSensitiveClipboard(context, "Doom removal trace", snapshot.serializeAscii())) {
            RemovalTraceCopyResult.COPIED
        } else {
            RemovalTraceCopyResult.UNAVAILABLE
        }
    }

    /** Explicit overlay action. It never reveals the report or changes the reviewed-copy state. */
    internal fun copyCurrentReportFromOverlay(context: Context): OverlayCopyResult {
        if (!consent || !connected) return OverlayCopyResult.UNAVAILABLE
        val current = report ?: return OverlayCopyResult.UNAVAILABLE
        return if (writeClipboard(context, current, markReviewedCopy = false)) OverlayCopyResult.COPIED
        else OverlayCopyResult.UNAVAILABLE
    }

    /** Atomic capture-button sink: stale report state is never retained on a failed write. */
    internal fun replaceAndCopyFreshReport(
        context: Context,
        candidate: SanitizedStructuralReport,
    ): OverlayCopyResult {
        clear()
        return if (writeSensitiveClipboard(
                context,
                "Doom sanitized structural report",
                candidate.text,
            )) {
            report = candidate
            copied = true
            // Capture-to-clipboard is not a local reveal action.
            revealed = false
            OverlayCopyResult.COPIED
        } else {
            clear()
            OverlayCopyResult.UNAVAILABLE
        }
    }

    private fun writeClipboard(
        context: Context,
        current: SanitizedStructuralReport,
        markReviewedCopy: Boolean
    ): Boolean = writeSensitiveClipboard(context, "Doom sanitized structural report", current.text).also {
        if (it && markReviewedCopy) copied = true
    }

    private fun writeSensitiveClipboard(context: Context, label: String, text: String): Boolean = try {
        val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return false
        val clip = ClipData.newPlainText(label, text)
        // Suppress supported system clipboard previews; this does not keep the copy in Doom.
        clip.description.extras = PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
        clipboard.setPrimaryClip(clip)
        true
    } catch (_: RuntimeException) {
        false
    }

    fun clear() {
        report = null
        revealed = false
        copied = false
    }
}
