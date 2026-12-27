package com.sweetsamosa.universaldl.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView

/**
 * Monitors clipboard copies (when permitted by the OS) and displays a floating Download option
 * or heads-up notification whenever a YouTube, GIF, image, audio, or video link is copied.
 * Plain text and non-media URLs are strictly ignored.
 */
class OutsideDownloadService : Service() {
    private var clipboardManager: ClipboardManager? = null

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        if (!isEnabledInPrefs(this)) return@OnPrimaryClipChangedListener
        val text = runCatching {
            val clip = clipboardManager?.primaryClip ?: return@runCatching null
            if (clip.itemCount <= 0) return@runCatching null
            val item = clip.getItemAt(0)
            item.text?.toString() ?: item.coerceToText(this)?.toString() ?: item.uri?.toString()
        }.getOrNull() ?: return@OnPrimaryClipChangedListener
        handleClipboardText(this, text, forceShowPrompt = false)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        clipboardManager = getSystemService(ClipboardManager::class.java)
        createChannels(this)
        runCatching { clipboardManager?.addPrimaryClipChangedListener(clipListener) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP || !isEnabledInPrefs(this)) {
            removeOverlay(this)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        startForeground(MONITOR_NOTIF_ID, buildMonitorNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

        if (intent?.action == ACTION_SHOW_PROMPT) {
            val urls = intent.getStringArrayListExtra(EXTRA_URLS).orEmpty()
            val links = urls.mapNotNull { url ->
                LinkDetector.detectOutsideMediaKind(url)?.let { kind -> url to kind }
            }
            if (links.isNotEmpty()) {
                showPromptNow(this, links)
            }
        }

        return START_STICKY
    }

    override fun onDestroy() {
        removeOverlay(this)
        runCatching { clipboardManager?.removePrimaryClipChangedListener(clipListener) }
        super.onDestroy()
    }

    private fun buildMonitorNotification(): Notification {
        val a11yActive = ClipboardWatcherAccessibilityService.isEnabled(this)
        val checkIntent = Intent(this, OutsideDownloadActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(OutsideDownloadActivity.EXTRA_CHECK_CLIPBOARD, true)
            putExtra(OutsideDownloadActivity.EXTRA_FROM_AUTO_COPY, false)
        }
        val checkPi = PendingIntent.getActivity(
            this, 201, checkIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val primaryIntent = if (a11yActive) {
            Intent(this, MainActivity::class.java)
        } else {
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
        }
        val primaryPi = PendingIntent.getActivity(
            this, 202, primaryIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, OutsideDownloadService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPi = PendingIntent.getService(
            this, 203, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (a11yActive) "Outside Download Active" else "Enable Accessibility for Copy Icon"
        val body = if (a11yActive) {
            "Watching copied YouTube, video, audio, GIF & image links"
        } else {
            "Auto-detect helper is off — tap to turn on, or tap Check Link"
        }

        return Notification.Builder(this, CH_MONITOR)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(primaryPi)
            .addAction(Notification.Action.Builder(null, "Check Link", checkPi).build())
            .addAction(Notification.Action.Builder(null, "Stop", stopPi).build())
            .build()
    }

    companion object {
        const val ACTION_START = "com.sweetsamosa.universaldl.ACTION_OUTSIDE_START"
        const val ACTION_STOP = "com.sweetsamosa.universaldl.ACTION_OUTSIDE_STOP"
        const val ACTION_SHOW_PROMPT = "com.sweetsamosa.universaldl.ACTION_OUTSIDE_SHOW_PROMPT"
        const val EXTRA_URLS = "extra_urls"

        private const val CH_MONITOR = "outside_dl_monitor"
        private const val CH_PROMPT = "outside_dl_prompt"
        private const val MONITOR_NOTIF_ID = 41
        private const val PROMPT_NOTIF_ID = 42
        private const val PREFS_NAME = "universaldl_settings"
        private const val KEY_OUTSIDE_ENABLED = "outside_download_enabled"

        private val mainHandler = Handler(Looper.getMainLooper())
        @Volatile private var overlayView: View? = null
        private var dismissRunnable: Runnable? = null

        @Volatile private var lastPromptSignature: String = ""
        @Volatile private var lastPromptTimeMs: Long = 0L

        fun isEnabledInPrefs(ctx: Context): Boolean {
            return ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_OUTSIDE_ENABLED, false)
        }

        fun start(ctx: Context) {
            val intent = Intent(ctx, OutsideDownloadService::class.java).apply {
                action = ACTION_START
            }
            ctx.startForegroundService(intent)
        }

        fun stop(ctx: Context) {
            val intent = Intent(ctx, OutsideDownloadService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { ctx.startService(intent) }
        }

        private fun createChannels(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CH_MONITOR, "Outside Download Monitor", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Keeps outside link download ready in the background"
                    setShowBadge(false)
                }
            )
            nm.createNotificationChannel(
                NotificationChannel(CH_PROMPT, "Copied Media Links", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Prompts to download copied YouTube, video, audio, GIF, or image links"
                    enableVibration(true)
                }
            )
        }

        fun handleClipboardText(ctx: Context, rawText: String, forceShowPrompt: Boolean = false): List<Pair<String, Kind>> {
            val links = LinkDetector.extractOutsideMediaLinks(rawText)
            if (links.isEmpty()) return emptyList()

            val signature = links.joinToString("\n") { it.first }
            val now = System.currentTimeMillis()
            if (!forceShowPrompt && signature == lastPromptSignature && (now - lastPromptTimeMs) < 2_000L) {
                return emptyList()
            }
            lastPromptSignature = signature
            lastPromptTimeMs = now

            showPromptNow(ctx.applicationContext, links)
            return links
        }

        /**
         * Displays the floating Download option immediately using the application WindowManager
         * (works even if the background service was put to sleep by the OS). Falls back to a
         * high-priority notification if overlay permission is missing or blocked.
         */
        fun showPromptNow(ctx: Context, links: List<Pair<String, Kind>>) {
            if (links.isEmpty()) return
            val appCtx = ctx.applicationContext
            createChannels(appCtx)

            val signature = links.joinToString("\n") { it.first }
            lastPromptSignature = signature
            lastPromptTimeMs = System.currentTimeMillis()

            val urls = ArrayList(links.map { it.first })
            if (Settings.canDrawOverlays(appCtx)) {
                mainHandler.post { showFloatingOption(appCtx, links, urls) }
            } else {
                showPromptNotification(appCtx, links, urls)
            }
        }

        private fun dp(ctx: Context, value: Int): Int =
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), ctx.resources.displayMetrics).toInt()

        private fun showPromptNotification(ctx: Context, links: List<Pair<String, Kind>>, urls: ArrayList<String>) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            val first = links.first()
            val title = if (links.size == 1) {
                "Download ${LinkDetector.displayLabel(first.first, first.second)}"
            } else {
                "Download ${links.size} media links"
            }
            val text = if (links.size == 1) {
                "Tap to download in default format (${Manager.formatSummary(Manager.defaultOptionsFor(first.second))})"
            } else {
                "Tap to download all in default format"
            }

            val clickIntent = Intent(ctx, OutsideDownloadActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putStringArrayListExtra(OutsideDownloadActivity.EXTRA_URLS, urls)
            }
            val pi = PendingIntent.getActivity(
                ctx, 301, clickIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notif = Notification.Builder(ctx, CH_PROMPT)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(true)
                .setTimeoutAfter(15_000L)
                .setContentIntent(pi)
                .addAction(Notification.Action.Builder(null, "Download", pi).build())
                .build()
            nm.notify(PROMPT_NOTIF_ID, notif)
        }

        private fun showFloatingOption(ctx: Context, links: List<Pair<String, Kind>>, urls: ArrayList<String>) {
            removeOverlay(ctx)
            val wm = ctx.getSystemService(WindowManager::class.java) ?: run {
                showPromptNotification(ctx, links, urls)
                return
            }

            val openDialog: () -> Unit = {
                removeOverlay(ctx)
                val intent = Intent(ctx, OutsideDownloadActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putStringArrayListExtra(OutsideDownloadActivity.EXTRA_URLS, urls)
                }
                runCatching { ctx.startActivity(intent) }
            }

            val containerSize = dp(ctx, 64)
            val bubbleSize = dp(ctx, 54)
            val iconSize = dp(ctx, 28)

            val container = FrameLayout(ctx).apply {
                clipChildren = false
                clipToPadding = false
            }

            val bubble = FrameLayout(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(bubbleSize, bubbleSize, Gravity.CENTER)
                elevation = dp(ctx, 10).toFloat()
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#381E72"))
                    setStroke(dp(ctx, 2), Color.parseColor("#EADDFF"))
                }
                contentDescription = if (links.size == 1) {
                    "Download ${LinkDetector.displayLabel(links.first().first, links.first().second)}"
                } else {
                    "Download ${links.size} links"
                }
                setOnClickListener { openDialog() }
                setOnLongClickListener {
                    removeOverlay(ctx)
                    true
                }
            }

            val iconView = ImageView(ctx).apply {
                setImageResource(R.drawable.ic_notification)
                setColorFilter(Color.parseColor("#EADDFF"))
                layoutParams = FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER)
            }
            bubble.addView(iconView)
            container.addView(bubble)

            if (links.size > 1) {
                val badge = TextView(ctx).apply {
                    text = links.size.toString()
                    setTextColor(Color.parseColor("#381E72"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                    paint.isFakeBoldText = true
                    gravity = Gravity.CENTER
                    elevation = dp(ctx, 12).toFloat()
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.parseColor("#EADDFF"))
                    }
                    layoutParams = FrameLayout.LayoutParams(dp(ctx, 19), dp(ctx, 19), Gravity.TOP or Gravity.END).apply {
                        topMargin = dp(ctx, 2)
                        marginEnd = dp(ctx, 2)
                    }
                }
                container.addView(badge)
            }

            val params = WindowManager.LayoutParams(
                containerSize,
                containerSize,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.END
                x = dp(ctx, 18)
                y = dp(ctx, 112)
            }

            runCatching {
                wm.addView(container, params)
                overlayView = container
                val runnable = Runnable { removeOverlay(ctx) }
                dismissRunnable = runnable
                mainHandler.postDelayed(runnable, 10_000L)
            }.onFailure {
                showPromptNotification(ctx, links, urls)
            }
        }

        private fun removeOverlay(ctx: Context) {
            dismissRunnable?.let { mainHandler.removeCallbacks(it) }
            dismissRunnable = null
            val view = overlayView ?: return
            overlayView = null
            runCatching { ctx.getSystemService(WindowManager::class.java)?.removeView(view) }
        }
    }
}
