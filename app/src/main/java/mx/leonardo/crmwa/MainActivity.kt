package mx.leonardo.crmwa

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Intent
import android.content.pm.PackageManager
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
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.PopupMenu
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

class MainActivity : Activity() {

    companion object {
        const val REQ_PICK = 10
        const val REQ_EXPORT = 11
        const val REQ_IMPORT = 12
        val TABS = listOf("Embudo", "Contactos", "Agenda", "Plantillas", "Resumen")
        val ICONS = listOf("▥", "☰", "⏰", "✉", "◔")
    }

    private lateinit var db: Db
    private lateinit var content: FrameLayout
    private lateinit var titleView: TextView
    private lateinit var backView: TextView
    private lateinit var actions: LinearLayout
    private val navItems = mutableListOf<LinearLayout>()

    private var tab = 0
    private var detailId = -1L
    private var search = ""
    private var tagFilter: String? = null
    private var listBox: LinearLayout? = null
    private var pickTarget: Pair<EditText, EditText>? = null

    // Difusión (envío uno por uno)
    private var bcQueue = listOf<Long>()
    private var bcTemplate: Template? = null
    private var bcIndex = 0
    private var bcAwaiting = false

    // =========================================================
    // Ciclo de vida
    // =========================================================
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        db = Db.get(this)
        Reminders.ensureChannel(this)
        window.statusBarColor = C.DARK
        window.navigationBarColor = C.WHITE

        val root = vbox().apply { setBackgroundColor(C.BG) }

        // Encabezado
        val header = hbox().apply {
            setBackgroundColor(C.DARK)
            setPadding(dp(8), dp(10), dp(8), dp(10))
        }
        backView = tv("←", 22f, C.WHITE, true).apply {
            setPadding(dp(8), 0, dp(12), 0)
            visibility = View.GONE
            setOnClickListener { goBack() }
        }
        titleView = tv("CRM", 20f, C.WHITE, true).apply { setPadding(dp(8), 0, 0, 0) }
        actions = hbox()
        header.addView(backView)
        header.addView(titleView, lp(0, WRAP, 1f))
        header.addView(actions)
        root.addView(header, lp(MATCH, WRAP))

        content = FrameLayout(this)
        root.addView(content, lp(MATCH, 0, 1f))

        // Barra inferior
        val nav = hbox().apply {
            setBackgroundColor(C.WHITE)
            elevation = dpf(8)
            setPadding(0, dp(6), 0, dp(6))
        }
        TABS.forEachIndexed { i, name ->
            val item = vbox().apply {
                gravity = Gravity.CENTER
                isClickable = true
                setOnClickListener { detailId = -1; tab = i; render() }
            }
            item.addView(tv(ICONS[i], 18f, C.MUTED).apply { gravity = Gravity.CENTER })
            item.addView(tv(name, 11f, C.MUTED).apply { gravity = Gravity.CENTER })
            navItems.add(item)
            nav.addView(item, lp(0, WRAP, 1f))
        }
        root.addView(nav, lp(MATCH, WRAP))
        setContentView(root)

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)

        render()
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (bcAwaiting) {
            bcAwaiting = false
            content.postDelayed({ nextBroadcast() }, 350)
        } else if (::content.isInitialized && content.childCount > 0) {
            render()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (detailId >= 0) goBack() else if (tab != 0) { tab = 0; render() } else super.onBackPressed()
    }

    private fun goBack() {
        detailId = -1; render()
    }

    private fun handleIntent(i: Intent?) {
        if (i == null) return
        val cid = i.getLongExtra("contact_id", -1L)
        if (cid > 0) {
            i.removeExtra("contact_id")
            openDetail(cid); return
        }
        if (i.action == Intent.ACTION_SEND) {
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
            i.action = null
            val existing = db.findByPhone(phone.filter { it.isDigit() })
            if (existing != null) {
                toast("Ese número ya está en el CRM")
                openDetail(existing.id)
            } else {
                editContact(Contact(name = name, phone = phone))
            }
        }
    }

    // =========================================================
    // Renderizado general
    // =========================================================
    private fun render() {
        content.removeAllViews()
        actions.removeAllViews()
        listBox = null
        navItems.forEachIndexed { i, item ->
            val color = if (i == tab) C.TEAL else C.MUTED
            (item.getChildAt(0) as TextView).setTextColor(color)
            (item.getChildAt(1) as TextView).apply {
                setTextColor(color); typeface = if (i == tab) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
        }
        if (detailId >= 0) { showDetail(detailId); return }
        backView.visibility = View.GONE
        when (tab) {
            0 -> showPipeline()
            1 -> showContacts()
            2 -> showAgenda()
            3 -> showTemplates()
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

    private fun stageMap() = db.stages().associateBy { it.id }

    // =========================================================
    // Embudo (kanban)
    // =========================================================
    private fun showPipeline() {
        setHeader(Prefs.business(this).ifBlank { "Embudo de ventas" })
        addAction("Etapas") { editStages() }
        val stages = db.stages()
        val contacts = db.contacts()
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
            list.forEach { c ->
                inner.addView(kanbanCard(c, stages, idx), lp(MATCH, WRAP).margins(b = dp(8)))
            }
            sv.addView(inner)
            col.addView(sv, lp(MATCH, 0, 1f))
            row.addView(col, lp(dp(270), MATCH).margins(r = dp(8)))
        }
        hs.addView(row, FrameLayout.LayoutParams(WRAP, MATCH))
        content.addView(hs, FrameLayout.LayoutParams(MATCH, MATCH))
        addFab { editContact(null) }
    }

    private fun kanbanCard(c: Contact, stages: List<Stage>, idx: Int): View {
        val cv = card()
        cv.addView(tv(c.name, 15f, C.TEXT, true))
        cv.addView(tv(c.phone, 13f, C.MUTED))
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
        bar.addView(tv("💬 WhatsApp", 13f, C.TEAL, true).apply {
            setOnClickListener { Wa.open(this@MainActivity, c.phone, null); db.addLog(c.id, "wa", "Chat abierto") }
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

    private fun moveTo(c: Contact, s: Stage) {
        if (c.stageId == s.id) return
        c.stageId = s.id
        db.saveContact(c)
        db.addLog(c.id, "etapa", "Movido a ${s.name}")
        if (s.kind != 0 && c.followup > 0) {
            c.followup = 0; db.saveContact(c); Reminders.cancel(this, c.id)
        }
        render()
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
            val stages = db.stages()
            stages.forEachIndexed { i, s ->
                val r = hbox().apply { setPadding(0, dp(6), 0, dp(6)) }
                r.addView(View(this).apply { background = rounded(s.color, dpf(6)) }, lp(dp(12), dp(12)).margins(r = dp(8)))
                val label = s.name + when (s.kind) { 1 -> "  (ganado)"; 2 -> "  (perdido)"; else -> "" }
                r.addView(tv(label, 15f), lp(0, WRAP, 1f))
                fun icon(t: String, f: () -> Unit) = tv(t, 17f, C.TEAL, true).apply {
                    setPadding(dp(8), dp(2), dp(8), dp(2)); setOnClickListener { f() }
                }
                if (i > 0) r.addView(icon("↑") {
                    val prev = stages[i - 1]
                    val p = s.position; s.position = prev.position; prev.position = p
                    if (s.position == prev.position) s.position -= 1
                    db.updateStage(s); db.updateStage(prev); rebuild()
                })
                if (i < stages.size - 1) r.addView(icon("↓") {
                    val next = stages[i + 1]
                    val p = s.position; s.position = next.position; next.position = p
                    if (s.position == next.position) s.position += 1
                    db.updateStage(s); db.updateStage(next); rebuild()
                })
                r.addView(icon("✎") { stageDialog(s) { rebuild() } })
                if (stages.size > 1) r.addView(icon("✕") {
                    val target = stages.first { it.id != s.id }
                    confirm("¿Eliminar la etapa \"${s.name}\"? Sus contactos pasarán a \"${target.name}\".") {
                        db.deleteStage(s.id, target.id); rebuild()
                    }
                })
                box.addView(r)
            }
        }
        rebuild()
        dialog.setOnShowListener {
            dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).setOnClickListener { stageDialog(null) { rebuild() } }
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
                if (s == null) db.addStage(n, kind) else { s.name = n; s.kind = kind; db.updateStage(s) }
                done()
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
            pm.menu.add(0, 1, 0, "Exportar CSV")
            pm.menu.add(0, 2, 1, "Importar CSV")
            pm.setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> exportCsv()
                    2 -> importCsv()
                }
                true
            }
            pm.show()
        }

        val wrap = vbox()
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
        val tags = db.allTags()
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
        return db.contacts().filter { c ->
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
        mid.addView(tv(c.name, 15f, C.TEXT, true))
        val sub = buildString {
            append(c.phone)
            if (st != null) append("  ·  ").append(st.name)
        }
        mid.addView(tv(sub, 13f, C.MUTED))
        if (c.followup > 0) {
            val late = c.followup < System.currentTimeMillis()
            mid.addView(tv("⏰ " + Fmt.relative(c.followup), 12f, if (late) C.RED else C.ORANGE))
        }
        row.addView(mid, lp(0, WRAP, 1f))
        row.addView(tv("💬", 22f).apply {
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener { Wa.open(this@MainActivity, c.phone, null); db.addLog(c.id, "wa", "Chat abierto") }
        })
        return row
    }

    private fun editContact(existing: Contact?) {
        val c = existing ?: Contact()
        val isNew = c.id == 0L
        val stages = db.stages()
        if (stages.isEmpty()) { toast("Primero crea una etapa"); return }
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
        val value = input("Valor del negocio (\$)", if (c.value > 0) c.value.toString() else "",
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        val tags = input("Etiquetas (separadas por coma)", c.tags)
        val notes = input("Notas", c.notes, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES).apply {
            minLines = 2
        }
        box.addView(value); box.addView(tags); box.addView(notes)
        val existingTags = db.allTags()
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
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val n = name.text.toString().trim()
                val p = phone.text.toString().trim()
                if (n.isEmpty()) { name.error = "Escribe un nombre"; return@setOnClickListener }
                if (p.count { it.isDigit() } < 8) { phone.error = "Teléfono inválido"; return@setOnClickListener }
                val dup = db.findByPhone(p.filter { it.isDigit() })
                if (dup != null && dup.id != c.id) { phone.error = "Ya existe: ${dup.name}"; return@setOnClickListener }
                val oldStage = c.stageId
                c.name = n; c.phone = p
                c.stageId = stages[spinner.selectedItemPosition.coerceIn(0, stages.size - 1)].id
                c.value = value.text.toString().replace(",", "").toDoubleOrNull() ?: 0.0
                c.tags = tags.text.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() }.joinToString(", ")
                c.notes = notes.text.toString().trim()
                db.saveContact(c)
                if (isNew) db.addLog(c.id, "nota", "Contacto creado")
                else if (oldStage != c.stageId) db.addLog(c.id, "etapa", "Movido a ${stages.first { it.id == c.stageId }.name}")
                dialog.dismiss()
                if (isNew) openDetail(c.id) else render()
            }
        }
        dialog.show()
    }

    // =========================================================
    // Ficha del contacto
    // =========================================================
    private fun openDetail(id: Long) {
        if (db.contact(id) == null) return
        detailId = id
        render()
    }

    private fun showDetail(id: Long) {
        val c = db.contact(id)
        if (c == null) { detailId = -1; render(); return }
        val stages = db.stages()
        val st = stages.firstOrNull { it.id == c.stageId }
        backView.visibility = View.VISIBLE
        setHeader(c.name)
        addAction("✎") { editContact(c) }
        addAction("🗑") {
            confirm("¿Eliminar a ${c.name} y todo su historial?") {
                Reminders.cancel(this, c.id); db.deleteContact(c.id); detailId = -1; render()
            }
        }
        val (_, box) = scrollPage()

        // Tarjeta principal
        val main = card()
        main.addView(tv(c.name, 22f, C.TEXT, true))
        main.addView(tv(c.phone, 15f, C.MUTED))
        main.addView(tv("Cliente desde " + Fmt.date(c.created), 12f, C.MUTED))
        val acts = hbox().apply { setPadding(0, dp(12), 0, 0) }
        acts.addView(btn("💬 WhatsApp", C.GREEN) {
            Wa.open(this, c.phone, null); db.addLog(c.id, "wa", "Chat abierto")
        }, lp(0, WRAP, 1f).margins(r = dp(6)))
        acts.addView(btn("✉ Plantilla", C.TEAL) { chooseTemplate(c) }, lp(0, WRAP, 1f).margins(r = dp(6)))
        acts.addView(btn("📞", C.COLUMN, C.TEAL) {
            db.addLog(c.id, "llamada", "Llamada")
            startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + c.phone.filter { it.isDigit() || it == '+' })))
        })
        main.addView(acts)
        box.addView(main, lp(MATCH, WRAP).margins(b = dp(10)))

        // Etapa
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

        // Seguimiento
        val fu = card()
        fu.addView(tv("PRÓXIMO SEGUIMIENTO", 12f, C.MUTED, true))
        if (c.followup > 0) {
            val late = c.followup < System.currentTimeMillis()
            fu.addView(tv((if (late) "⚠ Vencido: " else "⏰ ") + Fmt.dateTime(c.followup), 16f, if (late) C.RED else C.TEXT, true).apply {
                setPadding(0, dp(6), 0, 0)
            })
        } else fu.addView(tv("Sin seguimiento programado", 14f, C.MUTED).apply { setPadding(0, dp(6), 0, 0) })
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
        if (c.followup > 0) q2.addView(btn("✓ Hecho", C.GREEN) {
            db.addLog(c.id, "seguimiento", "Seguimiento completado")
            setFollowup(c, 0)
        }, lp(0, WRAP, 1f))
        fu.addView(q2)
        box.addView(fu, lp(MATCH, WRAP).margins(b = dp(10)))

        // Datos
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

        // Historial
        val hist = card()
        val hh = hbox()
        hh.addView(tv("HISTORIAL", 12f, C.MUTED, true), lp(0, WRAP, 1f))
        hh.addView(tv("+ Nota", 14f, C.TEAL, true).apply {
            setPadding(dp(8), dp(4), dp(4), dp(4))
            setOnClickListener { addNote(c) }
        })
        hist.addView(hh)
        val logs = db.logs(c.id)
        if (logs.isEmpty()) hist.addView(tv("Sin actividad todavía", 13f, C.MUTED).apply { setPadding(0, dp(6), 0, 0) })
        logs.take(100).forEach { l ->
            val icon = when (l.kind) { "wa" -> "💬"; "etapa" -> "➜"; "llamada" -> "📞"; "seguimiento" -> "⏰"; else -> "📝" }
            val r = vbox().apply { setPadding(0, dp(8), 0, dp(8)) }
            r.addView(tv("$icon  ${l.text}", 14f))
            r.addView(tv(Fmt.dateTime(l.ts), 11f, C.MUTED).apply { setPadding(dp(24), 0, 0, 0) })
            r.setOnLongClickListener { confirm("¿Borrar esta entrada del historial?") { db.deleteLog(l.id); render() }; true }
            hist.addView(View(this).apply { setBackgroundColor(C.LINE) }, lp(MATCH, 1))
            hist.addView(r)
        }
        box.addView(hist, lp(MATCH, WRAP))
    }

    private fun setFollowup(c: Contact, ms: Long) {
        c.followup = ms
        db.saveContact(c)
        if (ms > 0) {
            Reminders.schedule(this, c)
            db.addLog(c.id, "seguimiento", "Seguimiento para " + Fmt.dateTime(ms))
            toast("Te aviso: " + Fmt.relative(ms))
        } else Reminders.cancel(this, c.id)
        render()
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
                if (t.isNotEmpty()) { db.addLog(c.id, "nota", t); render() }
            }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun chooseTemplate(c: Contact) {
        val ts = db.templates()
        if (ts.isEmpty()) { toast("No tienes plantillas"); return }
        val stName = db.stages().firstOrNull { it.id == c.stageId }?.name ?: ""
        AlertDialog.Builder(this).setTitle("Enviar plantilla")
            .setItems(ts.map { it.title }.toTypedArray()) { _, w ->
                val t = ts[w]
                val msg = Wa.fill(t.body, c, stName, Prefs.business(this))
                db.addLog(c.id, "wa", "Plantilla enviada: ${t.title}")
                Wa.open(this, c.phone, msg)
            }.show()
    }

    // =========================================================
    // Agenda de seguimientos
    // =========================================================
    private fun showAgenda() {
        setHeader("Seguimientos")
        val (_, box) = scrollPage()
        val now = System.currentTimeMillis()
        val endToday = Fmt.startOfDay(now) + 86_400_000L
        val all = db.contacts().filter { it.followup > 0 }.sortedBy { it.followup }
        val stages = stageMap()
        val groups = listOf(
            Triple("Vencidos", C.RED, all.filter { it.followup < now }),
            Triple("Hoy", C.ORANGE, all.filter { it.followup in now until endToday }),
            Triple("Próximos", C.TEAL, all.filter { it.followup >= endToday })
        )
        if (all.isEmpty()) {
            box.addView(tv("No tienes seguimientos pendientes.\n\nAbre un contacto y programa cuándo volver a escribirle; la app te avisará con una notificación.", 15f, C.MUTED).apply {
                gravity = Gravity.CENTER; setPadding(dp(16), dp(60), dp(16), 0)
            })
            return
        }
        groups.forEach { (title, color, list) ->
            if (list.isEmpty()) return@forEach
            box.addView(tv("$title (${list.size})", 14f, color, true).apply { setPadding(dp(4), dp(10), 0, dp(6)) })
            list.forEach { c ->
                val r = card()
                val top = hbox()
                val left = vbox()
                left.addView(tv(c.name, 15f, C.TEXT, true))
                left.addView(tv(Fmt.dateTime(c.followup) + "  ·  " + (stages[c.stageId]?.name ?: ""), 12f, color))
                if (c.notes.isNotBlank()) left.addView(tv(c.notes.take(80), 13f, C.MUTED))
                top.addView(left, lp(0, WRAP, 1f))
                r.addView(top)
                val bar = hbox().apply { setPadding(0, dp(8), 0, 0) }
                bar.addView(btn("💬 Escribir", C.GREEN) { chooseTemplate(c) }, lp(0, WRAP, 1f).margins(r = dp(4)))
                bar.addView(btn("+1 día", C.COLUMN, C.TEAL) {
                    val cal = Calendar.getInstance().apply {
                        timeInMillis = maxOf(c.followup, now); add(Calendar.DAY_OF_YEAR, 1)
                    }
                    setFollowup(c, cal.timeInMillis)
                }, lp(0, WRAP, 1f).margins(r = dp(4)))
                bar.addView(btn("✓", C.TEAL) {
                    db.addLog(c.id, "seguimiento", "Seguimiento completado"); setFollowup(c, 0)
                })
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
        db.templates().forEach { t ->
            val c = card()
            c.addView(tv(t.title, 15f, C.TEXT, true))
            c.addView(tv(t.body, 14f, C.MUTED).apply { setPadding(0, dp(4), 0, 0) })
            c.setOnClickListener { editTemplate(t) }
            c.setOnLongClickListener {
                confirm("¿Eliminar la plantilla \"${t.title}\"?") { db.deleteTemplate(t.id); render() }; true
            }
            box.addView(c, lp(MATCH, WRAP).margins(b = dp(8)))
        }
        box.addView(tv("Mantén presionada una plantilla para eliminarla.", 12f, C.MUTED).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(8), 0, 0)
        })
        addFab { editTemplate(null) }
    }

    private fun editTemplate(t: Template?) {
        val tpl = t ?: Template()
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
                tpl.title = ti; tpl.body = b; db.saveTemplate(tpl); render()
            }
            .setNegativeButton("Cancelar", null).show()
    }

    // =========================================================
    // Resumen
    // =========================================================
    private fun showSummary() {
        setHeader("Resumen")
        addAction("Ajustes") { settings() }
        val (_, box) = scrollPage()
        val stages = db.stages()
        val contacts = db.contacts()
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
        if (tagCount.isEmpty()) tagCard.addView(tv("Aún no usas etiquetas", 13f, C.MUTED))
        tagCount.forEach { (t, n) ->
            val r = hbox().apply { setPadding(0, dp(3), 0, dp(3)) }
            r.addView(tv(t, 14f), lp(0, WRAP, 1f)); r.addView(tv(n.toString(), 14f, C.TEXT, true))
            tagCard.addView(r)
        }
        box.addView(tagCard, lp(MATCH, WRAP))
    }

    private fun settings() {
        val box = vbox().apply { setPadding(dp(20), dp(8), dp(20), 0) }
        val biz = input("Nombre de tu negocio", Prefs.business(this))
        val cc = input("Lada de país (México = 52)", Prefs.cc(this), InputType.TYPE_CLASS_NUMBER)
        box.addView(tv("Negocio", 12f, C.MUTED)); box.addView(biz)
        box.addView(tv("Lada para números de 10 dígitos", 12f, C.MUTED).apply { setPadding(0, dp(10), 0, 0) }); box.addView(cc)
        box.addView(tv("Abrir mensajes con", 12f, C.MUTED).apply { setPadding(0, dp(10), 0, 0) })
        val pkgs = listOf("" to "Preguntar / automático", "com.whatsapp" to "WhatsApp", "com.whatsapp.w4b" to "WhatsApp Business")
        val rg = RadioGroup(this)
        val cur = Prefs.waPkg(this)
        pkgs.forEachIndexed { i, (p, label) ->
            rg.addView(RadioButton(this).apply { text = label; id = 200 + i; isChecked = p == cur })
        }
        box.addView(rg)
        box.addView(tv("Tus datos se guardan solo en este celular. Usa Contactos → ⋮ → Exportar CSV para respaldarlos.", 12f, C.MUTED).apply {
            setPadding(0, dp(12), 0, 0)
        })
        AlertDialog.Builder(this).setTitle("Ajustes").setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Guardar") { _, _ ->
                Prefs.setBusiness(this, biz.text.toString().trim())
                Prefs.setCc(this, cc.text.toString().filter { it.isDigit() }.ifEmpty { "52" })
                val idx = (rg.checkedRadioButtonId - 200).coerceIn(0, pkgs.size - 1)
                Prefs.setWaPkg(this, pkgs[idx].first)
                render()
            }
            .setNegativeButton("Cancelar", null).show()
    }

    // =========================================================
    // Difusión: envía una plantilla a una lista, uno por uno
    // =========================================================
    private fun startBroadcast(list: List<Contact>) {
        if (list.isEmpty()) { toast("No hay contactos en esta lista"); return }
        val ts = db.templates()
        if (ts.isEmpty()) { toast("Crea una plantilla primero"); return }
        val scope = if (tagFilter != null) "con la etiqueta \"$tagFilter\"" else "de la lista actual"
        AlertDialog.Builder(this).setTitle("Difusión a ${list.size} contacto(s) $scope")
            .setItems(ts.map { it.title }.toTypedArray()) { _, w ->
                bcTemplate = ts[w]; bcQueue = list.map { it.id }; bcIndex = 0
                nextBroadcast()
            }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun nextBroadcast() {
        val t = bcTemplate ?: return
        if (bcIndex >= bcQueue.size) {
            toast("Difusión terminada ✅"); bcTemplate = null; render(); return
        }
        val c = db.contact(bcQueue[bcIndex])
        if (c == null) { bcIndex++; nextBroadcast(); return }
        val stName = db.stages().firstOrNull { it.id == c.stageId }?.name ?: ""
        val msg = Wa.fill(t.body, c, stName, Prefs.business(this))
        AlertDialog.Builder(this)
            .setTitle("Difusión ${bcIndex + 1} de ${bcQueue.size}")
            .setMessage("Para: ${c.name}\n\n$msg")
            .setCancelable(false)
            .setPositiveButton("Abrir WhatsApp") { _, _ ->
                db.addLog(c.id, "wa", "Difusión: ${t.title}")
                bcIndex++; bcAwaiting = true
                Wa.open(this, c.phone, msg)
            }
            .setNeutralButton("Saltar") { _, _ -> bcIndex++; nextBroadcast() }
            .setNegativeButton("Terminar") { _, _ -> bcTemplate = null; render() }
            .show()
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
        AlertDialog.Builder(this).setTitle("Importar CSV")
            .setMessage("Columnas: nombre, telefono, etapa, etiquetas, valor, notas.\nLa primera fila puede ser el encabezado. Los teléfonos repetidos se omiten.")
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
        val stages = db.stages()
        var added = 0; var skipped = 0
        for (r in data) {
            fun g(i: Int) = if (i in r.indices) r[i].trim() else ""
            val name = g(iName); val phone = g(iPhone)
            if (name.isEmpty() || phone.count { it.isDigit() } < 8 || db.findByPhone(phone.filter { it.isDigit() }) != null) {
                skipped++; continue
            }
            val stName = g(iStage)
            val st = stages.firstOrNull { it.name.equals(stName, true) } ?: stages.first()
            val c = Contact(
                name = name, phone = phone, stageId = st.id, tags = g(iTags),
                value = g(iValue).replace("$", "").replace(",", "").toDoubleOrNull() ?: 0.0, notes = g(iNotes)
            )
            db.saveContact(c); db.addLog(c.id, "nota", "Importado desde CSV"); added++
        }
        AlertDialog.Builder(this).setTitle("Importación lista")
            .setMessage("Agregados: $added\nOmitidos (repetidos o sin teléfono): $skipped")
            .setPositiveButton("OK", null).show()
        render()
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
                    contentResolver.openOutputStream(uri)?.use {
                        it.write(Csv.export(db.contacts(), db.stages()).toByteArray(Charsets.UTF_8))
                    }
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
