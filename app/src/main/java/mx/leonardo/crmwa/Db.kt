package mx.leonardo.crmwa

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** kind: 0 = normal, 1 = ganado, 2 = perdido */
data class Stage(val id: Long, var name: String, var position: Int, var color: Int, var kind: Int)

data class Contact(
    var id: Long = 0,
    var name: String = "",
    var phone: String = "",
    var stageId: Long = 0,
    var tags: String = "",
    var notes: String = "",
    var value: Double = 0.0,
    var followup: Long = 0,
    var created: Long = System.currentTimeMillis(),
    var updated: Long = System.currentTimeMillis()
) {
    fun tagList(): List<String> = tags.split(",").map { it.trim() }.filter { it.isNotEmpty() }
}

data class Template(var id: Long = 0, var title: String = "", var body: String = "")

data class LogEntry(val id: Long, val contactId: Long, val ts: Long, val kind: String, val text: String)

class Db private constructor(ctx: Context) : SQLiteOpenHelper(ctx, "crm.db", null, 1) {

    companion object {
        @Volatile private var inst: Db? = null
        fun get(ctx: Context): Db =
            inst ?: synchronized(this) { inst ?: Db(ctx.applicationContext).also { inst = it } }

        val PALETTE = intArrayOf(
            0xFF2196F3.toInt(), 0xFF8E24AA.toInt(), 0xFFFB8C00.toInt(), 0xFF00897B.toInt(),
            0xFF43A047.toInt(), 0xFFE53935.toInt(), 0xFF3949AB.toInt(), 0xFFD81B60.toInt(),
            0xFF6D4C41.toInt(), 0xFF546E7A.toInt()
        )
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE stages(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, position INTEGER NOT NULL, color INTEGER NOT NULL, kind INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE TABLE contacts(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, phone TEXT NOT NULL, stage_id INTEGER NOT NULL, tags TEXT NOT NULL DEFAULT '', notes TEXT NOT NULL DEFAULT '', value REAL NOT NULL DEFAULT 0, followup INTEGER NOT NULL DEFAULT 0, created INTEGER NOT NULL, updated INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE templates(id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL, body TEXT NOT NULL)")
        db.execSQL("CREATE TABLE logs(id INTEGER PRIMARY KEY AUTOINCREMENT, contact_id INTEGER NOT NULL, ts INTEGER NOT NULL, kind TEXT NOT NULL, text TEXT NOT NULL)")
        db.execSQL("CREATE INDEX idx_logs_contact ON logs(contact_id)")

        val stages = listOf(
            Triple("Nuevo", PALETTE[0], 0),
            Triple("Contactado", PALETTE[1], 0),
            Triple("Cotización", PALETTE[2], 0),
            Triple("Negociación", PALETTE[3], 0),
            Triple("Ganado", PALETTE[4], 1),
            Triple("Perdido", PALETTE[5], 2)
        )
        stages.forEachIndexed { i, (n, c, k) ->
            db.insert("stages", null, ContentValues().apply {
                put("name", n); put("position", i); put("color", c); put("kind", k)
            })
        }
        val templates = listOf(
            "Saludo" to "¡Hola {primer_nombre}! 👋 Gracias por escribirnos. ¿En qué te podemos ayudar?",
            "Cotización" to "Hola {primer_nombre}, te comparto la cotización que platicamos. Cualquier duda aquí estoy. 🙌",
            "Seguimiento" to "Hola {primer_nombre}, ¿cómo vas? Quería darle seguimiento a lo que platicamos. ¿Te puedo ayudar en algo más?",
            "Gracias" to "¡Muchas gracias por tu preferencia, {primer_nombre}! Quedamos a tus órdenes. ✅"
        )
        templates.forEach { (t, b) ->
            db.insert("templates", null, ContentValues().apply { put("title", t); put("body", b) })
        }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    // ---------- Etapas ----------
    fun stages(): List<Stage> {
        val out = mutableListOf<Stage>()
        readableDatabase.rawQuery("SELECT id,name,position,color,kind FROM stages ORDER BY position, id", null).use { c ->
            while (c.moveToNext()) out.add(Stage(c.getLong(0), c.getString(1), c.getInt(2), c.getInt(3), c.getInt(4)))
        }
        return out
    }

    fun addStage(name: String, kind: Int): Long {
        val list = stages()
        val pos = (list.maxOfOrNull { it.position } ?: -1) + 1
        return writableDatabase.insert("stages", null, ContentValues().apply {
            put("name", name); put("position", pos); put("color", PALETTE[list.size % PALETTE.size]); put("kind", kind)
        })
    }

    fun updateStage(s: Stage) {
        writableDatabase.update("stages", ContentValues().apply {
            put("name", s.name); put("position", s.position); put("color", s.color); put("kind", s.kind)
        }, "id=?", arrayOf(s.id.toString()))
    }

    fun deleteStage(id: Long, moveTo: Long) {
        val w = writableDatabase
        w.beginTransaction()
        try {
            w.update("contacts", ContentValues().apply { put("stage_id", moveTo) }, "stage_id=?", arrayOf(id.toString()))
            w.delete("stages", "id=?", arrayOf(id.toString()))
            w.setTransactionSuccessful()
        } finally {
            w.endTransaction()
        }
    }

    // ---------- Contactos ----------
    private fun readContact(c: Cursor) = Contact(
        id = c.getLong(c.getColumnIndexOrThrow("id")),
        name = c.getString(c.getColumnIndexOrThrow("name")),
        phone = c.getString(c.getColumnIndexOrThrow("phone")),
        stageId = c.getLong(c.getColumnIndexOrThrow("stage_id")),
        tags = c.getString(c.getColumnIndexOrThrow("tags")),
        notes = c.getString(c.getColumnIndexOrThrow("notes")),
        value = c.getDouble(c.getColumnIndexOrThrow("value")),
        followup = c.getLong(c.getColumnIndexOrThrow("followup")),
        created = c.getLong(c.getColumnIndexOrThrow("created")),
        updated = c.getLong(c.getColumnIndexOrThrow("updated"))
    )

    fun contacts(): List<Contact> {
        val out = mutableListOf<Contact>()
        readableDatabase.rawQuery("SELECT * FROM contacts ORDER BY updated DESC", null).use { c ->
            while (c.moveToNext()) out.add(readContact(c))
        }
        return out
    }

    fun contact(id: Long): Contact? =
        readableDatabase.rawQuery("SELECT * FROM contacts WHERE id=?", arrayOf(id.toString())).use { c ->
            if (c.moveToFirst()) readContact(c) else null
        }

    fun saveContact(ct: Contact): Long {
        ct.updated = System.currentTimeMillis()
        val v = ContentValues().apply {
            put("name", ct.name); put("phone", ct.phone); put("stage_id", ct.stageId)
            put("tags", ct.tags); put("notes", ct.notes); put("value", ct.value)
            put("followup", ct.followup); put("created", ct.created); put("updated", ct.updated)
        }
        return if (ct.id == 0L) {
            ct.id = writableDatabase.insert("contacts", null, v); ct.id
        } else {
            writableDatabase.update("contacts", v, "id=?", arrayOf(ct.id.toString())); ct.id
        }
    }

    fun deleteContact(id: Long) {
        writableDatabase.delete("contacts", "id=?", arrayOf(id.toString()))
        writableDatabase.delete("logs", "contact_id=?", arrayOf(id.toString()))
    }

    fun findByPhone(digits: String): Contact? {
        if (digits.length < 8) return null
        val tail = digits.takeLast(10)
        return contacts().firstOrNull { it.phone.filter(Char::isDigit).endsWith(tail) }
    }

    fun allTags(): List<String> =
        contacts().flatMap { it.tagList() }.distinct().sortedBy { it.lowercase() }

    // ---------- Plantillas ----------
    fun templates(): List<Template> {
        val out = mutableListOf<Template>()
        readableDatabase.rawQuery("SELECT id,title,body FROM templates ORDER BY title", null).use { c ->
            while (c.moveToNext()) out.add(Template(c.getLong(0), c.getString(1), c.getString(2)))
        }
        return out
    }

    fun saveTemplate(t: Template) {
        val v = ContentValues().apply { put("title", t.title); put("body", t.body) }
        if (t.id == 0L) t.id = writableDatabase.insert("templates", null, v)
        else writableDatabase.update("templates", v, "id=?", arrayOf(t.id.toString()))
    }

    fun deleteTemplate(id: Long) {
        writableDatabase.delete("templates", "id=?", arrayOf(id.toString()))
    }

    // ---------- Historial ----------
    fun logs(contactId: Long): List<LogEntry> {
        val out = mutableListOf<LogEntry>()
        readableDatabase.rawQuery(
            "SELECT id,contact_id,ts,kind,text FROM logs WHERE contact_id=? ORDER BY ts DESC",
            arrayOf(contactId.toString())
        ).use { c ->
            while (c.moveToNext()) out.add(LogEntry(c.getLong(0), c.getLong(1), c.getLong(2), c.getString(3), c.getString(4)))
        }
        return out
    }

    fun addLog(contactId: Long, kind: String, text: String) {
        writableDatabase.insert("logs", null, ContentValues().apply {
            put("contact_id", contactId); put("ts", System.currentTimeMillis()); put("kind", kind); put("text", text)
        })
        writableDatabase.execSQL("UPDATE contacts SET updated=? WHERE id=?", arrayOf<Any>(System.currentTimeMillis(), contactId))
    }

    fun deleteLog(id: Long) {
        writableDatabase.delete("logs", "id=?", arrayOf(id.toString()))
    }
}
