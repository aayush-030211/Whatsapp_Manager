package com.synapse.wa.core.result

/**
 * Typed domain outcome wrapper replacing unchecked exceptions across layers.
 */
sealed interface AppResult<out T> {
    /** Successful operation wrapping [value]. */
    data class Success<out T>(val value: T) : AppResult<T>

    /** Failed operation wrapping structured [error]. */
    data class Failure(val error: AppError) : AppResult<Nothing>
}

/**
 * Structured domain and system errors surfaced safely without leaking PII.
 */
sealed class AppError(val code: String, val message: String, val cause: Throwable? = null) {
    /** Requested permission or system service binding is missing. */
    class PermissionDenied(message: String) : AppError("PERMISSION_DENIED", message)

    /** Storage read/write/verification or SAF I/O failure. */
    class StorageIo(message: String, cause: Throwable? = null) : AppError("STORAGE_IO", message, cause)

    /** Path traversal or invalid path normalization detected. */
    class UnsafePath(message: String) : AppError("UNSAFE_PATH", message)

    /** Missing, expired, spent, or invalid UI confirm token. */
    class SafetyGateRejected(message: String) : AppError("SAFETY_GATE_REJECTED", message)

    /** WhatsApp UI accessibility driver error or unexpected state. */
    class AutomationAborted(code: String, message: String) : AppError(code, message)

    /** Database or rule evaluation failure. */
    class DataConflict(message: String, cause: Throwable? = null) : AppError("DATA_CONFLICT", message, cause)
}

/** Maps a successful [AppResult] value while preserving [AppResult.Failure]. */
inline fun <T, R> AppResult<T>.map(transform: (T) -> R): AppResult<R> =
    when (this) {
        is AppResult.Success -> AppResult.Success(transform(value))
        is AppResult.Failure -> this
    }

/** Returns encapsulated value or null on failure. */
fun <T> AppResult<T>.getOrNull(): T? = (this as? AppResult.Success)?.value
