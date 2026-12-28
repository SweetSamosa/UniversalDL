package com.sweetsamosa.universaldl.app

import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Gif
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * Translucent dialog activity used for:
 * 1) Reading clipboard safely with window focus on Android 10–15 when triggered by a copy event or notification.
 * 2) Displaying the default download format sheet when the user clicks the floating Download option.
 * 3) Handling ACTION_PROCESS_TEXT ("Download with Universal DL") from outside apps.
 */
class OutsideDownloadActivity : ComponentActivity() {
    private val handler = Handler(Looper.getMainLooper())
    private var pendingClipboardCheck = false
    private var fromAutoCopy = false
    private var handledFocusRead = false
    private var retryCount = 0
    private var initialLinks by mutableStateOf<List<Pair<String, Kind>>>(emptyList())

    private val safetyTimeout = Runnable {
        if (pendingClipboardCheck && initialLinks.isEmpty() && !isFinishing) {
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Manager.init(this)
        parseIntent(intent)

        if (pendingClipboardCheck && initialLinks.isEmpty()) {
            // Shrink to a 1x1 invisible focus probe so touches are never blocked while reading clipboard.
            configureAsFocusProbe()
            setContent { Box(Modifier.size(1.dp)) }
            handler.postDelayed(safetyTimeout, 1800L)
            return
        }

        if (initialLinks.isEmpty()) {
            finish()
            return
        }

        renderDialog()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handler.removeCallbacksAndMessages(null)
        handledFocusRead = false
        retryCount = 0
        parseIntent(intent)
        if (!pendingClipboardCheck && initialLinks.isNotEmpty()) {
            expandToFullWindow()
            renderDialog()
        } else if (pendingClipboardCheck) {
            configureAsFocusProbe()
            handler.postDelayed(safetyTimeout, 1800L)
        } else {
            finish()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun configureAsFocusProbe() {
        window?.apply {
            setLayout(1, 1)
            setGravity(Gravity.TOP or Gravity.START)
            addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0f)
        }
    }

    private fun expandToFullWindow() {
        window?.apply {
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            setGravity(Gravity.CENTER)
        }
    }

    private fun parseIntent(i: Intent?) {
        val intent = i ?: return
        pendingClipboardCheck = false
        fromAutoCopy = intent.getBooleanExtra(EXTRA_FROM_AUTO_COPY, false)

        if (intent.action == Intent.ACTION_PROCESS_TEXT) {
            val selectedText = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString().orEmpty()
            val links = LinkDetector.extractOutsideMediaLinks(selectedText)
            if (links.isEmpty()) {
                Toast.makeText(this, "No supported media link found in selection", Toast.LENGTH_SHORT).show()
                initialLinks = emptyList()
            } else {
                initialLinks = links
            }
            return
        }

        val passedUrls = intent.getStringArrayListExtra(EXTRA_URLS).orEmpty()
        if (passedUrls.isNotEmpty()) {
            initialLinks = passedUrls.mapNotNull { url ->
                LinkDetector.detectOutsideMediaKind(url)?.let { kind -> url to kind }
            }
            return
        }

        if (intent.getBooleanExtra(EXTRA_CHECK_CLIPBOARD, false)) {
            pendingClipboardCheck = true
            initialLinks = emptyList()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || !pendingClipboardCheck || handledFocusRead) return
        handledFocusRead = true
        // Wait briefly for window focus / clipboard write to settle.
        handler.postDelayed({ readClipboardAndHandle() }, 60L)
    }

    private fun readClipboardText(): String {
        val cm = getSystemService(ClipboardManager::class.java) ?: return ""
        return runCatching {
            val clip = cm.primaryClip ?: return@runCatching ""
            if (clip.itemCount <= 0) return@runCatching ""
            buildString {
                for (i in 0 until clip.itemCount) {
                    val item = clip.getItemAt(i)
                    val piece = item.text?.toString()
                        ?: item.coerceToText(this@OutsideDownloadActivity)?.toString()
                        ?: item.uri?.toString()
                        ?: ""
                    if (piece.isNotBlank()) {
                        if (isNotEmpty()) append('\n')
                        append(piece)
                    }
                }
            }
        }.getOrDefault("")
    }

    private fun readClipboardAndHandle() {
        if (isFinishing) return
        val clipText = readClipboardText()
        val links = LinkDetector.extractOutsideMediaLinks(clipText)
        android.util.Log.d("UniversalDL_Outside", "Clipboard probe read len=${clipText.length}, links=${links.size}, fromAutoCopy=$fromAutoCopy, retry=$retryCount")

        if (links.isEmpty()) {
            // Some apps write to the clipboard slightly after showing the copy button/toast.
            if (fromAutoCopy && retryCount < 2) {
                retryCount++
                val delayMs = if (retryCount == 1) 280L else 450L
                handler.postDelayed({ readClipboardAndHandle() }, delayMs)
                return
            }
            handler.removeCallbacks(safetyTimeout)
            pendingClipboardCheck = false
            if (!fromAutoCopy) {
                Toast.makeText(this, "No YouTube, video, audio, GIF, or image link in clipboard", Toast.LENGTH_SHORT).show()
            }
            finish()
            return
        }

        handler.removeCallbacks(safetyTimeout)
        pendingClipboardCheck = false

        if (fromAutoCopy && Settings.canDrawOverlays(this)) {
            // Show floating Download option directly over the current app, keeping user in place.
            OutsideDownloadService.showPromptNow(applicationContext, links)
            finish()
            if (android.os.Build.VERSION.SDK_INT >= 34) {
                overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
            } else {
                @Suppress("DEPRECATION")
                overridePendingTransition(0, 0)
            }
        } else {
            initialLinks = links
            expandToFullWindow()
            renderDialog()
        }
    }

    private fun renderDialog() {
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                val uiState by Manager.ui.collectAsStateWithLifecycle()
                OutsideDownloadDialog(
                    links = initialLinks,
                    defaultOpts = Manager.defaultOptionsFor(initialLinks.first().second),
                    ready = uiState.ready,
                    onDownload = { chosenOpts ->
                        val items = if (initialLinks.size == 1) {
                            listOf(initialLinks.first().first to chosenOpts)
                        } else {
                            initialLinks.map { (url, kind) ->
                                url to chosenOpts.copy(kind = kind)
                            }
                        }
                        Manager.enqueueDownloads(this, items)
                        val msg = if (items.size == 1) {
                            "Downloading (${Manager.formatSummary(chosenOpts)})…"
                        } else {
                            "Queued ${items.size} downloads in default format…"
                        }
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                        finish()
                    },
                    onOpenInApp = {
                        val openIntent = Intent(this, MainActivity::class.java).apply {
                            action = Intent.ACTION_SEND
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, initialLinks.joinToString("\n") { it.first })
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                        }
                        startActivity(openIntent)
                        finish()
                    },
                    onDismiss = { finish() }
                )
            }
        }
    }

    companion object {
        const val EXTRA_URLS = "extra_urls"
        const val EXTRA_CHECK_CLIPBOARD = "extra_check_clipboard"
        const val EXTRA_FROM_AUTO_COPY = "extra_from_auto_copy"
    }
}

@Composable
private fun OutsideDownloadDialog(
    links: List<Pair<String, Kind>>,
    defaultOpts: Options,
    ready: Boolean,
    onDownload: (Options) -> Unit,
    onOpenInApp: () -> Unit,
    onDismiss: () -> Unit
) {
    var selectedOpts by remember(defaultOpts) { mutableStateOf(defaultOpts) }
    val first = links.first()
    val isSingle = links.size == 1
    val label = if (isSingle) LinkDetector.displayLabel(first.first, selectedOpts.kind) else "${links.size} media links"

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.45f))
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = onDismiss
            )
            .padding(20.dp),
        contentAlignment = Alignment.Center
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                    onClick = {}
                ),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 8.dp)
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        val icon = when (selectedOpts.kind) {
                            Kind.VIDEO -> Icons.Filled.Movie
                            Kind.AUDIO -> Icons.Filled.Audiotrack
                            Kind.GIF -> Icons.Filled.Gif
                            Kind.IMAGE -> Icons.Filled.Image
                        }
                        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Text(
                            text = "Download $label",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Filled.Close, contentDescription = "Close")
                    }
                }

                // URL Preview
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = if (isSingle) first.first else links.joinToString("\n") { it.first },
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(10.dp)
                    )
                }

                // Highlighted Default Format Banner
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Default Format",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        Text(
                            text = if (isSingle) Manager.formatSummary(selectedOpts) else "Auto per link • ${selectedOpts.videoFormat.uppercase()} / ${selectedOpts.audioFormat.uppercase()}",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                }

                if (isSingle) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Kind.entries.forEach { kind ->
                            FilterChip(
                                selected = selectedOpts.kind == kind,
                                onClick = { selectedOpts = selectedOpts.copy(kind = kind) },
                                label = { Text(kind.name, fontSize = 12.sp) }
                            )
                        }
                    }

                    when (selectedOpts.kind) {
                        Kind.VIDEO -> {
                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                listOf("mp4", "mkv", "webm").forEach { fmt ->
                                    FilterChip(
                                        selected = selectedOpts.videoFormat == fmt,
                                        onClick = { selectedOpts = selectedOpts.copy(videoFormat = fmt) },
                                        label = { Text(fmt.uppercase(), fontSize = 11.sp) }
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                listOf("Best" to 0, "4K" to 2160, "1080p" to 1080, "720p" to 720, "480p" to 480).forEach { (resLabel, res) ->
                                    FilterChip(
                                        selected = selectedOpts.maxHeight == res,
                                        onClick = { selectedOpts = selectedOpts.copy(maxHeight = res) },
                                        label = { Text(resLabel, fontSize = 11.sp) }
                                    )
                                }
                            }
                        }
                        Kind.AUDIO -> {
                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                listOf("mp3", "m4a", "opus", "flac", "wav", "aac").forEach { fmt ->
                                    FilterChip(
                                        selected = selectedOpts.audioFormat == fmt,
                                        onClick = { selectedOpts = selectedOpts.copy(audioFormat = fmt) },
                                        label = { Text(fmt.uppercase(), fontSize = 11.sp) }
                                    )
                                }
                            }
                        }
                        Kind.GIF -> {
                            Text(
                                "Downloads GIF directly, or converts first 15s (480p, 12fps) for video links.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Kind.IMAGE -> {
                            Text(
                                "Downloads original image or gallery.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                if (!ready) {
                    Text(
                        "Engine is initializing — download will start automatically as soon as ready.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onOpenInApp,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Open App", maxLines = 1)
                    }
                    Button(
                        onClick = { onDownload(selectedOpts) },
                        modifier = Modifier.weight(1.4f)
                    ) {
                        Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (isSingle) "Download" else "Download All (${links.size})", fontWeight = FontWeight.Bold, maxLines = 1)
                    }
                }
            }
        }
    }
}
