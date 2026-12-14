package dev.animeshvarma.atropos.camera

import dev.animeshvarma.atropos.model.AppMode

/** Result of a bounded bind-with-fallback attempt (DECISIONS.md D3/D7). */
internal data class BindOutcome(
    val boundCombination: CameraCombination?,
    val rejected: Set<CameraCombination>,
    val attempts: Int
)

/**
 * Bounded bind-with-fallback: try the closest supported tuple to [requested];
 * on failure record the tuple as rejected and try the last known-good combo,
 * then the next coerced tuple, up to [maxAttempts]. Pure and testable.
 */
internal object CameraBinding {
    const val MAX_BIND_ATTEMPTS: Int = 3

    fun bindWithFallback(
        requested: CameraCombination,
        capabilities: CameraCapabilities,
        rejected: Set<CameraCombination>,
        lastKnownGood: CameraCombination?,
        maxAttempts: Int = MAX_BIND_ATTEMPTS,
        attempt: (CameraCombination) -> Boolean
    ): BindOutcome {
        var localRejected = rejected
        var candidate = capabilities.coerceCombination(requested, localRejected)
        var attempts = 0
        var bound: CameraCombination? = null

        while (candidate != null && bound == null && attempts < maxAttempts) {
            attempts++
            val binding = candidate
            if (attempt(binding)) {
                bound = binding
                break
            }
            localRejected = localRejected + binding
            val lastGood = lastKnownGood?.takeIf {
                it != binding && it !in localRejected &&
                    capabilities.isCombinationSupported(it.quality, it.fps, it.hdr)
            }
            candidate = lastGood
                ?: capabilities.coerceCombination(requested, localRejected)
                ?: capabilities.coerceCombination(binding.copy(fps = null), localRejected)
        }

        return BindOutcome(bound, localRejected, attempts)
    }
}

/**
 * Action for a failed `setCaptureRequestOptions(...).await()`. The tuple is
 * rejected for the session, readiness is cleared (no zombie state), and a
 * rebind to the last known-good combo is requested while keeping the preview
 * alive (no unbind-to-blank). Pure and testable.
 */
internal data class PreferenceFailure(
    val rejectedCombination: CameraCombination,
    val ready: Boolean = false,
    val shouldRebind: Boolean = true
)

internal fun preferenceFailure(combination: CameraCombination): PreferenceFailure =
    PreferenceFailure(combination)

/** Tuples that were newly rejected by a bind pass (to persist for the session, D3/D7). */
internal fun newlyRejected(before: Set<CameraCombination>, outcome: BindOutcome): Set<CameraCombination> =
    outcome.rejected - before

/**
 * Whether a pending preference-failure rebind should run now. Only in IDLE, so
 * a failure while recording survives the mode change and is consumed on stop.
 */
internal fun shouldRebindNow(mode: AppMode, hasPendingRebind: Boolean): Boolean =
    hasPendingRebind && mode == AppMode.IDLE
