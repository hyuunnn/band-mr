package com.bandmr.app.rehearsal

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.UUID
import javax.net.ssl.SSLContext
import javax.net.ssl.X509KeyManager
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal

/** QR의 인증서 지문으로 호스트를 확인한 TLS 연결에서만 초대 토큰을 보낸다. */
internal class RoomIdentity private constructor(
    private val store: KeyStore,
    private val alias: String,
    val context: SSLContext,
    val fingerprint: ByteArray,
) : AutoCloseable {
    override fun close() {
        store.deleteEntry(alias)
    }

    companion object {
        private const val ALIAS_PREFIX = "rehearsal-"

        fun create(): RoomIdentity {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            // 방은 한 번에 하나뿐이라 남은 키는 방이 열린 채 프로세스가 끝난 흔적이다.
            store.aliases().toList().filter { it.startsWith(ALIAS_PREFIX) }
                .forEach { runCatching { store.deleteEntry(it) } }
            val alias = ALIAS_PREFIX + UUID.randomUUID()
            try {
                val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, store.type)
                generator.initialize(
                    KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                        // Conscrypt signs the already-digested TLS transcript with NONEwithECDSA.
                        .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                        .setCertificateSubject(X500Principal("CN=Band MR Rehearsal"))
                        .build(),
                )
                val key = generator.generateKeyPair().private
                val certificate = store.getCertificate(alias) as X509Certificate
                val manager = RoomKeyManager(alias, key, certificate)
                val context = SSLContext.getInstance("TLS").apply { init(arrayOf(manager), null, null) }
                return RoomIdentity(store, alias, context, certificate.fingerprint())
            } catch (failure: Exception) {
                runCatching { store.deleteEntry(alias) }
                throw failure
            }
        }

        fun clientContext(fingerprint: ByteArray): SSLContext {
            val trust = object : X509TrustManager {
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
                    throw CertificateException("Room clients use invite tokens")
                }

                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                    val certificate = chain.firstOrNull() ?: throw CertificateException("Missing room certificate")
                    if (!MessageDigest.isEqual(fingerprint, certificate.fingerprint())) {
                        throw CertificateException("Room certificate does not match the invitation")
                    }
                }
            }
            return SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        }
    }
}

private fun X509Certificate.fingerprint(): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(encoded)

private class RoomKeyManager(
    private val alias: String,
    private val key: PrivateKey,
    private val certificate: X509Certificate,
) : X509KeyManager {
    override fun getClientAliases(keyType: String, issuers: Array<out Principal>?) = null

    override fun chooseClientAlias(keyType: Array<out String>, issuers: Array<out Principal>?, socket: Socket?) = null

    override fun getServerAliases(keyType: String, issuers: Array<out Principal>?): Array<String>? =
        chooseServerAlias(keyType, issuers, null)?.let { arrayOf(it) }

    override fun chooseServerAlias(keyType: String, issuers: Array<out Principal>?, socket: Socket?): String? =
        alias.takeIf { keyType.substringBefore('_') == certificate.publicKey.algorithm }

    override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
        if (alias == this.alias) arrayOf(certificate) else null

    override fun getPrivateKey(alias: String?): PrivateKey? = key.takeIf { alias == this.alias }
}
