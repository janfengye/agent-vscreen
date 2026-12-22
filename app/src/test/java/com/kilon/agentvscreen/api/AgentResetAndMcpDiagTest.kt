package com.kilon.agentvscreen.api

import android.app.Application
import com.kilon.agentvscreen.core.BackgroundOperation
import com.kilon.agentvscreen.core.TaskLog
import com.kilon.agentvscreen.host.AppLogger
import com.kilon.agentvscreen.host.Needs
import com.kilon.agentvscreen.host.StrongConfirm
import com.kilon.agentvscreen.ui.Mode
import com.kilon.agentvscreen.ui.modeOf
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Regression tests for force-finishing agent turns, full stopAndRelease reset, Look.modeOf, McpDiag, and deferred OAuth token minting. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AgentResetAndMcpDiagTest {
    @get:Rule val tmp = TemporaryFolder()
    private val app get() = RuntimeEnvironment.getApplication()

    @Before fun setUp() {
        AppLogger.init(app)
        ApiConfig.init(app)
        Tokens.init(app)
        TaskLog.init(app)
        BackgroundOperation.init(app)
        McpDiag.resetForTest()
        Needs.clearAll()
        Turns.finishAll()
    }

    @After fun tearDown() {
        McpDiag.resetForTest()
        Needs.clearAll()
        Turns.finishAll()
        PublicOAuth.resetForTests()
    }

    @Test fun modeOfReturnsIdleWhenOfflineOrNoScreenNeverStandby() {
        val offline = BackgroundOperation.State(
            enabled = false,
            connection = BackgroundOperation.Connection.DISCONNECTED,
            displayId = null,
            idle = false,
            operating = false,
        )
        assertEquals(Mode.IDLE, modeOf(offline))

        val noScreen = BackgroundOperation.State(
            enabled = true,
            connection = BackgroundOperation.Connection.READY,
            displayId = null,
            idle = false,
            operating = false,
        )
        assertEquals(Mode.IDLE, modeOf(noScreen))

        val liveStandby = BackgroundOperation.State(
            enabled = true,
            connection = BackgroundOperation.Connection.READY,
            displayId = 42,
            ownerSessionId = "s1",
            idle = false,
            operating = false,
        )
        assertEquals(Mode.STANDBY, modeOf(liveStandby))
    }

    @Test fun forceFinishAndStopAndReleaseAtomicallyClearTurnsNeedsAndOpenTasks() {
        Turns.begin("agent-a")
        assertTrue(Turns.isActive("agent-a"))
        assertTrue(BackgroundOperation.commandsInFlight > 0)
        // Normal finish refuses while a command is in-flight; forceFinish clears it immediately.
        Turns.finish("agent-a")
        assertTrue(Turns.isActive("agent-a"))
        Turns.forceFinish("agent-a")
        assertFalse(Turns.isActive("agent-a"))
        assertEquals(0, BackgroundOperation.commandsInFlight)

        // Simulate lingering turn, waiting agent, and running TaskLog cards, then stopAndRelease.
        Turns.begin("agent-b")
        Needs.refused("agent-c", "agent-b")
        TaskLog.onCommand("agent-b", "tok", listOf("look"), "OK", 0, 50L, "ok")
        TaskLog.onCommand("agent-c", "tok2", listOf("look"), "OK", 0, 50L, "ok")
        assertEquals(2, TaskLog.cards(10).count { it.running })
        assertTrue(Needs.waitingNow(owner = "agent-b").isNotEmpty())

        BackgroundOperation.stopAndRelease("test off")

        assertTrue(Turns.sessions().isEmpty())
        assertEquals(0, BackgroundOperation.commandsInFlight)
        assertTrue(Needs.waitingNow(owner = null).isEmpty())
        assertEquals(0, TaskLog.cards(10).count { it.running })
        val st = BackgroundOperation.state.value
        assertNull(st.displayId)
        assertNull(st.ownerSessionId)
        assertTrue(st.idle)
        assertFalse(st.operating)
        assertFalse(st.userStopped)
        assertEquals(Mode.IDLE, modeOf(st))
    }

    @Test fun mcpDiagRecordsBlockTypesAndSizesWithoutLeakingPayload() {
        McpDiag.recordHandshake("public", "2025-06-18", "gemini-connector/1.0")
        val content = JSONArray()
            .put(JSONObject().put("type", "text").put("text", "secret 张三 screen text"))
            .put(JSONObject().put("type", "image").put("mimeType", "image/jpeg").put("data", "A".repeat(4000)))
        McpDiag.recordToolReply("public", "2025-06-18", "vscreen_look", content, isError = false)

        val summary = McpDiag.summary()
        assertTrue(summary, summary.contains("proto=2025-06-18"))
        assertTrue(summary, summary.contains("gemini-connector/1.0"))
        assertTrue(summary, summary.contains("vscreen_look -> [text("))
        assertTrue(summary, summary.contains("image/jpeg("))
        assertFalse(summary, summary.contains("张三"))
        assertFalse(summary, summary.contains("AAAA"))
    }

    @Test fun publicOAuthDefersAgentTokenCreationUntilTokenExchangeSucceeds() {
        val oauthFile = tmp.newFile("oauth_defer.json")
        PublicOAuth.resetForTests(oauthFile)
        PublicOAuth.deviceSecureCheck = { true }
        val base = "https://phone.example.test"
        val regResp = PublicOAuth.handleRegister(
            ApiServer.Req(
                "POST", "/oauth/register", emptyMap(), mapOf("x-avs-public-src" to "203.0.113.10"),
                JSONObject()
                    .put("client_name", "Claude Test")
                    .put("redirect_uris", JSONArray().put("https://claude.ai/api/mcp/auth_callback"))
                    .toString().toByteArray(),
            ),
        )
        assertEquals(201, regResp.status)
        val clientId = JSONObject(String(regResp.body)).getString("client_id")
        val verifier = "v".repeat(48)
        val challenge = PublicOAuth.pkceS256Challenge(verifier)
        val authResp = PublicOAuth.handleAuthorize(
            app,
            ApiServer.Req(
                "GET", "/oauth/authorize",
                mapOf(
                    "response_type" to listOf("code"),
                    "client_id" to listOf(clientId),
                    "redirect_uri" to listOf("https://claude.ai/api/mcp/auth_callback"),
                    "code_challenge" to listOf(challenge),
                    "code_challenge_method" to listOf("S256"),
                    "scope" to listOf("look"),
                    "state" to listOf("st123"),
                ),
                mapOf("x-avs-public-src" to "203.0.113.10"),
                ByteArray(0),
            ),
            base,
        )
        assertEquals(200, authResp.status)
        val html = String(authResp.body)
        val pairCode = Regex("[A-HJ-NP-Z2-9]{4}-[A-HJ-NP-Z2-9]{4}").find(html)!!.value
        val beforeCount = Tokens.list.value.count { it.publicOnly }

        // Approve on phone: auth code issued, but NO public Token created yet (protects against failed client callbacks!).
        val claimed = PublicOAuth.claimPairingByCode(app, pairCode, openActivity = false) as PublicOAuth.ClaimResult.Opened
        StrongConfirm.approve(app, claimed.confirmId, StrongConfirm.BY_BIOMETRIC, "look")
        assertEquals(
            "Approving pairing must NOT mint a zombie public token before /oauth/token exchange",
            beforeCount,
            Tokens.list.value.count { it.publicOnly },
        )

        // Extract issued code from status endpoint and exchange it at /oauth/token.
        val statusResp = PublicOAuth.handleAuthorizeStatus(
            ApiServer.Req("GET", "/oauth/authorize/status", mapOf("id" to listOf(claimed.pairingId)), emptyMap(), ByteArray(0)),
        )
        val redirect = JSONObject(String(statusResp.body)).getString("redirect_uri")
        val authCode = Regex("[?&]code=([^&]+)").find(redirect)!!.groupValues[1]

        val tokResp = PublicOAuth.handleToken(
            ApiServer.Req(
                "POST", "/oauth/token", emptyMap(), mapOf("x-avs-public-src" to "203.0.113.10"),
                "grant_type=authorization_code&code=$authCode&redirect_uri=https%3A%2F%2Fclaude.ai%2Fapi%2Fmcp%2Fauth_callback&client_id=$clientId&code_verifier=$verifier"
                    .toByteArray(),
            ),
            base,
        )
        assertEquals(200, tokResp.status)
        assertEquals(
            "Successful /oauth/token exchange must mint exactly one public agent token",
            beforeCount + 1,
            Tokens.list.value.count { it.publicOnly },
        )
    }
}
