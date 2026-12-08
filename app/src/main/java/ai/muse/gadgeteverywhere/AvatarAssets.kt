package ai.muse.gadgeteverywhere

import java.io.File
import java.io.InputStream
import java.util.Locale

/** Logical display states for the resident avatar screen. */
enum class AvatarState(val key: String) {
    IDLE("idle"),
    LISTENING("listening"),
    THINKING("thinking"),
    SPEAKING("speaking"),
}

/** Workspace file roles stored under filesDir/workspace/avatar/<role>.<ext>. */
enum class AvatarRole(val key: String) {
    IDLE("idle"),
    LISTENING("listening"),
    THINKING("thinking"),
    SPEAKING("speaking"),
    STILL("still"),
}

/** Resolved visual asset for a given avatar state. */
sealed class ResolvedAsset {
    data class Video(val file: File) : ResolvedAsset()
    data class Image(val file: File) : ResolvedAsset()
    data object FallbackIcon : ResolvedAsset()
}

/** Deduplicated video playlist and per-state index mapping for single-player looping. */
data class VideoPlaylist(
    val files: List<File>,
    val indexByState: Map<AvatarState, Int>,
)

/** Raised when an imported avatar asset exceeds the maximum allowed byte size. */
class AssetTooLargeException(val limitBytes: Long) :
    IllegalArgumentException("asset exceeds ${limitBytes / (1024L * 1024L)} MiB")

/**
 * Pure-JVM asset resolution, role inference, and bounded workspace storage for avatar media.
 *
 * Resolution order (DESIGN §3.7):
 * - Non-idle states: avatar/<state>.mp4 -> idle fallback
 * - Idle state: avatar/idle.mp4 -> avatar_idle.mp4 -> avatar/still.{jpg,jpeg,png}
 *   -> avatar/idle.{jpg,jpeg,png} -> avatar.{jpg,jpeg,png} -> FallbackIcon
 */
object AvatarAssets {
    const val AVATAR_DIR = "avatar"
    const val MAX_ASSET_BYTES: Long = 64L * 1024L * 1024L
    val ALLOWED_MIME_TYPES: Array<String> = arrayOf("video/mp4", "image/jpeg", "image/png")

    private val IMAGE_EXTENSIONS = listOf("jpg", "jpeg", "png")
    private val ALL_EXTENSIONS = listOf("mp4", "jpg", "jpeg", "png")

    fun resolve(workspaceDir: File, state: AvatarState = AvatarState.IDLE): ResolvedAsset {
        val avatarDir = File(workspaceDir, AVATAR_DIR)
        if (state != AvatarState.IDLE) {
            validFile(avatarDir, "${state.key}.mp4")?.let { return ResolvedAsset.Video(it) }
        }
        return resolveIdle(workspaceDir, avatarDir)
    }

    /** Image-or-icon fallback used when no playable video exists or video playback fails. */
    fun resolveFallbackVisual(workspaceDir: File): ResolvedAsset {
        val avatarDir = File(workspaceDir, AVATAR_DIR)
        return resolveImage(workspaceDir, avatarDir) ?: ResolvedAsset.FallbackIcon
    }

    /** Build a deduplicated video playlist covering every state that resolves to a video. */
    fun resolveVideoPlaylist(workspaceDir: File): VideoPlaylist {
        val files = mutableListOf<File>()
        val indexByPath = linkedMapOf<String, Int>()
        val indexByState = linkedMapOf<AvatarState, Int>()
        for (state in AvatarState.entries) {
            val resolved = resolve(workspaceDir, state)
            if (resolved is ResolvedAsset.Video) {
                val canonical = resolved.file.canonicalPath
                val index = indexByPath.getOrPut(canonical) {
                    files.add(resolved.file)
                    files.lastIndex
                }
                indexByState[state] = index
            }
        }
        return VideoPlaylist(files, indexByState)
    }

    /**
     * Infer the avatar role from a file name.
     * Matches idle/listening/thinking/speaking/still case-insensitively on the base name.
     * Returns null when no role matches or when multiple roles match ambiguously.
     */
    fun inferRole(fileName: String?): AvatarRole? {
        if (fileName.isNullOrBlank()) return null
        val cleanName = fileName.substringAfterLast('/').substringAfterLast('\\')
        val baseName = cleanName.substringBeforeLast('.').lowercase(Locale.ROOT)
        if (baseName.isEmpty()) return null
        val matches = AvatarRole.entries.filter { baseName.contains(it.key) }
        return matches.singleOrNull()
    }

    /** Resolve canonical output extension (mp4/jpg/png) from MIME type or filename fallback. */
    fun resolveExtension(mimeType: String?, fileName: String?): String? {
        val normalizedMime = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
        if (!normalizedMime.isNullOrEmpty() && normalizedMime != "application/octet-stream") {
            return when (normalizedMime) {
                "video/mp4" -> "mp4"
                "image/jpeg", "image/jpg" -> "jpg"
                "image/png" -> "png"
                else -> null
            }
        }
        val cleanName = fileName?.substringAfterLast('/')?.substringAfterLast('\\') ?: return null
        if (!cleanName.contains('.')) return null
        return normalizeExtension(cleanName.substringAfterLast('.'))
    }

    fun normalizeExtension(extension: String?): String? = when (extension?.trim()?.lowercase(Locale.ROOT)) {
        "mp4" -> "mp4"
        "jpg", "jpeg" -> "jpg"
        "png" -> "png"
        else -> null
    }

    fun targetRelativePath(role: AvatarRole, extension: String): String {
        val normExt = normalizeExtension(extension)
            ?: throw IllegalArgumentException("unsupported asset extension")
        return "$AVATAR_DIR/${role.key}.$normExt"
    }

    /**
     * Stream an imported asset into workspace/avatar/<role>.<ext> with a strict byte cap.
     * Writes via a temporary file and cleans up sibling extensions for the same role on success.
     */
    fun saveAsset(
        workspaceDir: File,
        role: AvatarRole,
        extension: String,
        input: InputStream,
        reportedSize: Long? = null,
        maxBytes: Long = MAX_ASSET_BYTES,
    ): File {
        val normExt = normalizeExtension(extension)
            ?: throw IllegalArgumentException("unsupported asset extension")
        if (reportedSize != null && reportedSize > maxBytes) {
            throw AssetTooLargeException(maxBytes)
        }
        val root = workspaceDir.canonicalFile.apply { mkdirs() }
        val avatarDir = File(root, AVATAR_DIR).canonicalFile
        require(avatarDir.path.startsWith(root.path + File.separator)) { "path is outside the workspace" }
        avatarDir.mkdirs()

        val target = File(avatarDir, "${role.key}.$normExt").canonicalFile
        require(target.path.startsWith(avatarDir.path + File.separator)) { "path is outside the avatar directory" }

        val temp = File.createTempFile("import_${role.key}_", ".tmp", avatarDir)
        var committed = false
        try {
            var total = 0L
            val buffer = ByteArray(8192)
            temp.outputStream().use { output ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > maxBytes) throw AssetTooLargeException(maxBytes)
                    output.write(buffer, 0, read)
                }
            }
            require(total > 0L) { "asset file is empty" }
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            committed = true
            for (ext in ALL_EXTENSIONS) {
                if (ext != normExt) {
                    File(avatarDir, "${role.key}.$ext").delete()
                }
            }
            return target
        } finally {
            if (!committed) temp.delete()
        }
    }

    private fun resolveIdle(workspaceDir: File, avatarDir: File): ResolvedAsset {
        validFile(avatarDir, "idle.mp4")?.let { return ResolvedAsset.Video(it) }
        validFile(workspaceDir, "avatar_idle.mp4")?.let { return ResolvedAsset.Video(it) }
        resolveImage(workspaceDir, avatarDir)?.let { return it }
        return ResolvedAsset.FallbackIcon
    }

    private fun resolveImage(workspaceDir: File, avatarDir: File): ResolvedAsset.Image? {
        for (ext in IMAGE_EXTENSIONS) {
            validFile(avatarDir, "still.$ext")?.let { return ResolvedAsset.Image(it) }
        }
        for (ext in IMAGE_EXTENSIONS) {
            validFile(avatarDir, "idle.$ext")?.let { return ResolvedAsset.Image(it) }
        }
        for (ext in IMAGE_EXTENSIONS) {
            validFile(workspaceDir, "avatar.$ext")?.let { return ResolvedAsset.Image(it) }
        }
        return null
    }

    private fun validFile(dir: File, name: String): File? =
        File(dir, name).takeIf { it.isFile && it.length() > 0L }
}
