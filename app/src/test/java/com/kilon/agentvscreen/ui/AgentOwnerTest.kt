package com.kilon.agentvscreen.ui

import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.api.Policy
import com.kilon.agentvscreen.api.Tokens
import com.kilon.agentvscreen.tr
import com.kilon.agentvscreen.core.BackgroundOperation
import com.kilon.agentvscreen.core.ManualScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AgentOwnerTest {
    private val session = "main.chat"
    private val screen = BackgroundOperation.State(displayId = 2, ownerSessionId = session)
    private val turns = setOf(session)

    @Test fun customPermissionsNeverClaimToMatchAPreset() {
        assertEquals(tr(S.connect_custom), policySummary(Policy.CUSTOM, 0))
        assertEquals(tr(S.connect_custom), policySummary(Policy.CUSTOM, Policy.ROWS.size))
        assertEquals(tr(S.connect_same_as_the_level_preset), policySummary(Tokens.FREE, 0))
        assertEquals(tr(S.connect_changed_2, 1), policySummary(Tokens.FREE, 1))
    }

    @Test fun onlyTheCurrentOwnersActiveTurnCanBeReleased() {
        assertEquals(session, activeAgentOwner(Tokens.MAIN, screen, turns))
        assertNull(activeAgentOwner("other", screen, turns))
        assertNull(activeAgentOwner(Tokens.MAIN, screen, setOf("main.other")))
        assertNull(activeAgentOwner(Tokens.MAIN, screen.copy(idle = true), emptySet()))
        assertNull(activeAgentOwner(Tokens.MAIN, screen.copy(displayId = null), turns))
        assertNull(activeAgentOwner(Tokens.MAIN, screen.copy(ownerSessionId = null), turns))
    }

    @Test fun manualTakeoverAndStoppedScreensNeverBelongToTheMainAgent() {
        val manual = screen.copy(ownerSessionId = ManualScreen.SESSION)
        assertNull(activeAgentOwner(Tokens.MAIN, manual, setOf(ManualScreen.SESSION)))
        assertNull(activeAgentOwner(Tokens.MAIN, screen.copy(takeoverSessionId = session), turns))
        assertNull(activeAgentOwner(Tokens.MAIN, screen.copy(userStopped = true), turns))
    }
}
