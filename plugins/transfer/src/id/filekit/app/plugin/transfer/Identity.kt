package id.filekit.app.plugin.transfer

import java.io.ByteArrayInputStream
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/**
 * A key pair and a self-signed certificate for one session; both live in memory only. The other
 * device knows the certificate by its fingerprint, so names and dates in it mean nothing.
 */
class Identity {
    private val key: PrivateKey
    val certificate: X509Certificate

    init {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1"), SecureRandom()) }.generateKeyPair()
        key = pair.private
        val der = selfSigned(pair.public.encoded) { body ->
            Signature.getInstance("SHA256withECDSA").run { initSign(key); update(body); sign() }
        }
        certificate = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate
    }

    val fingerprint: ByteArray get() = fingerprint(certificate)

    fun context(): SSLContext = SSLContext.getInstance("TLS").apply { init(arrayOf(Keys()), arrayOf(NoClients), SecureRandom()) }

    private inner class Keys : X509ExtendedKeyManager() {
        private fun alias(type: String?) = if (type != null && type.startsWith("EC")) "filekit" else null
        override fun chooseServerAlias(type: String?, issuers: Array<out Principal>?, socket: Socket?) = alias(type)
        override fun chooseEngineServerAlias(type: String?, issuers: Array<out Principal>?, engine: SSLEngine?) = alias(type)
        override fun getServerAliases(type: String?, issuers: Array<out Principal>?) = alias(type)?.let { arrayOf(it) }
        override fun getCertificateChain(alias: String?) = arrayOf(certificate)
        override fun getPrivateKey(alias: String?) = key
        override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? = null
        override fun getClientAliases(type: String?, issuers: Array<out Principal>?): Array<String>? = null
    }

    /** The guest shows no certificate: it proves itself with the secret of the code. */
    private object NoClients : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, type: String?) = throw CertificateException("not asked for")
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, type: String?) = throw CertificateException("not a client")
        override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
    }

    /** Trusts exactly the certificate whose fingerprint is in the code. */
    private class Pinned(private val fingerprint: ByteArray) : X509TrustManager {
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, type: String?) {
            val shown = chain?.firstOrNull() ?: throw CertificateException("no certificate")
            if (!java.security.MessageDigest.isEqual(fingerprint(shown), fingerprint)) throw CertificateException(WRONG_DEVICE)
        }
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, type: String?) = throw CertificateException("not a server")
        override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
    }

    companion object {
        const val WRONG_DEVICE = "not the device that made the code"

        fun fingerprint(certificate: X509Certificate) = Code.sha256(certificate.encoded).copyOf(Code.FINGERPRINT)

        /** For the device that read the code. */
        fun guestContext(fingerprint: ByteArray): SSLContext =
            SSLContext.getInstance("TLS").apply { init(null, arrayOf(Pinned(fingerprint)), SecureRandom()) }

        /** Only TLS 1.3, or 1.2 with a fresh key exchange: Android 9 and older have no 1.3. */
        fun strict(socket: SSLSocket) {
            val only = System.getProperty("filekit.tls") // a check of 1.2 where both know 1.3
            socket.enabledProtocols = socket.supportedProtocols
                .filter { (it == "TLSv1.3" || it == "TLSv1.2") && (only == null || it == only) }.toTypedArray()
            socket.enabledCipherSuites = socket.supportedCipherSuites.filter {
                it == "TLS_AES_128_GCM_SHA256" || it == "TLS_AES_256_GCM_SHA384" || it == "TLS_CHACHA20_POLY1305_SHA256" ||
                    it.startsWith("TLS_ECDHE_ECDSA_WITH_") && ("_GCM_" in it || "CHACHA20" in it)
            }.toTypedArray()
        }

        // --- The certificate as DER. Android has no public API that makes one without the key store. ---

        private fun der(tag: Int, vararg parts: ByteArray): ByteArray {
            val body = parts.fold(ByteArray(0)) { all, part -> all + part }
            val length = when {
                body.size < 0x80 -> byteArrayOf(body.size.toByte())
                body.size < 0x100 -> byteArrayOf(0x81.toByte(), body.size.toByte())
                else -> byteArrayOf(0x82.toByte(), (body.size shr 8).toByte(), body.size.toByte())
            }
            return byteArrayOf(tag.toByte()) + length + body
        }

        private fun sequence(vararg parts: ByteArray) = der(0x30, *parts)
        private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

        private fun selfSigned(publicKey: ByteArray, sign: (ByteArray) -> ByteArray): ByteArray {
            val algorithm = sequence(der(0x06, bytes(0x2a, 0x86, 0x48, 0xce, 0x3d, 0x04, 0x03, 0x02))) // ecdsa-with-SHA256
            val name = sequence(der(0x31, sequence(der(0x06, bytes(0x55, 0x04, 0x03)), der(0x0c, "FileKit".toByteArray()))))
            val dates = sequence(der(0x17, "200101000000Z".toByteArray()), der(0x17, "491231235959Z".toByteArray()))
            val otherName = sequence(der(0x06, bytes(0x55, 0x1d, 0x11)), der(0x04, sequence(der(0x82, "filekit".toByteArray()))))
            val serial = ByteArray(8).also { SecureRandom().nextBytes(it); it[0] = ((it[0].toInt() and 0x3f) or 0x40).toByte() }
            val body = sequence(
                der(0xa0, der(0x02, bytes(2))), // version 3
                der(0x02, serial), algorithm, name, dates, name, publicKey,
                der(0xa3, sequence(otherName)),
            )
            return sequence(body, algorithm, der(0x03, bytes(0), sign(body)))
        }
    }
}
