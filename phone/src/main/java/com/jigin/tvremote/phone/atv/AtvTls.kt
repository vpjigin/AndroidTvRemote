package com.jigin.tvremote.phone.atv

import android.content.Context
import android.net.Network
import android.util.Log
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.util.Calendar
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

object AtvTls {
    private const val TAG = "AtvRemote"
    const val ALIAS = "atvremote_client"
    private const val P12_FILE = "atv_client.p12"
    private const val P12_PASSWORD = "atvremote"
    private const val OLD_KEYSTORE_ALIAS = "atvremote_client"

    const val PAIR_PORT = 6467
    const val REMOTE_PORT = 6466

    private val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    })

    @Volatile private var cachedStore: KeyStore? = null

    fun migrateLegacy(context: Context) {
        AtvPrefs.migrateClientCertChanged(context) {
            deleteAndroidKeyStoreAlias()
        }
    }

    fun ensureClientKey(context: Context): KeyStore {
        cachedStore?.let { return it }
        migrateLegacy(context)
        val app = context.applicationContext
        val file = File(app.filesDir, P12_FILE)
        val password = P12_PASSWORD.toCharArray()
        val store = KeyStore.getInstance("PKCS12")
        if (file.exists()) {
            FileInputStream(file).use { store.load(it, password) }
            val cert = store.getCertificate(ALIAS) as X509Certificate
            Log.i(TAG, "client cert loaded, sha256 fingerprint=${sha256Fingerprint(cert)}")
        } else {
            val keyPair = generateSoftwareRsa()
            val cert = selfSignedCert(keyPair)
            store.load(null, null)
            store.setKeyEntry(ALIAS, keyPair.private, password, arrayOf(cert))
            FileOutputStream(file).use { store.store(it, password) }
            Log.i(TAG, "client cert created, sha256 fingerprint=${sha256Fingerprint(cert)}")
        }
        cachedStore = store
        return store
    }

    fun sslContext(context: Context): SSLContext {
        val ks = ensureClientKey(context)
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, P12_PASSWORD.toCharArray())
        return SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, trustAll, SecureRandom())
        }
    }

    fun connect(context: Context, network: Network, host: String, port: Int): SSLSocket {
        val ctx = sslContext(context)
        val plain = Socket()
        network.bindSocket(plain)
        plain.connect(InetSocketAddress(host, port), 8_000)
        plain.tcpNoDelay = true
        val ssl = ctx.socketFactory.createSocket(plain, host, port, true) as SSLSocket
        ssl.soTimeout = 15_000
        val wanted = arrayOf("TLSv1.2", "TLSv1.3")
        ssl.enabledProtocols = wanted.filter { it in ssl.supportedProtocols }.toTypedArray()
        // No hostname verification for self-signed TV certs.
        ssl.startHandshake()
        val session = ssl.session
        Log.i(TAG, "TLS handshake ok protocol=${session.protocol} cipher=${session.cipherSuite}")
        return ssl
    }

    fun clientCertificate(context: Context): X509Certificate {
        val ks = ensureClientKey(context)
        return ks.getCertificate(ALIAS) as X509Certificate
    }

    fun stripLeadingZero(bytes: ByteArray): ByteArray {
        if (bytes.isNotEmpty() && bytes[0] == 0.toByte()) {
            return bytes.copyOfRange(1, bytes.size)
        }
        return bytes
    }

    fun rsaParts(cert: X509Certificate): Pair<ByteArray, ByteArray> {
        val pub = cert.publicKey as RSAPublicKey
        return stripLeadingZero(pub.modulus.toByteArray()) to
            stripLeadingZero(pub.publicExponent.toByteArray())
    }

    fun hexToBytes(hex: String): ByteArray {
        val s = hex.trim()
        require(s.length % 2 == 0) { "hex length" }
        return ByteArray(s.length / 2) { i ->
            s.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun generateSoftwareRsa(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("RSA") // default provider, not AndroidKeyStore
        kpg.initialize(2048, SecureRandom())
        return kpg.generateKeyPair()
    }

    private fun selfSignedCert(keyPair: KeyPair): X509Certificate {
        val serial = BigInteger(64, SecureRandom()).abs().let {
            if (it == BigInteger.ZERO) BigInteger.ONE else it
        }
        val notBefore = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
        val notAfter = Calendar.getInstance().apply { add(Calendar.YEAR, 10) }
        val algId = Der.sha256WithRsaEncryption()
        val spki = keyPair.public.encoded // SubjectPublicKeyInfo DER
        val tbs = Der.sequence(
            Der.contextExplicit(0, Der.integer(2L)), // version v3
            Der.integer(serial),
            algId,
            Der.nameCn("atvremote"),
            Der.sequence(Der.time(notBefore), Der.time(notAfter)),
            Der.nameCn("atvremote"),
            spki
        )
        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(keyPair.private)
        signer.update(tbs)
        val signature = signer.sign()
        val certDer = Der.sequence(
            tbs,
            algId,
            Der.bitString(0, signature)
        )
        val cf = CertificateFactory.getInstance("X.509")
        return cf.generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
    }

    private fun sha256Fingerprint(cert: X509Certificate): String {
        val dig = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
        return dig.joinToString("") { "%02x".format(it) }
    }

    private fun deleteAndroidKeyStoreAlias() {
        try {
            val aks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (aks.containsAlias(OLD_KEYSTORE_ALIAS)) {
                aks.deleteEntry(OLD_KEYSTORE_ALIAS)
                Log.i(TAG, "deleted old AndroidKeyStore alias $OLD_KEYSTORE_ALIAS")
            }
        } catch (e: Exception) {
            Log.w(TAG, "could not delete AndroidKeyStore alias: ${e.message}")
        }
    }
}
