package ai.muse.gadgeteverywhere

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Dedicated microphone foreground service for continuous conversation mode.
 * Keeps recognition and TTS observation alive when the screen turns off or locks,
 * using a finite-timeout partial WakeLock renewed while active (DESIGN 2026-12-09 addendum).
 */
class ConversationService : Service() {
    fun interface Listener {
        fun onUiStateChanged(state: ConversationController.UiState)
    }

    companion object {
        private const val TAG = "ConversationService"
        private const val CHANNEL = "conversation"
        private const val NOTIFICATION_ID = 2
        private const val REQ_CONTENT = 100
        private const val REQ_STOP = 101
        private const val ACTION_START = "ai.muse.gadgeteverywhere.action.CONVERSATION_START"
        private const val ACTION_STOP = "ai.muse.gadgeteverywhere.action.CONVERSATION_STOP"
        private const val WAKE_LOCK_TAG = "ai.muse.gadgeteverywhere:conversation"
        // Slightly longer than the 15-minute idle timeout; refreshed on active state transitions.
        private const val WAKE_LOCK_TIMEOUT_MS = 16L * 60L * 1_000L

        private val mainHandler = Handler(Looper.getMainLooper())
        private val listeners = CopyOnWriteArraySet<Listener>()
        private var instance = WeakReference<ConversationService>(null)

        val stats = ConversationStats()

        @Volatile var currentUiState: ConversationController.UiState = ConversationController.UiState()
            private set

        /** Start from a foreground Activity so Android 10+ grants background microphone access. */
        fun startAndToggleOn(context: Context): Boolean = try {
            val intent = Intent(context, ConversationService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            true
        } catch (e: RuntimeException) {
            Log.w(TAG, "Failed to start ConversationService: ${e.javaClass.simpleName}")
            false
        }

        fun toggleOff(context: Context) {
            val running = instance.get()
            if (running != null) {
                running.handleToggleOff()
            } else {
                context.stopService(Intent(context, ConversationService::class.java))
            }
        }

        fun notifyUserLeft() {
            instance.get()?.controller?.notifyUserLeft()
        }

        fun notifyCovered() {
            instance.get()?.controller?.notifyCovered()
        }

        fun notifyUncovered() {
            instance.get()?.controller?.notifyUncovered()
        }

        fun notifyDestroyed() {
            instance.get()?.controller?.notifyDestroyed()
        }

        fun addListener(listener: Listener) {
            listeners.add(listener)
            val snapshot = currentUiState
            if (Looper.myLooper() == Looper.getMainLooper()) {
                listener.onUiStateChanged(snapshot)
            } else {
                mainHandler.post {
                    if (listeners.contains(listener)) {
                        listener.onUiStateChanged(currentUiState)
                    }
                }
            }
        }

        fun removeListener(listener: Listener) {
            listeners.remove(listener)
        }

        private fun publishUiState(state: ConversationController.UiState) {
            currentUiState = state
            for (listener in listeners) {
                listener.onUiStateChanged(state)
            }
        }
    }

    private var controller: ConversationController? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotifiedState: ConversationState? = null
    private var lastNotifiedActivated: Boolean? = null
    private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = WeakReference(this)
        if (!promoteForeground(ConversationState.STANDBY)) {
            stopSelf()
            return
        }
        controller = ConversationController(
            context = applicationContext,
            stats = stats,
            onUiStateChanged = { ui -> handleUiState(ui) },
            onBecameOff = { finishService() },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                handleToggleOff()
            }
            else -> {
                stopping = false
                if (controller == null) {
                    controller = ConversationController(
                        context = applicationContext,
                        stats = stats,
                        onUiStateChanged = { ui -> handleUiState(ui) },
                        onBecameOff = { finishService() },
                    )
                }
                if (!promoteForeground(controller?.currentUiState?.state ?: ConversationState.STANDBY)) {
                    finishService()
                    return START_NOT_STICKY
                }
                refreshWakeLock()
                controller?.toggleOn()
            }
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Explicit app removal from Recents stops microphone capture cleanly.
        controller?.notifyDestroyed()
        finishService()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stopping = true
        controller?.release()
        controller = null
        releaseWakeLock()
        if (instance.get() === this) instance.clear()
        if (currentUiState.isActive) {
            publishUiState(
                currentUiState.copy(
                    state = ConversationState.OFF,
                    avatarState = AvatarState.IDLE,
                    activated = false,
                    partialTranscript = "",
                    rmsDb = 0f,
                ),
            )
        }
        super.onDestroy()
    }

    private fun handleToggleOff() {
        val ctrl = controller
        if (ctrl != null && ctrl.currentUiState.isActive) {
            ctrl.toggleOff()
        } else {
            finishService()
        }
    }

    private fun handleUiState(ui: ConversationController.UiState) {
        publishUiState(ui)
        if (stopping || !ui.isActive) return
        if (ui.state != lastNotifiedState || ui.activated != lastNotifiedActivated) {
            refreshWakeLock()
            updateNotification(ui.state)
        }
    }

    private fun finishService() {
        if (stopping) return
        stopping = true
        releaseWakeLock()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: RuntimeException) {
            // Ignore if foreground was not active.
        }
        stopSelf()
    }

    private fun promoteForeground(state: ConversationState): Boolean = try {
        val note = buildNotification(state)
        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(NOTIFICATION_ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIFICATION_ID, note)
        }
        lastNotifiedState = state
        lastNotifiedActivated = currentUiState.activated
        true
    } catch (e: RuntimeException) {
        Log.w(TAG, "startForeground failed: ${e.javaClass.simpleName}")
        stopping = true
        releaseWakeLock()
        false
    }

    private fun updateNotification(state: ConversationState) {
        try {
            val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_ID, buildNotification(state))
            lastNotifiedState = state
            lastNotifiedActivated = currentUiState.activated
        } catch (_: RuntimeException) {
            // Non-fatal notification refresh failure.
        }
    }

    private fun buildNotification(state: ConversationState): Notification {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val channelTitle = getString(R.string.conv_notif_channel)
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, channelTitle, NotificationManager.IMPORTANCE_LOW),
            )
        }
        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL)
        } else {
            Notification.Builder(this)
        }

        val statusLabel = when (state) {
            ConversationState.STANDBY, ConversationState.LISTENING ->
                if (currentUiState.activated) R.string.conv_state_listening else R.string.conv_state_standby_waiting
            ConversationState.SENDING, ConversationState.AWAITING_REPLY -> R.string.conv_state_thinking
            ConversationState.SPEAKING -> R.string.conv_state_speaking
            ConversationState.RECOVERING -> R.string.conv_state_recovering
            ConversationState.SUSPENDED -> R.string.conv_state_suspended
            ConversationState.OFF -> R.string.conv_state_off
        }

        val openAvatar = PendingIntent.getActivity(
            this,
            REQ_CONTENT,
            Intent(this, AvatarActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            REQ_STOP,
            Intent(this, ConversationService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopAction = Notification.Action.Builder(
            null as Icon?,
            getString(R.string.conv_notif_stop),
            stopIntent,
        ).build()

        return builder
            .setContentTitle(channelTitle)
            .setContentText(getString(statusLabel))
            .setContentIntent(openAvatar)
            .setSmallIcon(R.drawable.ic_mic)
            .setOngoing(true)
            .addAction(stopAction)
            .build()
    }

    private fun refreshWakeLock() {
        try {
            val wl = wakeLock ?: run {
                val pm = getSystemService(POWER_SERVICE) as PowerManager
                pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                    setReferenceCounted(false)
                }.also { wakeLock = it }
            }
            wl.acquire(WAKE_LOCK_TIMEOUT_MS)
        } catch (e: RuntimeException) {
            Log.w(TAG, "WakeLock acquire failed: ${e.javaClass.simpleName}")
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { wl ->
                if (wl.isHeld) wl.release()
            }
        } catch (_: RuntimeException) {
            // Ignore already-released WakeLock.
        } finally {
            wakeLock = null
        }
    }
}
