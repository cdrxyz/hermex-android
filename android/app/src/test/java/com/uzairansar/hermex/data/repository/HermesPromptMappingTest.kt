package com.uzairansar.hermex.data.repository

import com.uzairansar.hermex.core.network.hermes.HermesBlockingPrompt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HermesPromptMappingTest {
    @Test
    fun emptyPromptsProduceNoPending() {
        val approval = HermesPromptMapping.approvalPending(emptyList())
        assertNull(approval.pending)
        assertEquals(0, approval.pendingCount)

        val clarify = HermesPromptMapping.clarificationPending(emptyList(), "s1")
        assertNull(clarify.pending)
        assertEquals(0, clarify.pendingCount)
    }

    @Test
    fun approvalPromptsMapToPendingApproval() {
        val prompts = listOf(
            HermesBlockingPrompt.Approval(
                requestId = "req-1",
                command = "rm -rf build",
                description = "Clean build directory",
                patternKeys = listOf("rm:*"),
            ),
            HermesBlockingPrompt.Approval(requestId = "req-2"),
            HermesBlockingPrompt.Clarify(requestId = "c1", question = "Which branch?"),
        )

        val response = HermesPromptMapping.approvalPending(prompts)

        assertEquals(2, response.pendingCount)
        val pending = response.pending!!
        assertEquals("req-1", pending.normalizedApprovalId)
        assertEquals("rm -rf build", pending.command)
        assertEquals("Clean build directory", pending.description)
        assertEquals(listOf("rm:*"), pending.patternKeys)
        assertTrue(!pending.isEmpty)
    }

    @Test
    fun clarifyPromptsMapToPendingClarification() {
        val prompts = listOf(
            HermesBlockingPrompt.Clarify(
                requestId = "c1",
                question = "Which branch?",
                choices = listOf("main", "dev"),
            ),
        )

        val response = HermesPromptMapping.clarificationPending(prompts, "session-9")

        assertEquals(1, response.pendingCount)
        val pending = response.pending!!
        assertEquals("c1", pending.normalizedClarifyId)
        assertEquals("Which branch?", pending.displayQuestion)
        assertEquals(listOf("main", "dev"), pending.displayChoices)
        assertEquals("session-9", pending.sessionId)
        assertTrue(!pending.isEmpty)
    }

    @Test
    fun batchClarifyFallsBackToFirstQuestion() {
        val prompts = listOf(
            HermesBlockingPrompt.Clarify(
                requestId = "c2",
                questions = listOf(
                    HermesBlockingPrompt.ClarifyQuestion(
                        qid = "q1",
                        question = "Pick a region",
                        choices = listOf("eu", "us"),
                    ),
                    HermesBlockingPrompt.ClarifyQuestion(qid = "q2", question = "Pick a size"),
                ),
            ),
        )

        val pending = HermesPromptMapping.clarificationPending(prompts, "s2").pending!!

        assertEquals("Pick a region", pending.displayQuestion)
        assertEquals(listOf("eu", "us"), pending.displayChoices)
    }
}
