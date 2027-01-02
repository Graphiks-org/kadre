package org.graphiks.kadre.wayland

/**
 * Runs the owner-supplied destruction steps of one Wayland window in list order, attempting
 * every step even after a failure. The owner supplies the steps in the mandated destruction
 * order: listeners, decoration, toplevel, xdg-surface, surface.
 *
 * The first failure is thrown and later failures are attached to it as suppressed. Only
 * observable Kotlin failures are reported: kffi managed `close()` methods can mask native
 * destruction errors, so this is not complete native error reporting.
 */
internal class WaylandWindowCleanup(private val steps: List<() -> Unit>) {
    fun destroy() {
        val failures = mutableListOf<Throwable>()
        for (step in steps) {
            try { step() } catch (failure: Throwable) { failures += failure }
        }
        throwCombinedFailures(failures)
    }
}

/**
 * Throws the first failure with every later failure attached as suppressed, and returns
 * silently when there is nothing to report. A failure is never suppressed on itself.
 */
internal fun throwCombinedFailures(failures: List<Throwable>) {
    if (failures.isEmpty()) return
    val primary = failures.first()
    failures.drop(1).forEach { failure ->
        if (failure !== primary) primary.addSuppressed(failure)
    }
    throw primary
}

/**
 * Folds a cleanup failure into an in-flight primary failure: returns `cleanup` when there is
 * no primary yet, otherwise attaches `cleanup` as suppressed on `primary` and returns
 * `primary`. A failure is never suppressed on itself.
 */
internal fun accumulateFailure(primary: Throwable?, cleanup: Throwable): Throwable {
    if (primary == null) return cleanup
    if (primary !== cleanup) primary.addSuppressed(cleanup)
    return primary
}
