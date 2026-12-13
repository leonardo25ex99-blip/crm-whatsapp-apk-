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
import org.json.JSONArray
import org.json.JSONObject

/**
 * Avisos de seguimiento. Solo se programan para los contactos asignados
 * al usuario de este celular. Se guarda una copia para reprogramarlos
 * después de reiniciar el teléfono.
 */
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

    private fun pending(ctx: Context, id: Long, name: String, notes: String): PendingIntent =
        PendingIntent.getBroadcast(
            ctx, id.toInt(),
            Intent(ctx, ReminderReceiver::class.java)
                .putExtra("id", id).putExtra("name", name).putExtra("notes", notes),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun schedule(ctx: Context, id: Long, name: String, notes: String, at: Long) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending(ctx, id, name, notes))
    }

    private fun cancel(ctx: Context, id: Long) {
        ctx.getSystemService(AlarmManager::class.java).cancel(pending(ctx, id, "", ""))
    }

    /** Deja programados exactamente los seguimientos futuros de esta lista. */
    @Synchronized
    fun sync(ctx: Context, mine: List<Contact>) {
        val now = System.currentTimeMillis()
        val future = mine.filter { it.followup > now }
        val old = try { JSONArray(Prefs.reminders(ctx)) } catch (e: Exception) { JSONArray() }
        val keep = future.map { it.id }.toSet()
        for (i in 0 until old.length()) {
            val id = old.getJSONObject(i).optLong("id")
            if (id !in keep) cancel(ctx, id)
        }
        val out = JSONArray()
        future.forEach { c ->
            schedule(ctx, c.id, c.name, c.notes, c.followup)
            out.put(JSONObject().put("id", c.id).put("name", c.name).put("notes", c.notes.take(200)).put("at", c.followup))
        }
        Prefs.setReminders(ctx, out.toString())
    }

    fun rescheduleSaved(ctx: Context) {
        val now = System.currentTimeMillis()
        val arr = try { JSONArray(Prefs.reminders(ctx)) } catch (e: Exception) { return }
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val at = o.optLong("at")
            if (at > now) schedule(ctx, o.optLong("id"), o.optString("name"), o.optString("notes"), at)
        }
    }

    fun clearAll(ctx: Context) {
        sync(ctx, emptyList())
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            Reminders.rescheduleSaved(ctx); return
        }
        val id = intent.getLongExtra("id", -1L)
        if (id <= 0) return
        val name = intent.getStringExtra("name") ?: "Cliente"
        val notes = intent.getStringExtra("notes") ?: ""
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
        val text = if (notes.isNotBlank()) notes.take(120) else "Toca para ver el contacto y escribirle"
        val n = Notification.Builder(ctx, Reminders.CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("Seguimiento: $name")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        ctx.getSystemService(NotificationManager::class.java).notify(id.toInt(), n)
    }
}
