package ai.muse.gadgeteverywhere

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.exifinterface.media.ExifInterface
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import ai.muse.gadgeteverywhere.Ui.dp
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Resident full-screen avatar home activity.
 * Plays silent looping avatar media via a dedicated ExoPlayer that never takes audio focus,
 * falls back to still image or app icon, keeps DisplayActivity untouched for Muse overlays,
 * and hosts the conversation-mode toggle, state overlays, and long-press diagnostics panel.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class AvatarActivity : Activity() {
    private lateinit var playerView: PlayerView
    private lateinit var imageView: ImageView
    private lateinit var unpairedPanel: LinearLayout
    private lateinit var subtitleText: TextView
    private lateinit var levelBarTrack: FrameLayout
    private lateinit var levelBarFill: View
    private lateinit var overlayBadge: LinearLayout
    private lateinit var overlayWarningDot: View
    private lateinit var overlayPulseRow: LinearLayout
    private lateinit var pulseBars: List<View>
    private lateinit var overlayText: TextView
    private lateinit var statusText: TextView
    private lateinit var conversationButton: ImageButton

    private var player: ExoPlayer? = null
    private var currentPlaylist: VideoPlaylist? = null
    private var currentState: AvatarState = AvatarState.IDLE
    private var currentBitmap: Bitmap? = null
    private var imageLoad: Future<*>? = null
    private var mediaGeneration = 0
    private var started = false
    private var resumed = false
    private var autoStartedService = false
    private var internalNavigation = false
    private var userLeft = false
    private var transientStatusUntilMs = 0L
    private var lastShownMessageSeq = 0L
    private var animationStep = 0
    private var conversationUi: ConversationController.UiState = ConversationService.currentUiState
    private var backCallback: Any? = null

    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    private val statusRefresh = object : Runnable {
        override fun run() {
            updateConnectionStatus()
            handler.postDelayed(this, 2000L)
        }
    }

    private val overlayAnimator = object : Runnable {
        override fun run() {
            if (!resumed) return
            when (conversationBadgeFor(conversationUi.state, conversationUi.activated)) {
                ConversationBadge.SENDING -> {
                    val dots = when (animationStep % 3) {
                        0 -> R.string.conv_thinking_1
                        1 -> R.string.conv_thinking_2
                        else -> R.string.conv_thinking_3
                    }
                    overlayText.setText(dots)
                    animationStep += 1
                    handler.postDelayed(this, 400L)
                }

                ConversationBadge.SPEAKING -> {
                    val scales = SPEAKING_PULSE_FRAMES[animationStep % SPEAKING_PULSE_FRAMES.size]
                    for (i in pulseBars.indices) {
                        pulseBars[i].scaleY = scales[i]
                    }
                    animationStep += 1
                    handler.postDelayed(this, 180L)
                }

                else -> Unit
            }
        }
    }

    private val conversationListener = ConversationService.Listener { ui ->
        runOnUiThread {
            if (!isDestroyed) applyConversationUi(ui)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(buildContentView())
        applyImmersiveMode()

        if (Build.VERSION.SDK_INT >= 33) {
            val callback = OnBackInvokedCallback { /* Home screen: ignore back press */ }
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                callback,
            )
            backCallback = callback
        }
    }

    override fun onStart() {
        super.onStart()
        started = true
        internalNavigation = false
        userLeft = false

        val paired = isPaired()
        unpairedPanel.visibility = if (paired) View.GONE else View.VISIBLE
        if (paired && !autoStartedService) {
            autoStartedService = true
            if (GadgetService.lastState == "stopped") {
                GadgetService.start(this)
            }
        }

        ConversationService.addListener(conversationListener)
        if (ConversationService.currentUiState.state == ConversationState.SUSPENDED) {
            ConversationService.notifyUncovered()
        }

        reloadAvatarMedia()
        updateConnectionStatus()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        internalNavigation = false
        applyImmersiveMode()
        handler.removeCallbacks(statusRefresh)
        handler.post(statusRefresh)
        syncOverlayAnimation()
    }

    override fun onPause() {
        resumed = false
        handler.removeCallbacks(statusRefresh)
        handler.removeCallbacks(overlayAnimator)
        super.onPause()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!internalNavigation && ConversationService.currentUiState.isActive) {
            userLeft = true
            ConversationService.notifyUserLeft()
        }
    }

    override fun onStop() {
        started = false
        ConversationService.removeListener(conversationListener)
        imageLoad?.cancel(true)
        imageLoad = null
        releasePlayer()

        if (!userLeft && !isChangingConfigurations && ConversationService.currentUiState.isActive) {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            val km = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
            val screenOffOrLocked = !pm.isInteractive || km.isKeyguardLocked
            val otherVisible = GadgetApplication.visibleActivity.get()?.let { it !== this } == true
            val displayActive = DeviceBridge.current?.screenActivity?.get() != null
            val coveredByInAppActivity = internalNavigation || otherVisible || displayActive
            if (!screenOffOrLocked && coveredByInAppActivity) {
                ConversationService.notifyCovered()
            }
            // When screen turns off or locks, ConversationService continues running in foreground.
        }

        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveMode()
    }

    @Deprecated("Deprecated in Android")
    override fun onBackPressed() {
        // Home screen: ignore back press so accidental taps do not exit the avatar.
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_RECORD_AUDIO) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startConversationMode()
        } else {
            showTransientStatus(getString(R.string.voice_permission))
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != AvatarImport.REQUEST_CODE || resultCode != RESULT_OK) return
        val uris = AvatarImport.extractUris(data)
        if (uris.isEmpty()) return
        showTransientStatus(getString(R.string.avatar_import_working), 15000L)
        AvatarImport.handleSelection(this, uris, worker) { summary ->
            applyImportSummary(summary)
        }
    }

    override fun onDestroy() {
        if (isFinishing && !isChangingConfigurations && ConversationService.currentUiState.isActive) {
            ConversationService.notifyDestroyed()
        }
        ConversationService.removeListener(conversationListener)
        if (Build.VERSION.SDK_INT >= 33) {
            (backCallback as? OnBackInvokedCallback)?.let {
                onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it)
            }
            backCallback = null
        }
        handler.removeCallbacksAndMessages(null)
        imageLoad?.cancel(true)
        worker.shutdownNow()
        releasePlayer()
        // Let GC release any displayed bitmap once the window detaches.
        currentBitmap = null
        super.onDestroy()
    }

    /** Switch the displayed avatar state; driven by ConversationService state transitions. */
    fun setAvatarState(state: AvatarState) {
        if (currentState == state) return
        currentState = state
        val activePlayer = player
        val playlist = currentPlaylist
        if (activePlayer != null && playlist != null) {
            val targetIndex = playlist.indexByState[state]
            if (targetIndex != null) {
                if (activePlayer.currentMediaItemIndex != targetIndex) {
                    activePlayer.seekTo(targetIndex, 0L)
                }
                return
            }
        }
        if (started) reloadAvatarMedia()
    }

    private fun buildContentView(): View {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        playerView = PlayerView(this).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            setShutterBackgroundColor(Color.BLACK)
            isClickable = false
            isFocusable = false
            visibility = View.GONE
        }
        root.addView(
            playerView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        imageView = ImageView(this).apply {
            contentDescription = getString(R.string.avatar_content_description)
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
        }
        root.addView(
            imageView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        unpairedPanel = Ui.card(this).apply {
            visibility = View.GONE
            gravity = Gravity.CENTER_HORIZONTAL
            addView(
                Ui.bodyText(this@AvatarActivity, 16f).apply {
                    setText(R.string.avatar_unpaired_prompt)
                    gravity = Gravity.CENTER
                    setPadding(0, 0, 0, dp(12))
                },
            )
            addView(
                Ui.primaryButton(this@AvatarActivity, getString(R.string.avatar_pair_button)).apply {
                    setOnClickListener {
                        internalNavigation = true
                        startActivity(Intent(this@AvatarActivity, PairActivity::class.java))
                    }
                },
            )
        }
        root.addView(
            unpairedPanel,
            FrameLayout.LayoutParams(
                dp(320),
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ).apply {
                val margin = dp(24)
                setMargins(margin, margin, margin, margin)
            },
        )

        val gearButton = ImageButton(this).apply {
            contentDescription = getString(R.string.avatar_menu_button)
            setImageResource(R.drawable.ic_settings)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = circleDrawable(0x88101014.toInt(), getColor(R.color.line), dp(1))
            val pad = dp(12)
            setPadding(pad, pad, pad, pad)
            setOnClickListener { showGearMenu() }
        }
        root.addView(
            gearButton,
            FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(20)
                marginEnd = dp(20)
            },
        )

        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        subtitleText = TextView(this).apply {
            textSize = 15f
            setTextColor(getColor(R.color.ink))
            gravity = Gravity.CENTER
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            background = pillDrawable(0xB8101014.toInt(), dp(14))
            setPadding(dp(16), dp(8), dp(16), dp(8))
            visibility = View.GONE
        }
        bottomBar.addView(
            subtitleText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(8)
            },
        )

        levelBarTrack = FrameLayout(this).apply {
            background = pillDrawable(0x99101014.toInt(), dp(4))
            visibility = View.GONE
        }
        levelBarFill = View(this).apply {
            background = pillDrawable(getColor(R.color.ok), dp(4))
            pivotX = 0f
            scaleX = 0.08f
        }
        levelBarTrack.addView(
            levelBarFill,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        bottomBar.addView(
            levelBarTrack,
            LinearLayout.LayoutParams(dp(180), dp(6)).apply {
                bottomMargin = dp(8)
            },
        )

        overlayWarningDot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(getColor(R.color.warn))
            }
            visibility = View.GONE
        }
        val bars = mutableListOf<View>()
        overlayPulseRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            repeat(3) { idx ->
                val bar = View(this@AvatarActivity).apply {
                    background = pillDrawable(getColor(R.color.accent), dp(2))
                    scaleY = 0.4f
                }
                bars.add(bar)
                addView(
                    bar,
                    LinearLayout.LayoutParams(dp(4), dp(16)).apply {
                        if (idx > 0) marginStart = dp(4)
                    },
                )
            }
        }
        pulseBars = bars

        overlayText = TextView(this).apply {
            textSize = 14f
            setTextColor(getColor(R.color.ink))
            gravity = Gravity.CENTER
        }

        overlayBadge = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillDrawable(0xAA101014.toInt(), dp(14))
            setPadding(dp(14), dp(6), dp(14), dp(6))
            visibility = View.GONE
            addView(
                overlayWarningDot,
                LinearLayout.LayoutParams(dp(10), dp(10)).apply {
                    marginEnd = dp(8)
                },
            )
            addView(
                overlayPulseRow,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginEnd = dp(8)
                },
            )
            addView(
                overlayText,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        bottomBar.addView(
            overlayBadge,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(8)
            },
        )

        statusText = TextView(this).apply {
            textSize = 13f
            setTextColor(getColor(R.color.ink))
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            background = pillDrawable(0x99101014.toInt(), dp(16))
            setPadding(dp(14), dp(6), dp(14), dp(6))
            setOnLongClickListener {
                showDiagnosticsDialog()
                true
            }
        }
        bottomBar.addView(
            statusText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        conversationButton = ImageButton(this).apply {
            contentDescription = getString(R.string.avatar_conversation_start)
            setImageResource(R.drawable.ic_mic)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = circleDrawable(0x991B1D24.toInt(), getColor(R.color.line), dp(2))
            val pad = dp(20)
            setPadding(pad, pad, pad, pad)
            isEnabled = true
            setOnClickListener { toggleConversationMode() }
            setOnLongClickListener {
                showDiagnosticsDialog()
                true
            }
        }
        bottomBar.addView(
            conversationButton,
            LinearLayout.LayoutParams(dp(72), dp(72)).apply {
                topMargin = dp(12)
            },
        )

        root.addView(
            bottomBar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply {
                bottomMargin = dp(24)
                marginStart = dp(24)
                marginEnd = dp(24)
            },
        )

        return root
    }

    private fun toggleConversationMode() {
        if (conversationUi.isActive) {
            ConversationService.toggleOff(this)
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            internalNavigation = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_RECORD_AUDIO)
            return
        }
        startConversationMode()
    }

    private fun startConversationMode() {
        if (!ConversationService.startAndToggleOn(this)) {
            showTransientStatus(getString(R.string.conv_msg_start_failed))
        }
    }

    private fun applyConversationUi(ui: ConversationController.UiState) {
        val stateChanged = conversationUi.state != ui.state
        val activatedChanged = conversationUi.activated != ui.activated
        conversationUi = ui
        setAvatarState(ui.avatarState)

        // Show new one-shot state machine messages (deduplicated by monotonic sequence number).
        if (ui.message != null && ui.messageSeq != lastShownMessageSeq) {
            lastShownMessageSeq = ui.messageSeq
            showTransientStatus(formatConversationMessage(ui.message, ui.messageErrorCode), 6000L)
        }

        // Subtitle (partial recognition text during listening/sending).
        val subtitle = ui.partialTranscript.trim()
        if (subtitle.isNotEmpty() && (ui.state == ConversationState.LISTENING || ui.state == ConversationState.SENDING)) {
            subtitleText.text = subtitle
            subtitleText.visibility = View.VISIBLE
        } else {
            subtitleText.text = ""
            subtitleText.visibility = View.GONE
        }

        // Audio level bar (listening/standby).
        if (ui.state == ConversationState.LISTENING || ui.state == ConversationState.STANDBY) {
            levelBarTrack.visibility = View.VISIBLE
            val normalized = if (ui.state == ConversationState.LISTENING) {
                ((ui.rmsDb + 2f) / 12f).coerceIn(0.06f, 1f)
            } else {
                0.06f
            }
            levelBarFill.scaleX = normalized
        } else {
            levelBarTrack.visibility = View.GONE
        }

        // State-specific overlay badge (§3.7).
        when (conversationBadgeFor(ui.state, ui.activated)) {
            ConversationBadge.STANDBY -> {
                overlayBadge.visibility = View.VISIBLE
                overlayWarningDot.visibility = View.GONE
                overlayPulseRow.visibility = View.GONE
                overlayText.setText(R.string.conv_state_standby_waiting)
            }

            ConversationBadge.LISTENING -> {
                overlayBadge.visibility = View.VISIBLE
                overlayWarningDot.visibility = View.GONE
                overlayPulseRow.visibility = View.GONE
                overlayText.setText(R.string.conv_state_listening)
            }

            ConversationBadge.RECOVERING -> {
                overlayBadge.visibility = View.VISIBLE
                overlayWarningDot.visibility = View.VISIBLE
                overlayPulseRow.visibility = View.GONE
                overlayText.setText(R.string.conv_state_recovering)
            }

            ConversationBadge.SENDING -> {
                overlayBadge.visibility = View.VISIBLE
                overlayWarningDot.visibility = View.GONE
                overlayPulseRow.visibility = View.GONE
                if (stateChanged) overlayText.setText(R.string.conv_thinking_1)
            }

            ConversationBadge.THINKING -> {
                overlayBadge.visibility = View.VISIBLE
                overlayWarningDot.visibility = View.GONE
                overlayPulseRow.visibility = View.GONE
                overlayText.setText(R.string.conv_state_thinking)
            }

            ConversationBadge.SPEAKING -> {
                overlayBadge.visibility = View.VISIBLE
                overlayWarningDot.visibility = View.GONE
                overlayPulseRow.visibility = View.VISIBLE
                overlayText.setText(R.string.conv_state_speaking)
            }

            ConversationBadge.HIDDEN, ConversationBadge.SUSPENDED -> {
                overlayBadge.visibility = View.GONE
            }
        }

        // Toggle button styling (color change when active).
        val (fillColor, strokeColor, iconColor) = when (ui.state) {
            ConversationState.OFF -> Triple(0x991B1D24.toInt(), getColor(R.color.line), getColor(R.color.ink))
            ConversationState.STANDBY, ConversationState.LISTENING ->
                Triple(getColor(R.color.ok), getColor(R.color.ink), getColor(R.color.accent_ink))
            ConversationState.SENDING, ConversationState.AWAITING_REPLY ->
                Triple(getColor(R.color.accent), getColor(R.color.ink), getColor(R.color.accent_ink))
            ConversationState.SPEAKING ->
                Triple(getColor(R.color.accent), getColor(R.color.ok), getColor(R.color.accent_ink))
            ConversationState.RECOVERING ->
                Triple(getColor(R.color.warn), getColor(R.color.ink), getColor(R.color.accent_ink))
            ConversationState.SUSPENDED ->
                Triple(0xAA262932.toInt(), getColor(R.color.warn), getColor(R.color.ink_dim))
        }
        conversationButton.background = circleDrawable(fillColor, strokeColor, dp(2))
        conversationButton.imageTintList = ColorStateList.valueOf(iconColor)
        conversationButton.contentDescription = getString(
            if (ui.isActive) R.string.avatar_conversation_stop else R.string.avatar_conversation_start,
        )

        if (stateChanged) {
            syncOverlayAnimation()
            updateConnectionStatus()
        } else if (activatedChanged) {
            updateConnectionStatus()
        }
    }

    private fun syncOverlayAnimation() {
        handler.removeCallbacks(overlayAnimator)
        if (!resumed) return
        val badge = conversationBadgeFor(conversationUi.state, conversationUi.activated)
        if (badge == ConversationBadge.SENDING || badge == ConversationBadge.SPEAKING) {
            animationStep = 0
            handler.post(overlayAnimator)
        }
    }

    private fun formatConversationMessage(message: ConversationMessage, errorCode: Int?): String = when (message) {
        ConversationMessage.PERMISSION_REQUIRED -> getString(R.string.voice_permission)
        ConversationMessage.RECOGNIZER_UNAVAILABLE -> getString(R.string.voice_unavailable)
        ConversationMessage.SERVICE_NOT_READY -> getString(R.string.conv_msg_service_not_ready)
        ConversationMessage.FORWARDING_OFF -> getString(R.string.conv_msg_forwarding_off)
        ConversationMessage.NO_REPLY -> getString(R.string.conv_msg_no_reply)
        ConversationMessage.SEND_FAILED -> getString(R.string.conv_msg_send_failed)
        ConversationMessage.UNRECOVERABLE_ERROR ->
            getString(R.string.conv_msg_unrecoverable_error, errorCode ?: 0)
        ConversationMessage.TOO_MANY_ERRORS ->
            getString(R.string.conv_msg_too_many_errors, errorCode ?: 0)
        ConversationMessage.IDLE_TIMEOUT -> getString(R.string.conv_msg_idle_timeout)
        ConversationMessage.STOPPED_BY_VOICE -> getString(R.string.conv_msg_stopped_by_voice)
        ConversationMessage.OFFLINE_UNAVAILABLE -> getString(R.string.conv_msg_offline_unavailable)
    }

    private fun showDiagnosticsDialog() {
        val summary = ConversationService.stats.formatSummary(SystemClock.elapsedRealtime())
        val textView = Ui.monoBlock(this).apply {
            text = summary
            setPadding(dp(20), dp(14), dp(20), dp(14))
            setTextIsSelectable(true)
        }
        val scrollView = ScrollView(this).apply {
            addView(textView)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.conv_diag_title)
            .setView(scrollView)
            .setNeutralButton(R.string.conv_diag_reset) { _, _ ->
                ConversationService.stats.reset()
            }
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun circleDrawable(fillColor: Int, strokeColor: Int, strokeWidthPx: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fillColor)
            setStroke(strokeWidthPx, strokeColor)
        }

    private fun pillDrawable(fillColor: Int, radiusPx: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx.toFloat()
            setColor(fillColor)
        }

    private fun showGearMenu() {
        val items = arrayOf(
            getString(R.string.avatar_menu_controls),
            getString(R.string.avatar_menu_import),
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.avatar_menu_title)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        internalNavigation = true
                        startActivity(Intent(this, ControlActivity::class.java))
                    }
                    1 -> launchAssetPicker()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun launchAssetPicker() {
        try {
            internalNavigation = true
            startActivityForResult(AvatarImport.buildPickerIntent(), AvatarImport.REQUEST_CODE)
        } catch (_: ActivityNotFoundException) {
            internalNavigation = false
            showTransientStatus(getString(R.string.avatar_import_unavailable))
        }
    }

    private fun applyImportSummary(summary: AvatarImport.Summary) {
        val rejected = summary.tooLarge + summary.unsupported + summary.skipped + summary.failed
        val message = when {
            summary.imported > 0 && rejected == 0 ->
                getString(R.string.avatar_import_done, summary.imported)
            summary.imported > 0 ->
                getString(R.string.avatar_import_done_partial, summary.imported, rejected)
            summary.tooLarge > 0 ->
                getString(R.string.avatar_import_too_large)
            summary.unsupported > 0 ->
                getString(R.string.avatar_import_unsupported)
            summary.failed > 0 ->
                getString(R.string.avatar_import_failed)
            else ->
                getString(R.string.avatar_import_none)
        }
        showTransientStatus(message)
        if (summary.imported > 0 && started) {
            reloadAvatarMedia()
        }
    }

    private fun reloadAvatarMedia() {
        val workspace = workspaceDir()
        val playlist = AvatarAssets.resolveVideoPlaylist(workspace)
        val targetIndex = playlist.indexByState[currentState]
        if (playlist.files.isNotEmpty() && targetIndex != null) {
            currentPlaylist = playlist
            startVideoPlayback(playlist, targetIndex)
        } else {
            currentPlaylist = null
            releasePlayer()
            showStaticVisual(AvatarAssets.resolve(workspace, currentState))
        }
    }

    private fun startVideoPlayback(playlist: VideoPlaylist, targetIndex: Int) {
        releasePlayer()
        imageLoad?.cancel(true)
        imageLoad = null
        imageView.visibility = View.GONE
        playerView.visibility = View.VISIBLE

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        val exo = ExoPlayer.Builder(this).build().apply {
            setAudioAttributes(audioAttributes, false)
            volume = 0f
            repeatMode = Player.REPEAT_MODE_ONE
            addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    Log.w("AvatarActivity", "Avatar video playback error: ${error.errorCodeName}")
                    if (!isDestroyed && started) {
                        releasePlayer()
                        showStaticVisual(AvatarAssets.resolveFallbackVisual(workspaceDir()))
                    }
                }
            })
            setMediaItems(playlist.files.map { MediaItem.fromUri(Uri.fromFile(it)) }, targetIndex, 0L)
            prepare()
            play()
        }
        player = exo
        playerView.player = exo
    }

    private fun releasePlayer() {
        playerView.player = null
        player?.release()
        player = null
    }

    private fun showStaticVisual(asset: ResolvedAsset) {
        playerView.visibility = View.GONE
        imageView.visibility = View.VISIBLE
        imageLoad?.cancel(true)
        imageLoad = null
        val generation = ++mediaGeneration

        when (asset) {
            is ResolvedAsset.Image -> {
                imageView.scaleType = ImageView.ScaleType.CENTER_CROP
                imageView.setPadding(0, 0, 0, 0)
                if (worker.isShutdown) {
                    showFallbackIcon()
                    return
                }
                imageLoad = worker.submit {
                    try {
                        val bitmap = decodeImage(asset.file)
                        runOnUiThread {
                            if (isDestroyed || !started || generation != mediaGeneration) {
                                bitmap.recycle()
                            } else {
                                imageView.setImageBitmap(bitmap)
                                currentBitmap = bitmap
                            }
                        }
                    } catch (_: Exception) {
                        runOnUiThread {
                            if (!isDestroyed && started && generation == mediaGeneration) {
                                showFallbackIcon()
                            }
                        }
                    }
                }
            }
            is ResolvedAsset.Video, ResolvedAsset.FallbackIcon -> showFallbackIcon()
        }
    }

    private fun showFallbackIcon() {
        imageView.scaleType = ImageView.ScaleType.CENTER_INSIDE
        val pad = dp(96)
        imageView.setPadding(pad, pad, pad, pad)
        imageView.setImageResource(R.drawable.ic_gadget)
        currentBitmap = null
    }

    private fun decodeImage(file: File): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        require(bounds.outWidth in 1..16000 && bounds.outHeight in 1..16000) { "unsupported dimensions" }
        val options = BitmapFactory.Options().apply { inSampleSize = 1 }
        while (bounds.outWidth / options.inSampleSize > 2048 || bounds.outHeight / options.inSampleSize > 2048) {
            options.inSampleSize *= 2
        }
        val decoded = BitmapFactory.decodeFile(file.path, options) ?: error("image decode failed")
        val degrees = try {
            when (ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        } catch (_: Exception) {
            0f
        }
        if (degrees == 0f) return decoded
        val matrix = Matrix().apply { postRotate(degrees) }
        val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        if (rotated !== decoded) decoded.recycle()
        return rotated
    }

    private fun applyImmersiveMode() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }
    }

    private fun showTransientStatus(message: String, durationMs: Long = 5000L) {
        transientStatusUntilMs = SystemClock.elapsedRealtime() + durationMs
        statusText.text = message
    }

    private fun updateConnectionStatus() {
        val paired = isPaired()
        unpairedPanel.visibility = if (paired) View.GONE else View.VISIBLE
        if (SystemClock.elapsedRealtime() < transientStatusUntilMs) return
        val label = if (conversationUi.isActive) {
            when (conversationUi.state) {
                ConversationState.STANDBY, ConversationState.LISTENING ->
                    if (conversationUi.activated) R.string.conv_state_listening else R.string.conv_state_standby_waiting
                ConversationState.SENDING, ConversationState.AWAITING_REPLY -> R.string.conv_state_thinking
                ConversationState.SPEAKING -> R.string.conv_state_speaking
                ConversationState.RECOVERING -> R.string.conv_state_recovering
                ConversationState.SUSPENDED -> R.string.conv_state_suspended
                ConversationState.OFF -> R.string.conv_state_off
            }
        } else if (!paired) {
            R.string.service_unpaired
        } else {
            val state = DeviceBridge.current?.connection?.optString("state") ?: GadgetService.lastState
            when (state) {
                "connected" -> R.string.notif_connected
                "unpaired" -> R.string.service_unpaired
                "reconnecting" -> R.string.service_reconnecting
                "stopped", "stopping" -> R.string.service_stopped
                "error" -> R.string.service_error
                else -> R.string.service_connecting
            }
        }
        val text = getString(label)
        if (statusText.text.toString() != text) statusText.text = text
    }

    private fun isPaired(): Boolean = File(filesDir, "musegadget/pairing.json").isFile

    private fun workspaceDir(): File = File(filesDir, "workspace")

    companion object {
        private const val REQUEST_RECORD_AUDIO = 1001
        private val SPEAKING_PULSE_FRAMES = arrayOf(
            floatArrayOf(0.35f, 0.95f, 0.50f),
            floatArrayOf(0.85f, 0.45f, 0.90f),
            floatArrayOf(0.55f, 1.00f, 0.35f),
            floatArrayOf(0.95f, 0.60f, 0.75f),
        )
    }
}
