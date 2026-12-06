package app.lawnchair.nexus

import app.lawnchair.nexus.push.ChatNotice
import app.lawnchair.nexus.push.NexusPush
import app.lawnchair.nexus.push.PushStats
import app.lawnchair.nexus.push.decodeNexusPush
import app.lawnchair.nexus.push.parseChatNotice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What a push says, whatever carried it, and what push has counted. */
class NexusPushTest {

    @Test
    fun `what a push says is read the same whatever carried it`() {
        assertEquals(NexusPush.Notification("Nexus", "Hei på deg"), decodeNexusPush("Nexus", "Hei på deg"))
        assertEquals(NexusPush.Nudge(listOf(12)), decodeNexusPush("", """{"nexus":"banner","v":"0123456789ab","jobs":[12]}"""))
        assertEquals(NexusPush.CoderQuestions, decodeNexusPush("", """{"nexus":"coder","v":"0123456789ab"}"""))
    }

    @Test
    fun `a report, an approval and a check-in are read from their numbers`() {
        assertEquals(NexusPush.ChatReply(345), decodeNexusPush("", """{"nexus":"chat","m":345}"""))
        assertEquals(NexusPush.ApprovalWaiting(678), decodeNexusPush("", """{"nexus":"approval","f":678}"""))
        assertEquals(
            NexusPush.CoachCheckIn("ci-42", "Eir has a note for you"),
            decodeNexusPush("", """{"nexus":"coach","id":"ci-42","title":"Eir has a note for you"}"""),
        )
        assertEquals(NexusPush.Other, decodeNexusPush("", """{"nexus":"chat"}"""))
        assertEquals(NexusPush.Other, decodeNexusPush("", """{"nexus":"coach","id":""}"""))
    }

    @Test
    fun `what the server words a notice as is read, and its null is nothing`() {
        assertEquals(
            ChatNotice(12, "The Hindsight paper", null, "The Hindsight paper", "Your researcher is done.", null),
            parseChatNotice(
                """{"__className__":"ChatNotice","conversationId":12,"conversationTitle":"The Hindsight paper",""" +
                    """"title":"The Hindsight paper","text":"Your researcher is done."}""",
            ),
        )
        assertEquals(
            ChatNotice(7, "Nexus", "agent-1", "Robin waits for your approval", "run_command: rm", 1_765_000_000_000),
            parseChatNotice(
                """{"conversationId":7,"conversationTitle":"Nexus","agentId":"agent-1",""" +
                    """"title":"Robin waits for your approval","text":"run_command: rm",""" +
                    """"expiresAt":"2025-12-06T05:46:40.000Z"}""",
            ),
        )
        assertNull(parseChatNotice("null"))
        assertNull(parseChatNotice("""{"conversationId":0,"title":"x"}"""))
    }

    @Test
    fun `counts what the connection did and how long it stood`() {
        var clock = 0L
        val stats = PushStats { clock }
        clock = 10_000
        stats.opened()
        clock = 310_000
        stats.keepalive()
        clock = 400_000
        stats.message()
        clock = 500_000
        stats.lost("SocketTimeoutException")
        clock = 505_000
        stats.opened()
        clock = 605_000

        assertEquals(
            listOf(
                "push since=605s connected=true connectedFor=590s",
                "push opens=2 failures=1 keepalives=1 messages=1",
                "push lastEvent=100s ago lastFailure=SocketTimeoutException",
            ),
            stats.lines(),
        )
    }
}
