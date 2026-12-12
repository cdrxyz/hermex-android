package com.uzairansar.hermex.core.network.bots

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

class BotModeAndRfbTest {

    @Test
    fun botProfileNameSlugifiesAndValidatesRules() {
        assertEquals("code-reviewer", BotProfileName.slugify("Code Reviewer!"))
        assertEquals("bot__123", BotProfileName.slugify("  --Bot__123--  "))
        assertNull(BotProfileName.validate("code-reviewer", emptySet()))
        assertNotNull(BotProfileName.validate("default", emptySet()))
        assertNotNull(BotProfileName.validate("all", emptySet()))
        assertNotNull(BotProfileName.validate("everyone", emptySet()))
        assertNotNull(BotProfileName.validate("hermes", emptySet()))
        assertNotNull(BotProfileName.validate("existing-bot", setOf("existing-bot")))
        assertNotNull(BotProfileName.validate("bad space", emptySet()))
        assertNotNull(BotProfileName.validate("-leading-dash", emptySet()))
    }

    @Test
    fun botSectionIdGeneratesDesktopCompatiblePrefixAndHex() {
        val id = BotSectionId.generate()
        assertTrue("Expected sec- prefix, got $id", id.startsWith("sec-"))
        assertTrue(id.length >= 12)
    }

    @Test
    fun botMentionsAutocompleteAnnotateAndStrip() {
        val roster = listOf(
            BotProfile(id = "default", isDefault = true, displayName = "Hermes"),
            BotProfile(id = "researcher", isDefault = false, displayName = "Researcher"),
            BotProfile(id = "ops", isDefault = false, displayName = "Ops Bot"),
        )
        assertEquals("res", BotMentions.extractActiveQuery("Hey @res"))
        assertNull(BotMentions.extractActiveQuery("email@domain.com"))

        val matches = BotMentions.autocomplete("res", roster, activeBotId = "default")
        assertEquals(listOf("researcher"), matches.map { it.handle })

        val completed = BotMentions.applyCompletion("Ask @res", "researcher")
        assertEquals("Ask @researcher ", completed)

        val annotated = BotMentions.annotatePrompt("Check with @researcher on this", roster, activeBotId = "default")
        assertTrue(annotated.contains("researcher"))
        assertEquals("Check with @researcher on this", BotMentions.displayText(annotated))
    }

    @Test
    fun botInboxGroupsPinnedSectionsAndAttentionOrder() {
        val waiting = BotProfile(
            id = "waiter",
            isDefault = false,
            displayName = "Waiter",
            sectionId = "sec_eng",
            sectionName = "Engineering",
            liveStatus = BotLiveStatus.WAITING,
            lastActiveEpochSeconds = 100.0,
        )
        val idleNewer = BotProfile(
            id = "idle",
            isDefault = false,
            displayName = "Idle",
            sectionId = "sec_eng",
            sectionName = "Engineering",
            liveStatus = BotLiveStatus.IDLE,
            lastActiveEpochSeconds = 500.0,
        )
        val pinned = BotProfile(
            id = "pinbot",
            isDefault = false,
            displayName = "Pinned",
            pinned = true,
            lastActiveEpochSeconds = 200.0,
        )
        val hidden = BotProfile(
            id = "secret",
            isDefault = false,
            displayName = "Hidden",
            hidden = true,
        )
        val unfiled = BotProfile(
            id = "default",
            isDefault = true,
            displayName = "Hermes",
        )

        val (pinnedList, sections) = BotInboxClient.groupIntoSections(
            bots = listOf(idleNewer, waiting, pinned, hidden, unfiled),
            showHidden = false,
        )
        assertEquals(listOf("pinbot"), pinnedList.map { it.id })
        assertEquals(2, sections.size)
        assertEquals("Engineering", sections[0].title)
        assertEquals(listOf("waiter", "idle"), sections[0].bots.map { it.id })
        assertEquals("Other chats", sections[1].title)
        assertEquals(listOf("default"), sections[1].bots.map { it.id })

        val (_, sectionsWithHidden) = BotInboxClient.groupIntoSections(
            bots = listOf(idleNewer, waiting, pinned, hidden, unfiled),
            showHidden = true,
        )
        assertTrue(sectionsWithHidden.flatMap { it.bots }.any { it.id == "secret" })
    }

    @Test
    fun parseBotProfileReadsUiMetaAndCanonicalSession() {
        val raw = buildJsonObject {
            put("name", "reviewer")
            put("description", "Reviews PRs")
            put("model", "claude-sonnet-4")
            put("ui_meta", buildJsonObject {
                put("hermes-bots", buildJsonObject {
                    put("title", "PR Reviewer")
                    put("shape", "hexagon")
                    put("color", "#10b981")
                    put("expression", "happy")
                    put("pinned", true)
                    put("sectionId", "sec_dev")
                    put("sectionName", "Dev")
                })
            })
            put("ui_meta_revisions", buildJsonObject { put("hermes-bots", 4) })
            put("canonical_session", buildJsonObject {
                put("id", "sess_1")
                put("resolved_id", "sess_2")
                put("preview", "Looks good!")
                put("last_active", 1700000100.0)
            })
        }
        val parsed = BotInboxClient.parseBotProfile(raw, mapOf("reviewer" to 1700000000.0))
        assertNotNull(parsed)
        assertEquals("PR Reviewer", parsed!!.displayName)
        assertEquals(BotAvatarShape.HEXAGON, parsed.shape)
        assertEquals(BotAvatarExpression.HAPPY, parsed.expression)
        assertTrue(parsed.pinned)
        assertTrue(parsed.isUnread)
        assertEquals(4, parsed.lookRevision)
        assertEquals("sess_2", parsed.canonicalTipId)
    }

    @Test
    fun botRoomDeduplicationUsesServerEventIdMapping() {
        val id1 = BotRoomClient.serverEventIdForClient("client_1")
        assertTrue(id1.startsWith("user:"))
        assertEquals(5 + 64, id1.length)
        assertEquals(id1, BotRoomClient.serverEventIdForClient("client_1"))
        assertFalse(id1 == BotRoomClient.serverEventIdForClient("client_2"))
    }

    @Test
    fun rfbDecoderCompletesHandshakeAndDecodesRawCopyRectTightFillAndResize() {
        val decoder = RfbDecoder()
        // 1. Server sends RFB 3.8 banner
        val bannerActions = decoder.feed("RFB 003.008\n".toByteArray(Charsets.US_ASCII))
        val bannerSend = bannerActions.filterIsInstance<RfbDecoder.Action.SendBytes>()
        assertEquals(1, bannerSend.size)
        assertEquals("RFB 003.008\n", String(bannerSend[0].bytes, Charsets.US_ASCII))

        // 2. Server offers SecurityType None (1)
        val secSend = decoder.feed(byteArrayOf(1, 1)).filterIsInstance<RfbDecoder.Action.SendBytes>()
        assertEquals(1, secSend.size)
        assertEquals(1.toByte(), secSend[0].bytes[0])

        // 3. Server sends SecurityResult OK (0)
        val secOk = decoder.feed(byteArrayOf(0, 0, 0, 0)).filterIsInstance<RfbDecoder.Action.SendBytes>()
        assertEquals(1, secOk.size) // ClientInit shared=1

        // 4. ServerInit: 4x4 framebuffer, 16-byte pixel format, name "Bot"
        val initOut = ByteArrayOutputStream()
        initOut.write(byteArrayOf(0, 4, 0, 4)) // 4x4
        initOut.write(ByteArray(16)) // pixel format
        initOut.write(byteArrayOf(0, 0, 0, 3)) // name len = 3
        initOut.write("Bot".toByteArray(Charsets.US_ASCII))
        val initActions = decoder.feed(initOut.toByteArray())
        assertEquals(RfbDecoder.HandshakePhase.RUNNING, decoder.phase)
        assertEquals(3, initActions.filterIsInstance<RfbDecoder.Action.SendBytes>().size) // SetPixelFormat + SetEncodings + initial FBUR

        // 5. FramebufferUpdate: Raw rect (0,0 2x1) with BGRX pixels
        val rawUpdate = ByteArrayOutputStream()
        rawUpdate.write(byteArrayOf(0, 0, 0, 1)) // msgType=0, pad=0, numRects=1
        // x=0, y=0, w=2, h=1, encoding=0 (Raw)
        rawUpdate.write(ByteBuffer.allocate(12).putShort(0).putShort(0).putShort(2).putShort(1).putInt(0).array())
        // Pixel 0: B=0x11, G=0x22, R=0x33, X=0 -> ARGB 0xFF332211
        // Pixel 1: B=0x44, G=0x55, R=0x66, X=0 -> ARGB 0xFF665544
        rawUpdate.write(byteArrayOf(0x11, 0x22, 0x33, 0x00, 0x44, 0x55, 0x66, 0x00))
        val rawFrame = decoder.feed(rawUpdate.toByteArray()).filterIsInstance<RfbDecoder.Action.FrameUpdated>().single()
        assertEquals(0xFF332211.toInt(), rawFrame.argbPixels[0])
        assertEquals(0xFF665544.toInt(), rawFrame.argbPixels[1])

        // 6. FramebufferUpdate: Tight Fill (encoding=7, control=0x80, RGB=0xAA,0xBB,0xCC) at (0,1 2x1)
        val tightUpdate = ByteArrayOutputStream()
        tightUpdate.write(byteArrayOf(0, 0, 0, 1))
        tightUpdate.write(ByteBuffer.allocate(12).putShort(0).putShort(1).putShort(2).putShort(1).putInt(7).array())
        tightUpdate.write(byteArrayOf(0x80.toByte(), 0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte()))
        val tightFrame = decoder.feed(tightUpdate.toByteArray()).filterIsInstance<RfbDecoder.Action.FrameUpdated>().single()
        assertEquals(0xFFAABBCC.toInt(), tightFrame.argbPixels[4])
        assertEquals(0xFFAABBCC.toInt(), tightFrame.argbPixels[5])

        // 7. FramebufferUpdate: DesktopSize pseudo-encoding (-223) resize to 8x6
        val resizeUpdate = ByteArrayOutputStream()
        resizeUpdate.write(byteArrayOf(0, 0, 0, 1))
        resizeUpdate.write(ByteBuffer.allocate(12).putShort(0).putShort(0).putShort(8).putShort(6).putInt(-223).array())
        val resizeFrame = decoder.feed(resizeUpdate.toByteArray()).filterIsInstance<RfbDecoder.Action.FrameUpdated>().single()
        assertEquals(8, resizeFrame.width)
        assertEquals(6, resizeFrame.height)
    }

    @Test
    fun rfbInputPacketsAndViewerHashFormatCorrectly() {
        val key = RfbDecoder.buildKeyEvent(down = true, keysym = 0x0061)
        assertEquals(8, key.size)
        assertEquals(4.toByte(), key[0])
        assertEquals(1.toByte(), key[1])

        val ptr = RfbDecoder.buildPointerEvent(buttonMask = 1, x = 320, y = 240)
        assertEquals(6, ptr.size)
        assertEquals(5.toByte(), ptr[0])
        assertEquals(1.toByte(), ptr[1])

        val hash = BotScreenClient.viewerHash("viewer-abc-123")
        assertTrue(hash.length >= 12)
        assertFalse(hash.isBlank())
        assertEquals(hash, BotScreenClient.viewerHash("viewer-abc-123"))
    }
}
