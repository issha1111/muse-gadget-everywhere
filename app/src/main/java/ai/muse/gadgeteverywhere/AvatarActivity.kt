package ai.muse.gadgeteverywhere

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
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
 * falls back to still image or app icon, and keeps DisplayActivity untouched for Muse overlays.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class AvatarActivity : Activity() {
    private lateinit var playerView: PlayerView
    private lateinit var imageView: ImageView
    private lateinit var unpairedPanel: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var conversationButton: ImageButton

    private var player: ExoPlayer? = null
    private var currentPlaylist: VideoPlaylist? = null
    private var currentState: AvatarState = AvatarState.IDLE
    private var currentBitmap: Bitmap? = null
    private var imageLoad: Future<*>? = null
    private var mediaGeneration = 0
    private var started = false
    private var autoStartedService = false
    private var transientStatusUntilMs = 0L
    private var backCallback: Any? = null

    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val statusRefresh = object : Runnable {
        override fun run() {
            updateConnectionStatus()
            handler.postDelayed(this, 2000L)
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
        val paired = isPaired()
        unpairedPanel.visibility = if (paired) View.GONE else View.VISIBLE
        if (paired && !autoStartedService) {
            autoStartedService = true
            if (GadgetService.lastState == "stopped") {
                GadgetService.start(this)
            }
        }
        reloadAvatarMedia()
        updateConnectionStatus()
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveMode()
        handler.removeCallbacks(statusRefresh)
        handler.post(statusRefresh)
    }

    override fun onPause() {
        handler.removeCallbacks(statusRefresh)
        super.onPause()
    }

    override fun onStop() {
        started = false
        imageLoad?.cancel(true)
        imageLoad = null
        releasePlayer()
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

    /** Switch the displayed avatar state; M3 conversation mode will drive this. */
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

        statusText = TextView(this).apply {
            textSize = 13f
            setTextColor(getColor(R.color.ink))
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(16).toFloat()
                setColor(0x99101014.toInt())
            }
            setPadding(dp(14), dp(6), dp(14), dp(6))
        }
        bottomBar.addView(
            statusText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        // Placeholder for M3 conversation-mode toggle: disabled and non-crashing in M2.
        conversationButton = ImageButton(this).apply {
            contentDescription = getString(R.string.avatar_conversation_placeholder)
            setImageResource(R.drawable.ic_mic)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = circleDrawable(0x991B1D24.toInt(), getColor(R.color.line), dp(2))
            val pad = dp(20)
            setPadding(pad, pad, pad, pad)
            alpha = 0.55f
            isEnabled = false
            setOnClickListener { /* Wired in M3 */ }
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

    private fun circleDrawable(fillColor: Int, strokeColor: Int, strokeWidthPx: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fillColor)
            setStroke(strokeWidthPx, strokeColor)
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
                    0 -> startActivity(Intent(this, ControlActivity::class.java))
                    1 -> launchAssetPicker()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun launchAssetPicker() {
        try {
            startActivityForResult(AvatarImport.buildPickerIntent(), AvatarImport.REQUEST_CODE)
        } catch (_: ActivityNotFoundException) {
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
        val label = if (!paired) {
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
}
