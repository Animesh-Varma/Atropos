package dev.animeshvarma.atropos.camera

import android.Manifest
import android.media.MediaMetadataRetriever
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.animeshvarma.atropos.util.ChunkMerge
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * D10 / verdict-3: exercise the real recorder seam. Records two or more chunks,
 * reconnects (rebind) once, and asserts the production offset map is populated
 * and survives, so the plan can be shorter than the naive sum.
 */
@RunWith(AndroidJUnit4::class)
class SaveAllRecorderWiringTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private class TestOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
        fun resume() {
            registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }
    }

    private fun durationMs(file: File): Long? = try {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        } finally {
            retriever.release()
        }
    } catch (e: Exception) {
        null
    }

    @Test
    fun recorderWritesCaptureOffsetsAcrossReconnect() {
        // Instrumentation runs in the test APK's UID; grant it camera/audio for the recorder.
        val testPackage = instrumentation.context.packageName
        listOf(testPackage, context.packageName).forEach { pkg ->
            runCatching { instrumentation.uiAutomation.grantRuntimePermission(pkg, Manifest.permission.CAMERA) }
            runCatching { instrumentation.uiAutomation.grantRuntimePermission(pkg, Manifest.permission.RECORD_AUDIO) }
        }

        val manager = VideoBufferManager(context)
        manager.chunkDurationMs = 1_200L
        val owner = TestOwner()
        var provider: ProcessCameraProvider? = null

        instrumentation.runOnMainSync {
            owner.resume()
            provider = ProcessCameraProvider.getInstance(context).get()
            provider!!.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, manager.videoCapture)
        }

        try {
            manager.startRollingBuffer()
            Thread.sleep(3_500) // at least two chunks

            // Reconnect: stop, rebuild the recorder, rebind, and keep recording.
            manager.stopRecording()
            instrumentation.runOnMainSync {
                manager.updateHardwareConfig("HD", false)
                provider!!.unbindAll()
                provider!!.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, manager.videoCapture)
            }
            manager.startRollingBuffer()
            Thread.sleep(3_500)
            manager.stopRecording()
            Thread.sleep(1_500) // let the last chunk finalize

            val offsets = manager.chunkStartOffsetsMs()
            val files = manager.getBufferedFiles()
            assertTrue("no capture offsets recorded (offsets=$offsets)", offsets.size >= 2)
            assertTrue("fewer than two chunks (${files.size})", files.size >= 2)
            assertTrue("offsets missing for buffered files", files.all { offsets.containsKey(it.name) })

            val chunks = files.mapNotNull { file ->
                durationMs(file)?.takeIf { it > 0 }?.let {
                    ChunkMerge.Chunk(file, it, offsets[file.name])
                }
            }
            val plan = ChunkMerge.planFull(chunks)
            checkNotNull(plan) { "plan could not be built from real chunks" }
            val naive = chunks.sumOf { it.durationMs }

            println(
                "RECORDER_WIRING chunks=${chunks.size} offsets=$offsets " +
                    "plan=${plan.totalDurationMs} naive=$naive overlap=${plan.overlapRemovedMs}"
            )
            // Production offsets reached the plan and survive the reconnect.
            assertTrue("offsets not attached to chunks", chunks.all { it.startWallMs != null })
            assertTrue("plan ${plan.totalDurationMs} > naive $naive", plan.totalDurationMs <= naive)
            // If the recorder re-delivered frames at the reconnect, the plan must be shorter.
            if (plan.overlapRemovedMs > 0L) {
                assertTrue(
                    "overlap ${plan.overlapRemovedMs}ms not removed from plan",
                    plan.totalDurationMs < naive
                )
            }
        } finally {
            manager.stopRecording()
            instrumentation.runOnMainSync { provider?.unbindAll() }
        }
    }
}
