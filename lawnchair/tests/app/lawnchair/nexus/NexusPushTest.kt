package app.lawnchair.nexus

import app.lawnchair.nexus.push.NexusPush
import app.lawnchair.nexus.push.PushStats
import app.lawnchair.nexus.push.decodeNexusPush
import org.junit.Assert.assertEquals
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
