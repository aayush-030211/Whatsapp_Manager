package com.synapse.wa.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface RulesDao {
    @Query("SELECT * FROM spam_rules ORDER BY is_built_in DESC, weight DESC, name ASC")
    fun observeSpamRules(): Flow<List<SpamRuleEntity>>

    @Query("SELECT * FROM spam_rules WHERE is_enabled = 1")
    suspend fun getEnabledSpamRules(): List<SpamRuleEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSpamRule(rule: SpamRuleEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMissingSpamRules(rules: List<SpamRuleEntity>)

    @Query("UPDATE spam_rules SET is_enabled = :enabled, updated_at_ms = :nowMs WHERE rule_id = :ruleId")
    suspend fun setSpamRuleEnabled(
        ruleId: String,
        enabled: Boolean,
        nowMs: Long,
    )

    @Query("UPDATE spam_rules SET match_count = match_count + 1, updated_at_ms = :nowMs WHERE rule_id = :ruleId")
    suspend fun incrementSpamRuleMatch(
        ruleId: String,
        nowMs: Long,
    )

    @Query("DELETE FROM spam_rules WHERE rule_id = :ruleId AND is_built_in = 0")
    suspend fun deleteCustomSpamRule(ruleId: String)

    @Query("SELECT * FROM ttl_rules ORDER BY target_type ASC, retention_days ASC")
    fun observeTtlRules(): Flow<List<TtlRuleEntity>>

    @Query("SELECT * FROM ttl_rules WHERE is_enabled = 1")
    suspend fun getEnabledTtlRules(): List<TtlRuleEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTtlRule(rule: TtlRuleEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMissingTtlRules(rules: List<TtlRuleEntity>)

    @Query(
        """
        UPDATE ttl_rules
        SET retention_days = :days, is_enabled = :enabled, updated_at_ms = :nowMs
        WHERE rule_id = :ruleId
        """,
    )
    suspend fun updateTtlRule(
        ruleId: String,
        days: Int,
        enabled: Boolean,
        nowMs: Long,
    )
}
