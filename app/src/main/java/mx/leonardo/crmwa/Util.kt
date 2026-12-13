package mx.leonardo.crmwa

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.InputType
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

object C {
    val GREEN = 0xFF25D366.toInt()
    val DARK = 0xFF075E54.toInt()
    val TEAL = 0xFF128C7E.toInt()
    val BG = 0xFFF0F2F5.toInt()
    val CARD = 0xFFFFFFFF.toInt()
    val TEXT = 0xFF111B21.toInt()
    val MUTED = 0xFF667781.toInt()
    val RED = 0xFFE53935.toInt()
    val ORANGE = 0xFFFB8C00.toInt()
    val COLUMN = 0xFFE3E7EA.toInt()
    val LINE = 0xFFE9EDEF.toInt()
    val WHITE = 0xFFFFFFFF.toInt()
}

object Prefs {
    private fun sp(ctx: Context) = ctx.getSharedPreferences("crm", Context.MODE_PRIVATE)
    fun cc(ctx: Context): String = sp(ctx).getString("cc", "52") ?: "52"
    fun setCc(ctx: Context, v: String) = sp(ctx).edit().putString("cc", v).apply()
    /** "" = automático, "com.whatsapp", "com.whatsapp.w4b" */
    fun waPkg(ctx: Context): String = sp(ctx).getString("wa_pkg", "") ?: ""
    fun setWaPkg(ctx: Context, v: String) = sp(ctx).edit().putString("wa_pkg", v).apply()
    fun business(ctx: Context): String = sp(ctx).getString("business", "") ?: ""
    fun setBusiness(ctx: Context, v: String) = sp(ctx).edit().putString("business", v).apply()
    fun server(ctx: Context): String = sp(ctx).getString("server", "") ?: ""
    fun setServer(ctx: Context, v: String) = sp(ctx).edit().putString("server", v).apply()
    fun token(ctx: Context): String = sp(ctx).getString("token", "") ?: ""
    fun setToken(ctx: Context, v: String) = sp(ctx).edit().putString("token", v).apply()
    fun lastUser(ctx: Context): String = sp(ctx).getString("last_user", "") ?: ""
    fun setLastUser(ctx: Context, v: String) = sp(ctx).edit().putString("last_user", v).apply()
    /** "local" = este celular guarda los datos; "client" = se conecta al celular principal */
    fun mode(ctx: Context): String = sp(ctx).getString("mode", "local") ?: "local"
    fun setMode(ctx: Context, v: String) = sp(ctx).edit().putString("mode", v).apply()
    fun serverOn(ctx: Context): Boolean = sp(ctx).getBoolean("server_on", false)
    fun setServerOn(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("server_on", v).apply()
    fun serverSecret(ctx: Context): String = sp(ctx).getString("server_secret", "") ?: ""
    fun setServerSecret(ctx: Context, v: String) = sp(ctx).edit().putString("server_secret", v).apply()
    fun leadOwner(ctx: Context): Long = sp(ctx).getLong("lead_owner", 0L)
    fun setLeadOwner(ctx: Context, v: Long) = sp(ctx).edit().putLong("lead_owner", v).apply()
    @Synchronized fun nextRoundRobin(ctx: Context): Int {
        val i = sp(ctx).getInt("rr", 0)
        sp(ctx).edit().putInt("rr", i + 1).apply()
        return i
    }
    fun reminders(ctx: Context): String = sp(ctx).getString("reminders", "[]") ?: "[]"
    fun setReminders(ctx: Context, v: String) = sp(ctx).edit().putString("reminders", v).apply()
}

object Fmt {
    private val loc = Locale("es", "MX")
    private val dt = SimpleDateFormat("EEE dd/MM/yy HH:mm", loc)
    private val d = SimpleDateFormat("dd/MM/yyyy", loc)
    private val money = NumberFormat.getCurrencyInstance(loc)
    fun dateTime(ms: Long): String = dt.format(Date(ms))
    fun date(ms: Long): String = d.format(Date(ms))
    fun money(v: Double): String = money.format(v)

    fun startOfDay(ms: Long): Long = Calendar.getInstance().apply {
        timeInMillis = ms
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    fun relative(ms: Long): String {
        val today = startOfDay(System.currentTimeMillis())
        val day = startOfDay(ms)
        val diff = ((day - today) / 86_400_000L).toInt()
        val hm = SimpleDateFormat("HH:mm", loc).format(Date(ms))
        return when {
            diff == 0 -> "Hoy $hm"
            diff == 1 -> "Mañana $hm"
            diff == -1 -> "Ayer $hm"
            diff < 0 -> "Hace ${-diff} días"
            diff < 7 -> "En $diff días"
            else -> date(ms)
        }
    }
}

object Wa {
    fun normalize(phone: String, cc: String): String {
        var digits = phone.filter { it.isDigit() }
        if (digits.startsWith("00")) digits = digits.drop(2)
        if (digits.length == 10) digits = cc + digits
        // México: el formato antiguo 521 + 10 dígitos se convierte a 52 + 10
        if (digits.length == 13 && digits.startsWith("521")) digits = "52" + digits.drop(3)
        return digits
    }

    fun fill(body: String, c: Contact, stageName: String, business: String): String {
        val first = c.name.trim().split(" ").firstOrNull() ?: c.name
        return body
            .replace("{nombre}", c.name.trim())
            .replace("{primer_nombre}", first)
            .replace("{valor}", Fmt.money(c.value))
            .replace("{etapa}", stageName)
            .replace("{negocio}", business)
    }

    fun open(act: Activity, phone: String, text: String?) {
        val p = normalize(phone, Prefs.cc(act))
        if (p.length < 8) {
            val pkg = Prefs.waPkg(act).ifEmpty { "com.whatsapp" }
            val launch = act.packageManager.getLaunchIntentForPackage(pkg)
                ?: act.packageManager.getLaunchIntentForPackage("com.whatsapp.w4b")
                ?: act.packageManager.getLaunchIntentForPackage("com.whatsapp")
            Toast.makeText(act, "Este cliente no tiene número guardado: búscalo en WhatsApp por su nombre, o agrégale el número.", Toast.LENGTH_LONG).show()
            if (launch != null) try { act.startActivity(launch) } catch (e: Exception) {}
            return
        }
        var url = "https://api.whatsapp.com/send?phone=$p"
        if (!text.isNullOrEmpty()) url += "&text=" + Uri.encode(text)
        val i = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        val pkg = Prefs.waPkg(act)
        if (pkg.isNotEmpty()) i.setPackage(pkg)
        try {
            act.startActivity(i)
        } catch (e: ActivityNotFoundException) {
            i.setPackage(null)
            try { act.startActivity(i) } catch (e2: Exception) {
                Toast.makeText(act, "No se encontró WhatsApp", Toast.LENGTH_LONG).show()
            }
        }
    }
}

object Csv {
    private fun esc(s: String): String =
        if (s.contains(',') || s.contains('"') || s.contains('\n')) "\"" + s.replace("\"", "\"\"") + "\"" else s

    fun export(contacts: List<Contact>, stages: List<Stage>): String {
        val sb = StringBuilder("﻿")
        sb.append("nombre,telefono,etapa,etiquetas,valor,seguimiento,notas,creado,asignado\n")
        for (c in contacts) {
            val st = stages.firstOrNull { it.id == c.stageId }?.name ?: ""
            val row = listOf(
                c.name, c.phone, st, c.tags, c.value.toString(),
                if (c.followup > 0) Fmt.dateTime(c.followup) else "", c.notes, Fmt.date(c.created), c.ownerName
            )
            sb.append(row.joinToString(",") { esc(it) }).append('\n')
        }
        return sb.toString()
    }

    fun parse(raw: String): List<List<String>> {
        val text = raw.removePrefix("﻿")
        val firstLine = text.substringBefore('\n')
        val sep = if (firstLine.count { it == ';' } > firstLine.count { it == ',' }) ';' else ','
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val sb = StringBuilder()
        var q = false
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (q) {
                if (ch == '"') {
                    if (i + 1 < text.length && text[i + 1] == '"') { sb.append('"'); i++ } else q = false
                } else sb.append(ch)
            } else {
                when (ch) {
                    '"' -> q = true
                    sep -> { row.add(sb.toString()); sb.setLength(0) }
                    '\n' -> { row.add(sb.toString()); sb.setLength(0); rows.add(row); row = mutableListOf() }
                    '\r' -> {}
                    else -> sb.append(ch)
                }
            }
            i++
        }
        if (sb.isNotEmpty() || row.isNotEmpty()) { row.add(sb.toString()); rows.add(row) }
        return rows.filter { r -> r.any { it.isNotBlank() } }
    }
}

// ---------- Ayudantes de interfaz ----------
fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
fun Context.dpf(v: Int): Float = v * resources.displayMetrics.density

fun rounded(color: Int, radius: Float, strokeW: Int = 0, strokeColor: Int = 0) = GradientDrawable().apply {
    setColor(color); cornerRadius = radius
    if (strokeW > 0) setStroke(strokeW, strokeColor)
}

fun Context.tv(text: CharSequence, size: Float = 15f, color: Int = C.TEXT, bold: Boolean = false) =
    TextView(this).apply {
        this.text = text; textSize = size; setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

fun Context.btn(text: String, bg: Int = C.TEAL, fg: Int = C.WHITE, onClick: () -> Unit) =
    TextView(this).apply {
        this.text = text; textSize = 14f; setTextColor(fg); typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setPadding(dp(14), dp(9), dp(14), dp(9))
        background = rounded(bg, dpf(20))
        isClickable = true
        setOnClickListener { onClick() }
    }

fun Context.chip(text: String, color: Int, filled: Boolean = false) =
    TextView(this).apply {
        this.text = text; textSize = 12f
        setTextColor(if (filled) C.WHITE else color)
        setPadding(dp(8), dp(3), dp(8), dp(3))
        background = if (filled) rounded(color, dpf(12)) else rounded((color and 0x00FFFFFF) or 0x22000000, dpf(12))
    }

fun Context.vbox() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
fun Context.hbox() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }

fun Context.card() = vbox().apply {
    background = rounded(C.CARD, dpf(12))
    setPadding(dp(14), dp(12), dp(14), dp(12))
    elevation = dpf(1)
}

fun Context.input(hint: String, value: String = "", type: Int = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES) =
    EditText(this).apply {
        this.hint = hint; setText(value); inputType = type; textSize = 15f
    }

fun lp(w: Int, h: Int, weight: Float = 0f) = LinearLayout.LayoutParams(w, h, weight)
const val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
const val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT

fun LinearLayout.LayoutParams.margins(l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0) = apply { setMargins(l, t, r, b) }
