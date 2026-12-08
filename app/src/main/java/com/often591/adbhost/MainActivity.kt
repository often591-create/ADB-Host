package com.often591.adbhost

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Typeface
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.conscrypt.Conscrypt
import java.security.Security

class MainActivity : Activity() {

    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView
    private lateinit var cmdInput: EditText
    private lateinit var pairPortInput: EditText
    private lateinit var pairCodeInput: EditText
    private lateinit var connectPortInput: EditText

    private var session: AdbSession? = null
    @Volatile private var busy = false

    private val permAction = "com.often591.adbhost.USB_PERMISSION"
    private val pickApk = 1001

    private val permReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != permAction) return
            @Suppress("DEPRECATION")
            val dev = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            if (granted && dev != null) openUsb(dev) else log("没有拿到 USB 权限")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            Security.insertProviderAt(Conscrypt.newProvider(), 1)
        } catch (_: Throwable) {
        }
        buildUi()
        val filter = IntentFilter(permAction)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(permReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(permReceiver, filter)
        }
        log("三种连接方式任选一种，连上后就能装 APK 或执行指令。")
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(permReceiver)
        session?.close()
    }

    // ---------- 界面 ----------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        scroll = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(32), dp(16), dp(16))
        }
        scroll.addView(root)

        root.addView(TextView(this).apply {
            text = "ADB 主机"
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
        })

        // 方式一：USB 控制另一台
        root.addView(header("① 用 C 口线控制另一台手机"))
        root.addView(note("对方开 USB 调试，本机开 OTG。"))
        root.addView(button("USB 连接另一台手机") { connectUsb() })
        root.addView(button("让对方开启网络 ADB（端口 5555）") { enableTcpip() })
        root.addView(note("按了这个之后，对方手机装上本 App，就能用方式二自己控制自己（对方重启后要再做一次）。"))

        // 方式二：本机 5555
        root.addView(header("② 本机自己连自己（端口 5555）"))
        root.addView(button("连接本机 5555") { connectLocal5555() })

        // 方式三：无线调试
        root.addView(header("③ 无线调试（Android 11 以上，不用线）"))
        root.addView(note("开发者选项 → 无线调试 → 使用配对码配对设备。建议用分屏，一边看配对码，一边填到下面。"))
        root.addView(button("打开开发者选项") { openDevOptions() })
        pairPortInput = numberField("配对端口（配对窗口里冒号后面的数字）")
        root.addView(pairPortInput)
        pairCodeInput = numberField("6 位配对码")
        root.addView(pairCodeInput)
        root.addView(button("配对（只需做一次）") { pairWireless() })
        connectPortInput = numberField("连接端口（无线调试页面里的端口，可留空自动找）")
        root.addView(connectPortInput)
        root.addView(button("连接无线调试") { connectWireless() })

        // 共用操作
        root.addView(header("连上之后"))
        root.addView(button("选择 APK 并安装") { pickApkFile() })
        cmdInput = EditText(this).apply {
            hint = "ADB shell 指令，例如 pm list packages -3"
            setText("pm list packages -3")
            inputType = InputType.TYPE_CLASS_TEXT
        }
        root.addView(cmdInput)
        root.addView(button("执行指令") { runShell() })

        root.addView(header("常用指令（点一下就执行）"))
        val presets = listOf(
            "列出已安装的第三方应用" to "pm list packages -3",
            "安卓版本" to "getprop ro.build.version.release",
            "手机型号" to "getprop ro.product.model",
            "电池状态" to "dumpsys battery",
            "屏幕分辨率" to "wm size",
            "内存使用" to "cat /proc/meminfo | head -5",
            "打开无线调试" to "settings put global adb_wifi_enabled 1",
            "重启手机" to "reboot"
        )
        for ((label, cmd) in presets) {
            root.addView(button(label) {
                cmdInput.setText(cmd)
                runShell()
            })
        }

        logView = TextView(this).apply {
            textSize = 13f
            setTextIsSelectable(true)
            minHeight = dp(240)
            setPadding(0, dp(12), 0, 0)
        }
        root.addView(logView)
        setContentView(scroll)
    }

    private fun header(t: String) = TextView(this).apply {
        text = t
        textSize = 16f
        typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(18), 0, dp(4))
    }

    private fun note(t: String) = TextView(this).apply {
        text = t
        textSize = 13f
    }

    private fun numberField(h: String) = EditText(this).apply {
        hint = h
        inputType = InputType.TYPE_CLASS_NUMBER
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun log(msg: String) {
        runOnUiThread {
            logView.append(msg + "\n")
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    /** 在背景线程做事，同一时间只做一件。 */
    private fun work(block: () -> Unit) {
        if (busy) {
            log("上一个操作还没完成，请稍等。")
            return
        }
        busy = true
        Thread {
            try {
                block()
            } catch (e: Throwable) {
                log("出错：${e.javaClass.simpleName} ${e.message ?: ""}")
            } finally {
                busy = false
            }
        }.start()
    }

    private fun setSession(s: AdbSession) {
        if (session !== s) session?.close()
        session = s
    }

    // ---------- ① USB ----------

    private class AdbIf(val iface: UsbInterface, val inEp: UsbEndpoint, val outEp: UsbEndpoint)

    private fun findAdbInterface(dev: UsbDevice): AdbIf? {
        for (i in 0 until dev.interfaceCount) {
            val itf = dev.getInterface(i)
            if (itf.interfaceClass == 0xff && itf.interfaceSubclass == 0x42 && itf.interfaceProtocol == 1) {
                var inEp: UsbEndpoint? = null
                var outEp: UsbEndpoint? = null
                for (e in 0 until itf.endpointCount) {
                    val ep = itf.getEndpoint(e)
                    if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        if (ep.direction == UsbConstants.USB_DIR_IN) inEp = ep else outEp = ep
                    }
                }
                if (inEp != null && outEp != null) return AdbIf(itf, inEp, outEp)
            }
        }
        return null
    }

    private fun connectUsb() {
        val um = getSystemService(Context.USB_SERVICE) as UsbManager
        val dev = um.deviceList.values.firstOrNull { findAdbInterface(it) != null }
        if (dev == null) {
            log("没找到可用的 ADB 设备。请确认：线能传数据、对方开了 USB 调试、本机 OTG 已开启。")
            return
        }
        if (um.hasPermission(dev)) {
            openUsb(dev)
        } else {
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(
                this, 0, Intent(permAction).setPackage(packageName), flags
            )
            um.requestPermission(dev, pi)
        }
    }

    private fun openUsb(dev: UsbDevice) = work {
        val um = getSystemService(Context.USB_SERVICE) as UsbManager
        val found = findAdbInterface(dev) ?: throw IllegalStateException("设备没有 ADB 接口")
        val c = um.openDevice(dev) ?: throw IllegalStateException("无法打开 USB 设备")
        val key = AdbKey.loadOrCreate(filesDir)
        val conn = AdbConnection(c, found.iface, found.inEp, found.outEp, key) { log(it) }
        log("正在 USB 连接…")
        val banner = conn.connect()
        setSession(conn)
        log("已连接（USB）：$banner")
    }

    private fun enableTcpip() {
        val usb = session as? AdbConnection
        if (usb == null) {
            log("请先用 USB 连接另一台手机。")
            return
        }
        work {
            log("正在让对方开启端口 5555…")
            val r = try {
                usb.tcpip(5555).trim()
            } catch (e: Exception) {
                // adbd 重启时会断线，这是正常的
                "（连线已断开，通常表示已切换成功）"
            }
            log(r)
            session = null
            log("完成。现在可以拔线，在对方手机上用方式二「连接本机 5555」。")
        }
    }

    // ---------- ② 本机 5555 ----------

    private fun connectLocal5555() = work {
        val mgr = NetAdbManager.get(this)
        log("正在连接本机 127.0.0.1:5555…（首次会弹出「允许 USB 调试」，请点允许）")
        if (!mgr.connect("127.0.0.1", 5555)) throw IllegalStateException("连接失败，端口 5555 可能没开启")
        setSession(NetAdbSession(mgr, "本机 5555"))
        log("已连接（本机 5555）")
    }

    // ---------- ③ 无线调试 ----------

    private fun openDevOptions() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        } catch (_: Exception) {
            log("打不开开发者选项，请手动进入设置。")
        }
    }

    private fun pairWireless() {
        if (Build.VERSION.SDK_INT < 30) {
            log("无线调试需要 Android 11 以上。")
            return
        }
        val port = pairPortInput.text.toString().toIntOrNull()
        val code = pairCodeInput.text.toString().trim()
        if (port == null || code.length != 6) {
            log("请填配对端口和 6 位配对码。")
            return
        }
        work {
            log("正在配对…")
            val ok = NetAdbManager.get(this).pair("127.0.0.1", port, code)
            log(if (ok) "配对成功。接着点「连接无线调试」。" else "配对失败：请确认配对窗口还开着、码没过期。")
        }
    }

    private fun connectWireless() {
        if (Build.VERSION.SDK_INT < 30) {
            log("无线调试需要 Android 11 以上。")
            return
        }
        val port = connectPortInput.text.toString().toIntOrNull()
        work {
            val mgr = NetAdbManager.get(this)
            val ok = if (port != null) {
                log("正在连接 127.0.0.1:$port…")
                mgr.connect("127.0.0.1", port)
            } else {
                log("正在自动寻找无线调试端口…")
                mgr.autoConnect(applicationContext, 10_000)
            }
            if (!ok) throw IllegalStateException("连接失败：请确认无线调试已打开，并已配对")
            setSession(NetAdbSession(mgr, "无线调试"))
            log("已连接（无线调试）")
        }
    }

    // ---------- 指令与安装 ----------

    private fun runShell() {
        val s = session
        if (s == null) {
            log("还没连接。")
            return
        }
        val cmd = cmdInput.text.toString().trim()
        if (cmd.isEmpty()) return
        work {
            log("$ $cmd")
            log(s.shell(cmd).trimEnd())
        }
    }

    private fun pickApkFile() {
        if (session == null) {
            log("还没连接。")
            return
        }
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        @Suppress("DEPRECATION")
        startActivityForResult(i, pickApk)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == pickApk && resultCode == RESULT_OK) {
            data?.data?.let { installFrom(it) }
        }
    }

    private fun fileSize(uri: Uri): Long {
        contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) return c.getLong(0)
        }
        return -1
    }

    private fun installFrom(uri: Uri) {
        val s = session ?: return
        val size = fileSize(uri)
        if (size <= 0) {
            log("读不到文件大小，请换一个文件。")
            return
        }
        work {
            log("开始安装（${size / 1024} KB，经由${s.label}）…")
            var lastStep = -1
            val result = contentResolver.openInputStream(uri)!!.use { stream ->
                s.installApk(stream, size) { sent ->
                    val pct = (sent * 100 / size).toInt()
                    if (pct / 10 != lastStep) {
                        lastStep = pct / 10
                        log("已传输 $pct%")
                    }
                }
            }.trim()
            if (result.contains("Success")) log("安装成功。") else log("安装结果：$result")
        }
    }
}
