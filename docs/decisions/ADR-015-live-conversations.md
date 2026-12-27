# ADR-015: A Conversation Outlives Its Connections, and Agents May Have One

- **Status**: Accepted
- **Scope**: `live/Live.kt`, `live/LiveLog.kt`, `live/LiveErrand.kt`, `live/skydive/SkydiveMemory.kt`, `live/skydive/SkydiveWire.kt`, `cmd/VScreenLive.kt`, `ui/LiveTab.kt`, `ui/LiveSession.kt`, `ui/LiveHistory.kt`
- **Builds on**: [ADR-012](ADR-012-live-control-providers.md), [ADR-014](ADR-014-live-is-a-stream.md)

## Context
Users were thrown out of the session page in the middle of a conversation, and the model said it could not see what had been said. What was found:

1. A written session ended after 60 s without anything happening, and with it the page: a session was a connection, and nothing else held what was said. A process killed by the system lost it the same way.
2. The session watched who owns the screen. Opening an app of the other orientation builds the screen anew, and for about a second nobody owns it. When that second met one of the checks, the session took it for the user closing the screen.
3. **Skydive keeps nothing.** Its archive lives with the client: every piece is handed over as an update, and the model goes on only once the client says it is kept. The next connection offers it all again. We offered none, so the model had no memory between steps at times, and none after a reconnect. What we sent along instead was the text of the conversation, and a spoken request has no text.
4. A result that was not a success carried a time. The service refuses such a message as a whole, so steps that were out of date or failed were never answered. The question `computer.confirm` was read by field names it does not have, and never asked.

## Decision
1. **A conversation is what the user sees; a connection is something it has at times.** `Live.State.parked` is a conversation without one: the page stays, and what is said next opens the next connection under the same id. Whatever ends a connection (idle, the other side, a fault, the model, Stop) only parks it. The user alone leaves it, with Back. "Continue" on an earlier session is the same state, so there is one way to go on and not three.
2. **It is written down as it goes** (`LiveLog.put`), marked open until the user leaves it. After the process was killed the page is as it was; one left open more than eight hours ago is over, which is where the vendor's own app draws the line.
3. **A missing screen is given time.** Four seconds, longer than building one takes; then it is asked for once more. The user closing the screen comes as a Stop and is not guessed from its absence. A screen another session owns ends the connection at once.
4. **The archive is kept per conversation** (`live/memory/<id>.json`), and deleted with it. Not one per account, as in the vendor's app: a user who deletes a conversation here means all of it. It is applied in memory and acknowledged at once, written two seconds later. The model's thoughts and actions in it are sealed by the vendor; only the user's words are readable. Pictures it hands over are not fetched, and a request for one is answered "not available".
5. **Every connection is a new session to the vendor** (new id, next number, `resume: false`) that is given the whole archive. Going on under the old id got no reply in another client's live test. Up to 1 MB goes with the offer, newest first, the rest in pages.
6. **An archive the service refuses must not cost the session.** The protocol is not published. If a connection that was offered one ends before the model did anything, with a refusal or with silence, the next one is made at once without it and with the text of the conversation, as before.
7. **Spoken words come from the archive.** The task in it holds what was said, as the service understood it. It goes into the bubble of what was said last; how it sounded stays.
8. **`live` hands over a whole task.** An agent says what it wants and what to report; it waits for the closing words. It is not a remote control of the model step by step, because that is the loop ADR-014 got rid of.
   - It is a conversation of its own, never the user's. While one runs, anybody else gets `LIVE_BUSY`.
   - It runs under **the agent's own token**, so its payment, delete and system rules and the app rules hold. A period without confirmations that the user gave the agent does not come along. It lifts neither a Stop nor a takeover.
   - Three seconds after the model is done the connection ends, and the page on the screen is the agent's to look at. The user pays for an open connection.
   - `live` is a switch on the Skydive page, on by default: the user signed in to use it, sees every task on that page with the agent's name on it, and can stop it.

## Consequences
- The archive has been checked against the notes and code of three open clients and our own tests, and the first real sessions that were offered one were accepted (Android 17 on an Honor phone, 2026-12-27). The protocol can change at any time; the log says when the service did not take an archive.
- Two agents cannot have the model at once: there is one background screen.
- A conversation that is gone on with sends its archive to the vendor again. The page has said since the beginning that what is said goes there.

The rules of the archive were learned from [skydive-linux-niri-dms](https://github.com/lihaoze123/skydive-linux-niri-dms), [freefall](https://github.com/colonelpanic8/freefall) and [ripcord](https://github.com/INotSleep/ripcord) (all MIT).
