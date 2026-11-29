package app.tapir.agent.notices

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.tapir.agent.MainActivity
import app.tapir.agent.R
import app.tapir.agent.core.AgentNotification

/** The short kind text: the system notification's title. */
internal fun noticeTitleRes(kind: NoticeKind): Int = when (kind) {
    NoticeKind.QUESTION -> R.string.alert_title_question
    NoticeKind.CONFIRM -> R.string.alert_title_confirm
    NoticeKind.APP_ACCESS -> R.string.alert_title_app_access
    NoticeKind.HAND_OVER -> R.string.alert_title_hand_over
    NoticeKind.PAUSED -> R.string.alert_title_paused
    NoticeKind.DONE -> R.string.alert_title_done
    NoticeKind.NOT_DONE -> R.string.alert_title_not_done
}

/**
 * Puts each event in the inbox ([store]) and, while no Tapir activity is resumed, posts it as a
 * system notification on the "Task alerts" channel (tap opens the chat). Nothing is posted
 * without the notification permission, and never a screenshot. Main thread.
 *
 * @param inFront a Tapir activity is resumed: the user sees the event in Tapir itself.
 * @param floatingChatShown direct control's floating chat is on screen and shows the same thing.
 * @param conversation the open conversation, where the task is: a tap on the event opens it.
 */
internal class TaskAlerts(
    context: Context,
    private val store: NoticeStore,
    private val inFront: () -> Boolean,
    private val floatingChatShown: () -> Boolean,
    private val conversation: () -> String? = { null },
) : NoticeSink {
    private val app = context.applicationContext

    init {
        val channel = NotificationChannel(CHANNEL_ID, app.getString(R.string.notification_channel_alerts), NotificationManager.IMPORTANCE_HIGH)
            .apply { description = app.getString(R.string.notification_channel_alerts_description) }
        app.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    override fun notice(kind: NoticeKind, text: String) = notice(kind, text, null)

    /** The inbox keeps [text] (what the chat showed); [alert], if given, is what the system notification says. */
    override fun notice(kind: NoticeKind, text: String, alert: AlertText?) {
        val t = text.trim()
        if (t.isEmpty()) return
        val front = inFront()
        val from = conversation()
        store.add(kind, t, read = front, conversation = from)
        if (front || floatingChatShown()) return
        val waits = kind.waitsForUser
        val title = alert?.title ?: app.getString(noticeTitleRes(kind))
        val body = alert?.text ?: t
        val n = NotificationCompat.Builder(app, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tapir_screen)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            // Channel importance decides on Android 8+; the priority is for the record.
            .setPriority(if (waits) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(if (waits) NotificationCompat.CATEGORY_REMINDER else NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setContentIntent(MainActivity.openChatPendingIntent(app, from))
            .build()
        if (waits) cancel(FINISHED_ID) else cancel(WAITING_ID)
        AgentNotification.post(app, if (waits) WAITING_ID else FINISHED_ID, n)
    }

    /** The user answered or continued (the task works again, or ended). */
    fun cancelWaiting() = cancel(WAITING_ID)

    /** Tapir was opened, or the inbox was deleted. */
    fun cancelAll() {
        cancel(WAITING_ID)
        cancel(FINISHED_ID)
    }

    private fun cancel(id: Int) = NotificationManagerCompat.from(app).cancel(id)

    companion object {
        const val CHANNEL_ID = "tapir_task_alerts"
        private const val WAITING_ID = 0x7a94
        private const val FINISHED_ID = 0x7a95
    }
}
