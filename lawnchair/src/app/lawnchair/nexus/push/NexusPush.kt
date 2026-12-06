package app.lawnchair.nexus.push

import org.json.JSONObject

/**
 * What a push says once its transport has handed it over: Nexus's own, whatever carried it
 * (docs/features/push.md in nexus, "The contract"). FCM ([NexusFcmService]) hands over a data
 * message's `title` and `body` to [decodeNexusPush].
 */
sealed interface NexusPush {
    /** A notification to show: today only the admin page's test tab sends one. */
    data class Notification(val title: String, val text: String) : NexusPush

    /**
     * The server's word that the banner changed: never shown. [jobs] are the jobs that left the card,
     * whose end may be a notification for this person.
     */
    data class Nudge(val jobs: List<Int>) : NexusPush

    /**
     * The server's word that the questions this person's coding agents wait on changed: never
     * shown. The phone asks for them over the sealed coder route ([app.lawnchair.nexus.coder]).
     */
    data object CoderQuestions : NexusPush

    /**
     * The server's word that the cards waiting on the household in nexus-cyber changed: never
     * shown. The phone asks for them over the sealed cyber route ([app.lawnchair.nexus.cyber]).
     */
    data object CyberCards : NexusPush

    /** A word of Nexus's own that this build does not know: not a notification either. */
    data object Other : NexusPush
}

fun decodeNexusPush(title: String, body: String): NexusPush {
    val word = if (body.startsWith("{")) runCatching { JSONObject(body) }.getOrNull() else null
    return when {
        word?.optString("nexus") == "banner" -> {
            val jobs = word.optJSONArray("jobs")
            NexusPush.Nudge(List(jobs?.length() ?: 0) { jobs!!.optInt(it) })
        }
        word?.optString("nexus") == "coder" -> NexusPush.CoderQuestions
        word?.optString("nexus") == "cyber" -> NexusPush.CyberCards
        word?.has("nexus") == true -> NexusPush.Other
        else -> NexusPush.Notification(title, body)
    }
}

/**
 * What push has done since the launcher process started. FCM's shared connection is Play Services',
 * not Nexus's, so only [messages] is counted here; opens, failures and the time connected stay at
 * zero, as a power recording's `pushCounts` then says. Read with
 * `adb shell dumpsys activity service NexusFcmService`.
 */
class PushStats(private val now: () -> Long = System::currentTimeMillis) {
    companion object {
        /** The launcher process's own: a power recording reads it at both ends and takes the difference. */
        val process = PushStats()
    }

    private val startedAt = now()
    private var connectedAt = 0L
    private var connectedMs = 0L
    var opens = 0
        private set
    var failures = 0
        private set
    var keepalives = 0
        private set
    var messages = 0
        private set
    private var lastEventAt = 0L
    private var lastFailure = ""

    @Synchronized
    fun opened() {
        opens++
        connectedAt = now()
        lastEventAt = connectedAt
    }

    @Synchronized
    fun keepalive() {
        keepalives++
        lastEventAt = now()
    }

    @Synchronized
    fun message() {
        messages++
        lastEventAt = now()
    }

    /** The connection is gone, for [reason] (an exception's class, a close code: never content). */
    @Synchronized
    fun lost(reason: String) {
        if (connectedAt > 0) connectedMs += now() - connectedAt
        connectedAt = 0
        failures++
        lastFailure = reason
    }

    /** How long the connection has stood in all, in seconds. */
    @Synchronized
    fun connectedSeconds(): Long = (connectedMs + if (connectedAt > 0) now() - connectedAt else 0) / 1000

    @Synchronized
    fun lines(): List<String> {
        val at = now()
        val connected = connectedMs + if (connectedAt > 0) at - connectedAt else 0
        return listOf(
            "push since=${(at - startedAt) / 1000}s connected=${connectedAt > 0} connectedFor=${connected / 1000}s",
            "push opens=$opens failures=$failures keepalives=$keepalives messages=$messages",
            "push lastEvent=${if (lastEventAt > 0) "${(at - lastEventAt) / 1000}s ago" else "never"} " +
                "lastFailure=${lastFailure.ifEmpty { "none" }}",
        )
    }
}
