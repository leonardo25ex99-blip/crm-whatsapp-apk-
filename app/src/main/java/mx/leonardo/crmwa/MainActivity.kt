package mx.leonardo.crmwa

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.ContactsContract
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity() {

    companion object {
        const val REQ_PICK = 10
        const val REQ_EXPORT = 11
        const val REQ_IMPORT = 12
        val TABS = listOf("Mensajes", "Embudo", "Contactos", "Agenda", "Plantillas", "Resumen")
        val ICONS = listOf("✆", "▥", "☰", "⏰", "✉", "◔")
    }

    private lateinit var app: Context
    private lateinit var content: FrameLayout
    private lateinit var titleView: TextView
    private lateinit var backView: TextView
    private lateinit var actions: LinearLayout
    private lateinit var progress: ProgressBar
    private lateinit var nav: LinearLayout
    private val navItems = mutableListOf<LinearLayout>()

    private val exec = Executors.newSingleThreadExecutor()
    private var busy = 0
    private var lastRefresh = 0L

    private var tab = 0
    private var detailId = -1L
    private var chatId = -1L
    private var chatPrefill = ""
    private var teamOpen = false
    private var search = ""
    private var tagFilter: String? = null
    private var ownerFilter: Long? = null
    private var listBox: LinearLayout? = null
    private var pickTarget: Pair<EditText, EditText>? = null
    private var pendingIntent: Intent? = null

    // Difusión (envío uno por uno)

    private val loggedIn get() = Prefs.token(this).isNotEmpty()
    private val isAdmin get() = Store.isAdmin
    private val myId get() = Store.me?.id ?: 0L

    // =========================================================
    // Ciclo de vida
    // =========================================================
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = applicationContext
        Reminders.ensureChannel(this)
        window.statusBarColor = C.DARK
        window.navigationBarColor = C.WHITE

        val root = vbox().apply { setBackgroundColor(C.BG) }

        val header = hbox().apply {
            setBackgroundColor(C.DARK)
            setPadding(dp(8), dp(10), dp(8), dp(10))
        }
        backView = tv("←", 22f, C.WHITE, true).apply {
            setPadding(dp(8), 0, dp(12), 0)
            visibility = View.GONE
            setOnClickListener { goBack() }
        }
        titleView = tv("CRM WhatsApp", 20f, C.WHITE, true).apply {
            setPadding(dp(8), 0, 0, 0); setSingleLine()
        }
        actions = hbox()
        progress = ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(C.WHITE)
            visibility = View.GONE
        }
        header.addView(backView)
        header.addView(titleView, lp(0, WRAP, 1f))
        header.addView(progress, lp(dp(22), dp(22)).margins(r = dp(6)))
        header.addView(actions)
        root.addView(header, lp(MATCH, WRAP))

        content = FrameLayout(this)
        root.addView(content, lp(MATCH, 0, 1f))

        nav = hbox().apply {
            setBackgroundColor(C.WHITE)
            elevation = dpf(8)
            setPadding(0, dp(6), 0, dp(6))
        }
        TABS.forEachIndexed { i, name ->
            val item = vbox().apply {
                gravity = Gravity.CENTER
                isClickable = true
                setOnClickListener { detailId = -1; chatId = -1; teamOpen = false; tab = i; render() }
            }
            item.addView(tv(ICONS[i], 18f, C.MUTED).apply { gravity = Gravity.CENTER })
            item.addView(tv(name, 10f, C.MUTED).apply { gravity = Gravity.CENTER; setSingleLine() })
            navItems.add(item)
            nav.addView(item, lp(0, WRAP, 1f))
        }
        root.addView(nav, lp(MATCH, WRAP))
        setContentView(root)

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)

        pendingIntent = intent
        if (Prefs.mode(this) == "local") {
            // Venía de la versión sin servidor: se cierra esa sesión
            Prefs.setMode(this, "client"); Prefs.setToken(this, "")
        }
        render()
        if (loggedIn) refresh()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        pendingIntent = intent
        if (Store.loaded) processPending()
    }

    // Revisión periódica de mensajes nuevos
    private val poller = object : Runnable {
        override fun run() {
            if (chatId > 0) pollChat() else quietRefresh()
            content.postDelayed(this, if (chatId > 0) 3_000L else 7_000L)
        }
    }

    override fun onPause() {
        super.onPause()
        content.removeCallbacks(poller)
        stopAudio()
    }

    override fun onResume() {
        super.onResume()
        content.removeCallbacks(poller)
        content.postDelayed(poller, 3_000L)
        if (loggedIn && Store.loaded && System.currentTimeMillis() - lastRefresh > 30_000) refresh()
    }

    override fun onDestroy() {
        super.onDestroy()
        exec.shutdown()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            chatId > 0 || detailId >= 0 || teamOpen -> goBack()
            tab != 0 && loggedIn -> { tab = 0; render() }
            else -> super.onBackPressed()
        }
    }

    private fun goBack() {
        when {
            chatId > 0 -> { chatId = -1; stopAudio() }
            detailId >= 0 -> detailId = -1
            else -> teamOpen = false
        }
        render()
    }

    // =========================================================
    // Trabajo en segundo plano
    // =========================================================
    private fun setBusy(delta: Int) {
        busy = (busy + delta).coerceAtLeast(0)
        progress.visibility = if (busy > 0) View.VISIBLE else View.GONE
    }

    private fun <T> task(work: () -> T, onError: ((Exception) -> Unit)? = null, done: (T) -> Unit) {
        setBusy(1)
        exec.execute {
            try {
                val r = work()
                runOnUiThread { setBusy(-1); if (!isFinishing) done(r) }
            } catch (e: Exception) {
                runOnUiThread {
                    setBusy(-1)
                    if (isFinishing) return@runOnUiThread
                    if (e is ApiError && e.code == 401 && loggedIn) {
                        toast(e.message ?: "Sesión vencida"); logout()
                    } else {
                        toast(e.message ?: "Error")
                        onError?.invoke(e)
                    }
                }
            }
        }
    }

    /** Guarda algo en el servidor, recarga todo y vuelve a dibujar. */
    private fun save(work: () -> Unit, after: (() -> Unit)? = null) {
        val d = detailId
        task({
            work()
            Store.reload(app)
            lastRefresh = System.currentTimeMillis()
            if (d > 0) try { Store.logs[d] = Api.logs(app, d) } catch (e: Exception) {}
        }) { render(); after?.invoke() }
    }

    /** Registra algo en el historial sin esperar respuesta. */
    private fun logLater(contactId: Long, kind: String, text: String) {
        exec.execute {
            try { Api.addLog(app, contactId, kind, text) } catch (e: Exception) {}
            runOnUiThread { Store.logs.remove(contactId) }
        }
    }

    private var quietBusy = false

    /** Recarga sin mensajes de error; solo redibuja si algo cambió. */
    private fun quietRefresh() {
        if (!loggedIn || !Store.loaded || quietBusy || bcRunning) return
        quietBusy = true
        val before = Store.signature()
        val d = detailId
        exec.execute {
            var changed = false
            try {
                Store.reload(app)
                lastRefresh = System.currentTimeMillis()
                changed = Store.signature() != before
                if (changed && d > 0) {
                    try { Store.logs[d] = Api.logs(app, d); if (Store.contact(d)?.unread ?: 0 > 0) Api.markRead(app, d) } catch (e: Exception) {}
                }
            } catch (e: Exception) { }
            runOnUiThread {
                quietBusy = false
                if (!changed || isFinishing || chatId > 0) return@runOnUiThread
                if (tab == 2 && detailId < 0 && !teamOpen && listBox != null) refreshList() else render()
            }
        }
    }

    private fun refresh() {
        task({ Store.reload(app); lastRefresh = System.currentTimeMillis() }, onError = { if (!Store.loaded) render() }) {
            render(); processPending()
        }
    }

    private fun logout() {
        Prefs.setToken(this, "")
        Store.clear()
        if (Api.isClient(this)) Reminders.clearAll(this)
        detailId = -1; chatId = -1; teamOpen = false; tab = 0; ownerFilter = null; tagFilter = null; search = ""
        render()
    }

    private fun processPending() {
        val i = pendingIntent ?: return
        pendingIntent = null
        val cid = i.getLongExtra("contact_id", -1L)
        if (cid > 0) {
            i.removeExtra("contact_id")
            if (Store.contact(cid) != null) openDetail(cid) else toast("Ese cliente es de otro usuario. Entra con su cuenta para verlo.")
            return
        }
        if (i.action == Intent.ACTION_SEND) {
            i.action = null
            handleShare(i)
        }
    }

    private fun handleShare(i: Intent) {
        var name = ""
        var phone = ""
        val type = i.type ?: ""
        if (type.contains("vcard")) {
            @Suppress("DEPRECATION")
            val uri = i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            val fromFile: String? = try {
                uri?.let { u -> contentResolver.openInputStream(u)?.use { it.readBytes().toString(Charsets.UTF_8) } }
            } catch (e: Exception) { null }
            val txt = fromFile ?: i.getStringExtra(Intent.EXTRA_TEXT) ?: ""
            for (line in txt.lines()) {
                if (line.startsWith("FN:") && name.isEmpty()) name = line.substringAfter("FN:").trim()
                if (line.startsWith("TEL") && phone.isEmpty()) phone = line.substringAfterLast(':').trim()
            }
        } else {
            val txt = i.getStringExtra(Intent.EXTRA_TEXT) ?: ""
            phone = Regex("[+]?[0-9][0-9 ()\\-]{8,}[0-9]").find(txt)?.value ?: ""
            name = txt.replace(phone, "").lines().firstOrNull { it.isNotBlank() }?.trim()?.take(60) ?: ""
        }
        val existing = Store.findByPhone(phone.filter { it.isDigit() })
        if (existing != null) {
            toast("Ese número ya está en tu CRM"); openDetail(existing.id)
        } else editContact(Contact(name = name, phone = phone))
    }

    // =========================================================
    // Renderizado general
    // =========================================================
    private fun render() {
        content.removeAllViews()
        actions.removeAllViews()
        listBox = null
        backView.visibility = View.GONE

        if (!loggedIn) { nav.visibility = View.GONE; showLogin(); return }
        if (!Store.loaded) { nav.visibility = View.GONE; showLoading(); return }
        nav.visibility = View.VISIBLE

        navItems.forEachIndexed { i, item ->
            val color = if (i == tab) C.TEAL else C.MUTED
            (item.getChildAt(0) as TextView).setTextColor(color)
            (item.getChildAt(1) as TextView).apply {
                setTextColor(color); typeface = if (i == tab) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
        }
        if (chatId > 0) { showChat(chatId); return }
        if (detailId >= 0) { showDetail(detailId); return }
        if (teamOpen) { showTeam(); return }
        when (tab) {
            0 -> showInbox()
            1 -> showPipeline()
            2 -> showContacts()
            3 -> showAgenda()
            4 -> showTemplates()
            else -> showSummary()
        }
    }

    private fun setHeader(t: String) { titleView.text = t }

    private fun addAction(label: String, onClick: (View) -> Unit) {
        val v = tv(label, 15f, C.WHITE, true).apply {
            setPadding(dp(10), dp(4), dp(10), dp(4))
            isClickable = true
        }
        v.setOnClickListener { onClick(v) }
        actions.addView(v)
    }

    private fun addFab(onClick: () -> Unit) {
        val fab = tv("+", 28f, C.WHITE, true).apply {
            gravity = Gravity.CENTER
            background = rounded(C.GREEN, dpf(28))
            elevation = dpf(6)
            setOnClickListener { onClick() }
        }
        content.addView(fab, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.BOTTOM or Gravity.END).apply {
            setMargins(0, 0, dp(18), dp(18))
        })
    }

    private fun scrollPage(): Pair<ScrollView, LinearLayout> {
        val sv = ScrollView(this)
        val box = vbox().apply { setPadding(dp(12), dp(12), dp(12), dp(90)) }
        sv.addView(box)
        content.addView(sv, FrameLayout.LayoutParams(MATCH, MATCH))
        return sv to box
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun stageMap() = Store.stages.associateBy { it.id }

    private fun visibleContacts(): List<Contact> =
        Store.contacts.filter { ownerFilter == null || it.ownerId == ownerFilter }

    /** Filtro por agente (solo administradores con equipo). */
    private fun ownerChips(): View? {
        if (!isAdmin || Store.users.size < 2) return null
        val hs = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val tr = hbox().apply { setPadding(dp(8), dp(8), dp(8), 0) }
        (listOf<User?>(null) + Store.users.filter { it.active }).forEach { u ->
            val sel = ownerFilter == u?.id
            tr.addView(chip(if (u == null) "👥 Todo el equipo" else "👤 " + u.name, C.DARK, sel).apply {
                textSize = 13f
                setPadding(dp(12), dp(5), dp(12), dp(5))
                setOnClickListener { ownerFilter = u?.id; render() }
            }, lp(WRAP, WRAP).margins(r = dp(6)))
        }
        hs.addView(tr)
        return hs
    }

    // =========================================================
    // Inicio de sesión
    // =========================================================
    private fun showLogin() {
        setHeader("CRM WhatsApp")
        val (_, box) = scrollPage()
        box.addView(tv("💬", 54f).apply { gravity = Gravity.CENTER; setPadding(0, dp(24), 0, 0) }, lp(MATCH, WRAP))
        box.addView(tv("Entra a tu CRM", 22f, C.TEXT, true).apply { gravity = Gravity.CENTER }, lp(MATCH, WRAP))
        box.addView(tv("Escribe la dirección de tu servidor, tu usuario y tu contraseña. La primera vez, el usuario que escribas queda como administrador.", 14f, C.MUTED).apply {
            gravity = Gravity.CENTER; setPadding(dp(16), dp(6), dp(16), dp(16))
        }, lp(MATCH, WRAP))

        val cv = card()
        val saved = Prefs.server(this)
        val server = input("ej. micrm.up.railway.app", if (saved.startsWith("http")) saved.removePrefix("https://") else "",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val user = input("Usuario", Prefs.lastUser(this), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
        val pass = input("Contraseña", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        cv.addView(tv("Servidor", 12f, C.MUTED)); cv.addView(server)
        cv.addView(tv("Usuario", 12f, C.MUTED).apply { setPadding(0, dp(8), 0, 0) }); cv.addView(user)
        cv.addView(tv("Contraseña", 12f, C.MUTED).apply { setPadding(0, dp(8), 0, 0) }); cv.addView(pass)
        val enter = btn("Entrar", C.GREEN) {
            var url = server.text.toString().trim().trimEnd('/')
            val u = user.text.toString().trim().lowercase()
            val p = pass.text.toString()
            if (url.isEmpty()) { server.error = "Escribe la dirección"; return@btn }
            if (!url.startsWith("http://") && !url.startsWith("https://")) url = "https://$url"
            if (u.isEmpty()) { user.error = "Escribe tu usuario"; return@btn }
            if (p.isEmpty()) { pass.error = "Escribe tu contraseña"; return@btn }
            Prefs.setServer(this, url)
            task({ Api.needsSetup(app) }) { needs ->
                if (needs) firstAdmin(u, p) else doLogin(u, p)
            }
        }
        cv.addView(enter, lp(MATCH, WRAP).margins(t = dp(16)))
        box.addView(cv, lp(MATCH, WRAP))

        // Clientes de la versión sin servidor: se pueden exportar para importarlos en el servidor
        val old = try { Local.exportLocal(this) } catch (e: Exception) { null }
        if (old != null) {
            box.addView(tv("📦 Este celular tiene clientes de la versión anterior. Guárdalos en un archivo y luego impórtalos en Contactos → ⋮ → Importar CSV.", 13f, C.MUTED).apply {
                setPadding(dp(8), dp(20), dp(8), dp(6))
            })
            box.addView(btn("Exportar clientes anteriores", C.COLUMN, C.TEAL) {
                pendingExport = old
                val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("text/csv").putExtra(Intent.EXTRA_TITLE, "clientes_anteriores.csv")
                try { startActivityForResult(i, REQ_EXPORT) } catch (e: Exception) { toast("No se pudo exportar") }
            }, lp(MATCH, WRAP))
        }
    }

    private var pendingExport: String? = null

    private fun doLogin(u: String, p: String) {
        task({ Api.login(app, u, p); Store.reload(app); lastRefresh = System.currentTimeMillis() }) {
            Prefs.setLastUser(this, u)
            toast("Bienvenido, ${Store.me?.name ?: ""}")
            render(); processPending()
        }
    }

    private fun firstAdmin(u: String, p: String) {
        if (p.length < 6) { toast("La contraseña debe tener al menos 6 caracteres"); return }
        val box = vbox().apply { setPadding(dp(20), dp(8), dp(20), 0) }
        box.addView(tv("Este servidor es nuevo. Vamos a crear el administrador con el usuario \"$u\" y la contraseña que escribiste.", 14f, C.MUTED))
        val name = input("Tu nombre", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS)
        box.addView(name)
        AlertDialog.Builder(this).setTitle("Crear administrador").setView(box)
            .setPositiveButton("Crear") { _, _ ->
                val n = name.text.toString().trim().ifEmpty { u }
                task({ Api.setup(app, n, u, p); Store.reload(app) }) {
                    Prefs.setLastUser(this, u)
                    toast("Administrador creado ✅"); render()
                }
            }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun showLoading() {
        setHeader("CRM WhatsApp")
        val box = vbox().apply { gravity = Gravity.CENTER; setPadding(dp(24), dp(24), dp(24), dp(24)) }
        box.addView(tv("Conectando con el servidor…", 16f, C.MUTED).apply { gravity = Gravity.CENTER })
        box.addView(tv(Prefs.server(this), 12f, C.MUTED).apply { gravity = Gravity.CENTER; setPadding(0, dp(6), 0, dp(20)) })
        box.addView(btn("Reintentar", C.TEAL) { refresh() }, lp(WRAP, WRAP).margins(t = dp(12)))
        box.addView(btn("Cerrar sesión", C.COLUMN, C.TEAL) { logout() }, lp(WRAP, WRAP).margins(t = dp(10)))
        content.addView(box, FrameLayout.LayoutParams(MATCH, MATCH))
    }

    // =========================================================
    // Mensajes (bandeja en tiempo real)
    // =========================================================
    private fun showInbox() {
        setHeader("Mensajes")
        addAction("⟳") { refresh() }
        val wrapChips = ownerChips()
        val (_, box) = scrollPage()
        wrapChips?.let { box.addView(it, lp(MATCH, WRAP).margins(b = dp(8))) }

        if (!Store.waReady) {
            val cv = card()
            cv.addView(tv("⚠ WhatsApp no está conectado", 16f, C.ORANGE, true))
            cv.addView(tv("Falta poner en el servidor los datos de la API de WhatsApp (WA_TOKEN y WA_PHONE_NUMBER_ID). Mientras tanto puedes usar el CRM, pero no llegan ni salen mensajes.", 13f, C.MUTED).apply { setPadding(0, dp(6), 0, 0) })
            box.addView(cv, lp(MATCH, WRAP).margins(b = dp(10)))
        }

        val chats = visibleContacts().filter { it.lastMsgAt > 0 }.sortedByDescending { it.lastMsgAt }
        val unreadTotal = chats.sumOf { it.unread }
        if (unreadTotal > 0) box.addView(tv("$unreadTotal mensaje(s) sin leer", 13f, C.TEAL, true).apply { setPadding(dp(4), 0, 0, dp(6)) })
        if (chats.isEmpty()) {
            box.addView(tv("Aún no llegan mensajes.\n\nCuando alguien le escriba a tu número de WhatsApp aparecerá aquí en segundos. Si es nuevo, se agrega solo como cliente en la primera etapa del embudo.", 15f, C.MUTED).apply {
                gravity = Gravity.CENTER; setPadding(dp(16), dp(40), dp(16), 0)
            })
        }
        val stages = stageMap()
        chats.forEach { c ->
            val row = hbox().apply {
                background = rounded(C.WHITE, dpf(12))
                setPadding(dp(12), dp(10), dp(10), dp(10))
                setOnClickListener { openChat(c.id) }
            }
            val st = stages[c.stageId]
            val initial = c.name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
            row.addView(tv(initial, 18f, C.WHITE, true).apply {
                gravity = Gravity.CENTER
                background = rounded(st?.color ?: C.TEAL, dpf(22))
            }, lp(dp(44), dp(44)).margins(r = dp(12)))
            val mid = vbox()
            val top = hbox()
            top.addView(tv(c.name, 15f, C.TEXT, true).apply { setSingleLine(); ellipsize = android.text.TextUtils.TruncateAt.END }, lp(0, WRAP, 1f))
            top.addView(tv(Fmt.relative(c.lastMsgAt), 11f, if (c.unread > 0) C.GREEN else C.MUTED, c.unread > 0))
            mid.addView(top)
            val bottom = hbox()
            bottom.addView(tv(c.lastMsg, 14f, if (c.unread > 0) C.TEXT else C.MUTED).apply {
                maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
            }, lp(0, WRAP, 1f))
            if (c.unread > 0) bottom.addView(tv("${c.unread}", 12f, C.WHITE, true).apply {
                gravity = Gravity.CENTER; background = rounded(C.GREEN, dpf(11))
                setPadding(dp(6), 0, dp(6), 0)
            }, lp(WRAP, dp(22)).margins(l = dp(6)))
            mid.addView(bottom)
            val meta = (st?.name ?: "") + if (isAdmin && c.ownerName.isNotEmpty()) "  ·  👤 ${c.ownerName}" else ""
            mid.addView(tv(meta, 11f, C.MUTED))
            row.addView(mid, lp(0, WRAP, 1f))
            row.addView(tv("ⓘ", 20f, C.MUTED).apply {
                setPadding(dp(10), dp(4), dp(2), dp(4))
                setOnClickListener { openDetail(c.id) }
            })
            box.addView(row, lp(MATCH, WRAP).margins(b = dp(6)))
        }
    }

    // =========================================================
    // Chat (API oficial de WhatsApp)
    // =========================================================
    private var chatBox: LinearLayout? = null
    private var chatScroll: ScrollView? = null
    private var chatLastId = 0L
    private var chatBusy = false
    private var player: android.media.MediaPlayer? = null
    private val chatMsgs = mutableListOf<Msg>()

    private fun openChat(id: Long, prefill: String = "") {
        if (Store.contact(id) == null) return
        teamOpen = false
        chatId = id
        chatPrefill = prefill
        chatMsgs.clear(); chatLastId = 0
        render()
        task({
            val list = Api.messages(app, id, 0)
            if ((Store.contact(id)?.unread ?: 0) > 0) { Api.markRead(app, id); Store.reload(app) }
            list
        }) { list ->
            if (chatId != id) return@task
            chatMsgs.clear(); chatMsgs.addAll(list)
            chatLastId = list.lastOrNull()?.id ?: 0
            redrawBubbles()
            chatScroll?.post { chatScroll?.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun showChat(id: Long) {
        val c = Store.contact(id)
        if (c == null) { chatId = -1; render(); return }
        backView.visibility = View.VISIBLE
        setHeader(c.name)
        addAction("ⓘ") { val cid = chatId; chatId = -1; openDetail(cid) }

        val wrap = vbox().apply { setBackgroundColor(0xFFECE5DD.toInt()) }
        // Aviso de ventana de 24 h
        if (!c.windowOpen) {
            val warn = vbox().apply {
                setBackgroundColor(0xFFFFF3CD.toInt()); setPadding(dp(12), dp(8), dp(12), dp(8))
            }
            warn.addView(tv("Pasaron más de 24 h desde su último mensaje (o nunca te ha escrito). WhatsApp solo deja mandar una plantilla aprobada hasta que te conteste.", 12f, 0xFF7A5B00.toInt()))
            warn.addView(tv("📨 Enviar plantilla de WhatsApp", 14f, C.TEAL, true).apply {
                setPadding(0, dp(6), 0, 0)
                setOnClickListener { pickWaTemplate(c) { t, params -> sendTemplate(c, t, params) } }
            })
            wrap.addView(warn)
        }
        val sv = ScrollView(this)
        val box = vbox().apply { setPadding(dp(8), dp(8), dp(8), dp(8)) }
        sv.addView(box)
        wrap.addView(sv, lp(MATCH, 0, 1f))
        chatBox = box; chatScroll = sv
        if (chatMsgs.isEmpty()) box.addView(tv("Sin mensajes todavía.", 13f, C.MUTED).apply { gravity = Gravity.CENTER; setPadding(0, dp(30), 0, 0) }, lp(MATCH, WRAP))
        var lastDay = ""
        chatMsgs.forEach { m ->
            val day = Fmt.date(m.ts)
            if (day != lastDay) { box.addView(dayChip(m.ts)); lastDay = day }
            box.addView(bubble(m))
        }
        sv.post { sv.fullScroll(View.FOCUS_DOWN) }

        // Barra para escribir
        val bar = hbox().apply { setBackgroundColor(C.WHITE); setPadding(dp(6), dp(6), dp(6), dp(6)) }
        val input = EditText(this).apply {
            hint = "Escribe un mensaje"
            setText(chatPrefill); chatPrefill = ""
            textSize = 15f
            maxLines = 5
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            background = rounded(C.BG, dpf(20))
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        bar.addView(tv("📋", 22f).apply {
            setPadding(dp(6), 0, dp(8), 0)
            setOnClickListener {
                val ts = Store.templates
                if (ts.isEmpty()) { toast("No hay respuestas rápidas"); return@setOnClickListener }
                AlertDialog.Builder(this@MainActivity).setTitle("Respuesta rápida")
                    .setItems(ts.map { it.title }.toTypedArray()) { _, w ->
                        input.setText(Wa.fill(ts[w].body, c, Store.stageName(c.stageId), Prefs.business(this@MainActivity)))
                        input.setSelection(input.text.length)
                    }.show()
            }
        })
        bar.addView(input, lp(0, WRAP, 1f))
        val send = tv("➤", 22f, C.WHITE, true).apply {
            gravity = Gravity.CENTER
            background = rounded(C.TEAL, dpf(22))
        }
        send.setOnClickListener {
            val t = input.text.toString().trim()
            if (t.isEmpty()) return@setOnClickListener
            send.isEnabled = false
            task({ Api.sendText(app, c.id, t) }, onError = { send.isEnabled = true }) { m ->
                send.isEnabled = true
                input.setText("")
                addMsg(m)
            }
        }
        bar.addView(send, lp(dp(44), dp(44)).margins(l = dp(6)))
        wrap.addView(bar, lp(MATCH, WRAP))
        content.addView(wrap, FrameLayout.LayoutParams(MATCH, MATCH))
    }

    private fun dayChip(ts: Long): View {
        val f = hbox().apply { gravity = Gravity.CENTER; setPadding(0, dp(6), 0, dp(6)) }
        f.addView(tv(Fmt.relative(Fmt.startOfDay(ts) + 12 * 3600_000L).substringBefore(" ").let {
            if (it.startsWith("Hace") || it.startsWith("En") || it.contains("/")) Fmt.date(ts) else it
        }, 12f, C.MUTED).apply {
            background = rounded(0xFFE1F2FB.toInt(), dpf(8)); setPadding(dp(10), dp(3), dp(10), dp(3))
        })
        return f
    }

    private fun bubble(m: Msg): View {
        val mine = m.dir == "out"
        val row = LinearLayout(this).apply {
            gravity = if (mine) Gravity.END else Gravity.START
            setPadding(if (mine) dp(48) else 0, dp(2), if (mine) 0 else dp(48), dp(2))
        }
        val b = vbox().apply {
            background = rounded(if (mine) 0xFFDCF8C6.toInt() else C.WHITE, dpf(10))
            setPadding(dp(10), dp(6), dp(10), dp(4))
            elevation = dpf(1)
        }
        if (m.mediaId.isNotEmpty()) {
            val label = when (m.type) {
                "image" -> "📷 Ver foto"; "audio" -> "▶ Escuchar audio"; "video" -> "🎥 Ver video"
                "sticker" -> "💟 Ver sticker"; else -> "📄 Abrir documento"
            }
            b.addView(tv(label, 14f, C.TEAL, true).apply {
                setPadding(0, dp(2), 0, dp(2))
                setOnClickListener { openMedia(m) }
            })
        }
        if (m.type == "template") b.addView(tv("📨 Plantilla", 11f, C.MUTED))
        if (m.text.isNotEmpty()) b.addView(tv(m.text, 15f).apply { setTextIsSelectable(true); autoLinkMask = android.text.util.Linkify.WEB_URLS })
        val time = java.text.SimpleDateFormat("HH:mm", Locale.US).format(Date(m.ts))
        val ticks = if (!mine) "" else when (m.status) {
            "read" -> " ✓✓"; "delivered" -> " ✓✓"; "failed" -> " ⚠"; else -> " ✓"
        }
        val who = if (mine && isAdmin && m.userName.isNotEmpty()) m.userName + " · " else ""
        b.addView(tv(who + time + ticks, 10f, if (m.status == "read") 0xFF34B7F1.toInt() else C.MUTED).apply { gravity = Gravity.END }, lp(MATCH, WRAP))
        if (m.status == "failed") b.addView(tv("No se entregó: " + m.error.ifEmpty { "error de WhatsApp" }, 11f, C.RED))
        row.addView(b, lp(WRAP, WRAP))
        return row
    }

    /** Vuelve a dibujar solo los globos (no borra lo que estás escribiendo). */
    private fun redrawBubbles() {
        val box = chatBox ?: return
        box.removeAllViews()
        var lastDay = ""
        chatMsgs.forEach { m ->
            val day = Fmt.date(m.ts)
            if (day != lastDay) { box.addView(dayChip(m.ts)); lastDay = day }
            box.addView(bubble(m))
        }
    }

    private fun addMsg(m: Msg) {
        if (chatMsgs.any { it.id == m.id }) return
        chatMsgs.add(m)
        chatLastId = maxOf(chatLastId, m.id)
        val box = chatBox ?: return
        if (box.childCount == 1 && chatMsgs.size == 1) box.removeAllViews()
        box.addView(bubble(m))
        chatScroll?.post { chatScroll?.fullScroll(View.FOCUS_DOWN) }
    }

    /** Revisa si hay mensajes nuevos o cambios de palomitas en el chat abierto. */
    private fun pollChat() {
        val id = chatId
        if (id <= 0 || chatBusy) return
        chatBusy = true
        val since = (chatMsgs.filter { it.dir == "out" && it.status != "read" }.minOfOrNull { it.id } ?: (chatLastId + 1)) - 1
        exec.execute {
            val list = try { Api.messages(app, id, minOf(since, chatLastId)) } catch (e: Exception) { null }
            var gotIncoming = false
            if (list != null && list.any { it.dir == "in" && it.id > chatLastId }) {
                gotIncoming = true
                try { Api.markRead(app, id) } catch (e: Exception) {}
            }
            runOnUiThread {
                chatBusy = false
                if (list == null || chatId != id) return@runOnUiThread
                var statusChanged = false
                list.forEach { m ->
                    val i = chatMsgs.indexOfFirst { it.id == m.id }
                    if (i >= 0) { if (chatMsgs[i].status != m.status) { chatMsgs[i] = m; statusChanged = true } }
                    else addMsg(m)
                }
                if (statusChanged) redrawBubbles()
                if (gotIncoming) quietRefresh()
            }
        }
    }

    private fun sendTemplate(c: Contact, t: WaTemplate, params: List<String>) {
        task({ Api.sendWaTemplate(app, c.id, t, params) }) { m ->
            toast("Plantilla enviada ✅")
            if (chatId == c.id) addMsg(m)
        }
    }

    /** Elige una plantilla aprobada de Meta y pide sus variables {{1}}, {{2}}… */
    private fun pickWaTemplate(c: Contact?, done: (WaTemplate, List<String>) -> Unit) {
        task({ Api.waTemplates(app) }) { all ->
            val list = all.filter { it.usable }
            if (list.isEmpty()) { toast("No tienes plantillas aprobadas en Meta (solo se pueden usar las de texto)"); return@task }
            AlertDialog.Builder(this).setTitle("Plantillas de WhatsApp")
                .setItems(list.map { it.name + " (" + it.language + ")" }.toTypedArray()) { _, w ->
                    val t = list[w]
                    if (t.params == 0) { done(t, emptyList()); return@setItems }
                    val box = vbox().apply { setPadding(dp(20), dp(8), dp(20), 0) }
                    box.addView(tv(t.body, 13f, C.MUTED))
                    val fields = (1..t.params).map { i ->
                        val def = if (i == 1) (c?.name?.trim()?.split(" ")?.first() ?: "{nombre}") else ""
                        input("Valor para {{$i}}", def).also { box.addView(it) }
                    }
                    AlertDialog.Builder(this).setTitle(t.name).setView(ScrollView(this).apply { addView(box) })
                        .setPositiveButton("Enviar") { _, _ ->
                            val vals = fields.map { it.text.toString().trim() }
                            if (vals.any { it.isEmpty() }) { toast("Llena todos los valores"); return@setPositiveButton }
                            done(t, vals)
                        }
                        .setNegativeButton("Cancelar", null).show()
                }.show()
        }
    }

    private fun stopAudio() {
        try { player?.stop(); player?.release() } catch (e: Exception) {}
        player = null
    }

    private fun openMedia(m: Msg) {
        toast("Descargando…")
        task({ Api.media(app, m.mediaId) }) { bytes ->
            when (m.type) {
                "image", "sticker" -> {
                    val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (bmp == null) { toast("No se pudo mostrar la imagen"); return@task }
                    val iv = android.widget.ImageView(this).apply {
                        setImageBitmap(bmp); adjustViewBounds = true
                    }
                    AlertDialog.Builder(this).setView(iv).setPositiveButton("Cerrar", null)
                        .setNeutralButton("Guardar") { _, _ -> saveToDownloads(bytes, m) }.show()
                }
                "audio" -> {
                    stopAudio()
                    val ext = if (m.mime.contains("mpeg")) "mp3" else if (m.mime.contains("mp4") || m.mime.contains("aac")) "m4a" else "ogg"
                    val f = java.io.File(cacheDir, "audio_${m.id}.$ext")
                    f.writeBytes(bytes)
                    try {
                        player = android.media.MediaPlayer().apply {
                            setDataSource(f.absolutePath); prepare(); start()
                            setOnCompletionListener { stopAudio() }
                        }
                        AlertDialog.Builder(this).setTitle("🎤 Reproduciendo audio")
                            .setPositiveButton("Detener") { _, _ -> stopAudio() }
                            .setOnDismissListener { stopAudio() }.show()
                    } catch (e: Exception) { toast("No se pudo reproducir el audio") }
                }
                else -> saveToDownloads(bytes, m)
            }
        }
    }

    /** Guarda el archivo en Descargas y lo abre. */
    private fun saveToDownloads(bytes: ByteArray, m: Msg) {
        if (Build.VERSION.SDK_INT < 29) { toast("Tu Android no permite guardar desde aquí"); return }
        val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(m.mime.substringBefore(";")) ?: "bin"
        val name = (if (m.type == "document" && m.text.contains('.')) m.text else "whatsapp_${m.id}.$ext").replace("/", "_")
        try {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(android.provider.MediaStore.MediaColumns.MIME_TYPE, m.mime.substringBefore(";").ifEmpty { "application/octet-stream" })
            }
            val uri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw Exception()
            contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            toast("Guardado en Descargas: $name")
            try {
                startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, m.mime.substringBefore(";")).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            } catch (e: Exception) { }
        } catch (e: Exception) { toast("No se pudo guardar el archivo") }
    }

    // =========================================================
    // Embudo (kanban)
    // =========================================================
    private fun showPipeline() {
        setHeader(Prefs.business(this).ifBlank { "Embudo de ventas" })
        addAction("⟳") { refresh() }
        if (isAdmin) addAction("Etapas") { editStages() }
        val stages = Store.stages
        val contacts = visibleContacts()
        val wrap = vbox()
        ownerChips()?.let { wrap.addView(it) }
        val hs = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val row = hbox().apply {
            gravity = Gravity.TOP
            setPadding(dp(8), dp(10), dp(8), dp(10))
        }
        stages.forEachIndexed { idx, s ->
            val list = contacts.filter { it.stageId == s.id }
            val col = vbox().apply {
                background = rounded(C.COLUMN, dpf(12))
                setPadding(dp(8), dp(8), dp(8), dp(8))
            }
            val head = hbox().apply { setPadding(dp(4), 0, dp(4), dp(6)) }
            head.addView(View(this).apply { background = rounded(s.color, dpf(5)) }, lp(dp(10), dp(10)).margins(r = dp(6)))
            head.addView(tv(s.name, 15f, C.TEXT, true), lp(0, WRAP, 1f))
            head.addView(chip("${list.size}", s.color, true))
            col.addView(head)
            val total = list.sumOf { it.value }
            if (total > 0) col.addView(tv(Fmt.money(total), 12f, C.MUTED).apply { setPadding(dp(4), 0, 0, dp(6)) })

            val sv = ScrollView(this)
            val inner = vbox()
            if (list.isEmpty()) inner.addView(tv("Sin contactos", 13f, C.MUTED).apply {
                gravity = Gravity.CENTER; setPadding(0, dp(20), 0, dp(20))
            })
            list.forEach { c -> inner.addView(kanbanCard(c, stages, idx), lp(MATCH, WRAP).margins(b = dp(8))) }
            sv.addView(inner)
            col.addView(sv, lp(MATCH, 0, 1f))
            row.addView(col, lp(dp(270), MATCH).margins(r = dp(8)))
        }
        hs.addView(row, FrameLayout.LayoutParams(WRAP, MATCH))
        wrap.addView(hs, lp(MATCH, 0, 1f))
        content.addView(wrap, FrameLayout.LayoutParams(MATCH, MATCH))
        addFab { editContact(null) }
    }

    private fun kanbanCard(c: Contact, stages: List<Stage>, idx: Int): View {
        val cv = card()
        cv.addView(tv(c.name, 15f, C.TEXT, true))
        cv.addView(tv(c.phone.ifEmpty { "Sin número" }, 13f, C.MUTED))
        if (c.unread > 0) cv.addView(chip("📩 ${c.unread} sin leer: " + c.lastMsg.take(40), C.GREEN, true), lp(WRAP, WRAP).margins(t = dp(4)))
        if (isAdmin && c.ownerName.isNotEmpty()) cv.addView(tv("👤 " + c.ownerName, 12f, C.TEAL))
        val tags = c.tagList()
        if (tags.isNotEmpty()) {
            val tr = hbox().apply { setPadding(0, dp(4), 0, 0) }
            tags.take(3).forEach { tr.addView(chip(it, C.TEAL), lp(WRAP, WRAP).margins(r = dp(4))) }
            cv.addView(tr)
        }
        val info = hbox().apply { setPadding(0, dp(6), 0, 0) }
        if (c.value > 0) info.addView(tv(Fmt.money(c.value), 12f, C.TEXT, true), lp(WRAP, WRAP).margins(r = dp(8)))
        if (c.followup > 0) {
            val late = c.followup < System.currentTimeMillis()
            info.addView(chip("⏰ " + Fmt.relative(c.followup), if (late) C.RED else C.ORANGE))
        }
        if (info.childCount > 0) cv.addView(info)

        val bar = hbox().apply { setPadding(0, dp(8), 0, 0) }
        bar.addView(tv("💬 Chat", 13f, C.TEAL, true).apply {
            setOnClickListener { openChat(c.id) }
        }, lp(0, WRAP, 1f))
        if (idx > 0) bar.addView(tv("◀", 16f, C.MUTED, true).apply {
            setPadding(dp(10), 0, dp(10), 0)
            setOnClickListener { moveTo(c, stages[idx - 1]) }
        })
        if (idx < stages.size - 1) bar.addView(tv("▶", 16f, C.TEAL, true).apply {
            setPadding(dp(10), 0, dp(4), 0)
            setOnClickListener { moveTo(c, stages[idx + 1]) }
        })
        cv.addView(bar)
        cv.setOnClickListener { openDetail(c.id) }
        cv.setOnLongClickListener {
            AlertDialog.Builder(this).setTitle("Mover a…")
                .setItems(stages.map { it.name }.toTypedArray()) { _, w -> moveTo(c, stages[w]) }
                .show()
            true
        }
        return cv
    }

    private fun moveTo(c0: Contact, s: Stage) {
        val c = Store.contact(c0.id) ?: return
        if (c.stageId == s.id) return
        c.stageId = s.id
        if (s.kind != 0) c.followup = 0
        save({ Api.saveContact(app, c) })
    }

    private fun editStages() {
        val box = vbox().apply { setPadding(dp(16), dp(8), dp(16), dp(8)) }
        val dialog = AlertDialog.Builder(this).setTitle("Etapas del embudo")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Listo") { _, _ -> render() }
            .setNeutralButton("+ Nueva etapa", null)
            .create()

        fun rebuild() {
            box.removeAllViews()
            val stages = Store.stages
            stages.forEachIndexed { i, s ->
                val r = hbox().apply { setPadding(0, dp(6), 0, dp(6)) }
                r.addView(View(this).apply { background = rounded(s.color, dpf(6)) }, lp(dp(12), dp(12)).margins(r = dp(8)))
                val label = s.name + when (s.kind) { 1 -> "  (ganado)"; 2 -> "  (perdido)"; else -> "" }
                r.addView(tv(label, 15f), lp(0, WRAP, 1f))
                fun icon(t: String, f: () -> Unit) = tv(t, 17f, C.TEAL, true).apply {
                    setPadding(dp(8), dp(2), dp(8), dp(2)); setOnClickListener { f() }
                }
                fun reorder(to: Int) {
                    val list = stages.toMutableList()
                    val item = list.removeAt(i)
                    list.add(to, item)
                    task({
                        list.forEachIndexed { pos, st -> if (st.position != pos) { st.position = pos; Api.updateStage(app, st) } }
                        Store.reload(app)
                    }) { rebuild() }
                }
                if (i > 0) r.addView(icon("↑") { reorder(i - 1) })
                if (i < stages.size - 1) r.addView(icon("↓") { reorder(i + 1) })
                r.addView(icon("✎") { stageDialog(s) { rebuild() } })
                if (stages.size > 1) r.addView(icon("✕") {
                    val target = stages.first { it.id != s.id }
                    confirm("¿Eliminar la etapa \"${s.name}\"? Sus contactos pasarán a \"${target.name}\".") {
                        task({ Api.deleteStage(app, s.id, target.id); Store.reload(app) }) { rebuild() }
                    }
                })
                box.addView(r)
            }
        }
        rebuild()
        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener { stageDialog(null) { rebuild() } }
        }
        dialog.show()
    }

    private fun stageDialog(s: Stage?, done: () -> Unit) {
        val box = vbox().apply { setPadding(dp(20), dp(8), dp(20), 0) }
        val name = input("Nombre de la etapa", s?.name ?: "")
        box.addView(name)
        val rg = RadioGroup(this)
        listOf("Normal", "Ganado (venta cerrada)", "Perdido").forEachIndexed { i, t ->
            rg.addView(RadioButton(this).apply { text = t; id = 100 + i; isChecked = (s?.kind ?: 0) == i })
        }
        box.addView(rg)
        AlertDialog.Builder(this).setTitle(if (s == null) "Nueva etapa" else "Editar etapa").setView(box)
            .setPositiveButton("Guardar") { _, _ ->
                val n = name.text.toString().trim()
                if (n.isEmpty()) return@setPositiveButton
                val kind = (rg.checkedRadioButtonId - 100).coerceIn(0, 2)
                task({
                    if (s == null) Api.addStage(app, n, kind) else Api.updateStage(app, s.copy(name = n, kind = kind))
                    Store.reload(app)
                }) { done() }
            }
            .setNegativeButton("Cancelar", null).show()
    }

    // =========================================================
    // Contactos
    // =========================================================
    private fun showContacts() {
        setHeader("Contactos")
        addAction("Difusión") { startBroadcast(filteredContacts()) }
        addAction("⋮") { v ->
            val pm = PopupMenu(this, v)
            pm.menu.add(0, 1, 0, "Actualizar")
            pm.menu.add(0, 2, 1, "Exportar CSV")
            pm.menu.add(0, 3, 2, "Importar CSV")
            pm.setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> refresh()
                    2 -> exportCsv()
                    3 -> importCsv()
                }
                true
            }
            pm.show()
        }

        val wrap = vbox()
        ownerChips()?.let { wrap.addView(it) }
        val top = vbox().apply { setPadding(dp(12), dp(10), dp(12), dp(4)) }
        val searchBox = EditText(this).apply {
            hint = "🔍  Buscar nombre, teléfono o nota"
            setText(search)
            textSize = 15f
            setSingleLine()
            background = rounded(C.WHITE, dpf(22))
            setPadding(dp(16), dp(10), dp(16), dp(10))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { search = s?.toString() ?: ""; refreshList() }
            })
        }
        top.addView(searchBox, lp(MATCH, WRAP))
        val tags = Store.allTags()
        if (tags.isNotEmpty()) {
            val hs = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
            val tr = hbox().apply { setPadding(0, dp(8), 0, 0) }
            (listOf<String?>(null) + tags).forEach { t ->
                val sel = tagFilter == t
                tr.addView(chip(t ?: "Todas", C.TEAL, sel).apply {
                    textSize = 13f
                    setPadding(dp(12), dp(5), dp(12), dp(5))
                    setOnClickListener { tagFilter = t; render() }
                }, lp(WRAP, WRAP).margins(r = dp(6)))
            }
            hs.addView(tr)
            top.addView(hs)
        }
        wrap.addView(top)

        val sv = ScrollView(this)
        val box = vbox().apply { setPadding(dp(12), dp(6), dp(12), dp(90)) }
        sv.addView(box)
        wrap.addView(sv, lp(MATCH, 0, 1f))
        content.addView(wrap, FrameLayout.LayoutParams(MATCH, MATCH))
        listBox = box
        refreshList()
        addFab { editContact(null) }
    }

    private fun filteredContacts(): List<Contact> {
        val q = search.trim().lowercase()
        return visibleContacts().filter { c ->
            (tagFilter == null || c.tagList().any { it.equals(tagFilter, true) }) &&
                (q.isEmpty() || c.name.lowercase().contains(q) || c.phone.contains(q) ||
                    c.notes.lowercase().contains(q) || c.tags.lowercase().contains(q))
        }.sortedBy { it.name.lowercase() }
    }

    private fun refreshList() {
        val box = listBox ?: return
        box.removeAllViews()
        val stages = stageMap()
        val list = filteredContacts()
        box.addView(tv("${list.size} contacto(s)", 12f, C.MUTED).apply { setPadding(dp(4), 0, 0, dp(6)) })
        if (list.isEmpty()) {
            box.addView(tv("No hay contactos. Toca + para agregar uno, o comparte un contacto desde WhatsApp hacia esta app.", 14f, C.MUTED).apply {
                gravity = Gravity.CENTER; setPadding(dp(20), dp(40), dp(20), 0)
            })
        }
        list.forEach { c -> box.addView(contactRow(c, stages[c.stageId]), lp(MATCH, WRAP).margins(b = dp(6))) }
    }

    private fun contactRow(c: Contact, st: Stage?): View {
        val row = hbox().apply {
            background = rounded(C.WHITE, dpf(12))
            setPadding(dp(12), dp(10), dp(8), dp(10))
            setOnClickListener { openDetail(c.id) }
        }
        val initial = c.name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
        row.addView(tv(initial, 18f, C.WHITE, true).apply {
            gravity = Gravity.CENTER
            background = rounded(st?.color ?: C.TEAL, dpf(21))
        }, lp(dp(42), dp(42)).margins(r = dp(12)))
        val mid = vbox()
        mid.addView(tv(c.name + if (c.unread > 0) "  📩${c.unread}" else "", 15f, if (c.unread > 0) C.TEAL else C.TEXT, true))
        val sub = buildString {
            append(c.phone)
            if (st != null) append("  ·  ").append(st.name)
        }
        mid.addView(tv(sub, 13f, C.MUTED))
        if (isAdmin && c.ownerName.isNotEmpty()) mid.addView(tv("👤 " + c.ownerName, 12f, C.TEAL))
        if (c.followup > 0) {
            val late = c.followup < System.currentTimeMillis()
            mid.addView(tv("⏰ " + Fmt.relative(c.followup), 12f, if (late) C.RED else C.ORANGE))
        }
        row.addView(mid, lp(0, WRAP, 1f))
        row.addView(tv("💬", 22f).apply {
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener { openChat(c.id) }
        })
        return row
    }

    private fun editContact(existing: Contact?) {
        val c = existing?.copy() ?: Contact()
        val isNew = c.id == 0L
        val stages = Store.stages
        if (stages.isEmpty()) { toast("No hay etapas"); return }
        val box = vbox().apply { setPadding(dp(20), dp(8), dp(20), dp(8)) }
        val name = input("Nombre", c.name, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS)
        val phone = input("Teléfono (10 dígitos o con lada)", c.phone, InputType.TYPE_CLASS_PHONE)
        if (isNew) {
            box.addView(btn("📇  Elegir de mis contactos", C.COLUMN, C.TEAL) {
                pickTarget = name to phone
                try {
                    startActivityForResult(
                        Intent(Intent.ACTION_PICK).setType(ContactsContract.CommonDataKinds.Phone.CONTENT_TYPE), REQ_PICK
                    )
                } catch (e: Exception) { toast("No se pudo abrir la agenda") }
            }, lp(MATCH, WRAP).margins(b = dp(6)))
        }
        box.addView(name); box.addView(phone)
        box.addView(tv("Etapa", 12f, C.MUTED).apply { setPadding(dp(4), dp(10), 0, 0) })
        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, stages.map { it.name })
            val idx = stages.indexOfFirst { it.id == c.stageId }
            setSelection(if (idx >= 0) idx else 0)
        }
        box.addView(spinner)

        // Asignación (solo administradores)
        val owners = Store.users.filter { it.active || it.id == c.ownerId }
        var ownerSpinner: Spinner? = null
        if (isAdmin && owners.size > 1) {
            box.addView(tv("Asignado a", 12f, C.MUTED).apply { setPadding(dp(4), dp(10), 0, 0) })
            val target = if (c.ownerId > 0) c.ownerId else (ownerFilter ?: myId)
            ownerSpinner = Spinner(this).apply {
                adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                    owners.map { it.name + if (it.isAdmin) " (admin)" else "" })
                val idx = owners.indexOfFirst { it.id == target }
                setSelection(if (idx >= 0) idx else 0)
            }
            box.addView(ownerSpinner)
        }

        val value = input("Valor del negocio (\$)", if (c.value > 0) c.value.toString() else "",
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        val tags = input("Etiquetas (separadas por coma)", c.tags)
        val notes = input("Notas", c.notes, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES).apply {
            minLines = 2
        }
        box.addView(value); box.addView(tags); box.addView(notes)
        val existingTags = Store.allTags()
        if (existingTags.isNotEmpty()) {
            val hs = HorizontalScrollView(this)
            val tr = hbox().apply { setPadding(0, dp(4), 0, 0) }
            existingTags.forEach { t ->
                tr.addView(chip("+ $t", C.TEAL).apply {
                    setOnClickListener {
                        val cur = tags.text.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() }
                        if (cur.none { it.equals(t, true) }) tags.setText((cur + t).joinToString(", "))
                    }
                }, lp(WRAP, WRAP).margins(r = dp(4)))
            }
            hs.addView(tr); box.addView(hs)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (isNew) "Nuevo contacto" else "Editar contacto")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Guardar", null)
            .setNegativeButton("Cancelar", null)
            .create()
        dialog.setOnShowListener {
            val ok = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
            ok.setOnClickListener {
                val n = name.text.toString().trim()
                val p = phone.text.toString().trim()
                if (n.isEmpty()) { name.error = "Escribe un nombre"; return@setOnClickListener }
                if (p.count { it.isDigit() } < 8) { phone.error = "Teléfono inválido"; return@setOnClickListener }
                c.name = n; c.phone = p
                c.stageId = stages[spinner.selectedItemPosition.coerceIn(0, stages.size - 1)].id
                c.value = value.text.toString().replace(",", "").toDoubleOrNull() ?: 0.0
                c.tags = tags.text.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() }.joinToString(", ")
                c.notes = notes.text.toString().trim()
                ownerSpinner?.let { sp -> c.ownerId = owners[sp.selectedItemPosition.coerceIn(0, owners.size - 1)].id }
                ok.isEnabled = false
                task({ val saved = Api.saveContact(app, c); Store.reload(app); saved },
                    onError = { ok.isEnabled = true }) { saved ->
                    dialog.dismiss()
                    if (isNew) openDetail(saved.id) else render()
                }
            }
        }
        dialog.show()
    }

    // =========================================================
    // Ficha del contacto
    // =========================================================
    private fun openDetail(id: Long) {
        if (Store.contact(id) == null) return
        teamOpen = false
        detailId = id
        render()
        val hadUnread = (Store.contact(id)?.unread ?: 0) > 0
        task({
            val l = Api.logs(app, id)
            if (hadUnread) { Api.markRead(app, id); Store.reload(app) }
            l
        }) { list ->
            Store.logs[id] = list
            if (detailId == id) render()
        }
    }

    private fun showDetail(id: Long) {
        val c = Store.contact(id)
        if (c == null) { detailId = -1; render(); return }
        val stages = Store.stages
        val st = stages.firstOrNull { it.id == c.stageId }
        backView.visibility = View.VISIBLE
        setHeader(c.name)
        addAction("✎") { editContact(c) }
        if (isAdmin) addAction("🗑") {
            confirm("¿Eliminar a ${c.name} y todo su historial?") {
                detailId = -1
                save({ Api.deleteContact(app, c.id) })
            }
        }
        val (_, box) = scrollPage()

        val main = card()
        main.addView(tv(c.name, 22f, C.TEXT, true))
        main.addView(tv(c.phone, 15f, C.MUTED))
        val since = "Cliente desde " + Fmt.date(c.created) + if (c.ownerName.isNotEmpty()) "  ·  👤 ${c.ownerName}" else ""
        main.addView(tv(since, 12f, C.MUTED))
        val acts = hbox().apply { setPadding(0, dp(12), 0, 0) }
        acts.addView(btn("💬 Chat" + if (c.unread > 0) " (${c.unread})" else "", C.GREEN) { openChat(c.id) }, lp(0, WRAP, 1f).margins(r = dp(6)))
        acts.addView(btn("✉ Plantilla", C.TEAL) { chooseTemplate(c) }, lp(0, WRAP, 1f).margins(r = dp(6)))
        acts.addView(btn("📞", C.COLUMN, C.TEAL) {
            logLater(c.id, "llamada", "Llamada")
            startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + c.phone.filter { it.isDigit() || it == '+' })))
        })
        main.addView(acts)
        box.addView(main, lp(MATCH, WRAP).margins(b = dp(10)))

        val stCard = card()
        stCard.addView(tv("ETAPA", 12f, C.MUTED, true))
        val hs = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val sr = hbox().apply { setPadding(0, dp(8), 0, 0) }
        stages.forEach { s ->
            sr.addView(chip(s.name, s.color, s.id == c.stageId).apply {
                textSize = 14f
                setPadding(dp(12), dp(6), dp(12), dp(6))
                setOnClickListener { moveTo(c, s) }
            }, lp(WRAP, WRAP).margins(r = dp(6)))
        }
        hs.addView(sr); stCard.addView(hs)
        box.addView(stCard, lp(MATCH, WRAP).margins(b = dp(10)))

        val fu = card()
        fu.addView(tv("PRÓXIMO SEGUIMIENTO", 12f, C.MUTED, true))
        if (c.followup > 0) {
            val late = c.followup < System.currentTimeMillis()
            fu.addView(tv((if (late) "⚠ Vencido: " else "⏰ ") + Fmt.dateTime(c.followup), 16f, if (late) C.RED else C.TEXT, true).apply {
                setPadding(0, dp(6), 0, 0)
            })
        } else fu.addView(tv("Sin seguimiento programado", 14f, C.MUTED).apply { setPadding(0, dp(6), 0, 0) })
        if (c.ownerId != myId && c.ownerName.isNotEmpty())
            fu.addView(tv("Seguimiento de ${c.ownerName}", 12f, C.MUTED))
        val q = hbox().apply { setPadding(0, dp(10), 0, 0) }
        listOf("Mañana" to 1, "3 días" to 3, "1 semana" to 7).forEach { (label, days) ->
            q.addView(btn(label, C.COLUMN, C.TEAL) {
                val cal = Calendar.getInstance().apply {
                    add(Calendar.DAY_OF_YEAR, days); set(Calendar.HOUR_OF_DAY, 10); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0)
                }
                setFollowup(c, cal.timeInMillis)
            }, lp(0, WRAP, 1f).margins(r = dp(4)))
        }
        fu.addView(q)
        val q2 = hbox().apply { setPadding(0, dp(6), 0, 0) }
        q2.addView(btn("📅 Elegir fecha", C.TEAL) { pickDateTime(c) }, lp(0, WRAP, 1f).margins(r = dp(4)))
        if (c.followup > 0) q2.addView(btn("✓ Hecho", C.GREEN) { setFollowup(c, 0, done = true) }, lp(0, WRAP, 1f))
        fu.addView(q2)
        box.addView(fu, lp(MATCH, WRAP).margins(b = dp(10)))

        val data = card()
        data.addView(tv("DATOS", 12f, C.MUTED, true))
        data.addView(tv("Valor: " + if (c.value > 0) Fmt.money(c.value) else "—", 15f).apply { setPadding(0, dp(6), 0, 0) })
        val tags = c.tagList()
        if (tags.isNotEmpty()) {
            val tr = hbox().apply { setPadding(0, dp(6), 0, 0) }
            tags.forEach { tr.addView(chip(it, C.TEAL), lp(WRAP, WRAP).margins(r = dp(4))) }
            data.addView(HorizontalScrollView(this).apply { addView(tr) })
        }
        if (c.notes.isNotBlank()) data.addView(tv(c.notes, 14f).apply { setPadding(0, dp(8), 0, 0) })
        if (st != null && st.kind == 1) data.addView(tv("✅ Venta ganada", 14f, C.GREEN, true).apply { setPadding(0, dp(8), 0, 0) })
        box.addView(data, lp(MATCH, WRAP).margins(b = dp(10)))

        val hist = card()
        val hh = hbox()
        hh.addView(tv("HISTORIAL", 12f, C.MUTED, true), lp(0, WRAP, 1f))
        hh.addView(tv("+ Nota", 14f, C.TEAL, true).apply {
            setPadding(dp(8), dp(4), dp(4), dp(4))
            setOnClickListener { addNote(c) }
        })
        hist.addView(hh)
        val logs = Store.logs[c.id]
        when {
            logs == null -> hist.addView(tv("Cargando…", 13f, C.MUTED).apply { setPadding(0, dp(6), 0, 0) })
            logs.isEmpty() -> hist.addView(tv("Sin actividad todavía", 13f, C.MUTED).apply { setPadding(0, dp(6), 0, 0) })
        }
        logs?.take(150)?.forEach { l ->
            val icon = when (l.kind) { "wa" -> "💬"; "recibido" -> "📩"; "enviado" -> "📤"; "etapa" -> "➜"; "llamada" -> "📞"; "seguimiento" -> "⏰"; else -> "📝" }
            val r = vbox().apply { setPadding(0, dp(8), 0, dp(8)) }
            r.addView(tv("$icon  ${l.text}", 14f))
            val who = if (l.userName.isNotEmpty()) "  ·  ${l.userName}" else ""
            r.addView(tv(Fmt.dateTime(l.ts) + who, 11f, C.MUTED).apply { setPadding(dp(24), 0, 0, 0) })
            if (isAdmin) r.setOnLongClickListener {
                confirm("¿Borrar esta entrada del historial?") { save({ Api.deleteLog(app, l.id) }) }; true
            }
            hist.addView(View(this).apply { setBackgroundColor(C.LINE) }, lp(MATCH, 1))
            hist.addView(r)
        }
        box.addView(hist, lp(MATCH, WRAP))
    }

    private fun setFollowup(c0: Contact, ms: Long, done: Boolean = false) {
        val c = Store.contact(c0.id) ?: return
        c.followup = ms
        save({
            Api.saveContact(app, c)
            when {
                done -> Api.addLog(app, c.id, "seguimiento", "Seguimiento completado")
                ms > 0 -> Api.addLog(app, c.id, "seguimiento", "Seguimiento para " + Fmt.dateTime(ms))
            }
        }) { if (ms > 0) toast("Aviso: " + Fmt.relative(ms)) }
    }

    private fun pickDateTime(c: Contact) {
        val cal = Calendar.getInstance()
        if (c.followup > 0) cal.timeInMillis = c.followup else cal.add(Calendar.HOUR_OF_DAY, 1)
        DatePickerDialog(this, { _, y, m, d ->
            TimePickerDialog(this, { _, h, min ->
                val out = Calendar.getInstance().apply { set(y, m, d, h, min, 0) }
                setFollowup(c, out.timeInMillis)
            }, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), true).show()
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
    }

    private fun addNote(c: Contact) {
        val box = vbox().apply { setPadding(dp(20), dp(8), dp(20), 0) }
        val et = input("¿Qué pasó? (ej. pidió precio de mayoreo)", "",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES).apply { minLines = 3 }
        box.addView(et)
        AlertDialog.Builder(this).setTitle("Nueva nota").setView(box)
            .setPositiveButton("Guardar") { _, _ ->
                val t = et.text.toString().trim()
                if (t.isNotEmpty()) save({ Api.addLog(app, c.id, "nota", t) })
            }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun chooseTemplate(c: Contact) {
        val ts = Store.templates
        if (ts.isEmpty()) { openChat(c.id); return }
        AlertDialog.Builder(this).setTitle("Respuesta rápida")
            .setItems(ts.map { it.title }.toTypedArray()) { _, w ->
                openChat(c.id, Wa.fill(ts[w].body, c, Store.stageName(c.stageId), Prefs.business(this)))
            }.show()
    }

    // =========================================================
    // Agenda de seguimientos
    // =========================================================
    private fun showAgenda() {
        setHeader("Seguimientos")
        addAction("⟳") { refresh() }
        val wrapChips = ownerChips()
        val (_, box) = scrollPage()
        wrapChips?.let { box.addView(it) }
        val now = System.currentTimeMillis()
        val endToday = Fmt.startOfDay(now) + 86_400_000L
        val all = visibleContacts().filter { it.followup > 0 }.sortedBy { it.followup }
        val stages = stageMap()
        val groups = listOf(
            Triple("Vencidos", C.RED, all.filter { it.followup < now }),
            Triple("Hoy", C.ORANGE, all.filter { it.followup in now until endToday }),
            Triple("Próximos", C.TEAL, all.filter { it.followup >= endToday })
        )
        if (all.isEmpty()) {
            box.addView(tv("No hay seguimientos pendientes.\n\nAbre un contacto y programa cuándo volver a escribirle; la app te avisará con una notificación.", 15f, C.MUTED).apply {
                gravity = Gravity.CENTER; setPadding(dp(16), dp(60), dp(16), 0)
            })
            return
        }
        groups.forEach { (title, color, list) ->
            if (list.isEmpty()) return@forEach
            box.addView(tv("$title (${list.size})", 14f, color, true).apply { setPadding(dp(4), dp(10), 0, dp(6)) })
            list.forEach { c ->
                val r = card()
                r.addView(tv(c.name, 15f, C.TEXT, true))
                r.addView(tv(Fmt.dateTime(c.followup) + "  ·  " + (stages[c.stageId]?.name ?: ""), 12f, color))
                if (isAdmin && c.ownerName.isNotEmpty()) r.addView(tv("👤 " + c.ownerName, 12f, C.TEAL))
                if (c.notes.isNotBlank()) r.addView(tv(c.notes.take(80), 13f, C.MUTED))
                val bar = hbox().apply { setPadding(0, dp(8), 0, 0) }
                bar.addView(btn("💬 Escribir", C.GREEN) { chooseTemplate(c) }, lp(0, WRAP, 1f).margins(r = dp(4)))
                bar.addView(btn("+1 día", C.COLUMN, C.TEAL) {
                    val cal = Calendar.getInstance().apply {
                        timeInMillis = maxOf(c.followup, now); add(Calendar.DAY_OF_YEAR, 1)
                    }
                    setFollowup(c, cal.timeInMillis)
                }, lp(0, WRAP, 1f).margins(r = dp(4)))
                bar.addView(btn("✓", C.TEAL) { setFollowup(c, 0, done = true) })
                r.addView(bar)
                r.setOnClickListener { openDetail(c.id) }
                box.addView(r, lp(MATCH, WRAP).margins(b = dp(8)))
            }
        }
    }

    // =========================================================
    // Plantillas (respuestas rápidas)
    // =========================================================
    private fun showTemplates() {
        setHeader("Respuestas rápidas")
        val (_, box) = scrollPage()
        box.addView(tv("Variables: {nombre}  {primer_nombre}  {valor}  {etapa}  {negocio}", 12f, C.MUTED).apply {
            setPadding(dp(4), 0, 0, dp(10))
        })
        Store.templates.forEach { t ->
            val c = card()
            c.addView(tv(t.title, 15f, C.TEXT, true))
            c.addView(tv(t.body, 14f, C.MUTED).apply { setPadding(0, dp(4), 0, 0) })
            if (isAdmin) {
                c.setOnClickListener { editTemplate(t) }
                c.setOnLongClickListener {
                    confirm("¿Eliminar la plantilla \"${t.title}\"?") { save({ Api.deleteTemplate(app, t.id) }) }; true
                }
            }
            box.addView(c, lp(MATCH, WRAP).margins(b = dp(8)))
        }
        box.addView(tv(
            if (isAdmin) "Toca para editar. Mantén presionada para eliminar. Todo el equipo ve estas plantillas."
            else "Solo un administrador puede crear o cambiar plantillas.",
            12f, C.MUTED
        ).apply { gravity = Gravity.CENTER; setPadding(0, dp(8), 0, 0) })
        if (isAdmin) addFab { editTemplate(null) }
    }

    private fun editTemplate(t: Template?) {
        val tpl = t?.copy() ?: Template()
        val box = vbox().apply { setPadding(dp(20), dp(8), dp(20), 0) }
        val title = input("Título (ej. Precios)", tpl.title)
        val body = input("Mensaje", tpl.body,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES).apply { minLines = 4 }
        box.addView(title); box.addView(body)
        val vars = hbox().apply { setPadding(0, dp(6), 0, 0) }
        listOf("{primer_nombre}", "{nombre}", "{valor}", "{negocio}").forEach { v ->
            vars.addView(chip(v, C.TEAL).apply {
                setOnClickListener { body.text.insert(body.selectionStart.coerceAtLeast(0), v) }
            }, lp(WRAP, WRAP).margins(r = dp(4)))
        }
        box.addView(HorizontalScrollView(this).apply { addView(vars) })
        AlertDialog.Builder(this).setTitle(if (t == null) "Nueva plantilla" else "Editar plantilla")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Guardar") { _, _ ->
                val ti = title.text.toString().trim(); val b = body.text.toString().trim()
                if (ti.isEmpty() || b.isEmpty()) { toast("Faltan datos"); return@setPositiveButton }
                tpl.title = ti; tpl.body = b
                save({ Api.saveTemplate(app, tpl) })
            }
            .setNegativeButton("Cancelar", null).show()
    }

    // =========================================================
    // Resumen
    // =========================================================
    private fun showSummary() {
        setHeader("Resumen")
        if (isAdmin) addAction("👥 Equipo") { teamOpen = true; render() }
        addAction("⚙") { settings() }
        val wrapChips = ownerChips()
        val (_, box) = scrollPage()
        wrapChips?.let { box.addView(it, lp(MATCH, WRAP).margins(b = dp(8))) }
        val stages = Store.stages
        val contacts = visibleContacts()
        val now = System.currentTimeMillis()
        val wonIds = stages.filter { it.kind == 1 }.map { it.id }.toSet()
        val lostIds = stages.filter { it.kind == 2 }.map { it.id }.toSet()
        val won = contacts.filter { it.stageId in wonIds }
        val lost = contacts.filter { it.stageId in lostIds }
        val open = contacts.filter { it.stageId !in wonIds && it.stageId !in lostIds }
        val closed = won.size + lost.size
        val conv = if (closed > 0) won.size * 100 / closed else 0
        val week = contacts.count { it.created > now - 7 * 86_400_000L }
        val overdue = contacts.count { it.followup in 1 until now }

        fun stat(label: String, value: String, color: Int): View {
            val c = card()
            c.addView(tv(value, 22f, color, true))
            c.addView(tv(label, 12f, C.MUTED))
            return c
        }
        fun pair(a: View, b: View) {
            val r = hbox()
            r.addView(a, lp(0, WRAP, 1f).margins(r = dp(5)))
            r.addView(b, lp(0, WRAP, 1f).margins(l = dp(5)))
            box.addView(r, lp(MATCH, WRAP).margins(b = dp(10)))
        }
        pair(stat("Contactos", contacts.size.toString(), C.TEXT), stat("Nuevos (7 días)", week.toString(), C.TEAL))
        pair(stat("En proceso", Fmt.money(open.sumOf { it.value }), C.ORANGE), stat("Ventas ganadas", Fmt.money(won.sumOf { it.value }), C.GREEN))
        pair(stat("Cierre (ganados vs perdidos)", "$conv %", C.TEAL), stat("Seguimientos vencidos", overdue.toString(), if (overdue > 0) C.RED else C.TEXT))

        // Desempeño por agente (admin, viendo a todo el equipo)
        if (isAdmin && ownerFilter == null && Store.users.size > 1) {
            val tc = card()
            tc.addView(tv("POR AGENTE", 12f, C.MUTED, true).apply { setPadding(0, 0, 0, dp(8)) })
            val head = hbox()
            head.addView(tv("Agente", 12f, C.MUTED), lp(0, WRAP, 1.4f))
            head.addView(tv("Clientes", 12f, C.MUTED).apply { gravity = Gravity.END }, lp(0, WRAP, 0.8f))
            head.addView(tv("Ganado", 12f, C.MUTED).apply { gravity = Gravity.END }, lp(0, WRAP, 1.2f))
            head.addView(tv("Vencidos", 12f, C.MUTED).apply { gravity = Gravity.END }, lp(0, WRAP, 0.8f))
            tc.addView(head)
            Store.users.forEach { u ->
                val mine = Store.contacts.filter { it.ownerId == u.id }
                val r = hbox().apply { setPadding(0, dp(6), 0, dp(6)) }
                r.addView(tv(u.name + if (!u.active) " (inactivo)" else "", 14f, C.TEXT, true), lp(0, WRAP, 1.4f))
                r.addView(tv(mine.size.toString(), 14f).apply { gravity = Gravity.END }, lp(0, WRAP, 0.8f))
                r.addView(tv(Fmt.money(mine.filter { it.stageId in wonIds }.sumOf { it.value }), 13f, C.GREEN).apply { gravity = Gravity.END }, lp(0, WRAP, 1.2f))
                val od = mine.count { it.followup in 1 until now }
                r.addView(tv(od.toString(), 14f, if (od > 0) C.RED else C.TEXT).apply { gravity = Gravity.END }, lp(0, WRAP, 0.8f))
                r.setOnClickListener { ownerFilter = u.id; render() }
                tc.addView(View(this).apply { setBackgroundColor(C.LINE) }, lp(MATCH, 1))
                tc.addView(r)
            }
            box.addView(tc, lp(MATCH, WRAP).margins(b = dp(10)))
        }

        val sc = card()
        sc.addView(tv("CONTACTOS POR ETAPA", 12f, C.MUTED, true).apply { setPadding(0, 0, 0, dp(8)) })
        val max = stages.maxOfOrNull { s -> contacts.count { it.stageId == s.id } }?.coerceAtLeast(1) ?: 1
        stages.forEach { s ->
            val n = contacts.count { it.stageId == s.id }
            val r = hbox().apply { setPadding(0, dp(4), 0, dp(4)) }
            r.addView(tv(s.name, 13f), lp(dp(100), WRAP))
            val track = LinearLayout(this).apply { background = rounded(C.LINE, dpf(6)) }
            track.addView(View(this).apply { background = rounded(s.color, dpf(6)) }, lp(0, dp(12), n.toFloat()))
            track.addView(View(this), lp(0, dp(12), (max - n).toFloat()))
            r.addView(track, lp(0, dp(12), 1f))
            r.addView(tv(n.toString(), 13f, C.TEXT, true).apply { gravity = Gravity.END }, lp(dp(36), WRAP))
            sc.addView(r)
        }
        box.addView(sc, lp(MATCH, WRAP).margins(b = dp(10)))

        val tagCard = card()
        tagCard.addView(tv("ETIQUETAS MÁS USADAS", 12f, C.MUTED, true).apply { setPadding(0, 0, 0, dp(8)) })
        val tagCount = contacts.flatMap { it.tagList() }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(8)
        if (tagCount.isEmpty()) tagCard.addView(tv("Aún no hay etiquetas", 13f, C.MUTED))
        tagCount.forEach { (t, n) ->
            val r = hbox().apply { setPadding(0, dp(3), 0, dp(3)) }
            r.addView(tv(t, 14f), lp(0, WRAP, 1f)); r.addView(tv(n.toString(), 14f, C.TEXT, true))
            tagCard.addView(r)
        }
        box.addView(tagCard, lp(MATCH, WRAP))
    }

    // =========================================================
    // Equipo: usuarios y administradores (solo admin)
    // =========================================================
    private fun showTeam() {
        if (!isAdmin) { teamOpen = false; render(); return }
        backView.visibility = View.VISIBLE
        setHeader("Equipo")
        val (_, box) = scrollPage()
        box.addView(tv("Los administradores ven a todos los clientes, asignan contactos, editan etapas y plantillas y manejan el equipo. Los agentes solo ven los clientes que tienen asignados.", 13f, C.MUTED).apply {
            setPadding(dp(4), 0, dp(4), dp(10))
        })
        run {
            val lc = card()
            lc.addView(tv("CHATS NUEVOS DE WHATSAPP SE ASIGNAN A", 12f, C.MUTED, true))
            val opts = mutableListOf<Pair<Long, String>>(0L to "Administrador principal", -1L to "Repartir entre agentes (por turno)")
            Store.users.filter { it.active }.forEach { opts.add(it.id to it.name) }
            val sp = Spinner(this).apply {
                adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, opts.map { it.second })
                isEnabled = false
            }
            var ready = false
            task({ Api.leadOwner(app) }) { cur ->
                sp.setSelection(opts.indexOfFirst { it.first == cur }.coerceAtLeast(0))
                sp.isEnabled = true
                sp.post { ready = true }
            }
            sp.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    if (!ready) return
                    task({ Api.setLeadOwner(app, opts[pos].first) }) { toast("Guardado ✅") }
                }
                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            }
            lc.addView(sp)
            box.addView(lc, lp(MATCH, WRAP).margins(b = dp(10)))
        }
        Store.users.forEach { u ->
            val cv = card()
            val r = hbox()
            val initial = u.name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
            r.addView(tv(initial, 18f, C.WHITE, true).apply {
                gravity = Gravity.CENTER
                background = rounded(if (u.isAdmin) C.DARK else C.TEAL, dpf(21))
            }, lp(dp(42), dp(42)).margins(r = dp(12)))
            val mid = vbox()
            mid.addView(tv(u.name + if (u.id == myId) " (tú)" else "", 15f, C.TEXT, true))
            mid.addView(tv("@" + u.username + "  ·  " + Store.contacts.count { it.ownerId == u.id } + " clientes", 13f, C.MUTED))
            r.addView(mid, lp(0, WRAP, 1f))
            val badges = vbox().apply { gravity = Gravity.END }
            badges.addView(chip(if (u.isAdmin) "Administrador" else "Agente", if (u.isAdmin) C.DARK else C.TEAL, u.isAdmin))
            if (!u.active) badges.addView(chip("Desactivado", C.RED), lp(WRAP, WRAP).margins(t = dp(4)))
            r.addView(badges)
            cv.addView(r)
            cv.setOnClickListener { editUser(u) }
            if (u.id != myId) cv.setOnLongClickListener { deleteUser(u); true }
            box.addView(cv, lp(MATCH, WRAP).margins(b = dp(8)))
        }
        box.addView(tv("Toca un usuario para editarlo. Mantén presionado para eliminarlo.", 12f, C.MUTED).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(8), 0, 0)
        })
        addFab { editUser(null) }
    }

    private fun editUser(existing: User?) {
        val u = existing?.copy() ?: User()
        val isNew = u.id == 0L
        val box = vbox().apply { setPadding(dp(20), dp(8), dp(20), dp(8)) }
        val name = input("Nombre completo", u.name, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS)
        val user = input("Usuario para entrar (sin espacios)", u.username, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
        val pass = input(if (isNew) "Contraseña (mínimo 6)" else "Nueva contraseña (vacío = no cambiar)", "",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
        box.addView(name); box.addView(user); box.addView(pass)
        box.addView(tv("Rol", 12f, C.MUTED).apply { setPadding(dp(4), dp(10), 0, 0) })
        val rg = RadioGroup(this)
        rg.addView(RadioButton(this).apply { text = "Agente: solo ve sus clientes"; id = 301; isChecked = !u.isAdmin })
        rg.addView(RadioButton(this).apply { text = "Administrador: ve y controla todo"; id = 302; isChecked = u.isAdmin })
        box.addView(rg)
        val active = CheckBox(this).apply { text = "Puede entrar (activo)"; isChecked = u.active }
        if (!isNew && u.id != myId) box.addView(active)

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (isNew) "Nuevo usuario" else "Editar usuario")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Guardar", null)
            .setNegativeButton("Cancelar", null)
            .create()
        dialog.setOnShowListener {
            val ok = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
            ok.setOnClickListener {
                val n = name.text.toString().trim()
                val un = user.text.toString().trim().lowercase()
                val p = pass.text.toString()
                if (n.isEmpty()) { name.error = "Escribe el nombre"; return@setOnClickListener }
                if (!Regex("^[a-z0-9._-]{3,40}$").matches(un)) { user.error = "Mínimo 3 letras o números, sin espacios"; return@setOnClickListener }
                if (isNew && p.length < 6) { pass.error = "Mínimo 6 caracteres"; return@setOnClickListener }
                if (!isNew && p.isNotEmpty() && p.length < 6) { pass.error = "Mínimo 6 caracteres"; return@setOnClickListener }
                u.name = n; u.username = un
                u.role = if (rg.checkedRadioButtonId == 302) "admin" else "agent"
                if (!isNew && u.id != myId) u.active = active.isChecked
                ok.isEnabled = false
                task({ Api.saveUser(app, u, p.ifEmpty { null }); Store.reload(app) }, onError = { ok.isEnabled = true }) {
                    dialog.dismiss()
                    if (isNew) {
                        AlertDialog.Builder(this).setTitle("Usuario creado ✅")
                            .setMessage("Compártele estos datos para que entre desde su celular:\n\nServidor: ${Prefs.server(this)}\nUsuario: $un\nContraseña: $p")
                            .setPositiveButton("Enviar por WhatsApp") { _, _ ->
                                val msg = "Tu acceso al CRM:\nServidor: ${Prefs.server(this)}\nUsuario: $un\nContraseña: $p\n\nInstala la app CRM WhatsApp y entra con estos datos."
                                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, msg), "Enviar acceso"))
                            }
                            .setNegativeButton("Cerrar", null).show()
                    }
                    if (u.id == myId && u.role != "admin") { teamOpen = false }
                    render()
                }
            }
        }
        dialog.show()
    }

    private fun deleteUser(u: User) {
        val others = Store.users.filter { it.id != u.id && it.active }
        if (others.isEmpty()) { toast("No hay a quién pasarle sus clientes"); return }
        val count = Store.contacts.count { it.ownerId == u.id }
        val names = others.map { it.name + if (it.isAdmin) " (admin)" else "" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Eliminar a ${u.name}: ¿a quién pasan sus $count clientes?")
            .setItems(names) { _, w ->
                confirm("¿Eliminar a ${u.name}? Sus clientes pasarán a ${others[w].name}. Si solo quieres que ya no entre, mejor desactívalo.") {
                    save({ Api.deleteUser(app, u.id, others[w].id) })
                }
            }
            .setNegativeButton("Cancelar", null).show()
    }

    // =========================================================
    // Ajustes y cuenta
    // =========================================================
    private fun settings() {
        val me = Store.me
        val box = vbox().apply { setPadding(dp(20), dp(8), dp(20), 0) }
        box.addView(tv("Sesión", 12f, C.MUTED))
        box.addView(tv((me?.name ?: "") + "  ·  " + (if (me?.isAdmin == true) "Administrador" else "Agente"), 15f, C.TEXT, true))
        box.addView(tv("@" + (me?.username ?: "") + "  ·  " + Prefs.server(this), 12f, C.MUTED))
        val accRow = hbox().apply { setPadding(0, dp(8), 0, dp(6)) }
        box.addView(accRow)

        val biz = input("Nombre de tu negocio", Prefs.business(this))
        val cc = input("Lada de país (México = 52)", Prefs.cc(this), InputType.TYPE_CLASS_NUMBER)
        box.addView(tv("Negocio", 12f, C.MUTED).apply { setPadding(0, dp(10), 0, 0) }); box.addView(biz)
        box.addView(tv("Lada para números de 10 dígitos", 12f, C.MUTED).apply { setPadding(0, dp(10), 0, 0) }); box.addView(cc)
        box.addView(tv("Abrir mensajes con", 12f, C.MUTED).apply { setPadding(0, dp(10), 0, 0) })
        val pkgs = listOf("" to "Preguntar / automático", "com.whatsapp" to "WhatsApp", "com.whatsapp.w4b" to "WhatsApp Business")
        val rg = RadioGroup(this)
        val cur = Prefs.waPkg(this)
        pkgs.forEachIndexed { i, (p, label) ->
            rg.addView(RadioButton(this).apply { text = label; id = 200 + i; isChecked = p == cur })
        }
        box.addView(rg)
        val dialog = AlertDialog.Builder(this).setTitle("Ajustes").setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Guardar") { _, _ ->
                Prefs.setBusiness(this, biz.text.toString().trim())
                Prefs.setCc(this, cc.text.toString().filter { it.isDigit() }.ifEmpty { "52" })
                val idx = (rg.checkedRadioButtonId - 200).coerceIn(0, pkgs.size - 1)
                Prefs.setWaPkg(this, pkgs[idx].first)
                render()
            }
            .setNegativeButton("Cancelar", null).create()
        accRow.addView(btn("🔑 Contraseña", C.COLUMN, C.TEAL) { dialog.dismiss(); changePassword() }, lp(0, WRAP, 1f).margins(r = dp(6)))
        accRow.addView(btn("Salir", C.RED) {
            dialog.dismiss()
            confirm("¿Cerrar sesión en este celular?") { logout() }
        })
        dialog.show()
    }

    private fun changePassword() {
        val box = vbox().apply { setPadding(dp(20), dp(8), dp(20), 0) }
        val cur = input("Contraseña actual", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val nw = input("Nueva contraseña (mínimo 6)", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        box.addView(cur); box.addView(nw)
        AlertDialog.Builder(this).setTitle("Cambiar contraseña").setView(box)
            .setPositiveButton("Guardar") { _, _ ->
                val a = cur.text.toString(); val b = nw.text.toString()
                if (b.length < 6) { toast("La nueva contraseña debe tener al menos 6 caracteres"); return@setPositiveButton }
                task({ Api.changePassword(app, a, b) }) { toast("Contraseña actualizada ✅") }
            }
            .setNegativeButton("Cancelar", null).show()
    }

    // =========================================================
    // Difusión por la API de WhatsApp
    // =========================================================
    private var bcRunning = false

    private fun startBroadcast(list: List<Contact>) {
        if (list.isEmpty()) { toast("No hay contactos en esta lista"); return }
        val open = list.filter { it.windowOpen }
        val scope = if (tagFilter != null) "con la etiqueta \"$tagFilter\"" else "de la lista actual"
        AlertDialog.Builder(this).setTitle("Difusión a ${list.size} contacto(s) $scope")
            .setItems(arrayOf(
                "Plantilla aprobada de WhatsApp (llega a todos)",
                "Respuesta rápida del CRM (solo ${open.size} que escribieron en las últimas 24 h)"
            )) { _, w ->
                if (w == 0) pickWaTemplate(null) { t, params -> runBroadcast(list) { c -> Api.sendWaTemplate(app, c.id, t, params.map { p -> p.replace("{nombre}", c.name.trim().split(" ").first()) }) } }
                else {
                    val ts = Store.templates
                    if (ts.isEmpty() || open.isEmpty()) { toast("No hay plantillas o nadie escribió en 24 h"); return@setItems }
                    AlertDialog.Builder(this).setTitle("Respuesta rápida")
                        .setItems(ts.map { it.title }.toTypedArray()) { _, k ->
                            runBroadcast(open) { c -> Api.sendText(app, c.id, Wa.fill(ts[k].body, c, Store.stageName(c.stageId), Prefs.business(this))) }
                        }.show()
                }
            }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun runBroadcast(list: List<Contact>, send: (Contact) -> Unit) {
        confirm("¿Enviar a ${list.size} contacto(s)? Se manda uno por uno desde el servidor.") {
            bcRunning = true
            toast("Enviando…")
            task({
                var ok = 0; val fails = mutableListOf<String>()
                list.forEach { c ->
                    try { send(c); ok++ } catch (e: Exception) { fails.add("${c.name}: ${e.message}") }
                    Thread.sleep(250)
                }
                Store.reload(app)
                ok to fails
            }, onError = { bcRunning = false }) { (ok, fails) ->
                bcRunning = false
                AlertDialog.Builder(this).setTitle("Difusión terminada")
                    .setMessage("Enviados: $ok\nCon error: ${fails.size}" + if (fails.isNotEmpty()) "\n\n" + fails.take(8).joinToString("\n") else "")
                    .setPositiveButton("OK", null).show()
                render()
            }
        }
    }

    // =========================================================
    // CSV
    // =========================================================
    private fun exportCsv() {
        val name = "crm_contactos_" + SimpleDateFormat("yyyyMMdd", Locale.US).format(Date()) + ".csv"
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("text/csv").putExtra(Intent.EXTRA_TITLE, name)
        try { startActivityForResult(i, REQ_EXPORT) } catch (e: Exception) { toast("No se pudo exportar") }
    }

    private fun importCsv() {
        val who = if (isAdmin) "Quedarán asignados a ti; después puedes reasignarlos." else "Quedarán asignados a ti."
        AlertDialog.Builder(this).setTitle("Importar CSV")
            .setMessage("Columnas: nombre, telefono, etapa, etiquetas, valor, notas.\nLa primera fila puede ser el encabezado. Los teléfonos repetidos se omiten.\n\n$who")
            .setPositiveButton("Elegir archivo") { _, _ ->
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                    .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("text/csv", "text/comma-separated-values", "text/plain", "application/csv", "application/vnd.ms-excel"))
                try { startActivityForResult(i, REQ_IMPORT) } catch (e: Exception) { toast("No se pudo abrir") }
            }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun doImport(uri: Uri) {
        val text = try {
            contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
        } catch (e: Exception) { toast("No se pudo leer el archivo"); return }
        val rows = Csv.parse(text)
        if (rows.isEmpty()) { toast("Archivo vacío"); return }
        var header = rows.first().map { it.trim().lowercase() }
        val hasHeader = header.any { it.startsWith("nombre") || it.startsWith("name") }
        val data = if (hasHeader) rows.drop(1) else rows
        if (!hasHeader) header = listOf("nombre", "telefono", "etapa", "etiquetas", "valor", "notas")
        fun col(vararg names: String) = header.indexOfFirst { h -> names.any { h.startsWith(it) } }
        val iName = col("nombre", "name").let { if (it < 0) 0 else it }
        val iPhone = col("tel", "phone", "cel", "whats").let { if (it < 0) 1 else it }
        val iStage = col("etapa", "stage")
        val iTags = col("etiqueta", "tag")
        val iValue = col("valor", "value", "monto")
        val iNotes = col("nota", "note")
        val stages = Store.stages
        val me = myId
        toast("Importando ${data.size} filas…")
        task({
            var added = 0; var skipped = 0
            for (r in data) {
                fun g(i: Int) = if (i in r.indices) r[i].trim() else ""
                val name = g(iName); val phone = g(iPhone)
                if (name.isEmpty() || phone.count { it.isDigit() } < 8) { skipped++; continue }
                val stName = g(iStage)
                val st = stages.firstOrNull { it.name.equals(stName, true) } ?: stages.first()
                val c = Contact(
                    name = name, phone = phone, stageId = st.id, tags = g(iTags), ownerId = me,
                    value = g(iValue).replace("$", "").replace(",", "").toDoubleOrNull() ?: 0.0, notes = g(iNotes)
                )
                try { Api.saveContact(app, c, "Importado desde CSV"); added++ } catch (e: ApiError) {
                    if (e.code == 409 || e.code == 400) skipped++ else throw e
                }
            }
            Store.reload(app)
            added to skipped
        }) { (added, skipped) ->
            AlertDialog.Builder(this).setTitle("Importación lista")
                .setMessage("Agregados: $added\nOmitidos (repetidos o sin teléfono): $skipped")
                .setPositiveButton("OK", null).show()
            render()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQ_PICK -> {
                val target = pickTarget ?: return
                try {
                    contentResolver.query(
                        uri, arrayOf(
                            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                            ContactsContract.CommonDataKinds.Phone.NUMBER
                        ), null, null, null
                    )?.use { c ->
                        if (c.moveToFirst()) {
                            target.first.setText(c.getString(0) ?: "")
                            target.second.setText(c.getString(1) ?: "")
                        }
                    }
                } catch (e: Exception) { toast("No se pudo leer el contacto") }
            }
            REQ_EXPORT -> {
                try {
                    val data = pendingExport ?: Csv.export(filteredContacts(), Store.stages)
                    pendingExport = null
                    contentResolver.openOutputStream(uri)?.use { it.write(data.toByteArray(Charsets.UTF_8)) }
                    toast("Respaldo guardado ✅")
                } catch (e: Exception) { toast("Error al guardar") }
            }
            REQ_IMPORT -> doImport(uri)
        }
    }

    private fun confirm(msg: String, onYes: () -> Unit) {
        AlertDialog.Builder(this).setMessage(msg)
            .setPositiveButton("Sí") { _, _ -> onYes() }
            .setNegativeButton("No", null).show()
    }
}
