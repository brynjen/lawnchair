package app.lawnchair.nexus.push

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.util.Log
import app.lawnchair.nexus.NexusAppActivity
import app.lawnchair.nexus.NexusConfig
import app.lawnchair.nexus.chatRoute
import app.lawnchair.nexus.net.NexusClient
import java.net.URLEncoder
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * What the server's push says happened in one of this person's conversations while they were not
 * asking, as the server words it for them (`notification.chatNotice`, `notification.approvalNotice`).
 * [conversationTitle] heads the chat a tap opens; [agentId] is a direct session's agent;
 * [expiresAtMs] is when an approval stops waiting.
 */
data class ChatNotice(
    val conversationId: Int,
    val conversationTitle: String,
    val agentId: String?,
    val title: String,
    val text: String,
    val expiresAtMs: Long?,
)

/** The server's `ChatNotice`, or null for its `null` (not this person's, or no longer waiting). */
fun parseChatNotice(body: String): ChatNotice? {
    val json = runCatching { JSONObject(body.trim()) }.getOrNull() ?: return null
    val conversationId = json.optInt("conversationId")
    val title = json.optString("title")
    if (conversationId <= 0 || title.isEmpty()) return null
    return ChatNotice(
        conversationId = conversationId,
        conversationTitle = json.optString("conversationTitle").ifEmpty { title },
        agentId = json.optString("agentId").takeIf { !json.isNull("agentId") && it.isNotEmpty() },
        title = title,
        text = json.optString("text"),
        expiresAtMs = json.optString("expiresAt").takeIf { !json.isNull("expiresAt") && it.isNotEmpty() }
            ?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() },
    )
}

/**
 * The pushes that tell this person something happened in one of their conversations: the lead
 * reported a run they started ([NexusPush.ChatReply]), or a run waits for their approval
 * ([NexusPush.ApprovalWaiting]); and Eir's check-ins ([NexusPush.CoachCheckIn]). The first two carry a
 * number only, and what to show is asked of the server over the person's session.
 *
 * With the app in front, a reply or an approval is handed to it to drop down from the top for a
 * moment ([NexusAppActivity.showNotice]), not posted to the shade; otherwise it is a notification
 * whose tap opens the conversation. A check-in is always a notification, titled as the server
 * titled it, whose tap opens it in the app.
 */
object NexusChatNotices {
    private const val TAG = "NexusChatNotices"
    private const val REPLIES_CHANNEL = "nexus_replies"
    private const val APPROVALS_CHANNEL = "nexus_approvals"
    private const val COACH_CHANNEL = "nexus_coach"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun onChatReply(context: Context, messageId: Int): Job {
        val app = context.applicationContext
        return scope.launch {
            fetch(app, "chat") { base, key -> NexusClient().chatNotice(base, key, messageId) }
                ?.let { show(app, it, approval = false) }
        }
    }

    fun onApproval(context: Context, feedbackId: Int): Job {
        val app = context.applicationContext
        return scope.launch {
            fetch(app, "approval") { base, key -> NexusClient().approvalNotice(base, key, feedbackId) }
                ?.let { show(app, it, approval = true, key = "nexus-approval:$feedbackId") }
        }
    }

    fun onCoachCheckIn(context: Context, id: String, title: String) {
        val app = context.applicationContext
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(COACH_CHANNEL, "Eir's check-ins", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Eir has a note for you"
            },
        )
        val notificationId = "nexus-coach:$id".hashCode()
        val route = "/coach?checkIn=${URLEncoder.encode(id, Charsets.UTF_8)}"
        manager.notify(
            notificationId,
            Notification.Builder(app, COACH_CHANNEL)
                .setSmallIcon(com.android.launcher3.R.drawable.ic_nexus_status)
                .setContentTitle(title.ifEmpty { "Eir has a note for you" })
                .setAutoCancel(true)
                .setContentIntent(
                    PendingIntent.getActivity(
                        app,
                        notificationId,
                        NexusAppActivity.routeIntent(app, route),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    ),
                )
                .build(),
        )
        Log.i(TAG, "coach_check_in_shown")
    }

    private suspend fun fetch(
        app: Context,
        what: String,
        ask: suspend (base: String, key: String) -> ChatNotice?,
    ): ChatNotice? {
        val status = NexusConfig.read(app)
        if (!status.enabled) return null
        return runCatching { ask(status.serverUrl, status.authKey) }
            .onFailure { Log.w(TAG, "${what}_notice_fetch_failed ${it.javaClass.simpleName}") }
            .getOrNull()
    }

    /**
     * [notice] dropped down in the app when it is in front, else posted: one notification per
     * conversation for the lead's reports (the latest replaces the one before), one per [key] for an
     * approval, which goes when the approval stops waiting.
     */
    private fun show(app: Context, notice: ChatNotice, approval: Boolean, key: String? = null) {
        val expiresInMs = notice.expiresAtMs?.let { it - System.currentTimeMillis() }
        if (expiresInMs != null && expiresInMs <= 0) return
        val route = chatRoute(notice.conversationId, notice.conversationTitle, notice.agentId)
        if (NexusAppActivity.showNotice(notice.title, notice.text, route, notice.conversationId)) {
            Log.i(TAG, "notice_in_app approval=$approval")
            return
        }
        val manager = app.getSystemService(NotificationManager::class.java)
        val channel = if (approval) APPROVALS_CHANNEL else REPLIES_CHANNEL
        manager.createNotificationChannel(
            if (approval) {
                NotificationChannel(channel, "Approvals waiting", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "A run you started waits for your approval"
                }
            } else {
                NotificationChannel(channel, "Reports from Nexus", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Nexus reports a run you started"
                }
            },
        )
        val notificationId = (key ?: "nexus-chat:${notice.conversationId}").hashCode()
        manager.notify(
            notificationId,
            Notification.Builder(app, channel)
                .setSmallIcon(com.android.launcher3.R.drawable.ic_nexus_status)
                .setContentTitle(notice.title)
                .setContentText(notice.text.take(160))
                .setStyle(Notification.BigTextStyle().bigText(notice.text))
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setShowWhen(true)
                .setAutoCancel(true)
                .setContentIntent(
                    PendingIntent.getActivity(
                        app,
                        notificationId,
                        NexusAppActivity.chatIntent(
                            app,
                            notice.conversationId,
                            notice.conversationTitle,
                            notice.agentId,
                        ),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    ),
                )
                .apply { if (expiresInMs != null) setTimeoutAfter(expiresInMs) }
                .build(),
        )
        Log.i(TAG, "notice_posted approval=$approval")
    }
}
