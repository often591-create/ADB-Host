package com.often591.adbhost

import android.content.Context
import android.os.Build
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date

/** 网络 ADB（本机）：传统 TCP 5555，或 Android 11+ 的无线调试（配对 + TLS）。 */
class NetAdbManager private constructor(dir: File) : AbsAdbConnectionManager() {

    private val privateKey: PrivateKey
    private val certificate: Certificate

    init {
        setApi(Build.VERSION.SDK_INT)
        val keyFile = File(dir, "net.key")
        val certFile = File(dir, "net.crt")
        var key: PrivateKey? = null
        var cert: Certificate? = null
        if (keyFile.exists() && certFile.exists()) {
            try {
                key = KeyFactory.getInstance("RSA")
                    .generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
                cert = CertificateFactory.getInstance("X.509")
                    .generateCertificate(ByteArrayInputStream(certFile.readBytes()))
            } catch (_: Exception) {
                key = null
                cert = null
            }
        }
        if (key == null || cert == null) {
            val gen = KeyPairGenerator.getInstance("RSA")
            gen.initialize(2048)
            val kp = gen.generateKeyPair()
            val name = X500Name("CN=AdbHost")
            val now = System.currentTimeMillis()
            val builder = JcaX509v3CertificateBuilder(
                name,
                BigInteger.valueOf(now),
                Date(now - 86_400_000L),
                Date(now + 3650L * 86_400_000L),
                name,
                kp.public
            )
            val signer = JcaContentSignerBuilder("SHA256withRSA").build(kp.private)
            val der = builder.build(signer).encoded
            cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(der))
            key = kp.private
            keyFile.writeBytes(key.encoded)
            certFile.writeBytes(der)
        }
        privateKey = key!!
        certificate = cert!!
    }

    override fun getPrivateKey(): PrivateKey = privateKey
    override fun getCertificate(): Certificate = certificate
    override fun getDeviceName(): String = "AdbHost"

    companion object {
        @Volatile private var inst: NetAdbManager? = null
        fun get(ctx: Context): NetAdbManager =
            inst ?: synchronized(this) {
                inst ?: NetAdbManager(ctx.filesDir).also { inst = it }
            }
    }
}

/** 包装成和 USB 相同的操作接口。 */
class NetAdbSession(private val mgr: NetAdbManager, override val label: String) : AdbSession {

    private fun run(service: String, input: InputStream?, onProgress: ((Long) -> Unit)?): String {
        val stream = mgr.openStream(service)
        val out = ByteArrayOutputStream()
        val reader = Thread {
            try {
                stream.openInputStream().use { ins ->
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        synchronized(out) { out.write(buf, 0, n) }
                    }
                }
            } catch (_: Exception) {
            }
        }
        reader.start()
        if (input != null) {
            val os = stream.openOutputStream()
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                os.write(buf, 0, n)
                total += n
                onProgress?.invoke(total)
            }
            os.flush()
        }
        reader.join(180_000)
        try {
            stream.close()
        } catch (_: Exception) {
        }
        return synchronized(out) { String(out.toByteArray(), Charsets.UTF_8) }
    }

    override fun shell(command: String): String = run("shell:$command", null, null)

    override fun installApk(input: InputStream, size: Long, onProgress: (Long) -> Unit): String =
        run("exec:cmd package install -S $size", input, onProgress)

    override fun close() {
        try {
            mgr.disconnect()
        } catch (_: Exception) {
        }
    }
}
