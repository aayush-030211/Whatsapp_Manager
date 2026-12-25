package com.synapse.wa.brain

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class BrainPlannerTest {
    private val planner = BrainPlanner()

    @Test
    fun `parses quoted chat deletions and appends dock handoff`() {
        val plan = planner.buildPlan("Delete chats \"Promo Bot\", \"Old Group\"")!!
        assertThat(plan.highestRisk).isEqualTo(BrainRiskLevel.DESTRUCTIVE)
        assertThat(plan.requiresDockHold).isTrue()
        val queueAction = plan.actions.filterIsInstance<PlannedAction.QueueNamedChatsForDeletion>().single()
        assertThat(queueAction.chatTitles).containsExactly("Promo Bot", "Old Group").inOrder()
        assertThat(plan.actions.last()).isEqualTo(PlannedAction.OpenCleanupDock)
    }

    @Test
    fun `parses compound safe task plan`() {
        val plan =
            planner.buildPlan(
                "Give me status summary, sort my WhatsApp media and switch to copy mode and pause Style Twin",
            )!!
        assertThat(plan.highestRisk).isEqualTo(BrainRiskLevel.SAFE)
        assertThat(plan.actions).containsAtLeast(
            PlannedAction.ShowStatusSummary,
            PlannedAction.ReconcileMedia,
            PlannedAction.SetMoveMode(false),
            PlannedAction.SetStyleTwinPaused(true),
        )
    }

    @Test
    fun `parses stale day hint and max chats cap`() {
        val plan = planner.buildPlan("Find inactive chats older than 30 days and limit to 5 chats")!!
        val eval = plan.actions.filterIsInstance<PlannedAction.EvaluateCleanupRules>().single()
        val cap = plan.actions.filterIsInstance<PlannedAction.SetMaxChatsPerRun>().single()
        assertThat(eval.staleDaysHint).isEqualTo(30)
        assertThat(cap.limit).isEqualTo(5)
    }

    @Test
    fun `returns safe empty-actions guidance for unrecognized text`() {
        val plan = planner.buildPlan("tell me a joke about bananas")!!
        assertThat(plan.actions).isEmpty()
        assertThat(plan.highestRisk).isEqualTo(BrainRiskLevel.SAFE)
    }

    @Test
    fun `returns null for blank input`() {
        assertThat(planner.buildPlan("   ")).isNull()
    }
}
