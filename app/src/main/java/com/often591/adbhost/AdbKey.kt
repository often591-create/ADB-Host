package com.often591.adbhost

import android.util.Base64
import java.io.File
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

/** ADB 用的 RSA 密钥：本机生成一次后保存，对方手机勾选「始终允许」后就不会再弹窗。 */
class AdbKey private constructor(
    private val priv: PrivateKey,
    private val pub: RSAPublicKey
) {

    /** 对设备给的 20 字节 token 签名（等同 adb 的 RSA_sign(NID_sha1)）。 */
    fun sign(token: ByteArray): ByteArray {
        val s = Signature.getInstance("NONEwithRSA")
        s.initSign(priv)
        s.update(SHA1_DIGEST_INFO_PREFIX)
        s.update(token)
        return s.sign()
    }

    /** adb 格式的公钥（mincrypt 结构 + base64 + 备注，以 \0 结尾）。 */
    fun publicKeyBytes(): ByteArray {
        val words = KEY_BITS / 32
        val n = pub.modulus
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n0inv = r32.subtract(n.mod(r32).modInverse(r32)).toInt()
        val rr = BigInteger.ONE.shiftLeft(KEY_BITS * 2).mod(n)

        val bb = ByteBuffer.allocate(4 + 4 + KEY_BITS / 8 + KEY_BITS / 8 + 4)
            .order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(words)
        bb.putInt(n0inv)
        bb.put(leBytes(n, KEY_BITS / 8))
        bb.put(leBytes(rr, KEY_BITS / 8))
        bb.putInt(pub.publicExponent.toInt())

        val b64 = Base64.encodeToString(bb.array(), Base64.NO_WRAP)
        return (b64 + " adbhost@android\u0000").toByteArray(Charsets.US_ASCII)
    }

    companion object {
        private const val KEY_BITS = 2048

        private val SHA1_DIGEST_INFO_PREFIX = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
            0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14
        )

        private fun leBytes(v: BigInteger, len: Int): ByteArray {
            val be = v.toByteArray()
            val out = ByteArray(len)
            for (i in be.indices) {
                if (i >= len) break
                out[i] = be[be.size - 1 - i]
            }
            return out
        }

        fun loadOrCreate(dir: File): AdbKey {
            val privFile = File(dir, "adbkey.priv")
            val pubFile = File(dir, "adbkey.pub")
            val kf = KeyFactory.getInstance("RSA")
            if (privFile.exists() && pubFile.exists()) {
                try {
                    val priv = kf.generatePrivate(PKCS8EncodedKeySpec(privFile.readBytes()))
                    val pub = kf.generatePublic(X509EncodedKeySpec(pubFile.readBytes())) as RSAPublicKey
                    return AdbKey(priv, pub)
                } catch (_: Exception) {
                    // 密钥损坏就重新生成
                }
            }
            val gen = KeyPairGenerator.getInstance("RSA")
            gen.initialize(KEY_BITS)
            val kp = gen.generateKeyPair()
            privFile.writeBytes(kp.private.encoded)
            pubFile.writeBytes(kp.public.encoded)
            return AdbKey(kp.private, kp.public as RSAPublicKey)
        }
    }
}
