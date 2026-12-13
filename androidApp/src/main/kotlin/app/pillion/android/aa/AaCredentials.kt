package app.pillion.android.aa

import android.content.Context
import android.util.Base64
import app.pillion.core.Logger
import org.conscrypt.Conscrypt
import java.net.Socket
import java.security.KeyFactory
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/**
 * The head-unit TLS identity Android Auto checks during the handshake.
 *
 * It is NOT shipped with Pillion: Android Auto only accepts a Google-signed head-unit certificate, and
 * none can be licensed. The PEM cert and PKCS#8 key are read from `assets/aa/aa_cert` and
 * `assets/aa/aa_privkey`, which are kept out of git. Without them Android Auto mode reports itself
 * unavailable.
 */
class AaCredentials private constructor(val certificate: X509Certificate, val privateKey: PrivateKey) {

    /** A TLS client context that presents our cert and accepts the phone's (it's on loopback). */
    fun sslContext(): SSLContext {
        val ctx = runCatching { SSLContext.getInstance("TLS", Conscrypt.newProvider()) }
            .getOrElse {
                Logger.d("aa: Conscrypt unavailable (${it.message}) — using platform TLS")
                SSLContext.getInstance("TLS")
            }
        ctx.init(arrayOf(SingleKeyManager(certificate, privateKey)), arrayOf(TrustAll), null)
        return ctx
    }

    private class SingleKeyManager(
        private val cert: X509Certificate,
        private val key: PrivateKey,
    ) : X509ExtendedKeyManager() {
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = ALIAS
        override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = ALIAS
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
        override fun getCertificateChain(alias: String?) = arrayOf(cert)
        override fun getPrivateKey(alias: String?) = key
    }

    private object TrustAll : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    companion object {
        private const val ALIAS = "pillion-hu"
        private const val CERT_ASSET = "aa/aa_cert"
        private const val KEY_ASSET = "aa/aa_privkey"

        @Volatile private var cached: AaCredentials? = null

        /** Whether the cert + key are present in this build (cheap; doesn't parse them). */
        fun isInstalled(context: Context): Boolean = runCatching {
            val files = context.assets.list("aa").orEmpty()
            "aa_cert" in files && "aa_privkey" in files
        }.getOrDefault(false)

        /** Load and parse the credentials, or null (logged) if they're missing or unreadable. */
        fun load(context: Context): AaCredentials? {
            cached?.let { return it }
            return try {
                val cert = context.assets.open(CERT_ASSET).use {
                    CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
                }
                val pem = context.assets.open(KEY_ASSET).bufferedReader().use { it.readText() }
                val der = Base64.decode(
                    pem.replace(Regex("-----(BEGIN|END) [A-Z ]*PRIVATE KEY-----"), "").replace(Regex("\\s"), ""),
                    Base64.DEFAULT,
                )
                val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(der))
                Logger.d("aa: head-unit cert loaded — subject=${cert.subjectX500Principal.name}, valid until ${cert.notAfter}")
                AaCredentials(cert, key).also { cached = it }
            } catch (t: Throwable) {
                Logger.e("aa: head-unit cert/key not available (assets/aa/aa_cert + aa_privkey)", t)
                null
            }
        }
    }
}
