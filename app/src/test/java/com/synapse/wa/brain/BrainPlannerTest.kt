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

    @Test
    fun `handles conversational greeting help and thanks offline`() {
        val hi = planner.buildPlan("Hi!")!!
        val help = planner.buildPlan("what can you do?")!!
        val thanks = planner.buildPlan("thank you")!!
        assertThat(hi.isConversational).isTrue()
        assertThat(hi.actions).isEmpty()
        assertThat(hi.summary).contains("offline")
        assertThat(help.isConversational).isTrue()
        assertThat(help.summary).contains("100% offline")
        assertThat(thanks.isConversational).isTrue()
    }

    @Test
    fun `detects otp promotions and week-based inactivity hint`() {
        val plan = planner.buildPlan("Find promotions, OTP and inactive chats older than 2 weeks")!!
        val eval = plan.actions.filterIsInstance<PlannedAction.EvaluateCleanupRules>().single()
        assertThat(eval.staleDaysHint).isEqualTo(14)
        assertThat(plan.requiresDockHold).isTrue()
    }

    @Test
    fun `parses floating bubble show and hide intents without queuing deletion`() {
        val show = planner.buildPlan("Please float over WhatsApp")!!
        val hide = planner.buildPlan("Remove bubble")!!
        assertThat(show.actions).containsExactly(PlannedAction.SetFloatingBubble(enabled = true))
        assertThat(hide.actions).containsExactly(PlannedAction.SetFloatingBubble(enabled = false))
        assertThat(hide.highestRisk).isEqualTo(BrainRiskLevel.SAFE)
    }

    @Test
    fun `supports unquoted voice delete phrasing with mandatory dock gate`() {
        val plan = planner.buildPlan("delete chat with Promo Alerts")!!
        assertThat(plan.highestRisk).isEqualTo(BrainRiskLevel.DESTRUCTIVE)
        assertThat(plan.requiresDockHold).isTrue()
        val queue = plan.actions.filterIsInstance<PlannedAction.QueueNamedChatsForDeletion>().single()
        assertThat(queue.chatTitles).containsExactly("Promo Alerts")
        assertThat(plan.actions.last()).isEqualTo(PlannedAction.OpenCleanupDock)
    }

    @Test
    fun `resolves multi-turn yes and cancel replies against pending plan`() {
        val initial = planner.buildPlan("Show my status")!!
        val approved = planner.resolveTurn("do it", initial)
        assertThat(approved).isInstanceOf(BrainTurnResult.ApprovePending::class.java)
        assertThat((approved as BrainTurnResult.ApprovePending).planId).isEqualTo(initial.id)

        val second = planner.buildPlan("Turn on dry run")!!
        val cancelled = planner.resolveTurn("No thanks!", second)
        assertThat(cancelled).isInstanceOf(BrainTurnResult.CancelPending::class.java)
        assertThat((cancelled as BrainTurnResult.CancelPending).planId).isEqualTo(second.id)
        assertThat(planner.classifyFollowUp("notifications")).isNull()
        assertThat(planner.classifyFollowUp("yesterday")).isNull()
    }

    @Test
    fun `records non-negative deterministic planning latency`() {
        val plan = planner.buildPlan("Show bubble")!!
        assertThat(plan.planningLatencyMs).isAtLeast(0L)
    }

    @Test
    fun `named delete containing promo does not trigger global spam rule sweep`() {
        val plan = planner.buildPlan("delete chat Promo Bot")!!
        assertThat(plan.actions.filterIsInstance<PlannedAction.EvaluateCleanupRules>()).isEmpty()
        val queue = plan.actions.filterIsInstance<PlannedAction.QueueNamedChatsForDeletion>().single()
        assertThat(queue.chatTitles).containsExactly("Promo Bot")
        assertThat(plan.actions.last()).isEqualTo(PlannedAction.OpenCleanupDock)
    }

    @Test
    fun `help reply contains clean non-doubled quotes`() {
        val help = planner.buildPlan("what can you do?")!!
        assertThat(help.summary).doesNotContain("\"\"")
    }
}
