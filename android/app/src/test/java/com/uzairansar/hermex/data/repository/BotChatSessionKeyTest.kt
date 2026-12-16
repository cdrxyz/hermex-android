package com.uzairansar.hermex.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BotChatSessionKeyTest {
    @Test
    fun botChatSessionIdRoundTrips() {
        assertEquals("bot-chat:reviewer", botChatSessionId("reviewer"))
        assertEquals("reviewer", botChatProfile("bot-chat:reviewer"))
        assertEquals("default", botChatProfile(botChatSessionId("default")))
    }

    @Test
    fun regularSessionIdsAreNotBotChats() {
        assertNull(botChatProfile("local-5e46fb0de6030676"))
        assertNull(botChatProfile("8d947b"))
        assertNull(botChatProfile(""))
    }

    @Test
    fun blankBotProfileIsRejected() {
        assertNull(botChatProfile("bot-chat:"))
        assertNull(botChatProfile("bot-chat:   "))
    }

    @Test
    fun prefixMustBeAtStart() {
        assertNull(botChatProfile("session-bot-chat:reviewer"))
    }
}
