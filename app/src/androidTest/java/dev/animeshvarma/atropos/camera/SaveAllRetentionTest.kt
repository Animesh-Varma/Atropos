package dev.animeshvarma.atropos.camera

import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.animeshvarma.atropos.util.VideoExporter
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Real-seam retention: start a Save All, clear the buffer while it runs, force
 * the export to stall, and assert the sources survive and recording can resume.
 */
@RunWith(AndroidJUnit4::class)
class SaveAllRetentionTest {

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

    @Test
    fun clearBufferDuringFailedExportKeepsSourcesAndRecordingResumes() {
        val testPackage = instrumentation.context.packageName
        listOf(testPackage, context.packageName).forEach { pkg ->
            runCatching { instrumentation.uiAutomation.grantRuntimePermission(pkg, android.Manifest.permission.CAMERA) }
            runCatching { instrumentation.uiAutomation.grantRuntimePermission(pkg, android.Manifest.permission.RECORD_AUDIO) }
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

        val oldStall = VideoExporter.stallExportForTest
        val oldStallMs = VideoExporter.exportStallTimeoutMs
        val oldAbsoluteMs = VideoExporter.exportAbsoluteTimeoutMs
        val oldPollMs = VideoExporter.exportWatchdogPollMs

        try {
            manager.startRollingBuffer()
            Thread.sleep(3_500)
            manager.stopRecording()
            Thread.sleep(1_500)

            val sources = manager.getBufferedFiles()
            assertTrue("need at least two chunks, got ${sources.size}", sources.size >= 2)
            val offsetsBefore = manager.chunkStartOffsetsMs().keys

            VideoExporter.stallExportForTest = true
            VideoExporter.exportStallTimeoutMs = 500L
            VideoExporter.exportAbsoluteTimeoutMs = 3_000L
            VideoExporter.exportWatchdogPollMs = 100L

            val latch = CountDownLatch(1)
            var error: Exception? = null
            manager.exportBufferToGallery(
                onComplete = { latch.countDown() },
                onError = { e -> error = e; latch.countDown() }
            )
            // Clear while the export is in flight: this must not consume the sources.
            manager.clearBuffer()

            assertTrue("stalled export did not report", latch.await(15, TimeUnit.SECONDS))
            assertNotNull("expected a visible export error", error)
            assertTrue(
                "sources were consumed during export",
                sources.all { it.exists() }
            )

            // No partial output left behind.
            val exports = File(context.cacheDir, "exports")
            val partials = exports.listFiles()?.filter { it.extension == "mp4" }.orEmpty()
            assertTrue("partial export left behind: $partials", partials.isEmpty())

            // Recovery: recording can start again on the same bound camera.
            VideoExporter.stallExportForTest = false
            Thread.sleep(1_000)
            // A fresh capture session after the failed export, as the app would need on resume.
            instrumentation.runOnMainSync {
                provider!!.unbindAll()
                provider!!.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, manager.videoCapture)
            }
            manager.startRollingBuffer()
            Thread.sleep(6_000)
            manager.stopRecording()
            Thread.sleep(1_500)
            // Chunks are evicted at maxChunks, so compare identities rather than count.
            assertTrue(
                "recording did not resume (offsets unchanged: $offsetsBefore)",
                manager.chunkStartOffsetsMs().keys != offsetsBefore
            )
        } finally {
            VideoExporter.stallExportForTest = oldStall
            VideoExporter.exportStallTimeoutMs = oldStallMs
            VideoExporter.exportAbsoluteTimeoutMs = oldAbsoluteMs
            VideoExporter.exportWatchdogPollMs = oldPollMs
            manager.stopRecording()
            instrumentation.runOnMainSync { provider?.unbindAll() }
        }
    }
}
