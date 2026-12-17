package com.synapse.wa.data.db

/** Media classifications tracked across WhatsApp folders. */
enum class MediaType {
    IMAGE,
    VIDEO,
    DOCUMENT,
    AUDIO,
    VOICE_NOTE,
    GIF,
}

/** Attribution outcome for a sorted media artifact. */
enum class AttributionStatus {
    AUTO_ATTRIBUTED,
    MANUAL_ASSIGNED,
    UNSORTED,
}

/** SHA-256 verification status of a sorted file copy/move. */
enum class VerifyStatus {
    PENDING,
    VERIFIED,
    FAILED,
}

/** Lifecycle states for items in `junk_queue`. */
enum class JunkStatus {
    PENDING,
    SELECTED,
    DELETED,
    FAILED,
    SKIPPED,
}

/** Origin that placed an item into `junk_queue`. */
enum class TriggerSource {
    SPAM_CLASSIFIER,
    TTL_PROMO,
    TTL_INACTIVE_DM,
}

/** Category targeted by a TTL retention rule. */
enum class TtlTargetType {
    PROMO_FLAGGED,
    INACTIVE_DM,
}

/** Terminal and running states for a cleanup audit run. */
enum class CleanupRunStatus {
    RUNNING,
    COMPLETED,
    ABORTED_USER,
    ABORTED_UNEXPECTED_SCREEN,
    ABORTED_SYSTEM_INTERRUPT,
    FAILED,
}

/** Per-chat outcome within a cleanup run. */
enum class CleanupItemOutcome {
    PENDING,
    DELETED,
    DRY_RUN_VERIFIED,
    FAILED,
    SKIPPED,
    ABORTED,
}

/** Accessibility selector tier that succeeded during UI automation. */
enum class SelectorTier {
    VIEW_ID,
    LOCALIZED_TEXT,
    STRUCTURAL,
    NONE,
}
