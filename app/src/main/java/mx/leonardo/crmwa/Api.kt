package mx.leonardo.crmwa

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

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
    var created: Long = System.currentTimeMillis(),
    var updated: Long = System.currentTimeMillis()
) {
    fun tagList(): List<String> = tags.split(",").map { it.trim() }.filter { it.isNotEmpty() }
}

data class Template(var id: Long = 0, var title: String = "", var body: String = "")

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

object Api {

    private fun call(ctx: Context, method: String, path: String, body: Any? = null): String {
        val base = Prefs.server(ctx).trim().trimEnd('/')
        if (base.isEmpty()) throw ApiError("Falta la dirección del servidor", 0)
        val con: HttpURLConnection
        try {
            con = URL(base + path).openConnection() as HttpURLConnection
        } catch (e: Exception) {
            throw ApiError("Dirección del servidor inválida", 0)
        }
        try {
            con.requestMethod = method
            con.connectTimeout = 15000
            con.readTimeout = 25000
            con.setRequestProperty("Accept", "application/json")
            val tok = Prefs.token(ctx)
            if (tok.isNotEmpty()) con.setRequestProperty("Authorization", "Bearer $tok")
            if (body != null) {
                con.doOutput = true
                con.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                con.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = con.responseCode
            val stream = if (code in 200..299) con.inputStream else con.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) {
                val msg = try { JSONObject(text).optString("error") } catch (e: Exception) { "" }
                throw ApiError(msg.ifBlank { "Error del servidor ($code)" }, code)
            }
            return text
        } catch (e: ApiError) {
            throw e
        } catch (e: IOException) {
            throw ApiError("Sin conexión con el servidor. Revisa tu internet.", 0)
        } finally {
            con.disconnect()
        }
    }

    private fun obj(ctx: Context, method: String, path: String, body: Any? = null) = JSONObject(call(ctx, method, path, body))
    private fun arr(ctx: Context, path: String) = JSONArray(call(ctx, "GET", path))
    private inline fun <T> JSONArray.list(f: (JSONObject) -> T): List<T> = (0 until length()).map { f(getJSONObject(it)) }

    // ---------- Conversión ----------
    private fun user(o: JSONObject) = User(o.getLong("id"), o.optString("name"), o.optString("username"), o.optString("role", "agent"), o.optBoolean("active", true))
    private fun stage(o: JSONObject) = Stage(o.getLong("id"), o.optString("name"), o.optInt("position"), o.optInt("color"), o.optInt("kind"))
    private fun template(o: JSONObject) = Template(o.getLong("id"), o.optString("title"), o.optString("body"))
    private fun contact(o: JSONObject) = Contact(
        id = o.getLong("id"), name = o.optString("name"), phone = o.optString("phone"),
        stageId = o.optLong("stageId"), tags = o.optString("tags"), notes = o.optString("notes"),
        value = o.optDouble("value", 0.0), followup = o.optLong("followup"),
        ownerId = o.optLong("ownerId"), ownerName = o.optString("ownerName"),
        created = o.optLong("created"), updated = o.optLong("updated")
    )

    // ---------- Sesión ----------
    fun needsSetup(ctx: Context): Boolean = obj(ctx, "GET", "/api/status").optBoolean("needsSetup")

    private fun session(ctx: Context, o: JSONObject): User {
        Prefs.setToken(ctx, o.getString("token"))
        return user(o.getJSONObject("user"))
    }

    fun setup(ctx: Context, name: String, username: String, password: String): User =
        session(ctx, obj(ctx, "POST", "/api/setup", JSONObject().put("name", name).put("username", username).put("password", password)))

    fun login(ctx: Context, username: String, password: String): User =
        session(ctx, obj(ctx, "POST", "/api/login", JSONObject().put("username", username).put("password", password)))

    fun me(ctx: Context): User = user(obj(ctx, "GET", "/api/me"))

    fun changePassword(ctx: Context, current: String, password: String) {
        call(ctx, "PUT", "/api/me/password", JSONObject().put("current", current).put("password", password))
    }

    // ---------- Usuarios ----------
    fun users(ctx: Context): List<User> = arr(ctx, "/api/users").list { user(it) }

    fun saveUser(ctx: Context, u: User, password: String?): User {
        val b = JSONObject().put("name", u.name).put("username", u.username).put("role", u.role).put("active", u.active)
        if (!password.isNullOrEmpty()) b.put("password", password)
        return user(if (u.id == 0L) obj(ctx, "POST", "/api/users", b) else obj(ctx, "PUT", "/api/users/${u.id}", b))
    }

    fun deleteUser(ctx: Context, id: Long, moveTo: Long) {
        call(ctx, "DELETE", "/api/users/$id?moveTo=$moveTo")
    }

    // ---------- Etapas ----------
    fun stages(ctx: Context): List<Stage> = arr(ctx, "/api/stages").list { stage(it) }

    fun addStage(ctx: Context, name: String, kind: Int) {
        call(ctx, "POST", "/api/stages", JSONObject().put("name", name).put("kind", kind))
    }

    fun updateStage(ctx: Context, s: Stage) {
        call(ctx, "PUT", "/api/stages/${s.id}", JSONObject().put("name", s.name).put("position", s.position).put("kind", s.kind).put("color", s.color))
    }

    fun deleteStage(ctx: Context, id: Long, moveTo: Long) {
        call(ctx, "DELETE", "/api/stages/$id?moveTo=$moveTo")
    }

    // ---------- Contactos ----------
    fun contacts(ctx: Context): List<Contact> = arr(ctx, "/api/contacts").list { contact(it) }

    fun saveContact(ctx: Context, c: Contact, logText: String? = null): Contact {
        val b = JSONObject()
            .put("name", c.name).put("phone", c.phone).put("stageId", c.stageId)
            .put("tags", c.tags).put("notes", c.notes).put("value", c.value)
            .put("followup", c.followup)
        if (c.ownerId > 0) b.put("ownerId", c.ownerId)
        if (logText != null) b.put("logText", logText)
        return contact(if (c.id == 0L) obj(ctx, "POST", "/api/contacts", b) else obj(ctx, "PUT", "/api/contacts/${c.id}", b))
    }

    fun deleteContact(ctx: Context, id: Long) {
        call(ctx, "DELETE", "/api/contacts/$id")
    }

    // ---------- Historial ----------
    fun logs(ctx: Context, contactId: Long): List<LogEntry> = arr(ctx, "/api/contacts/$contactId/logs").list {
        LogEntry(it.getLong("id"), it.optLong("contactId"), it.optLong("ts"), it.optString("kind"), it.optString("text"), it.optString("userName"))
    }

    fun addLog(ctx: Context, contactId: Long, kind: String, text: String) {
        call(ctx, "POST", "/api/contacts/$contactId/logs", JSONObject().put("kind", kind).put("text", text))
    }

    fun deleteLog(ctx: Context, id: Long) {
        call(ctx, "DELETE", "/api/logs/$id")
    }

    // ---------- Plantillas ----------
    fun templates(ctx: Context): List<Template> = arr(ctx, "/api/templates").list { template(it) }

    fun saveTemplate(ctx: Context, t: Template) {
        val b = JSONObject().put("title", t.title).put("body", t.body)
        if (t.id == 0L) call(ctx, "POST", "/api/templates", b) else call(ctx, "PUT", "/api/templates/${t.id}", b)
    }

    fun deleteTemplate(ctx: Context, id: Long) {
        call(ctx, "DELETE", "/api/templates/$id")
    }
}

/** Copia en memoria de lo que hay en el servidor. */
object Store {
    var me: User? = null
    var stages: List<Stage> = emptyList()
    var contacts: List<Contact> = emptyList()
    var templates: List<Template> = emptyList()
    var users: List<User> = emptyList()
    var loaded = false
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
        Reminders.sync(ctx, cs.filter { it.ownerId == m.id })
    }

    fun clear() {
        me = null; stages = emptyList(); contacts = emptyList(); templates = emptyList(); users = emptyList()
        loaded = false; logs.clear()
    }

    fun contact(id: Long): Contact? = contacts.firstOrNull { it.id == id }?.copy()

    fun allTags(): List<String> = contacts.flatMap { it.tagList() }.distinctBy { it.lowercase() }.sortedBy { it.lowercase() }

    fun findByPhone(digits: String): Contact? {
        if (digits.length < 8) return null
        val tail = digits.takeLast(10)
        return contacts.firstOrNull { it.phone.filter(Char::isDigit).endsWith(tail) }
    }

    fun stageName(id: Long): String = stages.firstOrNull { it.id == id }?.name ?: ""
}
