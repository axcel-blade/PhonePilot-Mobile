package app.phonepilot.net

import android.annotation.SuppressLint
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.Date
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/** SHA-256 of a certificate, base64url without padding. The PC computes the same value. */
fun fingerprint(certificate: X509Certificate): String = Base64.getUrlEncoder().withoutPadding()
    .encodeToString(MessageDigest.getInstance("SHA-256").digest(certificate.encoded))

/** The short ID of a phone, the same one that the PC shows. */
fun phoneId(fingerprint: String): String =
    "phone-" + Base64.getUrlDecoder().decode(fingerprint).take(8).joinToString("") { "%02x".format(it) }

/** This phone's identity. The private key is created in Android Keystore and can never leave it. */
object PhoneIdentity {
    private const val STORE = "AndroidKeyStore"
    private const val ALIAS = "phonepilot-phone"
    private val keyStore: KeyStore by lazy { KeyStore.getInstance(STORE).apply { load(null) } }

    @get:Synchronized
    private val entry: KeyStore.PrivateKeyEntry
        get() {
            if (!keyStore.containsAlias(ALIAS)) create()
            return keyStore.getEntry(ALIAS, null) as KeyStore.PrivateKeyEntry
        }

    val id: String get() = phoneId(fingerprint(entry.certificate as X509Certificate))

    private fun create() {
        val day = 24L * 60 * 60 * 1000
        val now = System.currentTimeMillis()
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            // TLS hashes the data itself, so it also needs "none".
            .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
            .setCertificateSerialNumber(BigInteger.valueOf(now))
            .setCertificateNotBefore(Date(now - day))
            .setCertificateNotAfter(Date(now + 30 * 365 * day))
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, STORE).apply { initialize(spec) }.generateKeyPair()
    }

    /** Called after unpairing, so the next PC sees a brand new identity. */
    @Synchronized
    fun reset() = keyStore.deleteEntry(ALIAS)

    fun keyManager(): X509ExtendedKeyManager = entry.let { entry ->
        object : X509ExtendedKeyManager() {
            override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) =
                ALIAS
            override fun chooseEngineClientAlias(
                types: Array<out String>?,
                issuers: Array<out Principal>?,
                engine: SSLEngine?,
            ) = ALIAS
            override fun getClientAliases(type: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
            override fun getCertificateChain(alias: String?) = arrayOf(entry.certificate as X509Certificate)
            override fun getPrivateKey(alias: String?): PrivateKey = entry.privateKey
            override fun getServerAliases(type: String?, issuers: Array<out Principal>?): Array<String>? = null
            override fun chooseServerAlias(type: String?, issuers: Array<out Principal>?, socket: Socket?): String? =
                null
        }
    }
}

/** Trusts exactly one certificate: the one whose fingerprint was in the QR code. */
@SuppressLint("CustomX509TrustManager")
class PinnedTrust(private val pin: String) : X509TrustManager {
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val actual = chain?.firstOrNull()?.let(::fingerprint)
        if (actual == null || !MessageDigest.isEqual(actual.toByteArray(), pin.toByteArray())) {
            throw CertificateException("This is not the PC that was paired.")
        }
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
        throw CertificateException("Not used.")

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    private fun context(keys: KeyManager): SSLContext =
        SSLContext.getInstance("TLSv1.3").apply { init(arrayOf(keys), arrayOf(this@PinnedTrust), null) }

    fun socketFactory(): SSLSocketFactory = context(PhoneIdentity.keyManager()).socketFactory

    /** For connections that are not network sockets. */
    fun engine(keys: KeyManager): SSLEngine = context(keys).createSSLEngine().apply {
        useClientMode = true
        enabledProtocols = arrayOf("TLSv1.3")
    }
}
