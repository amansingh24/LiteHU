package dev.litehu.aa

import android.content.Context
import android.util.Base64
import dev.litehu.L
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec

/**
 * Loads the head unit TLS certificate and private key.
 * Order: files imported in the app (filesDir) first, then assets bundled at build time.
 * Nothing is embedded in the source code.
 */
object CertStore {
    class Identity(val cert: X509Certificate, val key: PrivateKey, val source: String)

    private const val CERT_FILE = "headunit.crt"
    private const val KEY_FILE = "headunit.key"

    fun load(ctx: Context): Identity? {
        val dir = ctx.filesDir
        val fCert = File(dir, CERT_FILE)
        val fKey = File(dir, KEY_FILE)
        if (fCert.exists() && fKey.exists()) {
            runCatching { return build(fCert.readText(), fKey.readText(), "imported") }
                .onFailure { L.e("Imported certificate/key invalid", it) }
        }
        val fromAssets = runCatching {
            val c = ctx.assets.open("aa/$CERT_FILE").bufferedReader().readText()
            val k = ctx.assets.open("aa/$KEY_FILE").bufferedReader().readText()
            c to k
        }.getOrNull()
        if (fromAssets != null) {
            runCatching { return build(fromAssets.first, fromAssets.second, "bundled") }
                .onFailure { L.e("Bundled certificate/key invalid", it) }
        }
        return null
    }

    /** Import PEM text that may contain a certificate, a key, or both. Returns what was found. */
    fun import(ctx: Context, pemText: String): String {
        val found = mutableListOf<String>()
        pemBlock(pemText, "CERTIFICATE")?.let {
            File(ctx.filesDir, CERT_FILE).writeText(it); found += "certificate"
        }
        (pemBlock(pemText, "PRIVATE KEY") ?: pemBlock(pemText, "RSA PRIVATE KEY"))?.let {
            File(ctx.filesDir, KEY_FILE).writeText(it); found += "private key"
        }
        return if (found.isEmpty()) "no PEM certificate or key found" else "imported " + found.joinToString(" and ")
    }

    private fun pemBlock(text: String, type: String): String? {
        val begin = "-----BEGIN $type-----"
        val end = "-----END $type-----"
        val s = text.indexOf(begin)
        if (s < 0) return null
        val e = text.indexOf(end, s)
        if (e < 0) return null
        return text.substring(s, e + end.length) + "\n"
    }

    private fun b64(pem: String, type: String): ByteArray? {
        val block = pemBlock(pem, type) ?: return null
        val body = block.substringAfter("-----BEGIN $type-----").substringBefore("-----END $type-----")
        return Base64.decode(body.replace(Regex("\\s"), ""), Base64.DEFAULT)
    }

    private fun build(certPem: String, keyPem: String, source: String): Identity {
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certPem.toByteArray())) as X509Certificate
        val pkcs8 = b64(keyPem, "PRIVATE KEY")
            ?: b64(keyPem, "RSA PRIVATE KEY")?.let { pkcs1ToPkcs8(it) }
            ?: throw IllegalArgumentException("no private key block")
        val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8))
        return Identity(cert, key, source)
    }

    /** Wraps a PKCS#1 RSAPrivateKey in a PKCS#8 PrivateKeyInfo structure. */
    private fun pkcs1ToPkcs8(pkcs1: ByteArray): ByteArray {
        val version = byteArrayOf(0x02, 0x01, 0x00)
        val algId = byteArrayOf(
            0x30, 0x0d, 0x06, 0x09, 0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(),
            0x0d, 0x01, 0x01, 0x01, 0x05, 0x00
        )
        val octet = der(0x04, pkcs1)
        return der(0x30, version + algId + octet)
    }

    private fun der(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val n = content.size
        when {
            n < 0x80 -> out.write(n)
            n < 0x100 -> { out.write(0x81); out.write(n) }
            n < 0x10000 -> { out.write(0x82); out.write(n shr 8); out.write(n and 0xFF) }
            else -> { out.write(0x83); out.write(n shr 16); out.write((n shr 8) and 0xFF); out.write(n and 0xFF) }
        }
        out.write(content)
        return out.toByteArray()
    }
}
