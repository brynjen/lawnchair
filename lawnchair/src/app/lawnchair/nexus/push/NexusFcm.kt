package app.lawnchair.nexus.push

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import app.lawnchair.nexus.NexusAppActivity
import app.lawnchair.nexus.NexusBannerSync
import app.lawnchair.nexus.NexusConfig
import app.lawnchair.nexus.coder.NexusCoderQuestions
import app.lawnchair.nexus.cyber.NexusCyberCards
import app.lawnchair.nexus.net.NexusClient
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import java.io.FileDescriptor
import java.io.PrintWriter
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Nexus's push through Firebase Cloud Messaging: the phone's one shared Play Services connection
 * carries it, so Nexus holds no socket and runs no service of its own while it waits (docs/features/push.md
 * in nexus). The server sends data messages only; each message's `title` and `body` go to
 * [decodeNexusPush], and what it says is done here as it was for every transport before.
 *
 * A nudge's fetch is waited for before this returns: once it has, the system may freeze the process.
 */
class NexusFcmService : FirebaseMessagingService() {

    override fun onMessageReceived(message: RemoteMessage) {
        if (!NexusPushTrigger.wanted(this)) return
        PushStats.process.message()
        val data = message.data
        // Each kind is shown only while its own switch in the app is on (NexusPushKinds).
        fun wants(kind: String) = NexusPushKinds.wanted(this, kind)
        val work: Job? = when (val push = decodeNexusPush(data["title"].orEmpty(), data["body"].orEmpty())) {
            is NexusPush.Notification -> {
                postPushNotification(this, message.messageId ?: push.text, push.title, push.text)
                null
            }
            // The banner follows the box whatever is switched off; only a job's end is a notification.
            is NexusPush.Nudge -> NexusBannerSync.onNudge(this, if (wants("jobs")) push.jobs else emptyList())
            NexusPush.CoderQuestions -> if (wants("coder")) NexusCoderQuestions.onNudge(this) else null
            NexusPush.CyberCards -> if (wants("cyber")) NexusCyberCards.onNudge(this) else null
            is NexusPush.ChatReply ->
                if (wants("reports")) NexusChatNotices.onChatReply(this, push.messageId) else null
            is NexusPush.ApprovalWaiting ->
                if (wants("approvals")) NexusChatNotices.onApproval(this, push.feedbackId) else null
            is NexusPush.CoachCheckIn -> {
                if (wants("coach")) NexusChatNotices.onCoachCheckIn(this, push.id, push.title)
                null
            }
            NexusPush.Other -> null
        }
        // On FCM's own worker thread, which may be held this long.
        if (work != null) runBlocking { withTimeoutOrNull(FETCH_WAIT_MS) { work.join() } }
    }

    /** FCM replaced this phone's token: the server is told the new one. */
    override fun onNewToken(token: String) {
        NexusPushTrigger.sync(this)
    }

    /** `adb shell dumpsys activity service NexusFcmService`: counts, never a message's text. */
    override fun dump(fd: FileDescriptor?, writer: PrintWriter, args: Array<out String>?) {
        PushStats.process.lines().forEach(writer::println)
        writer.println("push wanted=${NexusPushTrigger.wanted(this)} registered=${NexusPushTrigger.registered(this)}")
        writer.println("banner nudges=${NexusBannerSync.nudges} fetches=${NexusBannerSync.fetches}")
    }

    private companion object {
        const val FETCH_WAIT_MS = 15_000L
    }
}

private const val MESSAGE_CHANNEL = "nexus_push"

/**
 * A notification from Nexus: one the admin page's test tab sent, or a job's end the server worded for
 * this person. One for each [key]; a tap opens the app.
 */
fun postPushNotification(context: Context, key: String, title: String, text: String) {
    val manager = context.getSystemService(NotificationManager::class.java)
    manager.createNotificationChannel(
        NotificationChannel(MESSAGE_CHANNEL, "Notifications from Nexus", NotificationManager.IMPORTANCE_DEFAULT),
    )
    val open = PendingIntent.getActivity(
        context,
        2,
        Intent(context, NexusAppActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
    manager.notify(
        key.hashCode(),
        Notification.Builder(context, MESSAGE_CHANNEL)
            .setSmallIcon(com.android.launcher3.R.drawable.ic_nexus_status)
            .setContentTitle(title.ifEmpty { "Nexus" })
            .setContentText(text.take(160))
            .setStyle(Notification.BigTextStyle().bigText(text.take(600)))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build(),
    )
}

/**
 * Keeps this phone's FCM token with the server while it is wanted: a person is signed in and the
 * app's saved `settings.push.enabled` is not false. Run when the setting changes, when the launcher
 * starts, whenever the home screen or the app comes to the front, and when FCM gives a new token.
 * The server is told only when the token or the account changed. When push is not wanted the token
 * is taken back from the server and deleted on the phone, so FCM forgets it too.
 *
 * A build with no Firebase app (no google-services.json beside the launcher's build.gradle) has no
 * push, and says so in the log.
 */
object NexusPushTrigger {
    private const val TAG = "NexusPush"
    private const val FILE = "FlutterSharedPreferences"
    const val KEY = "flutter.settings.push.enabled"
    private const val PREFS = "nexus_push"

    // What the server was last told: the token, and the server and person it was told for.
    private const val KEY_TOKEN = "fcmToken"
    private const val KEY_FOR = "fcmTokenFor"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncing = Mutex()

    // Held so the listener is not garbage collected.
    private var listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null

    fun watch(context: Context) {
        val app = context.applicationContext
        if (listener != null) return
        val l = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == KEY) sync(app)
        }
        listener = l
        app.getSharedPreferences(FILE, Context.MODE_PRIVATE).registerOnSharedPreferenceChangeListener(l)
        sync(app)
    }

    fun wanted(context: Context): Boolean =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY, true) &&
            NexusConfig.read(context).enabled

    fun registered(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TOKEN, null) != null

    fun sync(context: Context) {
        val app = context.applicationContext
        if (FirebaseApp.getApps(app).isEmpty()) {
            Log.i(TAG, "push_no_firebase")
            return
        }
        scope.launch {
            syncing.withLock {
                runCatching { if (wanted(app)) register(app) else unregister(app) }
                    .onFailure { Log.w(TAG, "push_sync_failed ${it.javaClass.simpleName}") }
            }
        }
    }

    private suspend fun register(app: Context) {
        val status = NexusConfig.read(app)
        val token = Tasks.await(FirebaseMessaging.getInstance().token)
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // The person's key itself is not kept here: a digest says as well whether it changed.
        val owner = MessageDigest.getInstance("SHA-256")
            .digest("${status.serverUrl} ${status.authKey}".toByteArray())
            .joinToString("") { "%02x".format(it) }
        if (prefs.getString(KEY_TOKEN, null) == token && prefs.getString(KEY_FOR, null) == owner) return
        NexusClient().registerPushToken(status.serverUrl, status.authKey, token)
        prefs.edit().putString(KEY_TOKEN, token).putString(KEY_FOR, owner).apply()
        Log.i(TAG, "push_registered")
    }

    private suspend fun unregister(app: Context) {
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val token = prefs.getString(KEY_TOKEN, null) ?: return
        val status = NexusConfig.read(app)
        // Signed out, the server cannot be asked; the token deleted below is forgotten there at the
        // next push, when FCM answers that it no longer knows it.
        if (status.enabled) {
            runCatching { NexusClient().unregisterPushToken(status.serverUrl, status.authKey, token) }
        }
        Tasks.await(FirebaseMessaging.getInstance().deleteToken())
        prefs.edit().remove(KEY_TOKEN).remove(KEY_FOR).apply()
        Log.i(TAG, "push_unregistered")
    }
}

/**
 * The app's switch for each kind of notification (Settings → Notifications, `PushKind` in
 * nexus_mobile), saved as `settings.push.<kind>`: `reports`, `approvals`, `coach`, `coder`, `jobs`,
 * `cyber`. A kind is shown unless its switch was turned off.
 */
object NexusPushKinds {
    fun wanted(context: Context, kind: String): Boolean =
        context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
            .getBoolean("flutter.settings.push.$kind", true)
}

/**
 * Switches push on or off from a computer, for a battery measurement with it and one without:
 * `adb shell am broadcast -n <package>/app.lawnchair.nexus.push.NexusPushSwitch --ez on false`.
 * Only the shell may send it (the receiver asks for the DUMP permission).
 */
class NexusPushSwitch : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val on = intent.getBooleanExtra("on", true)
        context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
            .edit().putBoolean(NexusPushTrigger.KEY, on).apply()
        NexusPushTrigger.sync(context)
        Log.i("NexusPush", "push_switch on=$on")
    }
}
