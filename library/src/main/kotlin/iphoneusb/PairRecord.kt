package iphoneusb

import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.asn1.pkcs.RSAPublicKey
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.asn1.DERNull
import org.bouncycastle.cert.X509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.IOException
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.Date
import java.util.UUID

/**
 * What this device and one iPhone agree on when someone taps Trust.
 *
 * As in the MIT-licensed jkcoxson/idevice, one self-signed certificate serves as both root and host, and signs a
 * certificate for the phone's own key. [privateKey] is a secret: anyone holding it can talk to this phone as a
 * trusted computer, so store records encrypted.
 */
public class PairRecord internal constructor(
    internal val hostId: String,
    internal val systemBuid: String,
    internal val hostCertificatePem: ByteArray,
    internal val deviceCertificatePem: ByteArray,
    private val privateKeyDer: ByteArray,
) {
    /** The key behind the host certificate. */
    internal val privateKey: PrivateKey
        get() = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(privateKeyDer))

    /** The certificate this device shows the phone. */
    internal val hostCertificate: X509Certificate get() = certificate(hostCertificatePem)

    /** The certificate the phone must answer with. */
    internal val deviceCertificate: X509Certificate get() = certificate(deviceCertificatePem)

    /** The public half, as lockdownd's Pair request wants it. Never includes the private key. */
    internal fun forPairRequest(): Map<String, Any> = mapOf(
        "DeviceCertificate" to deviceCertificatePem,
        "HostCertificate" to hostCertificatePem,
        "HostID" to hostId,
        "RootCertificate" to hostCertificatePem,
        "SystemBUID" to systemBuid,
    )

    /** Everything, the private key included. Store it encrypted. */
    public fun serialize(): String = String(
        PlistXml.encode(forPairRequest() + ("HostPrivateKey" to privateKeyDer)),
        Charsets.UTF_8,
    )

    /** Creating and loading records. */
    public companion object {
        private const val YEARS_VALID = 10L
        private const val MS_PER_YEAR = 365L * 24 * 60 * 60 * 1000
        private const val MS_PER_DAY = 24L * 60 * 60 * 1000
        private val ROOT_NAME = X500Name("CN=android-iphone-usb")

        /** Makes a fresh identity for the phone whose key is [devicePublicKeyPem] (PKCS#1 PEM, from lockdownd). */
        internal fun create(devicePublicKeyPem: ByteArray): PairRecord {
            val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val hostKey = SubjectPublicKeyInfo.getInstance(pair.public.encoded)
            val deviceKey = SubjectPublicKeyInfo(
                AlgorithmIdentifier(PKCSObjectIdentifiers.rsaEncryption, DERNull.INSTANCE),
                RSAPublicKey.getInstance(pemBody(devicePublicKeyPem)),
            )
            return PairRecord(
                hostId = UUID.randomUUID().toString().uppercase(),
                systemBuid = UUID.randomUUID().toString().uppercase(),
                hostCertificatePem = sign(hostKey, ROOT_NAME, pair.private, isRoot = true),
                deviceCertificatePem = sign(deviceKey, X500Name("CN=Device"), pair.private, isRoot = false),
                privateKeyDer = pair.private.encoded,
            )
        }

        /** Loads what [serialize] wrote, or null when it is not usable. */
        public fun deserialize(text: String): PairRecord? {
            val values = try {
                PlistXml.decode(text.toByteArray(Charsets.UTF_8))
            } catch (_: IOException) {
                return null
            }
            return PairRecord(
                hostId = values["HostID"] as? String ?: return null,
                systemBuid = values["SystemBUID"] as? String ?: return null,
                hostCertificatePem = values["HostCertificate"] as? ByteArray ?: return null,
                deviceCertificatePem = values["DeviceCertificate"] as? ByteArray ?: return null,
                privateKeyDer = values["HostPrivateKey"] as? ByteArray ?: return null,
            )
        }

        /** A PEM certificate for [key], signed by the host key. Dated a day back in case the phone's clock is behind. */
        private fun sign(key: SubjectPublicKeyInfo, name: X500Name, signer: PrivateKey, isRoot: Boolean): ByteArray {
            val now = System.currentTimeMillis()
            val usage = if (isRoot) {
                KeyUsage.digitalSignature or KeyUsage.keyEncipherment or KeyUsage.keyCertSign
            } else {
                KeyUsage.digitalSignature or KeyUsage.keyEncipherment
            }
            val der = X509v3CertificateBuilder(
                ROOT_NAME, BigInteger.ONE, Date(now - MS_PER_DAY), Date(now + YEARS_VALID * MS_PER_YEAR), name, key,
            )
                .addExtension(Extension.basicConstraints, true, BasicConstraints(isRoot))
                .addExtension(Extension.keyUsage, true, KeyUsage(usage))
                .build(JcaContentSignerBuilder("SHA256withRSA").build(signer))
                .encoded
            val body = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der)
            return "-----BEGIN CERTIFICATE-----\n$body\n-----END CERTIFICATE-----\n".toByteArray()
        }

        /** The bytes inside a PEM block. */
        private fun pemBody(pem: ByteArray): ByteArray = try {
            val text = String(pem, Charsets.US_ASCII).lines().filterNot { it.startsWith("-----") }.joinToString("")
            Base64.getMimeDecoder().decode(text)
        } catch (error: IllegalArgumentException) {
            throw IOException("The iPhone's public key is not readable", error)
        }

        /** Parses a PEM certificate. */
        private fun certificate(pem: ByteArray): X509Certificate =
            CertificateFactory.getInstance("X.509").generateCertificate(pem.inputStream()) as X509Certificate
    }
}
