package ai.muse.gadgeteverywhere

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import java.io.File
import java.util.concurrent.ExecutorService

/**
 * Storage Access Framework (SAF) import coordinator for avatar assets.
 * Requires no storage permissions; copies selected mp4/jpg/png files into filesDir/workspace/avatar/.
 */
object AvatarImport {
    const val REQUEST_CODE = 4201

    data class Summary(
        val imported: Int = 0,
        val tooLarge: Int = 0,
        val unsupported: Int = 0,
        val skipped: Int = 0,
        val failed: Int = 0,
    )

    private data class Candidate(
        val uri: Uri,
        val displayName: String,
        val extension: String,
        val reportedSize: Long?,
    )

    private data class PlannedImport(
        val uri: Uri,
        val role: AvatarRole,
        val extension: String,
        val reportedSize: Long?,
    )

    fun buildPickerIntent(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "*/*"
        putExtra(Intent.EXTRA_MIME_TYPES, AvatarAssets.ALLOWED_MIME_TYPES)
        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
    }

    fun extractUris(data: Intent?): List<Uri> {
        if (data == null) return emptyList()
        val uris = mutableListOf<Uri>()
        val clip = data.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { uris.add(it) }
            }
        } else {
            data.data?.let { uris.add(it) }
        }
        return uris
    }

    /**
     * Inspect selected URIs, prompt for any ambiguous roles, copy into workspace/avatar/,
     * and invoke [onComplete] on the main thread.
     */
    fun handleSelection(
        activity: Activity,
        uris: List<Uri>,
        worker: ExecutorService,
        onComplete: (Summary) -> Unit,
    ) {
        if (uris.isEmpty()) return
        val ready = mutableListOf<PlannedImport>()
        val needRole = ArrayDeque<Candidate>()
        var tooLarge = 0
        var unsupported = 0
        var failed = 0

        for (uri in uris) {
            val info = inspect(activity, uri)
            if (info == null) {
                failed++
                continue
            }
            val ext = AvatarAssets.resolveExtension(info.mimeType, info.displayName)
            if (ext == null) {
                unsupported++
                continue
            }
            if (info.size != null && info.size > AvatarAssets.MAX_ASSET_BYTES) {
                tooLarge++
                continue
            }
            val inferred = AvatarAssets.inferRole(info.displayName)
            if (inferred != null) {
                ready.add(PlannedImport(uri, inferred, ext, info.size))
            } else {
                needRole.addLast(
                    Candidate(
                        uri = uri,
                        displayName = info.displayName ?: activity.getString(R.string.avatar_import_unnamed_file),
                        extension = ext,
                        reportedSize = info.size,
                    ),
                )
            }
        }

        var skipped = 0
        fun promptNext() {
            if (activity.isDestroyed || activity.isFinishing) return
            val next = needRole.removeFirstOrNull()
            if (next == null) {
                executeCopies(
                    activity = activity,
                    items = ready,
                    initialTooLarge = tooLarge,
                    unsupported = unsupported,
                    skipped = skipped,
                    initialFailed = failed,
                    worker = worker,
                    onComplete = onComplete,
                )
                return
            }
            val roles = AvatarRole.entries
            val labels = roles.map { roleLabel(activity, it) }.toTypedArray()
            var handled = false
            AlertDialog.Builder(activity)
                .setTitle(activity.getString(R.string.avatar_import_pick_role_title, next.displayName))
                .setItems(labels) { _, which ->
                    handled = true
                    ready.add(PlannedImport(next.uri, roles[which], next.extension, next.reportedSize))
                    promptNext()
                }
                .setNegativeButton(R.string.avatar_import_skip) { _, _ ->
                    handled = true
                    skipped++
                    promptNext()
                }
                .setOnCancelListener {
                    if (!handled) {
                        skipped++
                        promptNext()
                    }
                }
                .show()
        }

        promptNext()
    }

    private fun executeCopies(
        activity: Activity,
        items: List<PlannedImport>,
        initialTooLarge: Int,
        unsupported: Int,
        skipped: Int,
        initialFailed: Int,
        worker: ExecutorService,
        onComplete: (Summary) -> Unit,
    ) {
        if (items.isEmpty()) {
            onComplete(
                Summary(
                    imported = 0,
                    tooLarge = initialTooLarge,
                    unsupported = unsupported,
                    skipped = skipped,
                    failed = initialFailed,
                ),
            )
            return
        }
        if (worker.isShutdown) return
        val appContext = activity.applicationContext
        val workspaceDir = File(appContext.filesDir, "workspace")
        worker.submit {
            var imported = 0
            var tooLarge = initialTooLarge
            var failed = initialFailed
            for (item in items) {
                try {
                    val relative = AvatarAssets.targetRelativePath(item.role, item.extension)
                    // Enforce DeviceBridge workspace boundary rules before writing.
                    DeviceBridge.workspaceFile(appContext, relative)
                    val stream = appContext.contentResolver.openInputStream(item.uri)
                    if (stream == null) {
                        failed++
                        continue
                    }
                    stream.use { input ->
                        AvatarAssets.saveAsset(
                            workspaceDir = workspaceDir,
                            role = item.role,
                            extension = item.extension,
                            input = input,
                            reportedSize = item.reportedSize,
                        )
                    }
                    imported++
                } catch (_: AssetTooLargeException) {
                    tooLarge++
                } catch (e: Exception) {
                    Log.w("AvatarImport", "Import failed: ${e.javaClass.simpleName}")
                    failed++
                }
            }
            val summary = Summary(
                imported = imported,
                tooLarge = tooLarge,
                unsupported = unsupported,
                skipped = skipped,
                failed = failed,
            )
            activity.runOnUiThread {
                if (!activity.isDestroyed) onComplete(summary)
            }
        }
    }

    private data class DocumentInfo(
        val displayName: String?,
        val mimeType: String?,
        val size: Long?,
    )

    private fun inspect(context: Context, uri: Uri): DocumentInfo? {
        return try {
            val mimeType = context.contentResolver.getType(uri)
            var displayName: String? = null
            var size: Long? = null
            val projection = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
                        displayName = cursor.getString(nameIndex)
                    }
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                        val raw = cursor.getLong(sizeIndex)
                        if (raw >= 0L) size = raw
                    }
                }
            }
            DocumentInfo(displayName, mimeType, size)
        } catch (e: Exception) {
            Log.w("AvatarImport", "Document query failed: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun roleLabel(context: Context, role: AvatarRole): String = when (role) {
        AvatarRole.IDLE -> context.getString(R.string.avatar_role_idle)
        AvatarRole.LISTENING -> context.getString(R.string.avatar_role_listening)
        AvatarRole.THINKING -> context.getString(R.string.avatar_role_thinking)
        AvatarRole.SPEAKING -> context.getString(R.string.avatar_role_speaking)
        AvatarRole.STILL -> context.getString(R.string.avatar_role_still)
    }
}
