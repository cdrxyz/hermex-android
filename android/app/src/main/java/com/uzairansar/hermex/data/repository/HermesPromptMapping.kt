package com.uzairansar.hermex.data.repository

import com.uzairansar.hermex.core.model.ApprovalPendingResponse
import com.uzairansar.hermex.core.model.ClarificationPendingResponse
import com.uzairansar.hermex.core.model.PendingApproval
import com.uzairansar.hermex.core.model.PendingClarification
import com.uzairansar.hermex.core.network.hermes.HermesBlockingPrompt

/**
 * Maps Direct Hermes WebSocket blocking prompts onto the same response shapes the
 * hermes-webui REST pending endpoints return, so the chat UI can render approvals and
 * clarifications without calling webui-only endpoints on a gateway host.
 */
internal object HermesPromptMapping {
    fun approvalPending(
        prompts: List<HermesBlockingPrompt>,
    ): ApprovalPendingResponse {
        val approvals = prompts.filterIsInstance<HermesBlockingPrompt.Approval>()
        val first = approvals.firstOrNull()
        return ApprovalPendingResponse(
            pending = first?.let {
                PendingApproval(
                    approvalId = it.requestId,
                    command = it.command,
                    description = it.description,
                    patternKeys = it.patternKeys.takeIf { keys -> keys.isNotEmpty() },
                )
            },
            pendingCount = approvals.size,
        )
    }

    fun clarificationPending(
        prompts: List<HermesBlockingPrompt>,
        sessionId: String,
    ): ClarificationPendingResponse {
        val clarifications = prompts.filterIsInstance<HermesBlockingPrompt.Clarify>()
        val first = clarifications.firstOrNull()
        return ClarificationPendingResponse(
            pending = first?.let { clarify ->
                val firstQuestion = clarify.questions.firstOrNull()
                PendingClarification(
                    clarifyId = clarify.requestId,
                    question = clarify.question ?: firstQuestion?.question,
                    choicesOffered = clarify.choices
                        .ifEmpty { firstQuestion?.choices.orEmpty() }
                        .takeIf { choices -> choices.isNotEmpty() },
                    sessionId = sessionId,
                )
            },
            pendingCount = clarifications.size,
        )
    }
}
