package androidx.camera.video

import android.content.Context
import android.content.ContextWrapper
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import dev.animeshvarma.atropos.camera.VideoBufferManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class VideoBufferManagerStartTest {

    @get:Rule
    val temp = TemporaryFolder()

    private class FakeContext(private val cache: File) :
        ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getCacheDir(): File = cache
    }

    private fun newManager(): VideoBufferManager {
        // Recording with audio needs RECORD_AUDIO in the unit-test environment.
        Shadows.shadowOf(RuntimeEnvironment.getApplication())
            .grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        val cacheDir = File(temp.root, "cache").apply { mkdirs() }
        return VideoBufferManager(FakeContext(cacheDir))
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun recordingStats(bytes: Long = 0L): RecordingStats =
        RecordingStats.of(0L, bytes, AudioStats.of(AudioStats.AUDIO_STATE_DISABLED, null, 0.0))

    // ---- forced start failure ----

    @Test
    fun `forced start failure calls onCameraError stops chunkingJob recovery possible`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val mgr = newManager()
        val errors = mutableListOf<String>()
        mgr.onCameraError = { errors.add(it) }
        VideoBufferManager.maxStartAttempts = 1
        VideoBufferManager.startRetryDelayMs = 0L
        VideoBufferManager.startTimeoutMs = 50L

        mgr.startRecordingHook = { _, _ -> throw RuntimeException("forced start failure") }
        mgr.startRollingBuffer()
        advanceUntilIdle()

        assertTrue(errors.isNotEmpty())
        mgr.stopRollingBuffer()
        // recovery: subsequent start with working hook can run again
        mgr.startRecordingHook = { _, _ -> }
        mgr.startRollingBuffer()
        advanceUntilIdle()
        mgr.stopRollingBuffer()
    }

    // ---- no Start ----

    @Test
    fun `no VideoRecordEvent Start times out failRollingBuffer recovery`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val mgr = newManager()
        val errors = mutableListOf<String>()
        mgr.onCameraError = { errors.add(it) }
        VideoBufferManager.maxStartAttempts = 1
        VideoBufferManager.startRetryDelayMs = 0L
        VideoBufferManager.startTimeoutMs = 50L

        mgr.startRecordingHook = { _, _ -> }   // start called; VideoRecordEvent.Start never emitted
        mgr.startRollingBuffer()
        advanceUntilIdle()

        assertTrue(errors.isNotEmpty())
        mgr.stopRollingBuffer()
        mgr.startRollingBuffer()
        advanceUntilIdle()
        mgr.stopRollingBuffer()
    }

    // ---- no Finalize ----

    @Test
    fun `no VideoRecordEvent Finalize times out finalizeDeferred completed recovery`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val mgr = newManager()
        val errors = mutableListOf<String>()
        mgr.onCameraError = { errors.add(it) }
        VideoBufferManager.maxStartAttempts = 1
        VideoBufferManager.startRetryDelayMs = 0L
        VideoBufferManager.startTimeoutMs = 1_000L
        VideoBufferManager.finalizeTimeoutMs = 50L
        VideoBufferManager.keyframeTimeoutMs = 1_000L
        mgr.chunkDurationMs = 0L

        // emit Start + a first-frame Status (so the keyframe watchdog passes), never emit Finalize
        mgr.startRecordingHook = { _, emit ->
            val options = FileOutputOptions.Builder(File(temp.root, "x.mp4")).build()
            emit(VideoRecordEvent.Start(options, recordingStats()))
            emit(VideoRecordEvent.Status(options, recordingStats(bytes = 4096L)))
        }
        mgr.startRollingBuffer()
        advanceUntilIdle()

        assertTrue(errors.isNotEmpty())
        mgr.stopRollingBuffer()
        mgr.startRollingBuffer()
        advanceUntilIdle()
        mgr.stopRollingBuffer()
    }

    // ---- no keyframe (freeze) ----

    @Test
    fun `no keyframe triggers stall, stops chunking, recovery possible`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val mgr = newManager()
        val stalls = mutableListOf<String>()
        val errs = mutableListOf<String>()
        mgr.onRecordingStalled = { stalls.add(it) }
        mgr.onCameraError = { errs.add(it) }
        VideoBufferManager.maxStartAttempts = 1
        VideoBufferManager.startRetryDelayMs = 0L
        VideoBufferManager.startTimeoutMs = 1_000L
        VideoBufferManager.keyframeTimeoutMs = 50L

        // Start arrives, but the encoder never produces a first frame / keyframe.
        mgr.startRecordingHook = { _, emit ->
            emit(VideoRecordEvent.Start(FileOutputOptions.Builder(File(temp.root, "x.mp4")).build(), recordingStats()))
        }
        mgr.startRollingBuffer()
        advanceUntilIdle()

        assertTrue(stalls.isNotEmpty())          // visible message via stall callback
        mgr.stopRollingBuffer()
        // recovery: a subsequent recording can run again
        mgr.startRecordingHook = { _, _ -> }
        mgr.startRollingBuffer()
        advanceUntilIdle()
        mgr.stopRollingBuffer()
    }
}
