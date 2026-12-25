package com.synapse.wa.data.db

/**
 * Safe LIMIT/OFFSET pagination request. Clamps [limit] to `[1, MAX_PAGE_SIZE]`
 * and [offset] to `>= 0` so callers can never trigger unbounded full-table loads.
 */
data class PageRequest(
    val limit: Int = DEFAULT_PAGE_SIZE,
    val offset: Int = 0,
) {
    val safeLimit: Int = limit.coerceIn(1, MAX_PAGE_SIZE)
    val safeOffset: Int = offset.coerceAtLeast(0)

    companion object {
        const val DEFAULT_PAGE_SIZE = 50
        const val MAX_PAGE_SIZE = 200
    }
}

/** Result envelope returned by LIMIT/OFFSET paginated queries. */
data class PageResult<out T>(
    val items: List<T>,
    val offset: Int,
    val limit: Int,
    val totalCount: Int,
    val hasMore: Boolean,
)

/**
 * Keyset/cursor pagination request ordered by descending timestamp (`< cursorMs`).
 * When [cursorMs] is `null`, the newest page is returned.
 */
data class CursorPageRequest(
    val cursorMs: Long? = null,
    val limit: Int = PageRequest.DEFAULT_PAGE_SIZE,
) {
    val safeLimit: Int = limit.coerceIn(1, PageRequest.MAX_PAGE_SIZE)
}

/** Result envelope returned by cursor/keyset paginated queries. */
data class CursorPageResult<out T>(
    val items: List<T>,
    val nextCursorMs: Long?,
    val hasMore: Boolean,
)
