package ru.audiosynchronizer.network

import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import ru.audiosynchronizer.protocol.*
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

/** A fresh identity per room, kept in RAM. The short code must be compared on both screens.
 * Only public certificates are exchanged before TLS. No device name or audio is sent in clear.
 */
class PeerTls private constructor(private val mine: HeldCertificate) {
    val pin = mine.certificate.encoded.sha256()

    data class Link(val socket: SSLSocket, val otherPin: String, val code: String)

    fun open(raw: Socket, server: Boolean, expectedPin: String?): Link {
        val cert = mine.certificate.encoded
        DataOutputStream(raw.getOutputStream()).apply {
            writeInt(MessageCodec.MAGIC)
            writeShort(cert.size)
            write(cert)
            flush()
        }
        val input = DataInputStream(raw.getInputStream())
        checkWire(input.readInt() == MessageCodec.MAGIC)
        val size = input.readUnsignedShort()
        checkWire(size in 128..4096)
        val received = ByteArray(size).also { input.readFully(it) }
        val otherPin = received.sha256()
        checkWire(pin != otherPin && (expectedPin == null || expectedPin == otherPin),
            "Это другая пара. Отсканируйте новый QR-код на первом телефоне.")
        val other = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(received)) as X509Certificate
        checkWire(other.encoded.contentEquals(received))
        val tls = HandshakeCertificates.Builder()
            .heldCertificate(mine)
            .addTrustedCertificate(other)
            .build().sslSocketFactory()
            .createSocket(raw, raw.inetAddress.hostAddress, raw.port, true) as SSLSocket
        tls.useClientMode = !server
        if (server) tls.needClientAuth = true
        tls.enabledProtocols = tls.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
        tls.startHandshake()
        checkWire(tls.session.peerCertificates.first().encoded.contentEquals(received))
        val pair = if (server) cert + received else received + cert
        val number = (pair.sha256().take(12).toLong(16) % 1_000_000).toString().padStart(6, '0')
        return Link(tls, otherPin, number.take(3) + " " + number.takeLast(3))
    }

    companion object {
        fun create() = PeerTls(HeldCertificate.Builder()
            .ecdsa256()
            .commonName("AudioSynchronizer")
            .duration(24, TimeUnit.HOURS)
            .build())
    }
}
