package com.gamepilot

/**
 * Undo log for a learning restore spanning two SQLite files and preferences.
 * The durable copy is validated before any mutation. A missing commit point
 * means recovery must replay the old image, even after a second interruption.
 */
internal class RestoreTransaction<T>(
    private val remember: () -> Unit,
    private val previous: () -> T?,
    private val apply: (T) -> Unit,
    private val clear: () -> Unit
) {
    fun recover(): Boolean {
        val image=previous() ?: return false
        apply(image)
        clear()
        return true
    }

    fun replace(next: T) {
        check(previous()==null) { "Interrupted restore needs recovery" }
        remember()
        checkNotNull(previous()) { "Could not verify recovery copy" }
        try {
            apply(next)
            clear()
        } catch (problem: Exception) {
            try { recover() } catch (failure: Exception) {
                problem.addSuppressed(failure)
                throw IllegalStateException("Data recovery pending. Automation remains paused.",problem)
            }
            throw problem
        }
    }
}
