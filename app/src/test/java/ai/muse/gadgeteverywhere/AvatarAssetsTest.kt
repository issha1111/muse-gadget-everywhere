package ai.muse.gadgeteverywhere

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files

class AvatarAssetsTest {
    private lateinit var workspaceDir: File

    @Before
    fun setUp() {
        workspaceDir = Files.createTempDirectory("avatar-assets-test").toFile()
    }

    @After
    fun tearDown() {
        workspaceDir.deleteRecursively()
    }

    private fun writeFile(relativePath: String, content: ByteArray = byteArrayOf(1, 2, 3)): File {
        val file = File(workspaceDir, relativePath)
        file.parentFile?.mkdirs()
        file.writeBytes(content)
        return file
    }

    @Test
    fun resolveReturnsFallbackIconWhenWorkspaceIsEmpty() {
        for (state in AvatarState.entries) {
            assertEquals(ResolvedAsset.FallbackIcon, AvatarAssets.resolve(workspaceDir, state))
        }
    }

    @Test
    fun resolveFollowsIdleFallbackHierarchy() {
        val legacyImage = writeFile("avatar.jpg")
        assertEquals(ResolvedAsset.Image(legacyImage), AvatarAssets.resolve(workspaceDir, AvatarState.IDLE))

        val idleImage = writeFile("avatar/idle.png")
        assertEquals(ResolvedAsset.Image(idleImage), AvatarAssets.resolve(workspaceDir, AvatarState.IDLE))

        val stillImage = writeFile("avatar/still.jpg")
        assertEquals(ResolvedAsset.Image(stillImage), AvatarAssets.resolve(workspaceDir, AvatarState.IDLE))

        val legacyVideo = writeFile("avatar_idle.mp4")
        assertEquals(ResolvedAsset.Video(legacyVideo), AvatarAssets.resolve(workspaceDir, AvatarState.IDLE))

        val primaryVideo = writeFile("avatar/idle.mp4")
        assertEquals(ResolvedAsset.Video(primaryVideo), AvatarAssets.resolve(workspaceDir, AvatarState.IDLE))
    }

    @Test
    fun resolveNonIdleStatesPreferOwnVideoThenFallbackToIdle() {
        val idleVideo = writeFile("avatar/idle.mp4")
        val speakingVideo = writeFile("avatar/speaking.mp4")

        assertEquals(ResolvedAsset.Video(idleVideo), AvatarAssets.resolve(workspaceDir, AvatarState.IDLE))
        assertEquals(ResolvedAsset.Video(idleVideo), AvatarAssets.resolve(workspaceDir, AvatarState.LISTENING))
        assertEquals(ResolvedAsset.Video(idleVideo), AvatarAssets.resolve(workspaceDir, AvatarState.THINKING))
        assertEquals(ResolvedAsset.Video(speakingVideo), AvatarAssets.resolve(workspaceDir, AvatarState.SPEAKING))
    }

    @Test
    fun resolveIgnoresZeroByteFiles() {
        writeFile("avatar/idle.mp4", ByteArray(0))
        val still = writeFile("avatar/still.png", byteArrayOf(42))

        assertEquals(ResolvedAsset.Image(still), AvatarAssets.resolve(workspaceDir, AvatarState.IDLE))
    }

    @Test
    fun resolveFallbackVisualSkipsVideos() {
        writeFile("avatar/idle.mp4")
        assertEquals(ResolvedAsset.FallbackIcon, AvatarAssets.resolveFallbackVisual(workspaceDir))

        val still = writeFile("avatar/still.png")
        assertEquals(ResolvedAsset.Image(still), AvatarAssets.resolveFallbackVisual(workspaceDir))
    }

    @Test
    fun resolveVideoPlaylistDeduplicatesSharedFiles() {
        val idle = writeFile("avatar/idle.mp4")
        val speaking = writeFile("avatar/speaking.mp4")

        val playlist = AvatarAssets.resolveVideoPlaylist(workspaceDir)
        assertEquals(listOf(idle, speaking), playlist.files)
        assertEquals(0, playlist.indexByState[AvatarState.IDLE])
        assertEquals(0, playlist.indexByState[AvatarState.LISTENING])
        assertEquals(0, playlist.indexByState[AvatarState.THINKING])
        assertEquals(1, playlist.indexByState[AvatarState.SPEAKING])
    }

    @Test
    fun resolveVideoPlaylistIsEmptyWithoutVideos() {
        writeFile("avatar/still.jpg")
        val playlist = AvatarAssets.resolveVideoPlaylist(workspaceDir)
        assertTrue(playlist.files.isEmpty())
        assertTrue(playlist.indexByState.isEmpty())
    }

    @Test
    fun inferRoleMatchesKnownKeywordsCaseInsensitively() {
        assertEquals(AvatarRole.IDLE, AvatarAssets.inferRole("idle.mp4"))
        assertEquals(AvatarRole.IDLE, AvatarAssets.inferRole("avatar_IDLE_v2.MP4"))
        assertEquals(AvatarRole.LISTENING, AvatarAssets.inferRole("my-listening.mp4"))
        assertEquals(AvatarRole.THINKING, AvatarAssets.inferRole("ThinkingLoop.mp4"))
        assertEquals(AvatarRole.SPEAKING, AvatarAssets.inferRole("dir/speaking_01.mp4"))
        assertEquals(AvatarRole.STILL, AvatarAssets.inferRole("avatar_still.png"))
    }

    @Test
    fun inferRoleReturnsNullForUnknownOrAmbiguousNames() {
        assertNull(AvatarAssets.inferRole(null))
        assertNull(AvatarAssets.inferRole(""))
        assertNull(AvatarAssets.inferRole(".mp4"))
        assertNull(AvatarAssets.inferRole("avatar.jpg"))
        assertNull(AvatarAssets.inferRole("IMG_20261209.jpg"))
        assertNull(AvatarAssets.inferRole("idle_speaking.mp4"))
    }

    @Test
    fun resolveExtensionUsesMimeTypeOrFilenameFallback() {
        assertEquals("mp4", AvatarAssets.resolveExtension("video/mp4", "clip"))
        assertEquals("jpg", AvatarAssets.resolveExtension("image/jpeg", "photo"))
        assertEquals("png", AvatarAssets.resolveExtension("image/png", "still"))
        assertEquals("jpg", AvatarAssets.resolveExtension("application/octet-stream", "photo.JPEG"))
        assertEquals("mp4", AvatarAssets.resolveExtension(null, "avatar_idle.mp4"))
        assertEquals("png", AvatarAssets.resolveExtension(null, "still.PNG"))
        assertNull(AvatarAssets.resolveExtension("image/gif", "anim.gif"))
        assertNull(AvatarAssets.resolveExtension("video/webm", "idle.webm"))
        assertNull(AvatarAssets.resolveExtension(null, "noextension"))
    }

    @Test
    fun saveAssetWritesTargetAndReplacesSiblingExtensionForSameRole() {
        val existingIdle = writeFile("avatar/idle.mp4", byteArrayOf(9, 9))
        val oldStill = writeFile("avatar/still.jpg", byteArrayOf(1, 1))
        val payload = byteArrayOf(10, 20, 30, 40)

        val saved = AvatarAssets.saveAsset(
            workspaceDir = workspaceDir,
            role = AvatarRole.STILL,
            extension = "png",
            input = ByteArrayInputStream(payload),
            reportedSize = payload.size.toLong(),
        )

        assertEquals(File(workspaceDir, "avatar/still.png").canonicalPath, saved.canonicalPath)
        assertArrayEquals(payload, saved.readBytes())
        assertFalse(oldStill.exists())
        assertTrue(existingIdle.exists())
    }

    @Test
    fun saveAssetRejectsReportedSizeOverLimit() {
        try {
            AvatarAssets.saveAsset(
                workspaceDir = workspaceDir,
                role = AvatarRole.IDLE,
                extension = "mp4",
                input = ByteArrayInputStream(byteArrayOf(1)),
                reportedSize = AvatarAssets.MAX_ASSET_BYTES + 1L,
            )
            fail("Expected AssetTooLargeException")
        } catch (_: AssetTooLargeException) {
            assertFalse(File(workspaceDir, "avatar/idle.mp4").exists())
        }
    }

    @Test
    fun saveAssetRejectsStreamOverLimitAndCleansUpTempFiles() {
        val limit = 16L
        val oversized = ByteArray(17) { 7 }
        try {
            AvatarAssets.saveAsset(
                workspaceDir = workspaceDir,
                role = AvatarRole.IDLE,
                extension = "mp4",
                input = ByteArrayInputStream(oversized),
                reportedSize = null,
                maxBytes = limit,
            )
            fail("Expected AssetTooLargeException")
        } catch (_: AssetTooLargeException) {
            val avatarDir = File(workspaceDir, "avatar")
            assertFalse(File(avatarDir, "idle.mp4").exists())
            assertTrue(avatarDir.listFiles().orEmpty().isEmpty())
        }
    }

    @Test
    fun saveAssetRejectsEmptyStream() {
        try {
            AvatarAssets.saveAsset(
                workspaceDir = workspaceDir,
                role = AvatarRole.STILL,
                extension = "jpg",
                input = ByteArrayInputStream(ByteArray(0)),
            )
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            assertFalse(File(workspaceDir, "avatar/still.jpg").exists())
        }
    }
}
