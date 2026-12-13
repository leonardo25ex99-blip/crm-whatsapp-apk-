package mx.leonardo.crmwa

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

object Reminders {
    const val CHANNEL = "seguimientos"

    fun ensureChannel(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Seguimientos", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Avisos de seguimiento a clientes"
                }
            )
        }
    }

    private fun pending(ctx: Context, id: Long): PendingIntent =
        PendingIntent.getBroadcast(
            ctx, id.toInt(),
            Intent(ctx, ReminderReceiver::class.java).putExtra("id", id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    fun schedule(ctx: Context, c: Contact) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        val pi = pending(ctx, c.id)
        if (c.followup <= System.currentTimeMillis()) {
            am.cancel(pi); return
        }
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, c.followup, pi)
    }

    fun cancel(ctx: Context, id: Long) {
        ctx.getSystemService(AlarmManager::class.java).cancel(pending(ctx, id))
    }

    fun rescheduleAll(ctx: Context) {
        val now = System.currentTimeMillis()
        Db.get(ctx).contacts().filter { it.followup > now }.forEach { schedule(ctx, it) }
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            Reminders.rescheduleAll(ctx); return
        }
        val id = intent.getLongExtra("id", -1L)
        val c = Db.get(ctx).contact(id) ?: return
        if (c.followup == 0L) return
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return

        Reminders.ensureChannel(ctx)
        val open = PendingIntent.getActivity(
            ctx, id.toInt(),
            Intent(ctx, MainActivity::class.java)
                .putExtra("contact_id", id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val text = if (c.notes.isNotBlank()) c.notes.take(120) else "Toca para ver el contacto y escribirle"
        val n = Notification.Builder(ctx, Reminders.CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("Seguimiento: ${c.name}")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        ctx.getSystemService(NotificationManager::class.java).notify(id.toInt(), n)
    }
}
