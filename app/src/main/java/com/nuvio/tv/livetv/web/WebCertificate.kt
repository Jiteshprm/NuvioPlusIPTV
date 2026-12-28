package com.nuvio.tv.livetv.web

import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocketFactory
import org.bouncycastle.asn1.ASN1Encodable
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.DERBitString
import org.bouncycastle.asn1.DEROctetString
import org.bouncycastle.asn1.DERSequence
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x500.X500NameBuilder
import org.bouncycastle.asn1.x500.style.BCStyle
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.asn1.x509.AuthorityKeyIdentifier
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.ExtensionsGenerator
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.GeneralSubtree
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.asn1.x509.NameConstraints
import org.bouncycastle.asn1.x509.SubjectKeyIdentifier
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.asn1.x509.Time
import org.bouncycastle.asn1.x509.V3TBSCertificateGenerator

/**
 * The certificate behind the web view's https. Nobody outside the home can vouch for a box in it, so it makes its own:
 * an issuer, kept for good, which can be installed on a computer or phone once; and one for the box's addresses now,
 * made again when those change or it runs out. The issuer is only good for addresses and names of a home network, so
 * having it installed can't be used against any other website. Its key never leaves this device.
 */
internal class WebCertificate(private val dir: File, private val name: String, private val now: () -> Long = System::currentTimeMillis) {
    private class Issued(val key: PrivateKey, val certificate: X509Certificate)

    /** The issuer's certificate, the one to install; made the first time. */
    @Synchronized fun issuer(): X509Certificate = authority().certificate

    /** Whether [current] still does for [addresses]. */
    fun fits(current: X509Certificate, addresses: List<String>): Boolean =
        now() in current.notBefore.time until current.notAfter.time - RENEW_MS && usable(addresses).all { it in namesOf(current) }

    /** What the server answers https with, and the certificate in it. */
    @Synchronized fun open(addresses: List<String>): Pair<SSLServerSocketFactory, X509Certificate> {
        val ca = authority()
        val mine = load("box")?.takeIf { fits(it.certificate, addresses) && runCatching { it.certificate.verify(ca.certificate.publicKey) }.isSuccess }
            ?: issueFor(usable(addresses), ca).also { save("box", it) }
        val none = CharArray(0)
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null); setKeyEntry("box", mine.key, none, arrayOf(mine.certificate, ca.certificate)) }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, none) }
        return SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }.serverSocketFactory to mine.certificate
    }

    private fun authority(): Issued = load("issuer") ?: run {
        val keys = newKeys()
        val mark = MessageDigest.getInstance("SHA-256").digest(keys.public.encoded).take(2).joinToString("") { "%02x".format(it) }
        val who = named("$name WebView $mark")
        // From before any box this runs on, as some don't know the time when they start.
        Issued(keys.private, certificate(who, who, keys.public, keys.private, keys.public, Date(FROM), Date(FROM + 20 * YEAR_MS)) {
            addExtension(Extension.basicConstraints, true, BasicConstraints(0))
            addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.keyCertSign or KeyUsage.cRLSign))
            val home = HOME_ADDRESSES.map { GeneralName(GeneralName.iPAddress, it) } + HOME_NAMES.map { GeneralName(GeneralName.dNSName, it) }
            addExtension(Extension.nameConstraints, true, NameConstraints(home.map { GeneralSubtree(it) }.toTypedArray(), null))
        }).also { save("issuer", it) }
    }

    private fun issueFor(addresses: List<String>, ca: Issued): Issued {
        val keys = newKeys()
        val issuer = X500Name.getInstance(ca.certificate.subjectX500Principal.encoded)
        // Phones refuse one that's good for much longer than a year.
        return Issued(keys.private, certificate(issuer, named(name), keys.public, ca.key, ca.certificate.publicKey, Date(now() - DAY_MS), Date(now() + 396 * DAY_MS)) {
            addExtension(Extension.basicConstraints, true, BasicConstraints(false))
            addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.digitalSignature))
            addExtension(Extension.extendedKeyUsage, false, ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth))
            val names = addresses.map { GeneralName(GeneralName.iPAddress, it) } + GeneralName(GeneralName.dNSName, "localhost")
            addExtension(Extension.subjectAlternativeName, false, GeneralNames(names.toTypedArray()))
        })
    }

    private fun certificate(
        issuer: X500Name, subject: X500Name, key: PublicKey, signer: PrivateKey, signerKey: PublicKey, from: Date, until: Date, more: ExtensionsGenerator.() -> Unit,
    ): X509Certificate {
        val algorithm = AlgorithmIdentifier(ASN1ObjectIdentifier("1.2.840.10045.4.3.2")) // ECDSA with SHA-256
        val body = V3TBSCertificateGenerator().apply {
            setSerialNumber(org.bouncycastle.asn1.ASN1Integer(BigInteger(126, SecureRandom()).setBit(126)))
            setSignature(algorithm); setIssuer(issuer); setSubject(subject); setStartDate(Time(from)); setEndDate(Time(until))
            setSubjectPublicKeyInfo(SubjectPublicKeyInfo.getInstance(key.encoded))
            setExtensions(ExtensionsGenerator().apply {
                more()
                addExtension(Extension.subjectKeyIdentifier, false, SubjectKeyIdentifier(idOf(key)))
                addExtension(Extension.authorityKeyIdentifier, false, AuthorityKeyIdentifier(idOf(signerKey)))
            }.generate())
        }.generateTBSCertificate()
        val signature = Signature.getInstance("SHA256withECDSA").run { initSign(signer); update(body.getEncoded("DER")); sign() }
        return read(DERSequence(arrayOf<ASN1Encodable>(body, algorithm, DERBitString(signature))).getEncoded("DER"))
    }

    private fun save(what: String, it: Issued) {
        dir.mkdirs()
        // Both in one file, so one is never there without the other.
        val part = File(dir, "$what.part")
        part.writeBytes(DERSequence(arrayOf<ASN1Encodable>(DEROctetString(it.key.encoded), DEROctetString(it.certificate.encoded))).getEncoded("DER"))
        if (!part.renameTo(File(dir, what))) throw java.io.IOException("Couldn't keep the certificate")
    }

    private fun load(what: String): Issued? = runCatching {
        val both = org.bouncycastle.asn1.ASN1Sequence.getInstance(File(dir, what).readBytes())
        fun part(i: Int) = org.bouncycastle.asn1.ASN1OctetString.getInstance(both.getObjectAt(i)).octets
        Issued(KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(part(0))), read(part(1)))
    }.getOrNull()

    private fun read(der: ByteArray) = CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate
    private fun newKeys(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private fun named(text: String) = X500NameBuilder(BCStyle.INSTANCE).addRDN(BCStyle.CN, text).build()
    private fun idOf(key: PublicKey) = MessageDigest.getInstance("SHA-1").digest(SubjectPublicKeyInfo.getInstance(key.encoded).publicKeyData.octets)
    private fun namesOf(c: X509Certificate) = c.subjectAlternativeNames.orEmpty().map { it[1].toString() }

    /** The box's own address on itself, and those of [addresses] that belong to a home network. */
    private fun usable(addresses: List<String>) = (addresses.filter(::isHome) + "127.0.0.1").distinct()

    companion object {
        private const val DAY_MS = 86_400_000L
        private const val YEAR_MS = 365 * DAY_MS
        private const val RENEW_MS = 30 * DAY_MS
        private const val FROM = 1_735_689_600_000L // 2025
        private val HOME_ADDRESSES = listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16", "100.64.0.0/10", "127.0.0.0/8")
        private val HOME_NAMES = listOf("localhost", "local", "lan", "home.arpa")

        internal fun isHome(address: String): Boolean {
            val n = address.split('.').map { it.toIntOrNull() ?: return false }
            if (n.size != 4) return false
            return n[0] == 10 || n[0] == 127 || (n[0] == 172 && n[1] in 16..31) || (n[0] == 192 && n[1] == 168) || (n[0] == 169 && n[1] == 254) || (n[0] == 100 && n[1] in 64..127)
        }
    }
}
