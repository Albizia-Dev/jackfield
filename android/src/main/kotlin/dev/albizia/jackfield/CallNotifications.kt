package dev.albizia.jackfield

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import dev.albizia.jackfield.push.JackfieldActionReceiver
import dev.albizia.jackfield.store.CallEntity

internal class CallNotifications(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    init {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Calls", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null)
            },
        )
    }
    fun permitted() = NotificationManagerCompat.from(context).areNotificationsEnabled() && manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    fun show(call: CallEntity) {
        ContextCompat.startForegroundService(context, JackfieldCallService.showIntent(context, call))
    }
    fun end(callId: String) {
        manager.cancel(notificationId(callId))
        try { context.startService(JackfieldCallService.endIntent(context, callId)) } catch (_: IllegalStateException) { /* Nothing remains to stop. */ }
    }
    companion object {
        const val CHANNEL = "jackfield.calls.v2"
        fun notificationId(callId: String) = (callId.hashCode() and Int.MAX_VALUE).coerceAtLeast(1)
        fun build(context: Context, call: CallEntity) = build(context, call.callId, call.callerName, call.state)
        fun build(context: Context, callId: String, callerName: String, state: String): android.app.Notification {
            val person = Person.Builder().setName(callerName).setImportant(true).build()
            val incoming = state == "ringing"
            val decline = action(context, callId, if (incoming) "reject" else "end")
            val style = if (incoming) NotificationCompat.CallStyle.forIncomingCall(person, decline, action(context, callId, "answer"))
                else NotificationCompat.CallStyle.forOngoingCall(person, decline)
            val builder = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.sym_call_incoming)
                .setContentTitle(callerName)
                .setContentText(if (incoming) "Входящий звонок" else if (state == "connecting") "Соединение" else "Идёт разговор")
                .setCategory(NotificationCompat.CATEGORY_CALL).setOngoing(true).setStyle(style)
                .setContentIntent(openCallPendingIntent(context, callId))
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPriority(NotificationCompat.PRIORITY_HIGH)
            val notificationManager = context.getSystemService(NotificationManager::class.java)
            if (incoming && (Build.VERSION.SDK_INT < 34 || notificationManager.canUseFullScreenIntent())) {
                val fullScreenIntent = Intent(context, JackfieldIncomingCallActivity::class.java).apply {
                    data = Uri.Builder().scheme("jackfield").authority("incoming").appendPath(callId).build()
                    putExtra("callId", callId)
                    putExtra("callerName", callerName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                builder.setFullScreenIntent(
                    PendingIntent.getActivity(
                        context,
                        notificationId(callId),
                        fullScreenIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    ),
                    true,
                )
            }
            return builder.build()
        }
        private fun openCallPendingIntent(context: Context, callId: String): PendingIntent {
            val intent = Intent(Intent.ACTION_VIEW, callUri(callId, "call")).apply {
                setPackage(context.packageName)
                putExtra("callId", callId)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            return PendingIntent.getActivity(
                context,
                notificationId(callId),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        private fun callUri(callId: String, authority: String): Uri = Uri.Builder()
            .scheme("jackfield")
            .authority(authority)
            .appendPath(callId)
            .build()

        private fun action(context: Context, callId: String, action: String): PendingIntent {
            if (action in setOf("answer", "reject", "end")) {
                val intent = Intent(context, JackfieldAnswerActivity::class.java).apply {
                    data = Uri.Builder().scheme("jackfield").authority(action).appendPath(callId).build()
                    putExtra("callId", callId)
                    putExtra("action", action)
                }
                return PendingIntent.getActivity(
                    context,
                    notificationId(callId),
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }
            val intent = Intent(context, JackfieldActionReceiver::class.java).apply {
                this.action = action
                data = Uri.Builder().scheme("jackfield").authority("action").appendPath(callId).appendPath(action).build()
                putExtra("callId", callId)
            }
            return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
    }
}
