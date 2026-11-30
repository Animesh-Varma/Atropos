package dev.animeshvarma.atropos.util

internal enum class ExportTimeoutReason {
    /** No output growth for the stall window. */
    STALL,

    /** The absolute backstop for a zombie export. */
    ABSOLUTE_CEILING
}

/**
 * Progress-based export watchdog. Cancels only when the output file stops
 * growing for [stallTimeoutMs], with a much higher [absoluteTimeoutMs] backstop.
 * The two outcomes are distinct so the user is told which one happened.
 * Pure so the timing rules are unit-testable without a Transformer.
 */
internal class ExportProgressTracker(
    private val stallTimeoutMs: Long,
    private val absoluteTimeoutMs: Long
) {
    private var startedMs: Long = -1L
    private var lastSizeBytes: Long = -1L
    private var lastGrowthMs: Long = -1L

    fun start(nowMs: Long) {
        startedMs = nowMs
        lastSizeBytes = -1L
        lastGrowthMs = nowMs
    }

    /** Returns the reason to cancel, or null to keep going. */
    fun onSample(nowMs: Long, sizeBytes: Long): ExportTimeoutReason? {
        if (startedMs < 0L) start(nowMs)
        if (sizeBytes > lastSizeBytes) {
            lastSizeBytes = sizeBytes
            lastGrowthMs = nowMs
        }
        if (nowMs - lastGrowthMs >= stallTimeoutMs) return ExportTimeoutReason.STALL
        if (nowMs - startedMs >= absoluteTimeoutMs) return ExportTimeoutReason.ABSOLUTE_CEILING
        return null
    }

    fun stalledForMs(nowMs: Long): Long = nowMs - lastGrowthMs
}
