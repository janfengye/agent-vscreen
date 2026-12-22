package com.kilon.agentvscreen.api

import com.kilon.agentvscreen.BuildConfig
import com.kilon.agentvscreen.Changes

/**
 * Keeps each agent's saved L0 memory note synchronized after app updates.
 *
 * Every agent (token) confirms the version its note is for with `remembered`. While that version is older than the
 * running app, the next eligible command carries a concise English notice with changed abilities/items and, when
 * abilities changed, the full replacement L0 note tailored to the caller's transport and locality.
 */
object AgentNews {
    /** Version code -> name, for "your note is from ..." (older releases before [Changes.releases]). */
    private val NAMES: Map<Int, String> = mapOf(
        15 to "1.3.0-beta2",
        17 to "1.3.0-beta4",
        18 to "1.3.0-beta5",
        19 to "1.3.0-beta6",
        20 to "1.3.0-beta7",
        21 to "1.3.0-beta8",
        22 to "1.3.0-beta9",
        23 to "1.3.0-beta10",
        25 to "1.3.0-beta12",
        26 to "1.3.0-beta13",
        27 to "1.3.0-beta14",
        28 to "1.3.0-beta15",
        29 to "1.3.0-beta16",
        30 to "1.3.0-beta17",
        31 to "1.3.0-beta18",
        32 to "1.3.0-beta19",
        33 to "1.3.0",
        34 to "1.4.0-beta1",
        35 to "1.4.0-beta2",
        36 to "1.4.0-beta3",
        37 to "1.4.0-beta4",
        38 to "1.4.0-beta5",
        39 to "1.4.0-beta6",
        40 to "1.4.0-beta7",
        41 to "1.4.0-beta8",
        42 to "1.4.0-beta9",
        43 to "1.4.0-beta10",
        44 to "1.4.0-beta11",
        45 to "1.4.0-beta12",
        46 to "1.4.0-beta13",
        47 to "1.4.0-beta14",
        48 to "1.4.0-beta15",
        49 to "1.4.0",
        50 to "1.4.1-beta1",
        51 to "1.4.1",
        52 to "1.4.2-beta1",
        53 to "1.4.2-beta2",
        54 to "1.4.2-beta3",
        55 to "1.4.2-beta4",
        56 to "1.4.2-beta5",
        57 to "1.4.2-beta6",
        58 to "2.0.0-beta1",
        59 to "2.0.0-beta2",
        60 to "2.0.0-beta3",
        61 to "2.0.0-beta4",
        62 to "2.0.0-beta5",
        63 to "2.0.0-beta6",
        64 to "2.0.0-beta7",
        65 to "2.0.0-beta8",
        66 to "2.0.0-beta9",
        67 to "2.0.0-beta10",
        68 to "2.0.0-beta11",
    )

    fun since(since: Int): List<Abilities.Ability> =
        Abilities.changedSince(since).filter { it.changed <= BuildConfig.VERSION_CODE }

    fun nameOf(code: Int): String =
        Changes.versionNameOf(code)
            ?: NAMES.filterKeys { it <= code }.maxByOrNull { it.key }?.value
            ?: "an earlier version"

    /**
     * Returns the update notice, or null when this agent's note is current or it was just nudged.
     *
     * For remote HTTP agents (`local = false`), [AgentGuide.memoryFor] is called with `base = null, remote = true`
     * so their saved Tailscale URL and request-signing rules are never overwritten with localhost defaults.
     */
    fun notice(
        tokenId: String,
        freshStretch: Boolean,
        via: Abilities.Via = Abilities.Via.CLI,
        local: Boolean = true,
    ): String? {
        val ack = AgentLedger.ackVersion(tokenId)
        if (ack >= BuildConfig.VERSION_CODE) return null
        val abilities = since(ack)
        val changeItems = Changes.agentItemsSince(ack, BuildConfig.VERSION_CODE)
        if (abilities.isEmpty() && changeItems.isEmpty()) return null
        if (!AgentLedger.nudgeDue(tokenId, freshStretch)) return null
        val lines = buildList {
            changeItems.forEach { (_, item) -> add("- ${item.enTitle}: ${item.enDetail}") }
            abilities.mapNotNull { a -> a.news.takeIf { it.isNotEmpty() }?.let { "- $it" } }.forEach { add(it) }
        }
        val was = if (ack <= 0) "the version your note is for is unknown" else "your note is from ${nameOf(ack)}"
        val remembered = when (via) {
            Abilities.Via.CLI -> "`vscreen remembered \"<where>\"`"
            Abilities.Via.MCP -> "call `vscreen` with `command=\"remembered <where>\"`"
            Abilities.Via.HTTP -> "send `{\"cmd\": \"remembered <where>\"}`"
        }
        val memBase = if (local) ApiConfig.baseUrl else null
        val body = if (abilities.isNotEmpty()) {
            "Abilities were added or changed (${abilities.joinToString(", ") { it.id }}). Replace what your long-term memory or skill says about Agent-VScreen with the note below, whole (save it as it is, not as a summary):\n\"${AgentGuide.memoryFor(via, memBase, remote = !local)}\"\n"
        } else {
            val reread = when (via) {
                Abilities.Via.CLI -> "Run `vscreen guide`"
                Abilities.Via.MCP -> "Call `vscreen` with `command=\"guide\"`"
                Abilities.Via.HTTP -> "Send `{\"cmd\": \"guide\"}`"
            }
            "$reread to read the usage again and update your note as needed.\n"
        }
        return "[Agent-VScreen was updated to ${BuildConfig.VERSION_NAME}; $was]\n" +
            (if (lines.isNotEmpty()) "Changes in use:\n${lines.joinToString("\n")}\n" else "") +
            body +
            "When saved, $remembered; the notice then stops.\n"
    }
}
