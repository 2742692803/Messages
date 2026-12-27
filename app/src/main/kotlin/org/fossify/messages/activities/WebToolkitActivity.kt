package org.fossify.messages.activities

import org.fossify.commons.extensions.getProperBackgroundColor
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.getProperTextColor
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * SMS WebToolkit 控制端（集成自独立安装版 APK）
 *
 * 以 root 权限把 assets/sms-webtoolkit 下的守护进程部署到
 * /data/adb/sms-webtoolkit 并启动常驻 HTTP 服务，提供：
 * - 服务启停、状态、日志、开机自启
 * - 端口 / 监听范围 / 安全入口 / 访问密码配置
 * - 用系统浏览器打开本机页面（自动带上安全入口）
 *
 * 无 root 时也可进入并预置配置，获得授权后点「启动」生效。
 */
class WebToolkitActivity : SimpleActivity() {

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var statusView: TextView
    private lateinit var infoView: TextView
    private lateinit var prefs: android.content.SharedPreferences

    private var rootOk = false
    private var preferMode = "auto"   // auto / root / app
    private var appServer: AppHttpServer? = null
    private var port = 8080
    private var bindAll = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("web_toolkit_settings", Context.MODE_PRIVATE)
        port = loadPort()
        bindAll = prefs.getBoolean("bind_all", true)
        preferMode = prefs.getString("run_mode", "auto").orEmpty()
        buildUi()
        startInit()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    /* ==================== 界面 ==================== */

    private fun buildUi() {
        val scroll = ScrollView(this).apply { setBackgroundColor(getProperBackgroundColor()) }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getProperBackgroundColor())
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getProperBackgroundColor())
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        TextView(this).apply {
            text = "📱 Web 服务与 API"
            textSize = 18f
            setTextColor(getProperTextColor())
        }.also { card.addView(it) }

        statusView = TextView(this).apply {
            text = "正在检查 root…"
            textSize = 13f
            setTextColor(getProperTextColor())
            setPadding(0, dp(10), 0, 0)
        }.also { card.addView(it) }

        infoView = TextView(this).apply {
            textSize = 12f
            setTextColor(getProperTextColor())
            setPadding(0, dp(8), 0, 0)
            setLineSpacing(dp(3).toFloat(), 1f)
        }.also { card.addView(it) }

        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(16), 0, 0)
        }
        row1.addView(makeBtn("⚙ 配置") { showConfigDialog() }, btnParam())
        row1.addView(makeBtn("启动") { startService() }, btnParam())
        row1.addView(makeBtn("停止") { stopService() }, btnParam())
        card.addView(row1)

        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        row2.addView(makeBtn("🔒 安全入口") { showEntryDialog() }, btnParam())
        row2.addView(makeBtn("🌐 浏览器打开") { openInBrowser() }, btnParam())
        row2.addView(makeBtn("日志") { showLog() }, btnParam())
        card.addView(row2)

        val row3 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        row3.addView(makeBtn("🔄 运行模式（root / 免 root）") { showModeDialog() }, btnParam())
        card.addView(row3)

        content.addView(card, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        TextView(this).apply {
            textSize = 12f
            setTextColor(getProperTextColor())
            setPadding(dp(2), dp(16), dp(2), 0)
            setLineSpacing(dp(3).toFloat(), 1f)
            text = "使用说明：\n" +
                "1. 本页仅用于启动/停止守护进程与修改配置，网页需在系统浏览器中打开。\n" +
                "2. 首次启动需要 root 授权（Magisk / KernelSU / APatch），用于部署服务与读写短信。\n" +
                "3. 服务独立于本应用常驻运行，退出后仍可继续用浏览器访问。\n" +
                "4. 无 root 时也可进入并预置配置，获得授权后点「启动」生效。\n" +
                "5. 安全入口与 API Token 共存：网页端可管理多个 Token，带 Token 调用 API 无需安全入口前缀。"
        }.also { content.addView(it, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)) }

        scroll.addView(content, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(scroll)
    }

    private fun makeBtn(text: String, listener: View.OnClickListener): Button =
        Button(this).apply {
            this.text = text
            textSize = 13f
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener(listener)
        }

    private fun btnParam(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = dp(6)
        }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun setStatus(s: String) { ui.post { statusView.text = s } }
    private fun toast(s: String) { ui.post { Toast.makeText(this, s, Toast.LENGTH_SHORT).show() } }

    private fun webOrigin() = "http://127.0.0.1:$port"

    /** 浏览器打开使用的完整地址：配置了安全入口时带上 /<entry>/ */
    private fun webUrl(): String {
        val entry = prefs.getString("entry", "").orEmpty().trim().trim('/')
        return webOrigin() + "/" + (if (entry.isEmpty()) "" else "$entry/")
    }

    private fun loadPort(): Int = try {
        val p = prefs.getString("port", "8080").orEmpty().toInt()
        if (p in 1..65535) p else 8080
    } catch (_: Exception) {
        8080
    }

    /** 判断本应用是否为默认短信 App（优先 RoleManager.isRoleHeld，兼容 cmd role / secure setting） */
    private fun isDefaultSmsApp(): Boolean {
        try {
            val rm = getSystemService(Context.ROLE_SERVICE) as? android.app.role.RoleManager
            if (rm != null && rm.isRoleHeld(android.app.role.RoleManager.ROLE_SMS)) return true
        } catch (_: Exception) {}
        return try {
            val out = execApp("cmd role get-role-holders android.app.role.SMS").out.trim()
            if (out.split(Regex("\\s+")).contains(packageName)) return true
            android.provider.Settings.Secure.getString(
                contentResolver, "sms_default_application") == packageName
        } catch (_: Exception) {
            false
        }
    }

    private fun refreshStatus() {
        Thread({
            val running = isPortOpen()
            val mode = runCmd("cat ${dataDir()}/query_mode 2>/dev/null").out.trim()
            val isDefault = isDefaultSmsApp()
            ui.post {
                val ok = rootOk
                statusView.text = when {
                    ok && running -> "✅ root 已授权 · 服务运行中"
                    ok -> "✅ root 已授权 · 服务未启动"
                    running -> "✅ 普通应用权限 · 测试服务运行中"
                    else -> "⚠️ 服务未启动 · 点「启动」"
                }
                statusView.setTextColor(if (running) getProperPrimaryColor() else getProperTextColor())
                val entry = prefs.getString("entry", "").orEmpty()
                infoView.text = "访问地址：" + (if (running) webUrl() else "（服务未运行）") +
                    "\n监听范围：" + (if (bindAll) "所有网卡 0.0.0.0:$port" else "仅本机 127.0.0.1:$port") +
                    "\n安全入口：" + (if (entry.isEmpty()) "关闭" else "/$entry（仅未登录时需要）") +
                    "\n运行模式：" + when (preferMode) {
                        "root" -> "强制 root"
                        "app" -> "强制免 root（App UID）"
                        else -> "自动（当前：" + (if (useRoot()) "root" else "免 root") + "）"
                    } +
                    "\n默认短信 App：" + (if (isDefault) "是" else "否") +
                    "\n短信查询模式：" + when (mode) {
                        "app" -> if (ok) "普通应用权限（su <UID>）" else "普通应用权限（App UID）"
                        "root" -> "root"
                        else -> if (mode.isEmpty()) "未查询" else mode
                    }
            }
        }, "sms-status").start()
    }

    private fun openInBrowser() {
        Thread({
            if (!isPortOpen()) {
                toast("服务未运行，请先点「启动」")
                return@Thread
            }
            ui.post {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(webUrl())))
                } catch (_: Exception) {
                    toast("未找到可用浏览器")
                }
            }
        }, "sms-open").start()
    }

    /* ==================== 初始化与部署 ==================== */

    private fun startInit() {
        Thread({
            val r = execRoot("id -u")
            rootOk = (r.code == 0 && r.out.trim() == "0")
            setStatus(if (rootOk) "✅ root 已授权，正在部署服务…"
                      else "ℹ️ 未获得 root，以普通应用权限启动测试服务…")
            if (deployAndStart()) refreshStatus()
        }, "sms-init").start()
    }

    private fun deployAndStart(): Boolean {
        copyPayload()
        val payload = File(filesDir, "payload").absolutePath
        val ok: Boolean
        if (useRoot()) {
            val deploy = "mkdir -p $DATA_DIR && " +
                "cp -r ${shellQuote(payload)}/. $DATA_DIR/ && " +
                "chmod 755 $DATA_DIR/bin/*.sh && " +
                "printf '%s' " + shellQuote("APP_PKG=$packageName\nAPP_UID=${android.os.Process.myUid()}\n") +
                " > $DATA_DIR/app_identity.conf && chmod 600 $DATA_DIR/app_identity.conf && " +
                "sh $STOP_SH >/dev/null 2>&1; sh $START_SH"
            val dep = runCmd(deploy)
            ok = dep.code == 0 || dep.out.contains("已启动")
            if (!ok) setStatus("❌ 部署失败: ${firstLine(dep.out)}")
        } else {
            // 免 root 测试模式：用 App 内置 HTTP 服务 + ContentResolver 查询短信
            appServer?.stop()
            appServer = AppHttpServer(this, port, File(dataDir()), bindAll)
            ok = appServer!!.start()
            if (!ok) setStatus("❌ 无法监听 $port 端口")
        }
        if (!ok) return false
        setStatus("⏳ 等待服务启动…")
        if (!waitForPort(8000)) {
            setStatus("❌ 服务未监听 $port 端口，请查看日志")
            return false
        }
        return true
    }

    private fun copyPayload() {
        val outDir = File(filesDir, "payload")
        outDir.mkdirs()
        copyAssetDir("sms-webtoolkit", outDir)
    }

    private fun copyAssetDir(prefix: String, outDir: File) {
        val names = assets.list(prefix) ?: return
        for (name in names) {
            val path = "$prefix/$name"
            val target = File(outDir, name)
            val children = assets.list(path)
            if (children.isNullOrEmpty()) {
                FileOutputStream(target).use { out ->
                    assets.open(path).use { input -> input.copyTo(out) }
                }
            } else {
                target.mkdirs()
                copyAssetDir(path, target)
            }
        }
    }

    /* ==================== 配置面板 ==================== */

    private fun showConfigDialog() {
        val sv = ScrollView(this)
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }

        val ePort = input(port.toString()).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val cBind = CheckBox(this).apply {
            text = "监听所有网卡（关闭则仅本机 127.0.0.1）"
            isChecked = bindAll
        }
        val ePwd = input("").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val cAuto = CheckBox(this).apply {
            text = "开机自启（需 root）"
            isChecked = prefs.getBoolean("autostart", false)
        }

        form.addView(label("服务端口（1-65535）"))
        form.addView(ePort)
        form.addView(cBind)
        form.addView(label("新访问密码（留空 = 不修改，至少 6 位）"))
        form.addView(ePwd)
        form.addView(cAuto)
        sv.addView(form)

        AlertDialog.Builder(this)
            .setTitle("⚙ 服务配置")
            .setView(sv)
            .setPositiveButton("保存") { _, _ ->
                saveConfig(
                    ePort.text.toString().trim(),
                    cBind.isChecked,
                    ePwd.text.toString(),
                    cAuto.isChecked
                )
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun label(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 12f
        setTextColor(getProperTextColor())
        setPadding(0, dp(10), 0, dp(4))
    }

    private fun input(value: String): EditText = EditText(this).apply {
        setText(value)
        textSize = 14f
        isSingleLine = true
    }

    private fun saveConfig(portStr: String, bindAllVal: Boolean,
                           newPwd: String, autostart: Boolean) {
        val newPort = try {
            portStr.toInt().takeIf { it in 1..65535 }
        } catch (_: Exception) {
            null
        }
        if (newPort == null) { toast("端口需为 1–65535 的数字"); return }
        if (newPwd.isNotEmpty() && newPwd.length < 6) { toast("新密码至少 6 位"); return }

        port = newPort
        bindAll = bindAllVal
        prefs.edit()
            .putString("port", port.toString())
            .putBoolean("bind_all", bindAllVal)
            .putBoolean("autostart", autostart)
            .apply()
        refreshStatus()

        Thread({
            val d = dataDir()
            val cmd = StringBuilder()
                .append("mkdir -p $d && ")
                .append("printf '%s' ").append(shellQuote("PORT=$port\nBIND_ALL=${if (bindAllVal) 1 else 0}\n"))
                .append(" > $d/config.conf && ")
                .append("chmod 600 $d/config.conf")

            if (newPwd.isNotEmpty()) {
                val salt = readAuthSalt().ifEmpty { randomHex(8) }
                cmd.append(" && printf '%s' ")
                    .append(shellQuote("AUTH_SALT=$salt\nAUTH_HASH=${sha256Hex(salt + newPwd)}\nAUTH_DEFAULT=0\n"))
                    .append(" > $d/auth.conf && chmod 600 $d/auth.conf")
            }
            if (useRoot()) {
                if (autostart) {
                    cmd.append(" && mkdir -p /data/adb/service.d && printf '%s' ")
                        .append(shellQuote("#!/system/bin/sh\nsh $START_SH\n"))
                        .append(" > $AUTOSTART_SH && chmod 755 $AUTOSTART_SH")
                } else {
                    cmd.append(" && rm -f $AUTOSTART_SH")
                }
            }
            val r = runCmd(cmd.toString())
            if (useRoot()) {
                if (r.code != 0 && !r.out.contains("已启动")) {
                    setStatus("❌ 配置写入失败: ${firstLine(r.out)}")
                    return@Thread
                }
            } else {
                appServer?.stop()
                appServer = AppHttpServer(this@WebToolkitActivity, port, File(dataDir()), bindAll)
                if (appServer?.start() != true) { setStatus("❌ 无法监听 $port 端口"); return@Thread }
            }
            if (!waitForPort(8000)) {
                setStatus("❌ 服务未监听 $port 端口")
                return@Thread
            }
            refreshStatus()
            toast("配置已保存并生效")
        }, "sms-config").start()
    }

    private fun readAuthSalt(): String {
        val r = runCmd("cat ${dataDir()}/auth.conf 2>/dev/null")
        return r.out.lineSequence().firstOrNull { it.startsWith("AUTH_SALT=") }
            ?.removePrefix("AUTH_SALT=")?.trim().orEmpty()
    }

    private fun sha256Hex(s: String): String = try {
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    } catch (_: Exception) {
        ""
    }

    private fun randomHex(bytes: Int): String {
        val b = ByteArray(bytes)
        SecureRandom().nextBytes(b)
        return b.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    private fun randomEntry(): String {
        val alphabet = "abcdefghijkmnopqrstuvwxyz23456789"
        val rnd = SecureRandom()
        return (1..10).map { alphabet[rnd.nextInt(alphabet.length)] }.joinToString("")
    }

    /* ==================== 运行模式切换（测试分支） ==================== */

    private fun showModeDialog() {
        val modes = arrayOf("自动（有 root 用 root，否则免 root）", "强制 root（需授权）", "强制免 root（App UID，普通权限）")
        val values = arrayOf("auto", "root", "app")
        val checked = values.indexOf(preferMode).takeIf { it >= 0 } ?: 0
        AlertDialog.Builder(this)
            .setTitle("🔄 运行模式")
            .setSingleChoiceItems(modes, checked) { dialog, which ->
                val next = values[which]
                dialog.dismiss()
                if (next == "root" && !rootOk) {
                    toast("未获得 root 授权，无法使用强制 root 模式")
                    return@setSingleChoiceItems
                }
                if (next == preferMode) return@setSingleChoiceItems
                Thread({
                    // 先按旧模式停掉当前服务，再切换模式并部署启动，避免端口冲突
                    stopCurrentService()
                    preferMode = next
                    prefs.edit().putString("run_mode", next).apply()
                    setStatus("⏳ 切换运行模式…")
                    if (deployAndStart()) refreshStatus()
                }, "sms-mode").start()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /* ==================== 安全入口管理 ==================== */

    private fun showEntryDialog() {
        val cur = prefs.getString("entry", "").orEmpty().trim().trim('/')
        val ip = getLanIp()
        val host = (if (ip.isEmpty()) "127.0.0.1" else ip) + ":$port"
        val full = "http://$host/" + (if (cur.isEmpty()) "" else "$cur/")

        val sv = ScrollView(this)
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }

        form.addView(TextView(this).apply {
            text = if (cur.isEmpty())
                "状态：未启用\n当前任何路径均可访问；开启后未登录访问一律 404。"
            else
                "状态：已启用（仅未登录时需要）\n入口：/$cur\n完整地址：$full\n登录成功后自动跳回根域名，之后无需入口前缀。"
            textSize = 13f
            setTextColor(getProperTextColor())
            setPadding(0, dp(4), 0, dp(10))
        })
        form.addView(label("自定义入口（3-64 位字母/数字/下划线/连字符）"))

        val eEntry = input(cur)
        val customRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        customRow.addView(eEntry, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        customRow.addView(makeBtn("设置") {
            applyEntry(eEntry.text.toString().trim().trim('/'))
        })
        form.addView(customRow)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        actions.addView(makeBtn("随机") { applyEntry(randomEntry()) }, btnParam())
        actions.addView(makeBtn("关闭") { applyEntry("") }, btnParam())
        form.addView(actions)

        sv.addView(form)
        AlertDialog.Builder(this)
            .setTitle("🔒 安全入口")
            .setView(sv)
            .setPositiveButton("完成", null)
            .create()
            .apply {
                setCanceledOnTouchOutside(true)
                show()
            }
    }

    private fun applyEntry(entryVal: String) {
        if (entryVal.isNotEmpty() && !entryVal.matches(Regex("[A-Za-z0-9_-]{3,64}"))) {
            toast("安全入口需为 3–64 位字母/数字/下划线/连字符")
            return
        }
        prefs.edit().putString("entry", entryVal).apply()
        refreshStatus()
        Thread({
            val d = dataDir()
            val cmd = "mkdir -p $d && " +
                "printf '%s' ${shellQuote(entryVal)} > $d/.entry && " +
                "chmod 600 $d/.entry"
            val r = runCmd(cmd)
            if (r.code != 0) {
                setStatus("❌ 安全入口更新失败: ${firstLine(r.out)}")
                return@Thread
            }
            if (!useRoot()) {
                appServer?.stop()
                appServer = AppHttpServer(this@WebToolkitActivity, port, File(dataDir()), bindAll)
                if (appServer?.start() != true) { setStatus("❌ 无法监听 $port 端口"); return@Thread }
            }
            if (!waitForPort(8000)) {
                setStatus("❌ 服务未监听 $port 端口")
                return@Thread
            }
            refreshStatus()
            toast(if (entryVal.isEmpty()) "✅ 安全入口已关闭" else "✅ 安全入口已设为 /$entryVal")
        }, "sms-entry").start()
    }

    private fun getLanIp(): String {
        try {
            val nis = java.net.NetworkInterface.getNetworkInterfaces()
            while (nis.hasMoreElements()) {
                val ni = nis.nextElement()
                if (ni.isLoopback || !ni.isUp) continue
                val name = ni.name.lowercase()
                if (listOf("docker", "br-", "veth", "virbr", "tun", "tap", "tailscale", "wg", "zt", "ppp")
                        .any { name.startsWith(it) }) continue
                val addrs = ni.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is java.net.Inet4Address && !a.isLoopbackAddress && !a.isLinkLocalAddress) {
                        val ip = a.hostAddress ?: continue
                        if (!ip.startsWith("169.254.") &&
                            !Regex("^100\\.(6[4-9]|[7-9]\\d|1[01]\\d|12[0-7])\\..*").matches(ip)) return ip
                    }
                }
            }
        } catch (_: Exception) {}
        return ""
    }

    private fun stopCurrentService() {
        if (useRoot()) {
            val payload = File(filesDir, "payload").absolutePath
            runCmd("sh ${shellQuote("$payload/bin/stop.sh")} >/dev/null 2>&1")
        } else {
            appServer?.stop()
            appServer = null
        }
    }

    /* ==================== 服务操作 ==================== */

    private fun startService() {
        Thread({
            if (isPortOpen()) {
                toast("服务已在运行")
                refreshStatus()
                return@Thread
            }
            if (!rootOk) {
                val r = execRoot("id -u")
                rootOk = (r.code == 0 && r.out.trim() == "0")
                if (!rootOk) {
                    // 免 root 测试模式：继续以 AppHttpServer 启动服务
                    toast("将以普通应用权限启动测试服务")
                }
            }
            setStatus("⏳ 启动服务…")
            if (deployAndStart()) {
                refreshStatus()
                toast("服务已启动")
            }
        }, "sms-start").start()
    }

    private fun stopService() {
        setStatus("⏳ 停止服务…")
        if (useRoot()) {
            val payload = File(filesDir, "payload").absolutePath
            runAsync("sh ${shellQuote("$payload/bin/stop.sh")}", "⏹ 服务已停止") { refreshStatus() }
        } else {
            appServer?.stop(); appServer = null
            setStatus("⏹ 服务已停止")
            refreshStatus()
        }
    }

    private fun showLog() {
        if (!useRoot()) {
            toast("免 root 测试模式无 shell 日志；状态见上方显示")
            return
        }
        runAsync("tail -n 60 ${dataDir()}/server.log 2>/dev/null || echo '(暂无日志)'", null) {
            val log = lastResult
            ui.post {
                val sv = ScrollView(this)
                sv.addView(TextView(this).apply {
                    text = log
                    textSize = 11f
                    setTextColor(getProperTextColor())
                    setPadding(dp(12), dp(12), dp(12), dp(12))
                })
                AlertDialog.Builder(this)
                    .setTitle("守护进程日志")
                    .setView(sv)
                    .setPositiveButton("关闭", null)
                    .show()
            }
        }
    }

    @Volatile
    private var lastResult = ""

    private fun runAsync(cmd: String, okMsg: String?, done: (() -> Unit)?) {
        Thread({
            val r = runCmd(cmd)
            lastResult = r.out
            if (okMsg != null) setStatus(if (r.code == 0) okMsg else "❌ 执行失败: ${firstLine(r.out)}")
            done?.invoke()
        }, "sms-cmd").start()
    }

    /* ==================== root 执行与端口探测 ==================== */

    private class RootResult(val code: Int, val out: String)

    private fun execRoot(command: String) = execShell(command, true)
    private fun execApp(command: String) = execShell(command, false)
    private fun useRoot(): Boolean = when (preferMode) {
        "root" -> rootOk
        "app" -> false
        else -> rootOk
    }

    private fun runCmd(command: String) = execShell(command, useRoot())

    private fun dataDir(): String =
        if (useRoot()) DATA_DIR else "${filesDir.absolutePath}/sms-webtoolkit-data"

    private fun execShell(command: String, asRoot: Boolean): RootResult {
        var p: Process? = null
        return try {
            val pb = if (asRoot) ProcessBuilder("su", "-c", command)
                     else ProcessBuilder("sh", "-c", command)
            pb.environment()["SMS_WEBTOOLKIT_DATA_DIR"] = dataDir()
            pb.redirectErrorStream(true)
            val process = pb.start()
            p = process
            val sb = StringBuilder()
            BufferedReader(InputStreamReader(process.inputStream, "UTF-8")).useLines { lines ->
                lines.forEach { line ->
                    if (sb.isNotEmpty()) sb.append('\n')
                    sb.append(line)
                }
            }
            RootResult(process.waitFor(), sb.toString())
        } catch (e: Exception) {
            RootResult(-1, e.message ?: "执行异常")
        } finally {
            p?.destroy()
        }
    }

    private fun isPortOpen() = checkPort(300)

    private fun waitForPort(timeoutMs: Int): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (checkPort(250)) return true
            try { Thread.sleep(150) } catch (_: InterruptedException) { break }
        }
        return false
    }

    private fun checkPort(connectTimeoutMs: Int): Boolean {
        val s = Socket()
        return try {
            s.connect(InetSocketAddress("127.0.0.1", port), connectTimeoutMs)
            true
        } catch (_: Exception) {
            false
        } finally {
            try { s.close() } catch (_: Exception) {}
        }
    }

    companion object {
        private const val DATA_DIR = "/data/adb/sms-webtoolkit"
        private const val START_SH = "$DATA_DIR/bin/start.sh"
        private const val STOP_SH = "$DATA_DIR/bin/stop.sh"
        private const val LOG_FILE = "$DATA_DIR/server.log"
        private const val CONFIG_FILE = "$DATA_DIR/config.conf"
        private const val ENTRY_FILE = "$DATA_DIR/.entry"
        private const val AUTH_FILE = "$DATA_DIR/auth.conf"
        private const val AUTOSTART_SH = "/data/adb/service.d/sms-webtoolkit.sh"

        private fun shellQuote(s: String) = "'" + s.replace("'", "'\\''") + "'"

        private fun firstLine(s: String): String {
            val i = s.indexOf('\n')
            return (if (i < 0) s else s.substring(0, i)).trim()
        }
    }
}
