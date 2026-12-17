package com.synapse.wa.data.db

import androidx.room.TypeConverter

/** Room type converters for domain enums. */
class SynapseTypeConverters {
    @TypeConverter
    fun fromMediaType(value: MediaType): String = value.name

    @TypeConverter
    fun toMediaType(value: String): MediaType = MediaType.valueOf(value)

    @TypeConverter
    fun fromAttributionStatus(value: AttributionStatus): String = value.name

    @TypeConverter
    fun toAttributionStatus(value: String): AttributionStatus = AttributionStatus.valueOf(value)

    @TypeConverter
    fun fromVerifyStatus(value: VerifyStatus): String = value.name

    @TypeConverter
    fun toVerifyStatus(value: String): VerifyStatus = VerifyStatus.valueOf(value)

    @TypeConverter
    fun fromJunkStatus(value: JunkStatus): String = value.name

    @TypeConverter
    fun toJunkStatus(value: String): JunkStatus = JunkStatus.valueOf(value)

    @TypeConverter
    fun fromTriggerSource(value: TriggerSource): String = value.name

    @TypeConverter
    fun toTriggerSource(value: String): TriggerSource = TriggerSource.valueOf(value)

    @TypeConverter
    fun fromTtlTargetType(value: TtlTargetType): String = value.name

    @TypeConverter
    fun toTtlTargetType(value: String): TtlTargetType = TtlTargetType.valueOf(value)

    @TypeConverter
    fun fromCleanupRunStatus(value: CleanupRunStatus): String = value.name

    @TypeConverter
    fun toCleanupRunStatus(value: String): CleanupRunStatus = CleanupRunStatus.valueOf(value)

    @TypeConverter
    fun fromCleanupItemOutcome(value: CleanupItemOutcome): String = value.name

    @TypeConverter
    fun toCleanupItemOutcome(value: String): CleanupItemOutcome = CleanupItemOutcome.valueOf(value)

    @TypeConverter
    fun fromSelectorTier(value: SelectorTier): String = value.name

    @TypeConverter
    fun toSelectorTier(value: String): SelectorTier = SelectorTier.valueOf(value)
}
