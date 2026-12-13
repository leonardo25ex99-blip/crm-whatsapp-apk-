package mx.leonardo.crmwa

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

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
    var ownerId: Long = 0,
    var ownerName: String = "",
    var unread: Int = 0,
    var lastMsg: String = "",
    var lastMsgAt: Long = 0,
    var windowOpen: Boolean = false,
    var created: Long = System.currentTimeMillis(),
    var updated: Long = System.currentTimeMillis()
) {
    fun tagList(): List<String> = tags.split(",").map { it.trim() }.filter { it.isNotEmpty() }
}

data class Template(var id: Long = 0, var title: String = "", var body: String = "")

/** Mensaje de WhatsApp. dir: "in" (del cliente) u "out" (nuestro). status: sent, delivered, read, failed, received */
data class Msg(
    val id: Long, val contactId: Long, val dir: String, val type: String, val text: String,
    val mediaId: String, val mime: String, val status: String, val error: String, val ts: Long, val userName: String
)

/** Plantilla aprobada por Meta (para escribir después de 24 h). */
data class WaTemplate(val name: String, val language: String, val body: String, val params: Int, val usable: Boolean)

data class LogEntry(val id: Long, val contactId: Long, val ts: Long, val kind: String, val text: String, val userName: String)

data class User(
    var id: Long = 0,
    var name: String = "",
    var username: String = "",
    var role: String = "agent",
    var active: Boolean = true
) {
    val isAdmin: Boolean get() = role == "admin"
}

class ApiError(message: String, val code: Int) : Exception(message)

/** Base de datos local (SQLite) en el celular. */
class LocalDb private constructor(ctx: Context) : SQLiteOpenHelper(ctx, "crm.db", null, 3) {
    companion object {
        @Volatile private var inst: LocalDb? = null
        fun get(ctx: Context): LocalDb =
            inst ?: synchronized(this) { inst ?: LocalDb(ctx.applicationContext).also { inst = it } }

        val PALETTE = intArrayOf(
            0xFF2196F3.toInt(), 0xFF8E24AA.toInt(), 0xFFFB8C00.toInt(), 0xFF00897B.toInt(),
            0xFF43A047.toInt(), 0xFFE53935.toInt(), 0xFF3949AB.toInt(), 0xFFD81B60.toInt(),
            0xFF6D4C41.toInt(), 0xFF546E7A.toInt()
        )
    }

    private fun createUsers(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS users(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, username TEXT NOT NULL UNIQUE COLLATE NOCASE, password_hash TEXT NOT NULL, role TEXT NOT NULL, active INTEGER NOT NULL DEFAULT 1, created INTEGER NOT NULL)")
    }

    override fun onCreate(db: SQLiteDatabase) {
        createUsers(db)
        db.execSQL("CREATE TABLE stages(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, position INTEGER NOT NULL, color INTEGER NOT NULL, kind INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE TABLE contacts(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, phone TEXT NOT NULL, stage_id INTEGER NOT NULL, tags TEXT NOT NULL DEFAULT '', notes TEXT NOT NULL DEFAULT '', value REAL NOT NULL DEFAULT 0, followup INTEGER NOT NULL DEFAULT 0, created INTEGER NOT NULL, updated INTEGER NOT NULL, owner_id INTEGER, unread INTEGER NOT NULL DEFAULT 0, last_msg TEXT NOT NULL DEFAULT '', last_msg_at INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE TABLE templates(id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL, body TEXT NOT NULL)")
        db.execSQL("CREATE TABLE logs(id INTEGER PRIMARY KEY AUTOINCREMENT, contact_id INTEGER NOT NULL, ts INTEGER NOT NULL, kind TEXT NOT NULL, text TEXT NOT NULL, user_id INTEGER)")
        db.execSQL("CREATE INDEX idx_logs_contact ON logs(contact_id)")

        val stages = listOf(
            Triple("Nuevo", PALETTE[0], 0), Triple("Contactado", PALETTE[1], 0),
            Triple("Cotización", PALETTE[2], 0), Triple("Negociación", PALETTE[3], 0),
            Triple("Ganado", PALETTE[4], 1), Triple("Perdido", PALETTE[5], 2)
        )
        stages.forEachIndexed { i, (n, c, k) ->
            db.insert("stages", null, ContentValues().apply { put("name", n); put("position", i); put("color", c); put("kind", k) })
        }
        listOf(
            "Saludo" to "¡Hola {primer_nombre}! 👋 Gracias por escribirnos. ¿En qué te podemos ayudar?",
            "Cotización" to "Hola {primer_nombre}, te comparto la cotización que platicamos. Cualquier duda aquí estoy. 🙌",
            "Seguimiento" to "Hola {primer_nombre}, ¿cómo vas? Quería darle seguimiento a lo que platicamos. ¿Te puedo ayudar en algo más?",
            "Gracias" to "¡Muchas gracias por tu preferencia, {primer_nombre}! Quedamos a tus órdenes. ✅"
        ).forEach { (t, b) -> db.insert("templates", null, ContentValues().apply { put("title", t); put("body", b) }) }
    }

    /** Versión 1 (sin usuarios) → versión 2: se conservan todos los datos. */
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            createUsers(db)
            db.execSQL("ALTER TABLE contacts ADD COLUMN owner_id INTEGER")
            db.execSQL("ALTER TABLE logs ADD COLUMN user_id INTEGER")
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE contacts ADD COLUMN unread INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE contacts ADD COLUMN last_msg TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE contacts ADD COLUMN last_msg_at INTEGER NOT NULL DEFAULT 0")
        }
    }
}

/**
 * Operaciones del CRM con reglas de permisos:
 * - Administrador: ve y controla todo.
 * - Agente: solo ve y trabaja los contactos asignados a él.
 * La sesión es el id del usuario guardado en el celular.
 */
object Local {
    /** Usuario que hace la operación cuando la pide otro celular (servidor integrado). */
    val actingUser = ThreadLocal<Long?>()

    fun <T> asUser(uid: Long, f: () -> T): T {
        actingUser.set(uid)
        try { return f() } finally { actingUser.remove() }
    }

    private val USERNAME = Regex("^[a-z0-9._-]{3,40}$")
    private const val MIN_PASS = 4

    private fun db(ctx: Context) = LocalDb.get(ctx).writableDatabase
    private fun now() = System.currentTimeMillis()
    private fun fail(msg: String, code: Int = 400): Nothing = throw ApiError(msg, code)
    private fun digits(s: String) = s.filter { it.isDigit() }

    private inline fun <T> Cursor.all(f: (Cursor) -> T): List<T> = use { c ->
        val out = mutableListOf<T>()
        while (c.moveToNext()) out.add(f(c))
        out
    }
    private fun Cursor.str(col: String): String = getString(getColumnIndexOrThrow(col)) ?: ""
    private fun Cursor.lng(col: String): Long = getLong(getColumnIndexOrThrow(col))

    // ---------- Contraseñas ----------
    private fun hash(pass: String, salt: ByteArray): ByteArray =
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1")
            .generateSecret(PBEKeySpec(pass.toCharArray(), salt, 12000, 256)).encoded

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun makeHash(pass: String): String {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        return hex(salt) + ":" + hex(hash(pass, salt))
    }

    private fun checkHash(pass: String, stored: String): Boolean {
        val parts = stored.split(":")
        if (parts.size != 2) return false
        return hex(hash(pass, unhex(parts[0]))) == parts[1]
    }

    // ---------- Usuarios internos ----------
    private fun readUser(c: Cursor) = User(c.lng("id"), c.str("name"), c.str("username"), c.str("role"), c.getInt(c.getColumnIndexOrThrow("active")) == 1)

    private fun userById(ctx: Context, id: Long): User? =
        db(ctx).rawQuery("SELECT * FROM users WHERE id=?", arrayOf(id.toString())).all { readUser(it) }.firstOrNull()

    private fun userCount(ctx: Context): Int =
        db(ctx).rawQuery("SELECT COUNT(*) FROM users", null).use { it.moveToFirst(); it.getInt(0) }

    private fun current(ctx: Context): User {
        val id = actingUser.get() ?: Prefs.token(ctx).toLongOrNull() ?: fail("Vuelve a entrar.", 401)
        val u = userById(ctx, id) ?: fail("Tu usuario ya no existe.", 401)
        if (!u.active) fail("Tu usuario está desactivado.", 401)
        return u
    }

    private fun requireAdmin(ctx: Context): User {
        val u = current(ctx)
        if (!u.isAdmin) fail("Solo un administrador puede hacer esto.", 403)
        return u
    }

    private fun adminsLeft(ctx: Context, excludeId: Long): Int =
        db(ctx).rawQuery("SELECT COUNT(*) FROM users WHERE role='admin' AND active=1 AND id<>?", arrayOf(excludeId.toString()))
            .use { it.moveToFirst(); it.getInt(0) }

    private fun usernameTaken(ctx: Context, username: String, exceptId: Long): Boolean =
        db(ctx).rawQuery("SELECT id FROM users WHERE username=? AND id<>?", arrayOf(username, exceptId.toString())).use { it.count > 0 }

    // ---------- Sesión ----------
    fun needsSetup(ctx: Context): Boolean = userCount(ctx) == 0

    fun setup(ctx: Context, name: String, username: String, password: String): User {
        if (userCount(ctx) > 0) fail("Ya existe un administrador.", 409)
        val un = username.trim().lowercase()
        if (!USERNAME.matches(un)) fail("Usuario inválido (mínimo 3 letras o números, sin espacios).")
        if (password.length < MIN_PASS) fail("El PIN debe tener al menos $MIN_PASS caracteres.")
        val d = db(ctx)
        val id = d.insert("users", null, ContentValues().apply {
            put("name", name.trim().ifEmpty { un }); put("username", un); put("password_hash", makeHash(password))
            put("role", "admin"); put("active", 1); put("created", now())
        })
        // Los clientes que ya existían (versión sin usuarios) pasan al administrador
        d.execSQL("UPDATE contacts SET owner_id=? WHERE owner_id IS NULL", arrayOf<Any>(id))
        Prefs.setToken(ctx, id.toString())
        return userById(ctx, id)!!
    }

    fun login(ctx: Context, username: String, password: String): User {
        val u = authenticate(ctx, username, password)
        Prefs.setToken(ctx, u.id.toString())
        return u
    }

    fun hasUsers(ctx: Context): Boolean = userCount(ctx) > 0

    fun userFor(ctx: Context, id: Long): User? = userById(ctx, id)

    /** Revisa usuario y PIN sin iniciar sesión en este celular. */
    fun authenticate(ctx: Context, username: String, password: String): User {
        val un = username.trim().lowercase()
        val row = db(ctx).rawQuery("SELECT * FROM users WHERE username=?", arrayOf(un)).use { c ->
            if (c.moveToFirst()) readUser(c) to c.str("password_hash") else null
        }
        if (row == null || !checkHash(password, row.second)) fail("Usuario o PIN incorrecto.")
        if (!row.first.active) fail("Tu usuario está desactivado. Habla con el administrador.", 403)
        return row.first
    }

    fun me(ctx: Context): User = current(ctx)

    fun changePassword(ctx: Context, currentPass: String, password: String) {
        val u = current(ctx)
        val stored = db(ctx).rawQuery("SELECT password_hash FROM users WHERE id=?", arrayOf(u.id.toString()))
            .use { it.moveToFirst(); it.getString(0) }
        if (!checkHash(currentPass, stored)) fail("El PIN actual no es correcto.")
        if (password.length < MIN_PASS) fail("El nuevo PIN debe tener al menos $MIN_PASS caracteres.")
        db(ctx).update("users", ContentValues().apply { put("password_hash", makeHash(password)) }, "id=?", arrayOf(u.id.toString()))
    }

    // ---------- Usuarios (admin) ----------
    fun users(ctx: Context): List<User> {
        requireAdmin(ctx)
        return db(ctx).rawQuery("SELECT * FROM users ORDER BY role, name", null).all { readUser(it) }
    }

    fun saveUser(ctx: Context, u: User, password: String?): User {
        requireAdmin(ctx)
        val name = u.name.trim()
        val un = u.username.trim().lowercase()
        val role = if (u.role == "admin") "admin" else "agent"
        if (name.isEmpty()) fail("Escribe el nombre.")
        if (!USERNAME.matches(un)) fail("Usuario inválido (mínimo 3 letras o números, sin espacios).")
        if (usernameTaken(ctx, un, u.id)) fail("Ese usuario ya existe.", 409)
        if (password != null && password.length < MIN_PASS) fail("El PIN debe tener al menos $MIN_PASS caracteres.")
        val d = db(ctx)
        if (u.id == 0L) {
            if (password == null) fail("Escribe un PIN.")
            val id = d.insert("users", null, ContentValues().apply {
                put("name", name); put("username", un); put("password_hash", makeHash(password))
                put("role", role); put("active", 1); put("created", now())
            })
            return userById(ctx, id)!!
        }
        val old = userById(ctx, u.id) ?: fail("Usuario no encontrado.", 404)
        if (old.isAdmin && (role != "admin" || !u.active) && adminsLeft(ctx, old.id) == 0)
            fail("Debe quedar al menos un administrador activo.")
        d.update("users", ContentValues().apply {
            put("name", name); put("username", un); put("role", role); put("active", if (u.active) 1 else 0)
            if (password != null) put("password_hash", makeHash(password))
        }, "id=?", arrayOf(u.id.toString()))
        return userById(ctx, u.id)!!
    }

    fun deleteUser(ctx: Context, id: Long, moveTo: Long) {
        val me = requireAdmin(ctx)
        if (id == me.id) fail("No puedes borrar tu propio usuario.")
        val u = userById(ctx, id) ?: fail("Usuario no encontrado.", 404)
        if (u.isAdmin && adminsLeft(ctx, id) == 0) fail("Debe quedar al menos un administrador activo.")
        val target = userById(ctx, moveTo)?.id ?: me.id
        val d = db(ctx)
        d.beginTransaction()
        try {
            d.execSQL("UPDATE contacts SET owner_id=? WHERE owner_id=?", arrayOf<Any>(target, id))
            d.execSQL("UPDATE logs SET user_id=NULL WHERE user_id=?", arrayOf<Any>(id))
            d.delete("users", "id=?", arrayOf(id.toString()))
            d.setTransactionSuccessful()
        } finally { d.endTransaction() }
    }

    // ---------- Etapas ----------
    fun stages(ctx: Context): List<Stage> =
        db(ctx).rawQuery("SELECT id,name,position,color,kind FROM stages ORDER BY position, id", null)
            .all { Stage(it.getLong(0), it.getString(1), it.getInt(2), it.getInt(3), it.getInt(4)) }

    fun addStage(ctx: Context, name: String, kind: Int) {
        requireAdmin(ctx)
        val n = name.trim().take(40)
        if (n.isEmpty()) fail("Escribe el nombre de la etapa.")
        val list = stages(ctx)
        db(ctx).insert("stages", null, ContentValues().apply {
            put("name", n); put("position", (list.maxOfOrNull { it.position } ?: -1) + 1)
            put("color", LocalDb.PALETTE[list.size % LocalDb.PALETTE.size]); put("kind", kind.coerceIn(0, 2))
        })
    }

    fun updateStage(ctx: Context, s: Stage) {
        requireAdmin(ctx)
        if (s.name.isBlank()) fail("Escribe el nombre de la etapa.")
        db(ctx).update("stages", ContentValues().apply {
            put("name", s.name.trim().take(40)); put("position", s.position); put("color", s.color); put("kind", s.kind.coerceIn(0, 2))
        }, "id=?", arrayOf(s.id.toString()))
    }

    fun deleteStage(ctx: Context, id: Long, moveTo: Long) {
        requireAdmin(ctx)
        if (stages(ctx).size <= 1) fail("Debe quedar al menos una etapa.")
        val d = db(ctx)
        d.beginTransaction()
        try {
            d.execSQL("UPDATE contacts SET stage_id=? WHERE stage_id=?", arrayOf<Any>(moveTo, id))
            d.delete("stages", "id=?", arrayOf(id.toString()))
            d.setTransactionSuccessful()
        } finally { d.endTransaction() }
    }

    // ---------- Contactos ----------
    private const val CONTACT_SELECT = "SELECT c.*, u.name AS owner_name FROM contacts c LEFT JOIN users u ON u.id = c.owner_id"

    private fun readContact(c: Cursor) = Contact(
        id = c.lng("id"), name = c.str("name"), phone = c.str("phone"), stageId = c.lng("stage_id"),
        tags = c.str("tags"), notes = c.str("notes"), value = c.getDouble(c.getColumnIndexOrThrow("value")),
        followup = c.lng("followup"), ownerId = c.lng("owner_id"), ownerName = c.str("owner_name"),
        unread = c.getInt(c.getColumnIndexOrThrow("unread")), lastMsg = c.str("last_msg"), lastMsgAt = c.lng("last_msg_at"),
        created = c.lng("created"), updated = c.lng("updated")
    )

    private fun allContacts(ctx: Context): List<Contact> =
        db(ctx).rawQuery("$CONTACT_SELECT ORDER BY c.updated DESC", null).all { readContact(it) }

    private fun contactById(ctx: Context, id: Long): Contact? =
        db(ctx).rawQuery("$CONTACT_SELECT WHERE c.id=?", arrayOf(id.toString())).all { readContact(it) }.firstOrNull()

    private fun visible(ctx: Context, id: Long): Contact {
        val me = current(ctx)
        val c = contactById(ctx, id)
        if (c == null || (!me.isAdmin && c.ownerId != me.id)) fail("Contacto no encontrado.", 404)
        return c
    }

    fun contacts(ctx: Context): List<Contact> {
        val me = current(ctx)
        return if (me.isAdmin) allContacts(ctx)
        else db(ctx).rawQuery("$CONTACT_SELECT WHERE c.owner_id=? ORDER BY c.updated DESC", arrayOf(me.id.toString())).all { readContact(it) }
    }

    /** Todos los seguimientos futuros del celular (para los avisos, sin importar quién inició sesión). */
    fun pendingFollowups(ctx: Context): List<Contact> =
        allContacts(ctx).filter { it.followup > now() }

    private fun insertLog(ctx: Context, contactId: Long, userId: Long?, kind: String, text: String) {
        db(ctx).insert("logs", null, ContentValues().apply {
            put("contact_id", contactId); put("ts", now()); put("kind", kind); put("text", text)
            if (userId != null) put("user_id", userId)
        })
    }

    fun saveContact(ctx: Context, c: Contact, logText: String? = null): Contact {
        val me = current(ctx)
        val name = c.name.trim().take(120)
        val phone = c.phone.trim().take(40)
        if (name.isEmpty()) fail("Escribe un nombre.")
        if (digits(phone).length < 8) fail("Teléfono inválido.")
        val tail = digits(phone).takeLast(10)
        val dup = allContacts(ctx).firstOrNull { it.id != c.id && digits(it.phone).length >= 8 && digits(it.phone).takeLast(10) == tail }
        if (dup != null) fail("Ese número ya está registrado: ${dup.name}" + if (dup.ownerName.isNotEmpty()) " (asignado a ${dup.ownerName})" else "", 409)
        val stages = stages(ctx)
        val stageId = stages.firstOrNull { it.id == c.stageId }?.id ?: stages.first().id
        val old = if (c.id != 0L) visible(ctx, c.id) else null
        val ownerId = when {
            !me.isAdmin -> old?.ownerId?.takeIf { it > 0 } ?: me.id
            c.ownerId > 0 && userById(ctx, c.ownerId) != null -> c.ownerId
            else -> old?.ownerId?.takeIf { it > 0 } ?: me.id
        }
        val t = now()
        val v = ContentValues().apply {
            put("name", name); put("phone", phone); put("stage_id", stageId)
            put("tags", c.tags.trim().take(500)); put("notes", c.notes.trim().take(5000)); put("value", c.value)
            put("followup", c.followup); put("owner_id", ownerId); put("updated", t)
        }
        val d = db(ctx)
        if (old == null) {
            v.put("created", t)
            val id = d.insert("contacts", null, v)
            insertLog(ctx, id, me.id, "nota", logText ?: "Contacto creado")
            return contactById(ctx, id)!!
        }
        d.update("contacts", v, "id=?", arrayOf(old.id.toString()))
        if (stageId != old.stageId) insertLog(ctx, old.id, me.id, "etapa", "Movido a ${stages.first { it.id == stageId }.name}")
        if (ownerId != old.ownerId) insertLog(ctx, old.id, me.id, "nota", "Asignado a ${userById(ctx, ownerId)?.name ?: "?"}")
        return contactById(ctx, old.id)!!
    }

    fun markRead(ctx: Context, id: Long) {
        visible(ctx, id)
        db(ctx).execSQL("UPDATE contacts SET unread=0 WHERE id=?", arrayOf<Any>(id))
    }

    /** ¿A quién se le asigna un chat nuevo? -1 = repartir entre agentes; 0 = primer admin; otro = ese usuario. */
    private fun leadOwner(ctx: Context): Long? {
        val all = db(ctx).rawQuery("SELECT * FROM users WHERE active=1 ORDER BY id", null).all { readUser(it) }
        if (all.isEmpty()) return null
        val firstAdmin = all.firstOrNull { it.isAdmin }?.id ?: all.first().id
        val pref = Prefs.leadOwner(ctx)
        if (pref == -1L) {
            val agents = all.filter { !it.isAdmin }
            if (agents.isEmpty()) return firstAdmin
            val i = Prefs.nextRoundRobin(ctx) % agents.size
            return agents[i].id
        }
        if (pref > 0 && all.any { it.id == pref }) return pref
        return firstAdmin
    }

    /** CSV con los clientes guardados en este celular (versión sin servidor), para pasarlos al servidor. */
    fun exportLocal(ctx: Context): String? {
        val list = try { allContacts(ctx) } catch (e: Exception) { return null }
        if (list.isEmpty()) return null
        return Csv.export(list, stages(ctx))
    }

    fun findForChat(ctx: Context, phone: String, name: String): Contact? {
        val dp = digits(phone)
        val all = allContacts(ctx)
        return (if (dp.length >= 8) all.firstOrNull { digits(it.phone).length >= 8 && digits(it.phone).takeLast(10) == dp.takeLast(10) } else null)
            ?: all.firstOrNull { it.name.equals(name, true) }
    }

    /**
     * Llega un mensaje de WhatsApp (leído de la notificación). No requiere sesión.
     * Busca al cliente por número (o por nombre si no hay número); si no existe, lo crea.
     */
    @Synchronized
    fun incoming(ctx: Context, phone: String, name: String, text: String, ts: Long): Long {
        val d = db(ctx)
        val digitsPhone = digits(phone)
        val all = allContacts(ctx)
        var c = if (digitsPhone.length >= 8) all.firstOrNull { digits(it.phone).takeLast(10) == digitsPhone.takeLast(10) } else null
        if (c == null) c = all.firstOrNull { it.name.equals(name, true) }
        val id: Long
        if (c == null) {
            val stage = stages(ctx).firstOrNull() ?: return 0
            val t = now()
            id = d.insert("contacts", null, ContentValues().apply {
                put("name", name.take(120)); put("phone", if (digitsPhone.length >= 8) "+$digitsPhone" else "")
                put("stage_id", stage.id); put("tags", ""); put("notes", if (digitsPhone.length >= 8) "" else "Sin número: agrégalo al editar")
                put("value", 0.0); put("followup", 0); put("created", t); put("updated", t)
                leadOwner(ctx)?.let { put("owner_id", it) }
            })
            insertLog(ctx, id, null, "nota", "Nuevo chat desde WhatsApp")
        } else {
            id = c.id
            if (c.phone.isBlank() && digitsPhone.length >= 8)
                d.execSQL("UPDATE contacts SET phone=? WHERE id=?", arrayOf<Any>("+$digitsPhone", id))
        }
        d.insert("logs", null, ContentValues().apply {
            put("contact_id", id); put("ts", ts); put("kind", "recibido"); put("text", text.take(2000))
        })
        d.execSQL(
            "UPDATE contacts SET unread=unread+1, last_msg=?, last_msg_at=?, updated=? WHERE id=?",
            arrayOf<Any>(text.take(300), ts, now(), id)
        )
        return id
    }

    fun deleteContact(ctx: Context, id: Long) {
        requireAdmin(ctx)
        val d = db(ctx)
        d.beginTransaction()
        try {
            d.delete("logs", "contact_id=?", arrayOf(id.toString()))
            d.delete("contacts", "id=?", arrayOf(id.toString()))
            d.setTransactionSuccessful()
        } finally { d.endTransaction() }
    }

    // ---------- Historial ----------
    fun logs(ctx: Context, contactId: Long): List<LogEntry> {
        visible(ctx, contactId)
        return db(ctx).rawQuery(
            "SELECT l.id, l.contact_id, l.ts, l.kind, l.text, COALESCE(u.name,'') FROM logs l LEFT JOIN users u ON u.id=l.user_id WHERE l.contact_id=? ORDER BY l.ts DESC LIMIT 300",
            arrayOf(contactId.toString())
        ).all { LogEntry(it.getLong(0), it.getLong(1), it.getLong(2), it.getString(3), it.getString(4), it.getString(5) ?: "") }
    }

    fun addLog(ctx: Context, contactId: Long, kind: String, text: String) {
        val me = current(ctx)
        visible(ctx, contactId)
        if (text.isBlank()) fail("Escribe algo.")
        insertLog(ctx, contactId, me.id, kind, text.trim().take(2000))
        db(ctx).execSQL("UPDATE contacts SET updated=? WHERE id=?", arrayOf<Any>(now(), contactId))
    }

    fun deleteLog(ctx: Context, id: Long) {
        requireAdmin(ctx)
        db(ctx).delete("logs", "id=?", arrayOf(id.toString()))
    }

    // ---------- Plantillas ----------
    fun templates(ctx: Context): List<Template> =
        db(ctx).rawQuery("SELECT id,title,body FROM templates ORDER BY title", null)
            .all { Template(it.getLong(0), it.getString(1), it.getString(2)) }

    fun saveTemplate(ctx: Context, t: Template) {
        requireAdmin(ctx)
        if (t.title.isBlank() || t.body.isBlank()) fail("Faltan datos.")
        val v = ContentValues().apply { put("title", t.title.trim().take(60)); put("body", t.body.trim().take(4000)) }
        if (t.id == 0L) db(ctx).insert("templates", null, v)
        else db(ctx).update("templates", v, "id=?", arrayOf(t.id.toString()))
    }

    fun deleteTemplate(ctx: Context, id: Long) {
        requireAdmin(ctx)
        db(ctx).delete("templates", "id=?", arrayOf(id.toString()))
    }
}

/** Copia en memoria de lo que ve el usuario que inició sesión. */
object Store {
    var me: User? = null
    var stages: List<Stage> = emptyList()
    var contacts: List<Contact> = emptyList()
    var templates: List<Template> = emptyList()
    var users: List<User> = emptyList()
    var loaded = false
    var waReady = true
    val logs = HashMap<Long, List<LogEntry>>()

    val isAdmin: Boolean get() = me?.isAdmin == true

    fun reload(ctx: Context) {
        val m = Api.me(ctx)
        val st = Api.stages(ctx)
        val cs = Api.contacts(ctx)
        val ts = Api.templates(ctx)
        val us = if (m.isAdmin) Api.users(ctx) else listOf(m)
        me = m; stages = st; contacts = cs; templates = ts; users = us
        loaded = true
        val now = System.currentTimeMillis()
        try { waReady = Api.waReady(ctx) } catch (e: Exception) { }
        Reminders.sync(ctx, cs.filter { it.ownerId == m.id && it.followup > now })
    }

    fun clear() {
        me = null; stages = emptyList(); contacts = emptyList(); templates = emptyList(); users = emptyList()
        loaded = false; logs.clear()
    }

    fun contact(id: Long): Contact? = contacts.firstOrNull { it.id == id }?.copy()

    /** Cambia si cambió algo visible (para refrescar la pantalla solo cuando hace falta). */
    fun signature(): Long = contacts.fold(contacts.size.toLong()) { acc, c -> acc * 31 + c.updated + c.unread + c.lastMsgAt + c.stageId } +
        stages.size * 7L + templates.size * 13L + users.size * 17L

    fun allTags(): List<String> = contacts.flatMap { it.tagList() }.distinctBy { it.lowercase() }.sortedBy { it.lowercase() }

    fun findByPhone(digits: String): Contact? {
        if (digits.length < 8) return null
        val tail = digits.takeLast(10)
        return contacts.firstOrNull { it.phone.filter(Char::isDigit).endsWith(tail) }
    }

    fun stageName(id: Long): String = stages.firstOrNull { it.id == id }?.name ?: ""
}
