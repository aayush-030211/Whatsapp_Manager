package com.synapse.wa.core.resilience

import kotlinx.coroutines.CancellationException

/**
 * Outcome of a transactional operation managed by [RollbackManager].
 */
sealed interface RollbackOutcome<out T> {
    /** Operation committed cleanly without requiring rollback. */
    data class Committed<out T>(
        val value: T,
        val operationName: String,
    ) : RollbackOutcome<T>

    /** Operation failed and state was successfully restored from snapshot. */
    data class RolledBack(
        val operationName: String,
        val cause: Throwable,
    ) : RollbackOutcome<Nothing>

    /** Operation failed AND the rollback restore handler also threw [rollbackError]. */
    data class RollbackFailed(
        val operationName: String,
        val cause: Throwable,
        val rollbackError: Throwable,
    ) : RollbackOutcome<Nothing>
}

/**
 * Transactional snapshot/restore coordinator that provides automated rollback for
 * configuration changes, rule updates, and backup operations.
 */
class RollbackManager(
    private val onEvent: ((operationName: String, outcome: String, detail: String?) -> Unit)? = null,
) {
    /**
     * Captures a pre-change snapshot via [captureSnapshot], executes [action], and automatically
     * invokes [restoreSnapshot] if [action] throws a non-cancellation exception.
     */
    @Suppress("TooGenericExceptionCaught")
    suspend fun <S, T> runWithRollback(
        operationName: String,
        captureSnapshot: suspend () -> S,
        restoreSnapshot: suspend (S) -> Unit,
        onCommit: (suspend (S, T) -> Unit)? = null,
        action: suspend (S) -> T,
    ): RollbackOutcome<T> {
        require(operationName.isNotBlank()) { "operationName must not be blank" }

        val snapshot = captureSnapshot()
        return try {
            val result = action(snapshot)
            onCommit?.invoke(snapshot, result)
            onEvent?.invoke(operationName, "COMMITTED", null)
            RollbackOutcome.Committed(value = result, operationName = operationName)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (cause: Throwable) {
            try {
                restoreSnapshot(snapshot)
                onEvent?.invoke(operationName, "ROLLED_BACK", cause::class.java.simpleName)
                RollbackOutcome.RolledBack(operationName = operationName, cause = cause)
            } catch (rollbackError: Throwable) {
                onEvent?.invoke(
                    operationName,
                    "ROLLBACK_FAILED",
                    "${cause::class.java.simpleName}/${rollbackError::class.java.simpleName}",
                )
                RollbackOutcome.RollbackFailed(
                    operationName = operationName,
                    cause = cause,
                    rollbackError = rollbackError,
                )
            }
        }
    }
}
