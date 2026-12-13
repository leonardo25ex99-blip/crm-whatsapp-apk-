package mx.leonardo.crmwa

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Conversión a/desde JSON (la usan el servidor integrado y el modo cliente). */
object Json {
    fun user(u: User): JSONObject = JSONObject().put("id", u.id).put("name", u.name).put("username", u.username).put("role", u.role).put("active", u.active)
    fun user(o: JSONObject) = User(o.getLong("id"), o.optString("name"), o.optString("username"), o.optString("role", "agent"), o.optBoolean("active", true))

    fun stage(s: Stage): JSONObject = JSONObject().put("id", s.id).put("name", s.name).put("position", s.position).put("color", s.color).put("kind", s.kind)
    fun stage(o: JSONObject) = Stage(o.getLong("id"), o.optString("name"), o.optInt("position"), o.optInt("color"), o.optInt("kind"))

    fun template(t: Template): JSONObject = JSONObject().put("id", t.id).put("title", t.title).put("body", t.body)
    fun template(o: JSONObject) = Template(o.optLong("id"), o.optString("title"), o.optString("body"))

    fun contact(c: Contact): JSONObject = JSONObject()
        .put("id", c.id).put("name", c.name).put("phone", c.phone).put("stageId", c.stageId)
        .put("tags", c.tags).put("notes", c.notes).put("value", c.value).put("followup", c.followup)
        .put("ownerId", c.ownerId).put("ownerName", c.ownerName).put("created", c.created).put("updated", c.updated)
        .put("unread", c.unread).put("lastMsg", c.lastMsg).put("lastMsgAt", c.lastMsgAt)

    fun contact(o: JSONObject) = Contact(
        id = o.optLong("id"), name = o.optString("name"), phone = o.optString("phone"),
        stageId = o.optLong("stageId"), tags = o.optString("tags"), notes = o.optString("notes"),
        value = o.optDouble("value", 0.0), followup = o.optLong("followup"),
        ownerId = o.optLong("ownerId"), ownerName = o.optString("ownerName"),
        unread = o.optInt("unread"), lastMsg = o.optString("lastMsg"), lastMsgAt = o.optLong("lastMsgAt"),
        windowOpen = o.optBoolean("windowOpen"),
        created = o.optLong("created", System.currentTimeMillis()), updated = o.optLong("updated", System.currentTimeMillis())
    )

    fun log(l: LogEntry): JSONObject = JSONObject().put("id", l.id).put("contactId", l.contactId).put("ts", l.ts).put("kind", l.kind).put("text", l.text).put("userName", l.userName)
    fun log(o: JSONObject) = LogEntry(o.getLong("id"), o.optLong("contactId"), o.optLong("ts"), o.optString("kind"), o.optString("text"), o.optString("userName"))

    fun msg(o: JSONObject) = Msg(
        o.getLong("id"), o.optLong("contactId"), o.optString("dir"), o.optString("type", "text"), o.optString("text"),
        o.optString("mediaId"), o.optString("mime"), o.optString("status"), o.optString("error"), o.optLong("ts"), o.optString("userName")
    )

    fun <T> array(list: List<T>, f: (T) -> JSONObject): JSONArray = JSONArray().also { a -> list.forEach { a.put(f(it)) } }
    inline fun <T> list(a: JSONArray, f: (JSONObject) -> T): List<T> = (0 until a.length()).map { f(a.getJSONObject(it)) }
}

/** Modo cliente: habla con el celular principal por la red. */
object Remote {
    private fun call(ctx: Context, method: String, path: String, body: Any? = null): String {
        val base = Prefs.server(ctx).trim().trimEnd('/')
        if (base.isEmpty()) throw ApiError("Falta la dirección del celular principal", 0)
        val con: HttpURLConnection = try {
            URL(base + path).openConnection() as HttpURLConnection
        } catch (e: Exception) {
            throw ApiError("Dirección inválida", 0)
        }
        try {
            con.requestMethod = method
            con.connectTimeout = 8000
            con.readTimeout = 20000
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
                throw ApiError(msg.ifBlank { "Error del celular principal ($code)" }, code)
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

    fun needsSetup(ctx: Context): Boolean = obj(ctx, "GET", "/api/status").optBoolean("needsSetup")

    fun login(ctx: Context, username: String, password: String): User {
        val o = obj(ctx, "POST", "/api/login", JSONObject().put("username", username).put("password", password))
        Prefs.setToken(ctx, o.getString("token"))
        return Json.user(o.getJSONObject("user"))
    }

    fun me(ctx: Context) = Json.user(obj(ctx, "GET", "/api/me"))
    fun changePassword(ctx: Context, current: String, password: String) {
        call(ctx, "PUT", "/api/me/password", JSONObject().put("current", current).put("password", password))
    }

    fun users(ctx: Context) = Json.list(arr(ctx, "/api/users")) { Json.user(it) }
    fun saveUser(ctx: Context, u: User, password: String?): User {
        val b = JSONObject().put("name", u.name).put("username", u.username).put("role", u.role).put("active", u.active)
        if (!password.isNullOrEmpty()) b.put("password", password)
        return Json.user(if (u.id == 0L) obj(ctx, "POST", "/api/users", b) else obj(ctx, "PUT", "/api/users/${u.id}", b))
    }
    fun deleteUser(ctx: Context, id: Long, moveTo: Long) { call(ctx, "DELETE", "/api/users/$id?moveTo=$moveTo") }

    fun stages(ctx: Context) = Json.list(arr(ctx, "/api/stages")) { Json.stage(it) }
    fun addStage(ctx: Context, name: String, kind: Int) { call(ctx, "POST", "/api/stages", JSONObject().put("name", name).put("kind", kind)) }
    fun updateStage(ctx: Context, s: Stage) { call(ctx, "PUT", "/api/stages/${s.id}", Json.stage(s)) }
    fun deleteStage(ctx: Context, id: Long, moveTo: Long) { call(ctx, "DELETE", "/api/stages/$id?moveTo=$moveTo") }

    fun contacts(ctx: Context) = Json.list(arr(ctx, "/api/contacts")) { Json.contact(it) }
    fun saveContact(ctx: Context, c: Contact, logText: String?): Contact {
        val b = Json.contact(c)
        if (c.ownerId <= 0) b.remove("ownerId")
        if (logText != null) b.put("logText", logText)
        return Json.contact(if (c.id == 0L) obj(ctx, "POST", "/api/contacts", b) else obj(ctx, "PUT", "/api/contacts/${c.id}", b))
    }
    fun deleteContact(ctx: Context, id: Long) { call(ctx, "DELETE", "/api/contacts/$id") }
    fun markRead(ctx: Context, id: Long) { call(ctx, "POST", "/api/contacts/$id/read", JSONObject()) }
    // ---------- WhatsApp ----------
    fun waReady(ctx: Context): Boolean = obj(ctx, "GET", "/api/wa/status").optBoolean("ready")
    fun messages(ctx: Context, id: Long, after: Long) = Json.list(arr(ctx, "/api/contacts/$id/messages?after=$after")) { Json.msg(it) }
    fun sendText(ctx: Context, id: Long, text: String) = Json.msg(obj(ctx, "POST", "/api/contacts/$id/messages", JSONObject().put("text", text)))
    fun waTemplates(ctx: Context) = Json.list(arr(ctx, "/api/wa/templates")) {
        WaTemplate(it.optString("name"), it.optString("language"), it.optString("body"), it.optInt("params"), it.optBoolean("usable", true))
    }
    fun sendWaTemplate(ctx: Context, id: Long, t: WaTemplate, params: List<String>): Msg {
        val b = JSONObject().put("name", t.name).put("language", t.language).put("body", t.body).put("params", JSONArray(params))
        return Json.msg(obj(ctx, "POST", "/api/contacts/$id/wa-template", b))
    }
    fun leadOwner(ctx: Context): Long = obj(ctx, "GET", "/api/settings").optLong("leadOwner")
    fun setLeadOwner(ctx: Context, v: Long) { call(ctx, "PUT", "/api/settings", JSONObject().put("leadOwner", v)) }

    /** Descarga una foto, audio o documento recibido. */
    fun media(ctx: Context, mediaId: String): ByteArray {
        val base = Prefs.server(ctx).trim().trimEnd('/')
        val con = URL("$base/api/media/" + java.net.URLEncoder.encode(mediaId, "UTF-8")).openConnection() as HttpURLConnection
        try {
            con.connectTimeout = 10000; con.readTimeout = 60000
            con.setRequestProperty("Authorization", "Bearer " + Prefs.token(ctx))
            val code = con.responseCode
            if (code !in 200..299) {
                val t = con.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                val msg = try { JSONObject(t).optString("error") } catch (e: Exception) { "" }
                throw ApiError(msg.ifBlank { "No se pudo descargar ($code)" }, code)
            }
            return con.inputStream.use { it.readBytes() }
        } catch (e: IOException) {
            throw ApiError("Sin conexión con el servidor.", 0)
        } finally { con.disconnect() }
    }

    fun logs(ctx: Context, contactId: Long) = Json.list(arr(ctx, "/api/contacts/$contactId/logs")) { Json.log(it) }
    fun addLog(ctx: Context, contactId: Long, kind: String, text: String) {
        call(ctx, "POST", "/api/contacts/$contactId/logs", JSONObject().put("kind", kind).put("text", text))
    }
    fun deleteLog(ctx: Context, id: Long) { call(ctx, "DELETE", "/api/logs/$id") }

    fun templates(ctx: Context) = Json.list(arr(ctx, "/api/templates")) { Json.template(it) }
    fun saveTemplate(ctx: Context, t: Template) {
        val b = JSONObject().put("title", t.title).put("body", t.body)
        if (t.id == 0L) call(ctx, "POST", "/api/templates", b) else call(ctx, "PUT", "/api/templates/${t.id}", b)
    }
    fun deleteTemplate(ctx: Context, id: Long) { call(ctx, "DELETE", "/api/templates/$id") }
}

/**
 * Punto único que usa la app. En modo "principal" los datos viven en este celular;
 * en modo "cliente" se piden al celular principal por la red.
 */
object Api {
    /** Esta versión siempre trabaja con el servidor (API oficial de WhatsApp). */
    fun isClient(ctx: Context) = true

    fun needsSetup(ctx: Context) = if (isClient(ctx)) Remote.needsSetup(ctx) else Local.needsSetup(ctx)
    fun setup(ctx: Context, name: String, username: String, password: String) = Local.setup(ctx, name, username, password)
    fun login(ctx: Context, u: String, p: String) = if (isClient(ctx)) Remote.login(ctx, u, p) else Local.login(ctx, u, p)
    fun me(ctx: Context) = if (isClient(ctx)) Remote.me(ctx) else Local.me(ctx)
    fun changePassword(ctx: Context, cur: String, p: String) = if (isClient(ctx)) Remote.changePassword(ctx, cur, p) else Local.changePassword(ctx, cur, p)

    fun users(ctx: Context) = if (isClient(ctx)) Remote.users(ctx) else Local.users(ctx)
    fun saveUser(ctx: Context, u: User, p: String?) = if (isClient(ctx)) Remote.saveUser(ctx, u, p) else Local.saveUser(ctx, u, p)
    fun deleteUser(ctx: Context, id: Long, moveTo: Long) = if (isClient(ctx)) Remote.deleteUser(ctx, id, moveTo) else Local.deleteUser(ctx, id, moveTo)

    fun stages(ctx: Context) = if (isClient(ctx)) Remote.stages(ctx) else Local.stages(ctx)
    fun addStage(ctx: Context, n: String, k: Int) = if (isClient(ctx)) Remote.addStage(ctx, n, k) else Local.addStage(ctx, n, k)
    fun updateStage(ctx: Context, s: Stage) = if (isClient(ctx)) Remote.updateStage(ctx, s) else Local.updateStage(ctx, s)
    fun deleteStage(ctx: Context, id: Long, moveTo: Long) = if (isClient(ctx)) Remote.deleteStage(ctx, id, moveTo) else Local.deleteStage(ctx, id, moveTo)

    fun contacts(ctx: Context) = if (isClient(ctx)) Remote.contacts(ctx) else Local.contacts(ctx)
    fun saveContact(ctx: Context, c: Contact, logText: String? = null) = if (isClient(ctx)) Remote.saveContact(ctx, c, logText) else Local.saveContact(ctx, c, logText)
    fun waReady(ctx: Context) = Remote.waReady(ctx)
    fun messages(ctx: Context, id: Long, after: Long) = Remote.messages(ctx, id, after)
    fun sendText(ctx: Context, id: Long, text: String) = Remote.sendText(ctx, id, text)
    fun waTemplates(ctx: Context) = Remote.waTemplates(ctx)
    fun sendWaTemplate(ctx: Context, id: Long, t: WaTemplate, params: List<String>) = Remote.sendWaTemplate(ctx, id, t, params)
    fun media(ctx: Context, mediaId: String) = Remote.media(ctx, mediaId)
    fun leadOwner(ctx: Context) = Remote.leadOwner(ctx)
    fun setLeadOwner(ctx: Context, v: Long) = Remote.setLeadOwner(ctx, v)
    fun markRead(ctx: Context, id: Long) = if (isClient(ctx)) Remote.markRead(ctx, id) else Local.markRead(ctx, id)
    fun deleteContact(ctx: Context, id: Long) = if (isClient(ctx)) Remote.deleteContact(ctx, id) else Local.deleteContact(ctx, id)

    fun logs(ctx: Context, id: Long) = if (isClient(ctx)) Remote.logs(ctx, id) else Local.logs(ctx, id)
    fun addLog(ctx: Context, id: Long, k: String, t: String) = if (isClient(ctx)) Remote.addLog(ctx, id, k, t) else Local.addLog(ctx, id, k, t)
    fun deleteLog(ctx: Context, id: Long) = if (isClient(ctx)) Remote.deleteLog(ctx, id) else Local.deleteLog(ctx, id)

    fun templates(ctx: Context) = if (isClient(ctx)) Remote.templates(ctx) else Local.templates(ctx)
    fun saveTemplate(ctx: Context, t: Template) = if (isClient(ctx)) Remote.saveTemplate(ctx, t) else Local.saveTemplate(ctx, t)
    fun deleteTemplate(ctx: Context, id: Long) = if (isClient(ctx)) Remote.deleteTemplate(ctx, id) else Local.deleteTemplate(ctx, id)
}
