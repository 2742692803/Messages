package org.fossify.messages.activities

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.telephony.SmsManager
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.text.Charsets

/**
 * 免 root 测试模式的内置 HTTP 服务。
 *
 * 使用 App 自身 ContentResolver.query("content://sms") 读取短信，
 * 走普通应用权限（READ_SMS），不依赖 root 或命令行 content 工具。
 * 仅用于 test/default-sms-query 分支。
 */
class AppHttpServer(
    private val context: Context,
    private val port: Int,
    private val dataDir: File,
    private val bindAll: Boolean
) {
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    private val sessions = ConcurrentHashMap<String, Long>()
    private val tokens = ConcurrentHashMap<String, Boolean>()
    private val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    @Volatile
    private var running = false

    fun start(): Boolean {
        return try {
            val host = if (bindAll) "0.0.0.0" else "127.0.0.1"
            val ss = ServerSocket().apply {
                reuseAddress = true
                bind(java.net.InetSocketAddress(host, port), 10)
            }
            serverSocket = ss
            running = true
            loadTokens()
            pool.execute {
                while (running) {
                    try {
                        val client = ss.accept()
                        pool.execute { handle(client) }
                    } catch (_: Exception) {
                        if (!running) break
                    }
                }
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }

    /* ==================== HTTP 处理 ==================== */

    private class Request(
        val method: String, val path: String, val query: Map<String, String>,
        val headers: Map<String, String>, val body: String
    )

    private fun handle(client: java.net.Socket) {
        try {
            client.use { sock ->
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                val line = reader.readLine() ?: return
                val parts = line.split(" ")
                if (parts.size < 2) return
                val method = parts[0].uppercase(Locale.US)
                val rawPath = parts[1]
                val qIdx = rawPath.indexOf('?')
                val path = if (qIdx < 0) rawPath else rawPath.substring(0, qIdx)
                val query = mutableMapOf<String, String>()
                if (qIdx >= 0) {
                    for (pair in rawPath.substring(qIdx + 1).split('&')) {
                        val eq = pair.indexOf('=')
                        if (eq > 0) {
                            query[urlDecode(pair.substring(0, eq))] = urlDecode(pair.substring(eq + 1))
                        }
                    }
                }
                val headers = mutableMapOf<String, String>()
                var len = 0
                while (true) {
                    val h = reader.readLine() ?: break
                    if (h.isEmpty()) break
                    val c = h.indexOf(':')
                    if (c > 0) {
                        val k = h.substring(0, c).trim().lowercase(Locale.US)
                        val v = h.substring(c + 1).trim()
                        headers[k] = v
                        if (k == "content-length") len = v.toIntOrNull() ?: 0
                    }
                }
                val body = if (len > 0) {
                    val buf = CharArray(len)
                    var off = 0
                    while (off < len) {
                        val n = reader.read(buf, off, len - off)
                        if (n < 0) break
                        off += n
                    }
                    String(buf, 0, off)
                } else ""

                val req = Request(method, path, query, headers, body)
                val resp = route(req)
                val out: OutputStream = sock.getOutputStream()
                out.write(resp.first.toByteArray(Charsets.UTF_8))
                out.write(resp.second.toByteArray(Charsets.UTF_8))
                out.flush()
            }
        } catch (e: Exception) {
            try {
                val out = client.getOutputStream()
                val msg = "{\"ok\":false,\"error\":\"HTTP 服务异常: " +
                    (e.message ?: "unknown").replace("\\", "\\\\").replace("\"", "\\\"") + "\"}"
                out.write(response(500, msg).first.toByteArray(Charsets.UTF_8))
                out.write(msg.toByteArray(Charsets.UTF_8))
                out.flush()
            } catch (_: Exception) {}
        }
    }

    private fun response(code: Int, body: String, extraHeaders: String = "",
                         type: String = "application/json; charset=utf-8"): Pair<String, String> {
        val reason = when (code) {
            200 -> "OK"; 401 -> "Unauthorized"; 404 -> "Not Found"
            405 -> "Method Not Allowed"; else -> "Internal Server Error"
        }
        val bytes = body.toByteArray(Charsets.UTF_8).size
        return ("HTTP/1.1 $code $reason\r\nContent-Type: $type\r\n" +
                "Cache-Control: no-store\r\nContent-Length: $bytes\r\n" +
                "Connection: close\r\n$extraHeaders\r\n") to body
    }

    private fun json(obj: String) = response(200, obj)

    private fun route(req: Request): Pair<String, String> {
        val entry = getEntry()
        val hasEntryPrefix = entry.isNotEmpty() &&
            (req.path == "/$entry" || req.path.startsWith("/$entry/"))
        var path = req.path
        if (hasEntryPrefix) path = path.substring(entry.length + 1).ifEmpty { "/" }

        val cookieToken = parseCookie(req.headers["cookie"] ?: "")
        val session = cookieToken != null && validSession(cookieToken)
        val apiTokenOk = hasValidApiToken(req)
        val authed = session || apiTokenOk

        if (entry.isNotEmpty() && !hasEntryPrefix && !authed) {
            return response(404, "404 Not Found", type = "text/plain; charset=utf-8")
        }

        return when {
            path == "/" || path == "/index.html" -> {
                if (req.method != "GET" && req.method != "HEAD") response(405, "{\"ok\":false}")
                else serveIndex(hasEntryPrefix)
            }
            path == "/api/auth/status" && req.method == "GET" ->
                json("{\"ok\":true,\"authenticated\":$session}")
            path == "/api/login" && req.method == "POST" -> doLogin(req)
            path == "/api/logout" && req.method == "POST" -> {
                if (cookieToken != null) sessions.remove(cookieToken)
                json("{\"ok\":true}")
            }
            path == "/api/entry/status" && req.method == "GET" -> {
                if (!authed) return response(401, "{\"ok\":false,\"error\":\"未登录\"}")
                val ev = if (entry.isEmpty()) "\"\"" else "\"$entry\""
                json("{\"ok\":true,\"enabled\":${entry.isNotEmpty()},\"entry\":$ev}")
            }
            path == "/api/entry" && req.method == "POST" -> {
                if (!session) return response(401, "{\"ok\":false,\"error\":\"请在网页登录后管理安全入口\"}")
                val action = jsonString(req.body, "action")
                when (action) {
                    "disable" -> saveEntry("")
                    "rotate" -> saveEntry(randomEntry())
                    "set" -> saveEntry(jsonString(req.body, "value").trim('/'))
                    "enable" -> saveEntry(entry.ifEmpty { randomEntry() })
                    else -> return response(400, "{\"ok\":false,\"error\":\"未知操作\"}")
                }
                val cur = getEntry()
                val ev = if (cur.isEmpty()) "\"\"" else "\"$cur\""
                json("{\"ok\":true,\"enabled\":${cur.isNotEmpty()},\"entry\":$ev,\"changed\":true}")
            }
            path == "/api/token/status" && req.method == "GET" -> {
                if (!session) return response(401, "{\"ok\":false,\"error\":\"请在网页登录后管理 API Token\"}")
                json("{\"ok\":true,\"tokens\":[${tokens.keys.joinToString(",") { "\"$it\"" }}]}")
            }
            path == "/api/token/create" || path == "/api/token/rotate" -> {
                if (!session) return response(401, "{\"ok\":false,\"error\":\"请在网页登录后管理 API Token\"}")
                val t = randomToken()
                tokens[t] = true
                saveTokens()
                json("{\"ok\":true,\"token\":\"$t\",\"tokens\":[${tokens.keys.joinToString(",") { "\"$it\"" }}]}")
            }
            path == "/api/token/delete" -> {
                if (!session) return response(401, "{\"ok\":false,\"error\":\"请在网页登录后管理 API Token\"}")
                val t = jsonString(req.body, "token")
                val removed = if (tokens.remove(t) != null) 1 else 0
                saveTokens()
                json("{\"ok\":true,\"removed\":$removed,\"tokens\":[${tokens.keys.joinToString(",") { "\"$it\"" }}]}")
            }
            path == "/api/token/clear" || path == "/api/token/disable" -> {
                if (!session) return response(401, "{\"ok\":false,\"error\":\"请在网页登录后管理 API Token\"}")
                tokens.clear(); saveTokens()
                json("{\"ok\":true,\"tokens\":[]}")
            }
            !authed -> response(401, "{\"ok\":false,\"error\":\"未登录或缺少有效的 API Token\"}")
            path == "/api/sms" && req.method == "GET" -> doSms(req)
            path == "/api/conversation" && req.method == "GET" -> doConversation(req)
            else -> response(404, "{\"ok\":false,\"error\":\"该接口在免 root 测试模式下未实现\"}")
        }
    }

    /* ==================== 业务 ==================== */

    private fun serveIndex(hasEntryPrefix: Boolean): Pair<String, String> {
        val html = try {
            context.assets.open("sms-webtoolkit/webroot/index.html")
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Exception) {
            return response(500, "页面文件缺失", type = "text/plain; charset=utf-8")
        }
        val entry = getEntry()
        val apiEntry = if (hasEntryPrefix) "/$entry" else ""
        val inject = "<script>window.__SAFE_ENTRY__=\"$apiEntry\";window.__SAFE_ENTRY_PATH__=\"$entry\";</script>"
        return response(200, html.replace("<head>", "<head>$inject"), type = "text/html; charset=utf-8")
    }

    private fun doLogin(req: Request): Pair<String, String> {
        val pw = jsonString(req.body, "password")
        val conf = readConf(File(dataDir, "auth.conf"))
        val salt = conf["AUTH_SALT"].orEmpty()
        val hash = conf["AUTH_HASH"].orEmpty()
        val ok = if (salt.isEmpty() || hash.isEmpty()) pw == "123456"
                 else sha256Hex(salt + pw).equals(hash, ignoreCase = true)
        if (!ok) return response(401, "{\"ok\":false,\"error\":\"密码不正确\"}")
        val tok = randomToken()
        sessions[tok] = System.currentTimeMillis() + 12 * 60 * 60 * 1000
        return json("{\"ok\":true}").let { (head, body) ->
            head.replace("\r\n\r\n", "\r\nSet-Cookie: sms_session=$tok; Path=/; HttpOnly; SameSite=Strict; Max-Age=43200\r\n\r\n") to body
        }
    }

    /** 核心：用 App 自身 ContentResolver 以普通应用权限查询短信 */
    private fun querySms(where: String?, selectionArgs: Array<String>?): List<SmsRow> {
        val rows = mutableListOf<SmsRow>()
        try {
            val uri = Uri.parse("content://sms")
            val cursor = context.contentResolver.query(
                uri, arrayOf("_id", "address", "body", "date", "read", "type"),
                where, selectionArgs, "date DESC"
            ) ?: return rows
            cursor.use {
                val iId = it.getColumnIndex("_id")
                val iAddr = it.getColumnIndex("address")
                val iBody = it.getColumnIndex("body")
                val iDate = it.getColumnIndex("date")
                val iRead = it.getColumnIndex("read")
                val iType = it.getColumnIndex("type")
                while (it.moveToNext()) {
                    val ms = if (iDate >= 0) it.getLong(iDate) else 0L
                    rows.add(SmsRow(
                        id = if (iId >= 0) it.getString(iId).orEmpty() else "",
                        address = if (iAddr >= 0) it.getString(iAddr).orEmpty() else "",
                        body = if (iBody >= 0) it.getString(iBody).orEmpty() else "",
                        dateMs = ms,
                        date = dateFmt.format(Date(ms)),
                        read = if (iRead >= 0) it.getString(iRead).orEmpty() else "0",
                        type = if (iType >= 0) it.getString(iType).orEmpty() else "1"
                    ))
                }
            }
        } catch (e: Exception) {
            writeMode("error:" + e.message?.take(120))
        }
        writeMode("app")
        return rows
    }

    private fun doSms(req: Request): Pair<String, String> = try {
        doSmsInner(req)
    } catch (e: Exception) {
        writeMode("error:" + e.message?.take(120))
        response(500, "{\"ok\":false,\"error\":\"查询短信失败: " +
            (e.message ?: "unknown").replace("\\", "\\\\").replace("\"", "\\\"") + "\"}")
    }

    private fun doSmsInner(req: Request): Pair<String, String> {
        val limit = req.query["limit"]?.toIntOrNull()?.coerceIn(1, 2000) ?: 100
        val filter = req.query["filter"].orEmpty()
        val keyword = req.query["keyword"].orEmpty().lowercase(Locale.US)
        val rows = querySms(null, null)

        data class Conv(val first: SmsRow, val count: Int, val unread: Int, val hasInbox: Boolean, val hit: Boolean)
        val map = LinkedHashMap<String, Conv>()
        for (r in rows) {
            val c = map[r.address] ?: Conv(r, 0, 0, false, false)
            val cnt = c.count + 1
            val unread = c.unread + (if (r.read == "0") 1 else 0)
            val inbox = c.hasInbox || r.type == "1"
            val hit = c.hit || keyword.isEmpty() ||
                r.body.lowercase(Locale.US).contains(keyword) ||
                r.address.lowercase(Locale.US).contains(keyword)
            map[r.address] = Conv(c.first, cnt, unread, inbox, hit)
        }
        val items = map.values.asSequence()
            .filter { it.hit }
            .filter { if (filter == "unread") it.unread > 0 else true }
            .filter { if (filter == "inbox") it.hasInbox else true }
            .take(limit)
            .joinToString(",") { c ->
                val r = c.first
                "{\"id\":${j(r.id)},\"address\":${j(r.address)},\"body\":${j(r.body)}," +
                    "\"date\":${j(r.date)},\"dateMs\":\"${r.dateMs}\",\"read\":${j(r.read)}," +
                    "\"type\":${j(r.type)},\"count\":${c.count},\"unread\":${c.unread}}"
            }
        return json("{\"ok\":true,\"count\":${map.size},\"limit\":$limit,\"device\":\"local\",\"items\":[$items]}")
    }

    private fun doConversation(req: Request): Pair<String, String> {
        val addr = req.query["address"].orEmpty()
        val rows = querySms("address=?", arrayOf(addr))
        val items = rows.asReversed().joinToString(",") { r ->
            "{\"id\":${j(r.id)},\"address\":${j(r.address)},\"body\":${j(r.body)}," +
                "\"date\":${j(r.date)},\"dateMs\":\"${r.dateMs}\",\"read\":${j(r.read)},\"type\":${j(r.type)}}"
        }
        return json("{\"ok\":true,\"count\":${rows.size},\"address\":${j(addr)},\"items\":[$items]}")
    }

    private data class SmsRow(
        val id: String, val address: String, val body: String,
        val dateMs: Long, val date: String, val read: String, val type: String
    )

    /* ==================== 配置与工具 ==================== */

    private fun parseCookie(header: String): String? {
        for (p in header.split(';')) {
            val kv = p.trim()
            if (kv.startsWith("sms_session=")) return kv.substring("sms_session=".length)
        }
        return null
    }

    private fun validSession(tok: String): Boolean {
        val exp = sessions[tok] ?: return false
        if (exp < System.currentTimeMillis()) { sessions.remove(tok); return false }
        return true
    }

    private fun hasValidApiToken(req: Request): Boolean {
        if (tokens.isEmpty()) return false
        val auth = req.headers["authorization"].orEmpty()
        val cand = if (auth.startsWith("Bearer ")) auth.substring(7).trim()
                   else req.headers["x-api-token"].orEmpty().trim()
        return cand.isNotEmpty() && tokens.containsKey(cand)
    }

    private fun getEntry(): String = File(dataDir, ".entry").readText(Charsets.UTF_8).trim().trim('/')

    private fun saveEntry(v: String) {
        val f = File(dataDir, ".entry")
        f.writeText(v, Charsets.UTF_8)
        f.setReadable(false, false); f.setReadable(true, true)
        f.setWritable(false, false); f.setWritable(true, true)
        writeMode("app")
    }

    private fun readConf(f: File): Map<String, String> {
        if (!f.exists()) return emptyMap()
        return f.readLines(Charsets.UTF_8).associate { line ->
            val i = line.indexOf('=')
            if (i > 0) line.substring(0, i).trim() to line.substring(i + 1).trim() else "" to ""
        }
    }

    private fun loadTokens() {
        tokens.clear()
        val f = File(dataDir, ".api_tokens")
        if (f.exists()) f.readLines(Charsets.UTF_8).map { it.trim() }.filter { it.length >= 16 }.forEach { tokens[it] = true }
    }

    private fun saveTokens() {
        val f = File(dataDir, ".api_tokens")
        f.writeText(tokens.keys.joinToString("\n") + if (tokens.isNotEmpty()) "\n" else "", Charsets.UTF_8)
    }

    private fun writeMode(mode: String) {
        try { File(dataDir, "query_mode").writeText(mode, Charsets.UTF_8) } catch (_: Exception) {}
    }

    private fun sha256Hex(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun randomToken(): String = ByteArray(24).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun randomEntry(): String {
        val ab = "abcdefghijkmnopqrstuvwxyz23456789"
        val r = SecureRandom()
        return (1..10).map { ab[r.nextInt(ab.length)] }.joinToString("")
    }

    private fun urlDecode(s: String): String = try { URLDecoder.decode(s, "UTF-8") } catch (_: Exception) { s }

    private fun jsonString(body: String, key: String): String {
        val re = Regex("\"$key\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
        val m = re.find(body) ?: return ""
        val raw = m.groupValues[1]
        return raw.replace("\\\"", "\"").replace("\\\\", "\\").replace("\\n", "\n").replace("\\t", "\t")
    }

    /** 完整 JSON 字符串转义（含 U+0000–U+001F 控制字符，避免短信正文破坏 JSON） */
    private fun j(s: String): String {
        val sb = StringBuilder("\"")
        for (ch in s) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (ch.code < 0x20) sb.append(String.format("\\u%04x", ch.code))
                        else sb.append(ch)
            }
        }
        return sb.append('"').toString()
    }
}
