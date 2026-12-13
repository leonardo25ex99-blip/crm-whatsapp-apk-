package mx.leonardo.crmwa

import android.app.Notification
import android.app.Person
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Lee las notificaciones de WhatsApp y WhatsApp Business en tiempo real
 * y guarda cada mensaje recibido en el CRM (solo en el celular principal).
 */
class WaListener : NotificationListenerService() {

    companion object {
        const val ACTION_NEW = "mx.leonardo.crmwa.NUEVO_MENSAJE"
        private val PKGS = setOf("com.whatsapp", "com.whatsapp.w4b")
        private val NOISE = Regex(
            "^(\\d+ (new )?messages?( from \\d+ chats)?|\\d+ mensajes? nuevos?.*|\\d+ mensajes? de \\d+ chats|checking for new messages|buscando mensajes nuevos.*|whatsapp web.*)$",
            RegexOption.IGNORE_CASE
        )

        /** Acción "Responder" de la última notificación de cada cliente (id del contacto → acción). */
        private val replies = ConcurrentHashMap<Long, Notification.Action>()

        fun canReply(contactId: Long) = replies.containsKey(contactId)

        /** Envía un texto usando la respuesta rápida de WhatsApp. Regresa false si no hay forma. */
        fun reply(ctx: Context, contactId: Long, text: String): Boolean {
            val action = replies[contactId] ?: return false
            val inputs = action.remoteInputs ?: return false
            return try {
                val intent = Intent()
                val results = Bundle()
                inputs.forEach { results.putCharSequence(it.resultKey, text) }
                RemoteInput.addResultsToIntent(inputs, intent, results)
                action.actionIntent.send(ctx, 0, intent)
                true
            } catch (e: Exception) {
                replies.remove(contactId)
                false
            }
        }

        private fun replyAction(n: Notification): Notification.Action? {
            val all = (n.actions?.toList() ?: emptyList()) + Notification.WearableExtender(n).actions
            return all.firstOrNull { a -> a.remoteInputs?.any { it.allowFreeFormInput } == true }
        }

        fun isEnabled(ctx: Context): Boolean {
            val flat = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners") ?: return false
            val me = ComponentName(ctx, WaListener::class.java).flattenToString()
            return flat.split(":").any { it == me || it.startsWith(ctx.packageName + "/") }
        }
    }

    private val exec = Executors.newSingleThreadExecutor()

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        try { process(sbn) } catch (e: Exception) { }
    }

    private fun process(sbn: StatusBarNotification) {
        if (sbn.packageName !in PKGS) return
        if (Prefs.mode(this) == "client") return  // solo el celular principal guarda mensajes
        val n = sbn.notification ?: return
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val ex = n.extras ?: return
        if (ex.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false)) return

        val sid = n.shortcutId ?: ""
        if (sid.endsWith("@g.us") || sid.endsWith("@broadcast") || sid.endsWith("@newsletter") || sid.startsWith("status")) return

        val title = (ex.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE) ?: ex.getCharSequence(Notification.EXTRA_TITLE))
            ?.toString()?.trim() ?: return
        if (title.isEmpty() || title.equals("WhatsApp", true) || title.equals("WhatsApp Business", true)) return
        // Grupos viejos: "Grupo: Persona" o "Persona @ Grupo"
        if (ex.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE) == null && (title.contains(": ") || title.contains(" @ "))) return

        // Número: del identificador del chat, de la lista de personas o del título
        var phone = if (sid.endsWith("@s.whatsapp.net") || sid.endsWith("@c.us")) sid.substringBefore("@").filter { it.isDigit() } else ""
        if (phone.isEmpty() && Build.VERSION.SDK_INT >= 28) {
            @Suppress("DEPRECATION")
            val people = ex.getParcelableArrayList<Person>(Notification.EXTRA_PEOPLE_LIST)
            people?.forEach { p ->
                val uri = p.uri ?: return@forEach
                if (phone.isEmpty() && uri.startsWith("tel:")) phone = uri.removePrefix("tel:").filter { it.isDigit() }
            }
        }
        if (phone.isEmpty() && title.all { it.isDigit() || it in "+ -()" } && title.count { it.isDigit() } >= 10) {
            phone = title.filter { it.isDigit() }
        }

        // Mensajes (estilo conversación) o texto simple
        val found = mutableListOf<Pair<Long, String>>()
        @Suppress("DEPRECATION")
        val arr = ex.getParcelableArray(Notification.EXTRA_MESSAGES)
        if (arr != null && arr.isNotEmpty()) {
            for (item in arr) {
                val b = item as? Bundle ?: continue
                val text = b.getCharSequence("text")?.toString()?.trim() ?: continue
                @Suppress("DEPRECATION")
                val fromOther = b.getCharSequence("sender") != null || b.get("sender_person") != null
                if (!fromOther) continue  // mensajes que mandaste tú
                found.add(b.getLong("time", sbn.postTime) to text)
            }
        } else {
            val text = (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: ex.getCharSequence(Notification.EXTRA_TEXT))
                ?.toString()?.trim() ?: return
            found.add(sbn.postTime to text)
        }
        val msgs = found.filter { it.second.isNotEmpty() && !NOISE.matches(it.second) }
        if (msgs.isEmpty()) return

        // Evitar duplicados: WhatsApp vuelve a publicar los mensajes anteriores en cada aviso
        val key = (if (sid.isNotEmpty()) sid else title).take(80)
        val seen = getSharedPreferences("wa_seen", Context.MODE_PRIVATE)
        val lastTs = seen.getLong("t_$key", 0L)
        val lastText = seen.getString("x_$key", "") ?: ""
        val fresh = msgs.filter { (t, txt) -> t > lastTs || (t == lastTs && txt != lastText) }
            .filter { (t, txt) -> !(txt == lastText && t - lastTs < 60_000L && arr == null) }
        if (fresh.isEmpty()) {
            val action = replyAction(n) ?: return
            val app = applicationContext
            exec.execute {
                try {
                    val tail = phone.takeLast(10)
                    val c = Local.findForChat(app, phone, title)
                    if (c != null && (tail.isEmpty() || c.phone.filter { it.isDigit() }.endsWith(tail) || c.name.equals(title, true))) replies[c.id] = action
                } catch (e: Exception) { }
            }
            return
        }
        val newest = fresh.maxByOrNull { it.first }!!
        seen.edit().putLong("t_$key", maxOf(lastTs, newest.first)).putString("x_$key", newest.second).apply()

        val app = applicationContext
        val action = replyAction(n)
        exec.execute {
            try {
                var cid = 0L
                fresh.sortedBy { it.first }.forEach { (t, txt) -> cid = Local.incoming(app, phone, title, txt, t) }
                if (cid > 0 && action != null) replies[cid] = action
                Reminders.ensureChannel(app)
                app.sendBroadcast(Intent(ACTION_NEW).setPackage(app.packageName))
            } catch (e: Exception) { }
        }
    }

    override fun onDestroy() {
        exec.shutdown()
        super.onDestroy()
    }
}
