package mx.leonardo.crmwa

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Servidor integrado: este celular comparte el CRM con los celulares de los agentes
 * en la misma red WiFi (o conectados a su hotspot). Responde la misma API que usa el modo cliente.
 */
class CrmServer(private val ctx: Context, private val port: Int) {
    private var socket: ServerSocket? = null
    private val pool = Executors.newFixedThreadPool(6)
    private val failures = ConcurrentHashMap<String, Pair<Long, Int>>()

    fun start() {
        val ss = ServerSocket(port)
        socket = ss
        Thread {
            while (!ss.isClosed) {
                try {
                    val s = ss.accept()
                    pool.execute { handle(s) }
                } catch (e: SocketException) {
                    break
                } catch (e: Exception) { }
            }
        }.apply { isDaemon = true; name = "crm-server" }.start()
    }

    fun stop() {
        try { socket?.close() } catch (e: Exception) {}
        pool.shutdownNow()
    }

    // ---------- Tokens de sesión firmados ----------
    private fun secret(): ByteArray {
        var s = Prefs.serverSecret(ctx)
        if (s.isEmpty()) {
            val b = ByteArray(32).also { SecureRandom().nextBytes(it) }
            s = b.joinToString("") { "%02x".format(it) }
            Prefs.setServerSecret(ctx, s)
        }
        return s.toByteArray()
    }

    private fun sign(data: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret(), "HmacSHA256"))
        return mac.doFinal(data.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun tokenFor(uid: Long): String {
        val payload = "$uid.${System.currentTimeMillis()}"
        return "$payload.${sign(payload)}"
    }

    private fun uidFrom(token: String): Long? {
        val parts = token.split(".")
        if (parts.size != 3) return null
        val payload = parts[0] + "." + parts[1]
        if (sign(payload) != parts[2]) return null
        val issued = parts[1].toLongOrNull() ?: return null
        if (System.currentTimeMillis() - issued > 30L * 86_400_000L) return null
        return parts[0].toLongOrNull()
    }

    // ---------- HTTP mínimo ----------
    private class Req(val method: String, val path: String, val query: Map<String, String>, val headers: Map<String, String>, val body: String)

    private fun readLine(inp: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = inp.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
            if (sb.length > 8192) return null
        }
    }

    private fun parse(inp: InputStream): Req? {
        val first = readLine(inp) ?: return null
        val parts = first.split(" ")
        if (parts.size < 2) return null
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(inp) ?: break
            if (line.isEmpty()) break
            val i = line.indexOf(':')
            if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
        }
        val len = (headers["content-length"]?.toIntOrNull() ?: 0).coerceIn(0, 5_000_000)
        val buf = ByteArray(len)
        var read = 0
        while (read < len) {
            val n = inp.read(buf, read, len - read)
            if (n < 0) break
            read += n
        }
        val target = parts[1]
        val path = target.substringBefore('?')
        val query = HashMap<String, String>()
        if (target.contains('?')) {
            target.substringAfter('?').split('&').forEach { kv ->
                val k = kv.substringBefore('=')
                if (k.isNotEmpty()) query[k] = URLDecoder.decode(kv.substringAfter('=', ""), "UTF-8")
            }
        }
        return Req(parts[0].uppercase(), path, query, headers, String(buf, 0, read, Charsets.UTF_8))
    }

    private fun respond(s: Socket, code: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val status = when (code) {
            200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"
            404 -> "Not Found"; 409 -> "Conflict"; 429 -> "Too Many Requests"; else -> "Error"
        }
        val head = "HTTP/1.1 $code $status\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        val out = ByteArrayOutputStream()
        out.write(head.toByteArray(Charsets.UTF_8)); out.write(bytes)
        s.getOutputStream().apply { write(out.toByteArray()); flush() }
    }

    private fun err(msg: String) = JSONObject().put("error", msg).toString()

    private fun handle(s: Socket) {
        s.use { sock ->
            try {
                sock.soTimeout = 15000
                val req = parse(BufferedInputStream(sock.getInputStream())) ?: return
                val ip = sock.inetAddress?.hostAddress ?: "?"
                val (code, body) = try {
                    200 to route(req, ip)
                } catch (e: ApiError) {
                    (if (e.code in 400..499) e.code else 400) to err(e.message ?: "Error")
                } catch (e: org.json.JSONException) {
                    400 to err("Datos inválidos")
                } catch (e: Exception) {
                    500 to err("Error interno del celular principal")
                }
                respond(sock, code, body)
            } catch (e: Exception) { }
        }
    }

    private fun tooMany(ip: String): Boolean {
        val f = failures[ip] ?: return false
        if (System.currentTimeMillis() - f.first > 15 * 60_000L) { failures.remove(ip); return false }
        return f.second >= 10
    }

    private fun failed(ip: String) {
        val now = System.currentTimeMillis()
        val f = failures[ip]
        failures[ip] = if (f == null || now - f.first > 15 * 60_000L) now to 1 else f.first to (f.second + 1)
    }

    private fun route(r: Req, ip: String): String {
        val p = r.path.trimEnd('/')
        val body = if (r.body.isBlank()) JSONObject() else JSONObject(r.body)

        // Públicas
        if (r.method == "GET" && (p == "" || p == "/api")) return JSONObject().put("ok", true).put("app", "CRM WhatsApp").toString()
        if (r.method == "GET" && p == "/api/status") {
            if (!Local.hasUsers(ctx)) throw ApiError("El celular principal todavía no tiene administrador.", 400)
            return JSONObject().put("ok", true).put("needsSetup", false).toString()
        }
        if (r.method == "POST" && p == "/api/login") {
            if (tooMany(ip)) throw ApiError("Demasiados intentos. Espera 15 minutos.", 429)
            val u = try {
                Local.authenticate(ctx, body.optString("username"), body.optString("password"))
            } catch (e: ApiError) { failed(ip); throw e }
            failures.remove(ip)
            return JSONObject().put("token", tokenFor(u.id)).put("user", Json.user(u)).toString()
        }

        // Con sesión
        val auth = r.headers["authorization"] ?: ""
        val uid = uidFrom(auth.removePrefix("Bearer ").trim()) ?: throw ApiError("Sesión vencida. Vuelve a entrar.", 401)
        return Local.asUser(uid) { authed(r, p, body) }
    }

    private val ID = Regex("^/api/(users|stages|contacts|templates|logs)/(\\d+)$")
    private val REPLY = Regex("^/api/contacts/(\\d+)/reply$")
    private val READ = Regex("^/api/contacts/(\\d+)/read$")
    private val LOGS = Regex("^/api/contacts/(\\d+)/logs$")

    private fun ok() = JSONObject().put("ok", true).toString()

    private fun authed(r: Req, p: String, b: JSONObject): String {
        val m = r.method
        when {
            p == "/api/me" && m == "GET" -> return Json.user(Local.me(ctx)).toString()
            p == "/api/me/password" && m == "PUT" -> { Local.changePassword(ctx, b.optString("current"), b.optString("password")); return ok() }

            p == "/api/users" && m == "GET" -> return Json.array(Local.users(ctx)) { Json.user(it) }.toString()
            p == "/api/users" && m == "POST" -> {
                val u = User(0, b.optString("name"), b.optString("username"), b.optString("role", "agent"), true)
                return Json.user(Local.saveUser(ctx, u, b.optString("password").ifEmpty { null })).toString()
            }
            p == "/api/stages" && m == "GET" -> return Json.array(Local.stages(ctx)) { Json.stage(it) }.toString()
            p == "/api/stages" && m == "POST" -> { Local.addStage(ctx, b.optString("name"), b.optInt("kind")); return ok() }
            p == "/api/contacts" && m == "GET" -> return Json.array(Local.contacts(ctx)) { Json.contact(it) }.toString()
            p == "/api/contacts" && m == "POST" -> {
                val c = Json.contact(b).apply { id = 0 }
                return Json.contact(Local.saveContact(ctx, c, b.optString("logText").ifEmpty { null })).toString()
            }
            p == "/api/templates" && m == "GET" -> return Json.array(Local.templates(ctx)) { Json.template(it) }.toString()
            p == "/api/templates" && m == "POST" -> { Local.saveTemplate(ctx, Json.template(b).apply { id = 0 }); return ok() }
        }
        REPLY.find(p)?.let { mt ->
            if (m != "POST") throw ApiError("No encontrado", 404)
            Local.reply(ctx, mt.groupValues[1].toLong(), b.optString("text")); return ok()
        }
        READ.find(p)?.let { mt ->
            if (m != "POST") throw ApiError("No encontrado", 404)
            Local.markRead(ctx, mt.groupValues[1].toLong()); return ok()
        }
        LOGS.find(p)?.let { mt ->
            val cid = mt.groupValues[1].toLong()
            return when (m) {
                "GET" -> Json.array(Local.logs(ctx, cid)) { Json.log(it) }.toString()
                "POST" -> { Local.addLog(ctx, cid, b.optString("kind", "nota"), b.optString("text")); ok() }
                else -> throw ApiError("No encontrado", 404)
            }
        }
        ID.find(p)?.let { mt ->
            val kind = mt.groupValues[1]
            val rid = mt.groupValues[2].toLong()
            val moveTo = r.query["moveTo"]?.toLongOrNull() ?: 0L
            when ("$m $kind") {
                "PUT users" -> {
                    val old = Local.userFor(ctx, rid) ?: throw ApiError("Usuario no encontrado.", 404)
                    val u = User(rid, b.optString("name", old.name), b.optString("username", old.username),
                        b.optString("role", old.role), if (b.has("active")) b.optBoolean("active") else old.active)
                    return Json.user(Local.saveUser(ctx, u, b.optString("password").ifEmpty { null })).toString()
                }
                "DELETE users" -> { Local.deleteUser(ctx, rid, moveTo); return ok() }
                "PUT stages" -> {
                    val old = Local.stages(ctx).firstOrNull { it.id == rid } ?: throw ApiError("Etapa no encontrada.", 404)
                    Local.updateStage(ctx, Stage(rid, b.optString("name", old.name), b.optInt("position", old.position), b.optInt("color", old.color), b.optInt("kind", old.kind)))
                    return ok()
                }
                "DELETE stages" -> {
                    val target = if (moveTo > 0) moveTo else Local.stages(ctx).first { it.id != rid }.id
                    Local.deleteStage(ctx, rid, target); return ok()
                }
                "PUT contacts" -> {
                    val c = Json.contact(b).apply { this.id = rid }
                    return Json.contact(Local.saveContact(ctx, c, null)).toString()
                }
                "DELETE contacts" -> { Local.deleteContact(ctx, rid); return ok() }
                "PUT templates" -> { Local.saveTemplate(ctx, Json.template(b).apply { this.id = rid }); return ok() }
                "DELETE templates" -> { Local.deleteTemplate(ctx, rid); return ok() }
                "DELETE logs" -> { Local.deleteLog(ctx, rid); return ok() }
                else -> {}
            }
        }
        throw ApiError("No encontrado", 404)
    }

    companion object {
        const val PORT = 8080

        /** Direcciones IPv4 de este celular en la red local (WiFi o hotspot). */
        fun addresses(): List<String> = try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { ni -> ni.inetAddresses.toList().filterIsInstance<Inet4Address>().map { ni.name to it.hostAddress } }
                .filter { (_, ip) -> ip != null && (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.matches(Regex("^172\\.(1[6-9]|2\\d|3[01])\\..*"))) }
                .sortedBy { (name, _) -> if (name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("swlan")) 0 else 1 }
                .mapNotNull { it.second }
                .distinct()
        } catch (e: Exception) { emptyList() }
    }
}

/** Servicio en primer plano que mantiene encendido el servidor integrado. */
class ServerService : Service() {
    private var server: CrmServer? = null
    private var wake: PowerManager.WakeLock? = null

    companion object {
        const val CHANNEL = "servidor"
        @Volatile var running = false
        @Volatile var lastError = ""

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, ServerService::class.java))
        }
        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, ServerService::class.java))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Servidor del CRM", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val ip = CrmServer.addresses().firstOrNull()
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("CRM compartido con tu equipo")
            .setContentText(if (ip != null) "Dirección: http://$ip:${CrmServer.PORT}" else "Conéctate a una red WiFi o enciende tu hotspot")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(77, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(77, n)

        if (server == null) {
            try {
                server = CrmServer(applicationContext, CrmServer.PORT).also { it.start() }
                running = true; lastError = ""
                wake = getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "crmwa:server").apply { acquire() }
            } catch (e: Exception) {
                running = false
                lastError = "No se pudo abrir el puerto ${CrmServer.PORT}: ${e.message}"
                stopSelf()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        server?.stop(); server = null
        running = false
        try { wake?.release() } catch (e: Exception) {}
        wake = null
        super.onDestroy()
    }
}
