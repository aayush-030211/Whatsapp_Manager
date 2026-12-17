package com.synapse.wa.styletwin.data.db

import androidx.room.TypeConverter

/** Per-contact Style Twin autonomy level (fail-closed default: [OFF]). */
enum class ConsentLevel(val rank: Int) {
    OFF(0),
    LEARN_ONLY(1),
    SUGGEST(2),
    APPROVE(3),
    AUTO(4),
    ;

    fun isAtLeast(other: ConsentLevel): Boolean = rank >= other.rank
}

/** Chat thread structural scope enforcing Group max cap of [ConsentLevel.SUGGEST]. */
enum class ChatScope {
    ONE_TO_ONE,
    GROUP,
}

/** Social cluster bucket used for tone adaptation and safe non-sensitive exemplar fallback. */
enum class ClusterTag {
    FAMILY,
    FRIENDS,
    WORK,
    CASUAL,
    GLOBAL,
}

/** Origin of a learned training sample. */
enum class SampleSource {
    CHAT_EXPORT,
    ACCESSIBILITY_CAPTURE,
    MANUAL_PASTE,
    DRAFT_FEEDBACK,
    NOTIFICATION_INBOUND,
}

/** Direction of a message inside an exchange pair or sample stream. */
enum class MessageDirection {
    INBOUND,
    OUTBOUND,
}

/** Model provider backend that synthesized a draft candidate. */
enum class ModelRuntimeType {
    RETRIEVAL_ONLY,
    LITERT_LM,
    CLOUD_BYO,
}

/** Lifecycle verdict for a generated draft. */
enum class DraftOutcome {
    GENERATED,
    ACCEPTED,
    EDITED,
    REJECTED,
    BLOCKED,
    EXPIRED,
}

/** Delivery transport used or attempted when dispatching an approved/auto reply. */
enum class DeliveryChannel {
    REMOTE_INPUT,
    ACCESSIBILITY_DRAFT,
    NONE,
}

/** Delivery execution status persisted in `style_reply_audits`. */
enum class DeliveryStatus {
    SENT,
    DRAFTED,
    ESCALATED_SUGGEST,
    ABORTED_PAUSED,
    DEFERRED_NO_REMOTE_INPUT,
    FAILED_EXPIRED,
}

/** Deterministic [com.synapse.wa.styletwin.domain.safety.StyleSafetyGate] rejection categories. */
enum class SafetyBlockReason {
    NONE,
    MONEY_PAYMENT,
    OTP_OR_CODE,
    EXTERNAL_URL_OR_DOMAIN,
    ATTACHMENT_OR_FORWARD,
    PERSONAL_IDENTIFIER,
    HEALTH_OR_CRISIS,
    LEGAL_OR_CONTRACT,
    CONFLICT_OR_PROFANITY,
    SCHEDULING_COMMITMENT,
    UNKNOWN_SENDER,
    LOW_FIDELITY_OR_CONFIDENCE,
    PROMPT_INJECTION_MIRROR,
    INTERNAL_GATE_ERROR,
}

/** Room TypeConverters for Style Twin enums. */
class StyleTwinTypeConverters {
    @TypeConverter
    fun fromConsentLevel(value: ConsentLevel): String = value.name

    @TypeConverter
    fun toConsentLevel(value: String): ConsentLevel = ConsentLevel.valueOf(value)

    @TypeConverter
    fun fromChatScope(value: ChatScope): String = value.name

    @TypeConverter
    fun toChatScope(value: String): ChatScope = ChatScope.valueOf(value)

    @TypeConverter
    fun fromClusterTag(value: ClusterTag): String = value.name

    @TypeConverter
    fun toClusterTag(value: String): ClusterTag = ClusterTag.valueOf(value)

    @TypeConverter
    fun fromSampleSource(value: SampleSource): String = value.name

    @TypeConverter
    fun toSampleSource(value: String): SampleSource = SampleSource.valueOf(value)

    @TypeConverter
    fun fromMessageDirection(value: MessageDirection): String = value.name

    @TypeConverter
    fun toMessageDirection(value: String): MessageDirection = MessageDirection.valueOf(value)

    @TypeConverter
    fun fromModelRuntimeType(value: ModelRuntimeType): String = value.name

    @TypeConverter
    fun toModelRuntimeType(value: String): ModelRuntimeType = ModelRuntimeType.valueOf(value)

    @TypeConverter
    fun fromDraftOutcome(value: DraftOutcome): String = value.name

    @TypeConverter
    fun toDraftOutcome(value: String): DraftOutcome = DraftOutcome.valueOf(value)

    @TypeConverter
    fun fromDeliveryChannel(value: DeliveryChannel): String = value.name

    @TypeConverter
    fun toDeliveryChannel(value: String): DeliveryChannel = DeliveryChannel.valueOf(value)

    @TypeConverter
    fun fromDeliveryStatus(value: DeliveryStatus): String = value.name

    @TypeConverter
    fun toDeliveryStatus(value: String): DeliveryStatus = DeliveryStatus.valueOf(value)

    @TypeConverter
    fun fromSafetyBlockReason(value: SafetyBlockReason?): String? = value?.name

    @TypeConverter
    fun toSafetyBlockReason(value: String?): SafetyBlockReason? = value?.let { SafetyBlockReason.valueOf(it) }
}
