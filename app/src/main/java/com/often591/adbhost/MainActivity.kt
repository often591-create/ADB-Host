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
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView
    private lateinit var cmdInput: EditText

    private var adb: AdbConnection? = null
    @Volatile private var busy = false

    private val permAction = "com.often591.adbhost.USB_PERMISSION"
    private val pickApk = 1001

    private val permReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != permAction) return
            @Suppress("DEPRECATION")
            val dev = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            if (granted && dev != null) openDevice(dev) else log("没有拿到 USB 权限")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        val filter = IntentFilter(permAction)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(permReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(permReceiver, filter)
        }
        log("用 C 口线连接另一台手机（对方要先开启 USB 调试），再点「连接」。")
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(permReceiver)
        adb?.close()
    }

    // ---------- 界面 ----------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(32), dp(16), dp(16))
        }

        val title = TextView(this).apply {
            text = "ADB 主机"
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
        }
        root.addView(title)

        root.addView(makeButton("连接另一台手机") { connectUsb() })
        root.addView(makeButton("选择 APK 并安装到对方手机") { pickApkFile() })

        cmdInput = EditText(this).apply {
            hint = "ADB shell 指令，例如 pm list packages -3"
            setText("pm list packages -3")
            inputType = InputType.TYPE_CLASS_TEXT
        }
        root.addView(cmdInput)
        root.addView(makeButton("执行指令") { runShell() })

        scroll = ScrollView(this)
        logView = TextView(this).apply {
            textSize = 13f
            setTextIsSelectable(true)
        }
        scroll.addView(logView)
        root.addView(
            scroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )
        setContentView(root)
    }

    private fun makeButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            gravity = Gravity.CENTER
            setOnClickListener { onClick() }
        }

    private fun log(msg: String) {
        runOnUiThread {
            logView.append(msg + "\n")
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    // ---------- USB 连接 ----------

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
            openDevice(dev)
        } else {
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(
                this, 0, Intent(permAction).setPackage(packageName), flags
            )
            um.requestPermission(dev, pi)
        }
    }

    private fun openDevice(dev: UsbDevice) {
        if (busy) return
        busy = true
        Thread {
            try {
                val um = getSystemService(Context.USB_SERVICE) as UsbManager
                val found = findAdbInterface(dev) ?: throw IllegalStateException("设备没有 ADB 接口")
                val c = um.openDevice(dev) ?: throw IllegalStateException("无法打开 USB 设备")
                adb?.close()
                val key = AdbKey.loadOrCreate(filesDir)
                val connection = AdbConnection(c, found.iface, found.inEp, found.outEp, key) { log(it) }
                log("正在连接…")
                val banner = connection.connect()
                adb = connection
                log("已连接：$banner")
            } catch (e: Exception) {
                adb = null
                log("连接失败：${e.message}")
            } finally {
                busy = false
            }
        }.start()
    }

    // ---------- 指令与安装 ----------

    private fun runShell() {
        val conn = adb
        if (conn == null) {
            log("还没连接。")
            return
        }
        val cmd = cmdInput.text.toString().trim()
        if (cmd.isEmpty() || busy) return
        busy = true
        Thread {
            try {
                log("$ $cmd")
                log(conn.shell(cmd).trimEnd())
            } catch (e: Exception) {
                log("执行失败：${e.message}")
            } finally {
                busy = false
            }
        }.start()
    }

    private fun pickApkFile() {
        if (adb == null) {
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
        val conn = adb ?: return
        if (busy) return
        val size = fileSize(uri)
        if (size <= 0) {
            log("读不到文件大小，请换一个文件。")
            return
        }
        busy = true
        Thread {
            try {
                log("开始安装（${size / 1024} KB）…")
                var lastPct = -1
                val result = contentResolver.openInputStream(uri)!!.use { stream ->
                    conn.installApk(stream, size) { sent ->
                        val pct = (sent * 100 / size).toInt()
                        if (pct / 10 != lastPct / 10) {
                            lastPct = pct
                            log("已传输 $pct%")
                        }
                    }
                }.trim()
                if (result.contains("Success")) log("安装成功。") else log("安装结果：$result")
            } catch (e: Exception) {
                log("安装失败：${e.message}")
            } finally {
                busy = false
            }
        }.start()
    }
}
