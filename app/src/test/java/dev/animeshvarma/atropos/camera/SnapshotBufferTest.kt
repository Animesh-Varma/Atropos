package dev.animeshvarma.atropos.camera

import android.content.Context
import android.content.ContextWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File

/**
 * Snapshot / Save All must only ever see finalized chunks. During recording the
 * buffer directory also holds the chunk still being written (and, once the
 * start-normalization lands, its `_norm.mp4` temp); both lack a moov atom and
 * must not reach the merger.
 */
@RunWith(org.robolectric.RobolectricTestRunner::class)
@Config(sdk = [33])
class SnapshotBufferTest {

    @get:Rule
    val temp = TemporaryFolder()

    private class FakeContext(private val cache: File) :
        ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getCacheDir(): File = cache
    }

    private fun newManager(): VideoBufferManager {
        Shadows.shadowOf(RuntimeEnvironment.getApplication())
            .grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        val cacheDir = File(temp.root, "cache").apply { mkdirs() }
        return VideoBufferManager(FakeContext(cacheDir))
    }

    private fun bufferDir(): File = File(temp.root, "cache/atropos_buffer").apply { mkdirs() }

    @Test
    fun `unfinished chunk and normalization temp are excluded from the merge list`() {
        val manager = newManager()
        val dir = bufferDir()

        val active = File(dir, "chunk_active.mp4").apply { writeBytes(ByteArray(32)) }
        val normalizeTemp = File(dir, "chunk_old_norm.mp4").apply { writeBytes(ByteArray(32)) }
        val finalized = File(dir, "chunk_final.mp4").apply { writeBytes(ByteArray(32)) }

        manager.manageQueue(finalized)

        assertEquals(listOf(finalized), manager.getBufferedFiles())
        assertTrue("active chunk must not be mergeable", manager.getBufferedFiles().none { it == active })
        assertTrue("normalization temp must not be mergeable", manager.getBufferedFiles().none { it == normalizeTemp })
    }

    @Test
    fun `queued chunk missing from disk is skipped`() {
        val manager = newManager()
        val missing = File(bufferDir(), "chunk_gone.mp4")
        manager.manageQueue(missing)

        assertTrue(manager.getBufferedFiles().isEmpty())
    }

    @Test
    fun `save all says the chunk is still finalizing instead of rejecting it`() {
        val manager = newManager()
        File(bufferDir(), "chunk_active.mp4").writeBytes(ByteArray(32))

        var error: Exception? = null
        manager.exportBufferToGallery(
            onComplete = { error = Exception("unexpected success") },
            onError = { error = it }
        )

        assertTrue("got: ${error?.message}", error?.message?.contains("still being finalized") == true)
    }

    @Test
    fun `save all on an empty buffer keeps the no buffer message`() {
        val manager = newManager()

        var error: Exception? = null
        manager.exportBufferToGallery(
            onComplete = { error = Exception("unexpected success") },
            onError = { error = it }
        )

        assertTrue("got: ${error?.message}", error?.message?.contains("No buffered video") == true)
    }
}
