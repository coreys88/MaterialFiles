/*
 * Files+: the certificate that identifies this device to other LocalSend devices.
 */

package me.zhanghai.android.files.localsend

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

class LocalSendIdentity private constructor(
    private val privateKey: PrivateKey,
    private val certificate: X509Certificate
) {
    val fingerprint = fingerprint(certificate)

    fun createSslContext(trustManager: X509TrustManager): SSLContext {
        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("key", privateKey, CharArray(0), arrayOf<Certificate>(certificate))
        }
        val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            .apply { init(keyStore, CharArray(0)) }
            .keyManagers
        return SSLContext.getInstance("TLS")
            .apply { init(keyManagers, arrayOf(trustManager), SecureRandom()) }
    }

    private fun save(file: File) {
        val newFile = File(file.path + ".new")
        DataOutputStream(newFile.outputStream()).use {
            for (bytes in arrayOf(privateKey.encoded, certificate.encoded)) {
                it.writeInt(bytes.size)
                it.write(bytes)
            }
        }
        if (!newFile.renameTo(file)) {
            throw IOException("Cannot save $file")
        }
    }

    companion object {
        private const val YEAR_MILLIS = 365L * 24 * 60 * 60 * 1000

        /** The file holds the private key, so it belongs in private storage without backup. */
        fun loadOrCreate(file: File): LocalSendIdentity {
            try {
                if (file.exists()) {
                    return load(file)
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
            return create().also { it.save(file) }
        }

        private fun load(file: File): LocalSendIdentity =
            DataInputStream(file.inputStream().buffered()).use {
                fun readBytes(): ByteArray {
                    val size = it.readInt()
                    if (size !in 1..65536) {
                        throw IOException("Invalid identity file")
                    }
                    return ByteArray(size).also { bytes -> it.readFully(bytes) }
                }
                val privateKey = KeyFactory.getInstance("RSA")
                    .generatePrivate(PKCS8EncodedKeySpec(readBytes()))
                val certificate = CertificateFactory.getInstance("X.509")
                    .generateCertificate(ByteArrayInputStream(readBytes())) as X509Certificate
                LocalSendIdentity(privateKey, certificate)
            }

        fun create(): LocalSendIdentity {
            val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
                .generateKeyPair()
            // The same name for everyone, so that the certificate tells nothing about the user.
            val name = X500Name("CN=LocalSend User")
            val now = System.currentTimeMillis()
            val encoded = JcaX509v3CertificateBuilder(
                name, BigInteger(64, SecureRandom()).add(BigInteger.ONE), Date(now - 86400000),
                Date(now + 10 * YEAR_MILLIS), name, keyPair.public
            ).build(JcaContentSignerBuilder("SHA256withRSA").build(keyPair.private)).encoded
            val certificate = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(encoded)) as X509Certificate
            return LocalSendIdentity(keyPair.private, certificate)
        }

        fun fingerprint(certificate: X509Certificate): String =
            MessageDigest.getInstance("SHA-256").digest(certificate.encoded).toHexString()
    }
}

internal fun ByteArray.toHexString(): String = joinToString("") { "%02X".format(it) }

/**
 * LocalSend devices have self-signed certificates, so the certificate itself is what's checked:
 * it has to be the one that the device announced. Without [expectedFingerprint] any is accepted,
 * and [actualFingerprint] tells which one it was.
 */
internal class FingerprintTrustManager(
    private val expectedFingerprint: String?
) : X509TrustManager {
    @Volatile
    var actualFingerprint: String? = null
        private set

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val fingerprint = LocalSendIdentity.fingerprint(chain[0])
        if (expectedFingerprint != null && !fingerprint.equals(expectedFingerprint, true)) {
            throw CertificateException("The device's certificate isn't the one it announced")
        }
        actualFingerprint = fingerprint
    }

    // Clients are identified by the user accepting their files, not by a certificate.
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}
