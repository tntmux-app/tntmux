package com.tntmux.core.keyvault

import com.tntmux.ffi.ImportedKey
import com.tntmux.ffi.ImportedKeyMaterial
import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAPrivateCrtKeySpec
import java.security.spec.RSAPublicKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * A parsed key as the Keystore imports it: its JCA halves, a certificate for them, and the digests
 * it signs with.
 */
internal class KeystoreImport(
    val privateKey: PrivateKey,
    val certificate: X509Certificate,
    /** `KeyProperties` digest names. */
    val digests: List<String>,
    /**
     * The private bytes this holds itself, to zero once the import is done: an Ed25519 key's
     * PKCS#8.
     */
    val secret: ByteArray? = null,
)

/** Ed25519's OID (RFC 8410), the algorithm Android 17's Keystore imports an Ed25519 key by. */
const val ED25519_OID = "1.3.101.112"

/**
 * An Ed25519 private key as Android 17's Keystore imports it: [ED25519_OID], and RFC 8410's PKCS#8
 * without the public key, which is all KeyMint reads.
 */
private class Ed25519Pkcs8(private val pkcs8: ByteArray) : PrivateKey {
    override fun getAlgorithm(): String = ED25519_OID

    override fun getFormat(): String = "PKCS#8"

    override fun getEncoded(): ByteArray = pkcs8.copyOf()
}

/**
 * [key] as the Keystore imports it. An Ed25519 key's is for Android 17's
 * ([KeystoreOps.importsEd25519]), whose JCA signs it.
 */
internal fun keystoreImport(key: ImportedKey): KeystoreImport =
    when (val material = key.material) {
        is ImportedKeyMaterial.Rsa -> {
            val n = BigInteger(1, material.modulus)
            val e = BigInteger(1, material.publicExponent)
            val d = BigInteger(1, material.privateExponent)
            val p = BigInteger(1, material.primeP)
            val q = BigInteger(1, material.primeQ)
            val factory = KeyFactory.getInstance("RSA")
            val private =
                factory.generatePrivate(
                    RSAPrivateCrtKeySpec(
                        n,
                        e,
                        d,
                        p,
                        q,
                        d.mod(p - BigInteger.ONE),
                        d.mod(q - BigInteger.ONE),
                        BigInteger(1, material.crtCoefficient),
                    ),
                )
            val public = factory.generatePublic(RSAPublicKeySpec(n, e))
            KeystoreImport(
                private,
                selfSignedCertificate(private, public, "SHA256withRSA"),
                listOf("SHA-256", "SHA-512"),
            )
        }
        is ImportedKeyMaterial.Ecdsa -> {
            val parameters =
                AlgorithmParameters.getInstance("EC")
                    .apply { init(ECGenParameterSpec(material.curve)) }
                    .getParameterSpec(ECParameterSpec::class.java)
            val factory = KeyFactory.getInstance("EC")
            val private =
                factory.generatePrivate(
                    ECPrivateKeySpec(BigInteger(1, material.scalar), parameters),
                )
            val public = factory.generatePublic(ECPublicKeySpec(ecPoint(key.publicKey), parameters))
            val digest =
                when (material.curve) {
                    "secp256r1" -> "SHA-256"
                    "secp384r1" -> "SHA-384"
                    else -> "SHA-512"
                }
            KeystoreImport(
                private,
                selfSignedCertificate(private, public, "SHA256withECDSA"),
                listOf(digest),
            )
        }
        is ImportedKeyMaterial.Ed25519 -> {
            val pkcs8 = ED25519_PKCS8_PREFIX + material.seed
            try {
                val factory = KeyFactory.getInstance("Ed25519")
                val signer = factory.generatePrivate(PKCS8EncodedKeySpec(pkcs8))
                val public =
                    factory.generatePublic(
                        X509EncodedKeySpec(ED25519_SPKI_PREFIX + ed25519PublicKey(key.publicKey)),
                    )
                KeystoreImport(
                    Ed25519Pkcs8(pkcs8),
                    selfSignedCertificate(signer, public, "Ed25519"),
                    listOf("NONE"),
                    pkcs8,
                )
            } catch (error: Exception) {
                pkcs8.fill(0)
                throw error
            }
        }
    }

/** An Ed25519 key's 32 public bytes, from its OpenSSH line: its blob's second string. */
private fun ed25519PublicKey(publicLine: String): ByteArray {
    val blob = ByteBuffer.wrap(Base64.getDecoder().decode(publicLine.split(' ')[1]))
    val name = blob.int // the algorithm's name
    blob.position(blob.position() + name)
    return ByteArray(blob.int).also(blob::get)
}

/** RFC 8410's PKCS#8 version 0 for an Ed25519 key, before its 32-byte seed. */
private val ED25519_PKCS8_PREFIX =
    byteArrayOf(
        0x30,
        0x2e,
        0x02,
        0x01,
        0x00,
        0x30,
        0x05,
        0x06,
        0x03,
        0x2b,
        0x65,
        0x70,
        0x04,
        0x22,
        0x04,
        0x20,
    )

/** RFC 8410's SubjectPublicKeyInfo for an Ed25519 key, before its 32 public bytes. */
private val ED25519_SPKI_PREFIX =
    byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00)

/** How [key] reads in a list: `Ed25519`, `ECDSA P-256`, or `RSA 3072`. */
internal fun keyType(key: ImportedKey): String =
    when (key.material) {
        is ImportedKeyMaterial.Ed25519 -> "Ed25519"
        is ImportedKeyMaterial.Ecdsa -> "ECDSA P-${key.bits}"
        is ImportedKeyMaterial.Rsa -> "RSA ${key.bits}"
    }

/** Zeroes [key]'s private material, as far as the app holds it. */
internal fun wipe(key: ImportedKey) {
    key.privateKey.fill(0)
    when (val material = key.material) {
        is ImportedKeyMaterial.Ed25519 -> material.seed.fill(0)
        is ImportedKeyMaterial.Ecdsa -> material.scalar.fill(0)
        is ImportedKeyMaterial.Rsa -> {
            material.privateExponent.fill(0)
            material.primeP.fill(0)
            material.primeQ.fill(0)
            material.crtCoefficient.fill(0)
        }
    }
}

/**
 * The JCA signature algorithm a Keystore key signs SSH's [algorithm] with. The core asks only for
 * its keys' own, so another is a fault, not a lost key.
 */
internal fun jcaSignatureAlgorithm(algorithm: String): String =
    when (algorithm) {
        "ssh-ed25519" -> "Ed25519"
        "rsa-sha2-256" -> "SHA256withRSA"
        "rsa-sha2-512" -> "SHA512withRSA"
        "ecdsa-sha2-nistp256" -> "SHA256withECDSA"
        "ecdsa-sha2-nistp384" -> "SHA384withECDSA"
        "ecdsa-sha2-nistp521" -> "SHA512withECDSA"
        else -> error("No Keystore signature for $algorithm")
    }

/** The public point in an ECDSA key's OpenSSH line: its blob's third string, `04 ‖ x ‖ y`. */
internal fun ecPoint(publicLine: String): ECPoint {
    val blob = ByteBuffer.wrap(Base64.getDecoder().decode(publicLine.split(' ')[1]))
    repeat(2) { // the algorithm's and the curve's names
        val length = blob.int
        blob.position(blob.position() + length)
    }
    val point = ByteArray(blob.int).also(blob::get)
    require(point.size % 2 == 1 && point[0] == 4.toByte()) { "Not an uncompressed EC point" }
    val half = point.size / 2
    return ECPoint(
        BigInteger(1, point.copyOfRange(1, 1 + half)),
        BigInteger(1, point.copyOfRange(1 + half, point.size)),
    )
}

/**
 * A certificate for [public], signed by [private] with [algorithm]: the Keystore imports a private
 * key only with one. Nothing reads its names or dates, so it names the app and never expires (RFC
 * 5280's 99991231235959Z).
 */
internal fun selfSignedCertificate(
    private: PrivateKey,
    public: PublicKey,
    algorithm: String,
): X509Certificate {
    val signatureAlgorithm =
        when (algorithm) {
            "SHA256withRSA" -> der(SEQUENCE, der(OID, SHA256_WITH_RSA), byteArrayOf(NULL, 0))
            "SHA256withECDSA" -> der(SEQUENCE, der(OID, ECDSA_WITH_SHA256))
            "Ed25519" -> der(SEQUENCE, der(OID, ED25519))
            else -> throw IllegalArgumentException("No certificate signature $algorithm")
        }
    val name =
        der(
            SEQUENCE,
            der(
                SET,
                der(
                    SEQUENCE,
                    der(OID, COMMON_NAME),
                    der(UTF8_STRING, "tntmux".encodeToByteArray()),
                ),
            ),
        )
    val validity =
        der(
            SEQUENCE,
            der(UTC_TIME, "700101000000Z".encodeToByteArray()),
            der(GENERALIZED_TIME, "99991231235959Z".encodeToByteArray()),
        )
    val tbs =
        der(
            SEQUENCE,
            der(VERSION_TAG, der(INTEGER, byteArrayOf(2))), // v3
            der(INTEGER, byteArrayOf(1)),
            signatureAlgorithm,
            name,
            validity,
            name,
            public.encoded,
        )
    val signature =
        Signature.getInstance(algorithm).run {
            initSign(private)
            update(tbs)
            sign()
        }
    val certificate =
        der(SEQUENCE, tbs, signatureAlgorithm, der(BIT_STRING, byteArrayOf(0) + signature))
    return CertificateFactory.getInstance("X.509")
        .generateCertificate(ByteArrayInputStream(certificate)) as X509Certificate
}

private const val INTEGER: Byte = 0x02
private const val BIT_STRING: Byte = 0x03
private const val NULL: Byte = 0x05
private const val OID: Byte = 0x06
private const val UTF8_STRING: Byte = 0x0c
private const val UTC_TIME: Byte = 0x17
private const val GENERALIZED_TIME: Byte = 0x18
private const val SEQUENCE: Byte = 0x30
private const val SET: Byte = 0x31
private const val VERSION_TAG: Byte = 0xa0.toByte()

/** 1.2.840.113549.1.1.11 */
private val SHA256_WITH_RSA =
    byteArrayOf(0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x0b)

/** 1.2.840.10045.4.3.2 */
private val ECDSA_WITH_SHA256 =
    byteArrayOf(0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x04, 0x03, 0x02)

/** 1.3.101.112 */
private val ED25519 = byteArrayOf(0x2b, 0x65, 0x70)

/** 2.5.4.3 */
private val COMMON_NAME = byteArrayOf(0x55, 0x04, 0x03)

/** A DER element of [tag] holding [parts] in turn: under 64 KiB, as a certificate's are. */
private fun der(
    tag: Byte,
    vararg parts: ByteArray,
): ByteArray {
    val size = parts.sumOf { it.size }
    val length =
        when {
            size < 0x80 -> byteArrayOf(size.toByte())
            size < 0x100 -> byteArrayOf(0x81.toByte(), size.toByte())
            else -> byteArrayOf(0x82.toByte(), (size shr 8).toByte(), size.toByte())
        }
    val out = ByteBuffer.allocate(1 + length.size + size).put(tag).put(length)
    parts.forEach(out::put)
    return out.array()
}
