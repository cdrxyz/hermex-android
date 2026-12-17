package com.uzairansar.hermex.core.network.hermes

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HermesResubscribeTest {
    @Test
    fun detectsCanonicalSubscriptionPermissionDenied() {
        val error = HermesFailure.RpcError(
            code = 4003,
            rpcMessage = "permission_denied",
            data = buildJsonObject {
                put("reason", "permission_denied")
                put("field", "subscription")
                put("detail", "resume required")
            },
        )
        assertTrue(HermesConversationEngine.isSubscriptionPermissionError(error))
    }

    @Test
    fun detectsResumeRequiredMessageEvenWithoutStructuredData() {
        val error = HermesFailure.RpcError(
            code = 4003,
            rpcMessage = "permission_denied: resume required",
            data = null,
        )
        assertTrue(HermesConversationEngine.isSubscriptionPermissionError(error))
    }

    @Test
    fun doesNotMisclassifyOtherRpcErrorsAsSubscriptionErrors() {
        val notFound = HermesFailure.RpcError(
            code = 4004,
            rpcMessage = "not_found",
            data = buildJsonObject { put("reason", "not_found") },
        )
        val otherPermission = HermesFailure.RpcError(
            code = 4003,
            rpcMessage = "permission_denied",
            data = buildJsonObject {
                put("reason", "permission_denied")
                put("field", "tool")
                put("detail", "blocked by policy")
            },
        )
        assertFalse(HermesConversationEngine.isSubscriptionPermissionError(notFound))
        assertFalse(HermesConversationEngine.isSubscriptionPermissionError(otherPermission))
    }
}
