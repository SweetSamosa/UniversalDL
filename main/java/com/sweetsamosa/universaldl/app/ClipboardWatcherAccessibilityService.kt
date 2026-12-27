package com.sweetsamosa.universaldl.app

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Optional accessibility helper enabling automatic copy-link detection on Android 10–15,
 * where background services cannot read the clipboard directly.
 *
 * Detects:
 * 1) Taps on copy buttons (including child/parent labels and view IDs in Share sheets).
 * 2) Toast, announcement, and in-app Snackbar confirmations ("Link copied", "Copied").
 * 3) Android 13+ SystemUI clipboard overlay and Gboard clipboard chip events.
 *
 * Triggers [OutsideDownloadActivity] as a 1x1 invisible focus probe to inspect the clipboard
 * and show the floating download option ONLY for YouTube, GIF, image, audio, or video links.
 */
class ClipboardWatcherAccessibilityService : AccessibilityService() {
    private val handler = Handler(Looper.getMainLooper())
    private var lastTriggerMs = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.d(TAG, "Accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg == packageName) return
        if (!OutsideDownloadService.isEnabledInPrefs(this)) return

        val reason: String? = when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED ->
                if (isCopyClickEvent(event)) "click:$pkg" else null
            AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED,
            AccessibilityEvent.TYPE_ANNOUNCEMENT ->
                if (isCopiedMessageEvent(event)) "notif:$pkg" else null
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ->
                when {
                    isSystemClipboardOverlay(pkg, event) -> "sysui_win:$pkg"
                    isCopiedSnackbarEvent(event) -> "win_msg:$pkg"
                    else -> null
                }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ->
                when {
                    isSystemClipboardOverlay(pkg, event) -> "sysui_content:$pkg"
                    isCopiedSnackbarEvent(event) -> "content_msg:$pkg"
                    isKeyboardClipboardChip(pkg, event) -> "ime_clip:$pkg"
                    else -> null
                }
            else -> null
        }

        if (reason == null) return

        val minInterval = if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) 1800L else 900L
        val now = System.currentTimeMillis()
        if (now - lastTriggerMs < minInterval) return
        lastTriggerMs = now

        Log.d(TAG, "Copy trigger detected ($reason)")

        // Small delay so the source app finishes writing the link to ClipboardManager.
        handler.postDelayed({
            if (!OutsideDownloadService.isEnabledInPrefs(this)) return@postDelayed
            val checkIntent = Intent(this, OutsideDownloadActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                putExtra(OutsideDownloadActivity.EXTRA_CHECK_CLIPBOARD, true)
                putExtra(OutsideDownloadActivity.EXTRA_FROM_AUTO_COPY, true)
            }
            runCatching { startActivity(checkIntent) }
                .onFailure { Log.w(TAG, "Failed to launch clipboard probe", it) }
        }, 160L)
    }

    private fun isCopyClickEvent(event: AccessibilityEvent): Boolean {
        val directText = buildEventText(event)
        if (matchesCopyLabel(directText)) return true

        val source = event.source ?: return false
        if (nodeMatchesCopy(source)) return true
        if (nodeSubtreeMatches(source, maxDepth = 4, budget = intArrayOf(28), ::nodeMatchesCopy)) return true

        // Some apps put the clickable listener on an icon whose sibling inside the same row holds "Copy link".
        val parent = runCatching { source.parent }.getOrNull()
        if (parent != null && parent.childCount in 1..6) {
            if (nodeSubtreeMatches(parent, maxDepth = 2, budget = intArrayOf(12), ::nodeMatchesCopy)) return true
        }
        return false
    }

    private fun nodeMatchesCopy(node: AccessibilityNodeInfo): Boolean {
        val id = node.viewIdResourceName?.lowercase().orEmpty()
        if (id.contains("copy_link") ||
            id.contains("copy_url") ||
            id.contains("copy_address") ||
            id.contains("action_copy") ||
            id.contains("copy_button") ||
            id.contains("copy_btn") ||
            id.contains("btn_copy") ||
            id.endsWith(":id/copy")
        ) {
            return true
        }
        val label = buildString {
            node.text?.let { append(it).append(' ') }
            node.contentDescription?.let { append(it) }
        }.lowercase()
        return matchesCopyLabel(label)
    }

    private fun isCopiedMessageEvent(event: AccessibilityEvent): Boolean {
        val msg = buildEventText(event)
        return msg.contains("copied") || msg.contains("clipboard")
    }

    private fun isCopiedSnackbarEvent(event: AccessibilityEvent): Boolean {
        val msg = buildEventText(event).trim()
        if (msg.isEmpty() || msg.length > 72) return false
        return msg.contains("link copied") ||
            msg.contains("url copied") ||
            msg.contains("copied to clipboard") ||
            msg == "copied" ||
            msg == "copied!" ||
            msg.startsWith("copied ")
    }

    private fun isKeyboardClipboardChip(pkg: String, event: AccessibilityEvent): Boolean {
        if (!pkg.contains("inputmethod", ignoreCase = true) &&
            !pkg.contains("honeyboard", ignoreCase = true) &&
            !pkg.contains("keyboard", ignoreCase = true)
        ) {
            return false
        }
        val msg = buildEventText(event)
        if (msg.contains("http://") || msg.contains("https://") || msg.contains("youtu.be") || msg.contains("copied")) {
            return true
        }
        val source = event.source ?: return false
        return nodeSubtreeMatches(source, maxDepth = 3, budget = intArrayOf(12)) { node ->
            val id = node.viewIdResourceName?.lowercase().orEmpty()
            id.contains("clipboard") || id.contains("proactive_suggestion")
        }
    }

    private fun isSystemClipboardOverlay(pkg: String, event: AccessibilityEvent): Boolean {
        val isSysPkg = pkg.contains("systemui", ignoreCase = true) ||
            pkg.contains("clipboard", ignoreCase = true) ||
            pkg.contains("smartsidebar", ignoreCase = true) ||
            pkg == "android"
        if (!isSysPkg) return false

        val cls = event.className?.toString()?.lowercase().orEmpty()
        if (cls.contains("clipboard")) return true

        val directText = buildEventText(event)
        if (directText.contains("copied") || directText.contains("clipboard")) return true

        val source = event.source ?: return false
        return nodeSubtreeMatches(source, maxDepth = 4, budget = intArrayOf(20)) { node ->
            val id = node.viewIdResourceName?.lowercase().orEmpty()
            val label = buildString {
                node.text?.let { append(it).append(' ') }
                node.contentDescription?.let { append(it) }
            }.lowercase()
            id.contains("clipboard") || label.contains("copied")
        }
    }

    private fun buildEventText(event: AccessibilityEvent): String = buildString {
        event.text.forEach { append(it).append(' ') }
        event.contentDescription?.let { append(it) }
    }.lowercase()

    private fun matchesCopyLabel(raw: String): Boolean {
        val s = raw.trim()
        if (s.isEmpty() || s.length > 64) return false
        return s == "copy" ||
            s.contains("copy link") ||
            s.contains("copy url") ||
            s.contains("copy address") ||
            s.contains("copy image") ||
            s.contains("copy video") ||
            s.contains("copy audio") ||
            s.contains("copy to clipboard") ||
            s.contains("copied") ||
            s.startsWith("copy ") ||
            s.endsWith(" copy")
    }

    private fun nodeSubtreeMatches(
        node: AccessibilityNodeInfo?,
        maxDepth: Int,
        budget: IntArray,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): Boolean {
        if (node == null || maxDepth < 0 || budget[0] <= 0) return false
        budget[0]--
        if (predicate(node)) return true
        for (i in 0 until node.childCount) {
            if (budget[0] <= 0) break
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            if (nodeSubtreeMatches(child, maxDepth - 1, budget, predicate)) return true
        }
        return false
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "UniversalDL_Outside"

        fun isEnabled(ctx: android.content.Context): Boolean {
            val masterEnabled = runCatching {
                android.provider.Settings.Secure.getInt(
                    ctx.contentResolver,
                    android.provider.Settings.Secure.ACCESSIBILITY_ENABLED,
                    0
                ) == 1
            }.getOrDefault(false)
            if (!masterEnabled) return false

            val enabledServices = android.provider.Settings.Secure.getString(
                ctx.contentResolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val expected = android.content.ComponentName(ctx, ClipboardWatcherAccessibilityService::class.java)
            return enabledServices.split(':').any { raw ->
                android.content.ComponentName.unflattenFromString(raw.trim()) == expected
            }
        }
    }
}
