package com.often591.adbhost

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 通过 USB 主机模式讲 ADB 协议的最小实现：连接、授权、执行服务（shell / 安装 APK）。 */
class AdbConnection(
    private val conn: UsbDeviceConnection,
    private val usbIf: UsbInterface,
    private val inEp: UsbEndpoint,
    private val outEp: UsbEndpoint,
    private val key: AdbKey,
    private val log: (String) -> Unit
) : AdbSession {
    override val label = "USB"

    class Packet(val cmd: Int, val arg0: Int, val arg1: Int, val data: ByteArray)

    private var nextLocalId = 1
    private var chunkSize = 4096

    companion object {
        const val A_CNXN = 0x4e584e43
        const val A_AUTH = 0x48545541
        const val A_OPEN = 0x4e45504f
        const val A_OKAY = 0x59414b4f
        const val A_CLSE = 0x45534c43
        const val A_WRTE = 0x45545257

        private const val VERSION = 0x01000001
        private const val MAX_PAYLOAD = 256 * 1024
        private const val USB_CHUNK = 16384
    }

    // ---------- 底层收发 ----------

    private fun send(cmd: Int, arg0: Int, arg1: Int, data: ByteArray = ByteArray(0)) {
        var crc = 0
        for (b in data) crc += (b.toInt() and 0xff)
        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(cmd).putInt(arg0).putInt(arg1)
            .putInt(data.size).putInt(crc).putInt(cmd xor -1)
            .array()
        writeUsb(header)
        if (data.isNotEmpty()) writeUsb(data)
    }

    private fun writeUsb(buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = minOf(USB_CHUNK, buf.size - off)
            val r = conn.bulkTransfer(outEp, buf, off, n, 10000)
            if (r < 0) throw IOException("USB 写入失败")
            off += r
        }
    }

    /** 读满 len 字节；开头就超时返回 null，中途超时抛异常。 */
    private fun readExact(len: Int, timeoutMs: Int): ByteArray? {
        val buf = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = minOf(USB_CHUNK, len - off)
            val r = conn.bulkTransfer(inEp, buf, off, n, timeoutMs)
            if (r < 0) {
                if (off == 0) return null
                throw IOException("USB 读取中断")
            }
            off += r
        }
        return buf
    }

    private fun readPacket(timeoutMs: Int): Packet? {
        val h = readExact(24, timeoutMs) ?: return null
        val bb = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = bb.int
        val a0 = bb.int
        val a1 = bb.int
        val len = bb.int
        val data = if (len > 0) {
            readExact(len, 10000) ?: throw IOException("读取数据超时")
        } else ByteArray(0)
        return Packet(cmd, a0, a1, data)
    }

    // ---------- 连接与授权 ----------

    /** 握手；需要时会请对方手机弹出「允许 USB 调试」。成功返回设备标识。 */
    fun connect(): String {
        if (!conn.claimInterface(usbIf, true)) throw IOException("无法占用 USB 接口")
        send(A_CNXN, VERSION, MAX_PAYLOAD, "host::\u0000".toByteArray())

        var sentSignature = false
        var sentKey = false
        val deadline = System.currentTimeMillis() + 90_000
        while (System.currentTimeMillis() < deadline) {
            val p = readPacket(3000) ?: continue
            when (p.cmd) {
                A_CNXN -> {
                    chunkSize = p.arg1.coerceIn(4096, 65536)
                    return String(p.data).trimEnd('\u0000')
                }
                A_AUTH -> if (p.arg0 == 1) {
                    if (!sentSignature) {
                        send(A_AUTH, 2, 0, key.sign(p.data))
                        sentSignature = true
                    } else if (!sentKey) {
                        send(A_AUTH, 3, 0, key.publicKeyBytes())
                        sentKey = true
                        log("请看对方手机：点「允许 USB 调试」（建议勾选始终允许）")
                    }
                }
            }
        }
        throw IOException("连接超时：对方没有允许调试，或没有开启 USB 调试")
    }

    // ---------- 服务调用 ----------

    /**
     * 打开一个服务（例如 "shell:ls" 或 "exec:cmd package install -S 1234"），
     * 可选把 input 的内容写进去，最后返回设备输出的文字。
     */
    fun exec(
        service: String,
        input: InputStream? = null,
        onProgress: ((Long) -> Unit)? = null
    ): String {
        val localId = nextLocalId++
        send(A_OPEN, localId, 0, (service + "\u0000").toByteArray())

        val out = ByteArrayOutputStream()
        var remoteId = 0

        // 等设备同意打开
        var opened = false
        var deadline = System.currentTimeMillis() + 15_000
        while (!opened) {
            val p = readPacket(2000)
            if (p == null) {
                if (System.currentTimeMillis() > deadline) throw IOException("打开服务超时")
                continue
            }
            when (p.cmd) {
                A_OKAY -> {
                    remoteId = p.arg0
                    opened = true
                }
                A_CLSE -> throw IOException("设备拒绝了这个服务")
                A_WRTE -> {
                    out.write(p.data)
                    send(A_OKAY, localId, p.arg0)
                }
            }
        }

        var closed = false

        // 写入数据（例如 APK）
        if (input != null) {
            val buf = ByteArray(chunkSize)
            var total = 0L
            while (!closed) {
                val n = input.read(buf)
                if (n <= 0) break
                send(A_WRTE, localId, remoteId, buf.copyOf(n))
                total += n
                var gotOkay = false
                while (!gotOkay && !closed) {
                    val p = readPacket(30_000) ?: throw IOException("等待设备确认超时")
                    when (p.cmd) {
                        A_OKAY -> gotOkay = true
                        A_WRTE -> {
                            out.write(p.data)
                            send(A_OKAY, localId, remoteId)
                        }
                        A_CLSE -> {
                            closed = true
                            send(A_CLSE, localId, remoteId)
                        }
                    }
                }
                onProgress?.invoke(total)
            }
        }

        // 等设备输出完并关闭
        deadline = System.currentTimeMillis() + 120_000
        while (!closed) {
            val p = readPacket(2000)
            if (p == null) {
                if (System.currentTimeMillis() > deadline) throw IOException("等待结果超时")
                continue
            }
            when (p.cmd) {
                A_WRTE -> {
                    out.write(p.data)
                    send(A_OKAY, localId, remoteId)
                }
                A_CLSE -> {
                    closed = true
                    send(A_CLSE, localId, remoteId)
                }
            }
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    override fun shell(command: String): String = exec("shell:$command")

    /** 让对方手机的 adbd 改听网络端口（之后对方可连 localhost 自己控制自己，重启失效）。 */
    fun tcpip(port: Int): String = exec("tcpip:$port")

    override fun installApk(input: InputStream, size: Long, onProgress: (Long) -> Unit): String =
        exec("exec:cmd package install -S $size", input, onProgress)

    override fun close() {
        try {
            conn.releaseInterface(usbIf)
        } catch (_: Exception) {
        }
        conn.close()
    }
}
