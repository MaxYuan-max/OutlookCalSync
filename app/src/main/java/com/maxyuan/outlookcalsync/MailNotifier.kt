package com.maxyuan.outlookcalsync

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

object MailNotifier {
    private const val CHANNEL = "mail_updates"
    private const val NOTIF_ID = 1040
    const val ACTION_MARK_READ = "com.maxyuan.outlookcalsync.ACTION_MAIL_MARK_READ"
    const val EXTRA_MESSAGE_IDS = "mail_message_ids"

    internal fun notifyNewMail(ctx: Context, newlyArrived: List<CachedMailMessage>) {
        if (newlyArrived.isEmpty()) return
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return

        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Outlook 邮件提醒", NotificationManager.IMPORTANCE_DEFAULT),
        )

        val ids = newlyArrived.map { it.id }.toTypedArray()
        val markReadIntent = Intent(ctx, MailNotificationActionReceiver::class.java)
            .setAction(ACTION_MARK_READ)
            .putExtra(EXTRA_MESSAGE_IDS, ids)
        val markReadPi = PendingIntent.getBroadcast(
            ctx,
            NOTIF_ID + 1,
            markReadIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = if (newlyArrived.size == 1) {
            val msg = newlyArrived.first()
            val leafFolder = msg.folderPath.substringAfterLast(" / ").ifBlank { "Outlook" }
            val openIntent = Intent(ctx, MailDetailActivity::class.java)
                .putExtra(MailDetailActivity.EXTRA_MESSAGE_ID, msg.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            val openPi = PendingIntent.getActivity(
                ctx,
                NOTIF_ID,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val preview = msg.bodyPreview.ifBlank { "(无正文预览)" }
            Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_email)
                .setContentTitle("${msg.fromName} · $leafFolder")
                .setContentText(msg.subject)
                .setStyle(Notification.BigTextStyle().bigText("${msg.subject}\n$preview"))
                .setContentIntent(openPi)
                .setAutoCancel(true)
                .addAction(
                    Notification.Action.Builder(null, "标为已读", markReadPi).build(),
                )
        } else {
            val openIntent = Intent(ctx, MailActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            val openPi = PendingIntent.getActivity(
                ctx,
                NOTIF_ID,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val style = Notification.InboxStyle()
                .setBigContentTitle("收到 ${newlyArrived.size} 封新邮件")
                .setSummaryText("Outlook 邮件")
            for (msg in newlyArrived.take(6)) {
                style.addLine("${msg.fromName}: ${msg.subject}")
            }
            val first = newlyArrived.first()
            Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_email)
                .setContentTitle("收到 ${newlyArrived.size} 封新邮件")
                .setContentText("${first.fromName}: ${first.subject}")
                .setStyle(style)
                .setContentIntent(openPi)
                .setAutoCancel(true)
                .addAction(
                    Notification.Action.Builder(null, "全部标为已读", markReadPi).build(),
                )
        }

        nm.notify(NOTIF_ID, builder.build())
    }

    fun clear(ctx: Context) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(NOTIF_ID)
    }
}

class MailNotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != MailNotifier.ACTION_MARK_READ) return
        val ids = intent.getStringArrayExtra(MailNotifier.EXTRA_MESSAGE_IDS)?.filter { it.isNotEmpty() }.orEmpty()
        if (ids.isNotEmpty()) {
            MailStore.updateReadState(context) { MailPolicy.markRead(it, ids) }
            SecureStore(context).mailReadStateUpdatedAt = System.currentTimeMillis()
        }
        MailNotifier.clear(context)
    }
}
