package app.phonepilot

import app.phonepilot.net.FramedTransport
import app.phonepilot.net.NotPairedException
import app.phonepilot.net.PinnedTrust
import app.phonepilot.net.Wire
import app.phonepilot.net.fingerprint
import app.phonepilot.tools.Screen
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

/** Talks to a real TLS 1.3 server over plain streams, as it does over Bluetooth. */
class FramedTransportTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var pc: KeyStore
    private lateinit var phone: KeyStore
    private lateinit var server: SSLServerSocket
    private val accepted = LinkedBlockingQueue<SSLSocket>()

    private fun identity(name: String): KeyStore {
        val file = File(folder.root, "$name.p12")
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val process = ProcessBuilder(
            keytool, "-genkeypair", "-alias", "key", "-keyalg", "EC", "-groupname", "secp256r1",
            "-dname", "CN=$name", "-storetype", "PKCS12", "-storepass", "test-only", "-keystore", file.path,
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(output, 0, process.waitFor())
        return KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, "test-only".toCharArray()) } }
    }

    private fun keys(store: KeyStore) = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        .apply { init(store, "test-only".toCharArray()) }.keyManagers

    private fun pinOf(store: KeyStore) = fingerprint(store.getCertificate("key") as X509Certificate)

    private object TrustAll : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    @Before fun start() {
        pc = identity("pc")
        phone = identity("phone")
        val context = SSLContext.getInstance("TLSv1.3").apply { init(keys(pc), arrayOf(TrustAll), null) }
        server = context.serverSocketFactory
            .createServerSocket(0, 5, InetAddress.getLoopbackAddress()) as SSLServerSocket
        server.needClientAuth = true
        thread {
            while (true) {
                accepted += try {
                    server.accept() as SSLSocket
                } catch (_: IOException) {
                    return@thread
                }
            }
        }
    }

    @After fun stop() = server.close()

    private fun transport(pairing: Boolean = false, pin: String = pinOf(pc)): FramedTransport {
        val wire = object : Wire {
            private val socket = Socket()
            override val input get() = socket.getInputStream()
            override val output get() = socket.getOutputStream()
            override fun connect() = socket.connect(server.localSocketAddress)
            override fun close() = socket.close()
        }
        return FramedTransport(wire, pairing) { PinnedTrust(pin).engine(keys(phone).first()) }
    }

    private fun DataOutputStream.message(text: String) {
        val body = text.toByteArray()
        writeInt(body.size)
        write(body)
        flush()
    }

    private fun DataInputStream.message() = ByteArray(readInt()).also(::readFully).decodeToString()

    private fun welcome(paired: Boolean, pairing: Boolean) =
        """{"v":1,"type":"event","event":"welcome","data":{"paired":$paired,"pairing":$pairing}}"""

    /** Plays the PC: says welcome, then hands over the connection. */
    private fun serve(welcome: String, then: (SSLSocket) -> Unit = {}) = thread {
        val socket = accepted.poll(5, TimeUnit.SECONDS) ?: return@thread
        try {
            DataOutputStream(socket.outputStream).message(welcome)
            then(socket)
        } catch (_: IOException) {
            // The phone refused this PC.
        }
    }

    @Test fun `exchanges messages of every size and answers keep-alives`() {
        val large = "é😀".repeat(50_000)
        val fromPhone = LinkedBlockingQueue<String>()
        val clientPin = LinkedBlockingQueue<String>()
        serve(welcome(paired = true, pairing = false)) { socket ->
            clientPin += fingerprint(socket.session.peerCertificates[0] as X509Certificate)
            val input = DataInputStream(socket.inputStream)
            val output = DataOutputStream(socket.outputStream)
            output.message("")
            fromPhone += input.message()
            output.message(large)
            fromPhone += input.message()
        }
        val transport = transport()
        val received = LinkedBlockingQueue<String>()
        val closed = LinkedBlockingQueue<Unit>()
        transport.onMessage { received += it }
        transport.onClose { closed += Unit }
        runBlocking { transport.connect() }
        assertEquals(pinOf(phone), clientPin.poll(5, TimeUnit.SECONDS))
        assertEquals("", fromPhone.poll(5, TimeUnit.SECONDS))
        assertEquals(large, received.poll(5, TimeUnit.SECONDS))
        transport.send(large)
        assertEquals(large, fromPhone.poll(5, TimeUnit.SECONDS))
        transport.close()
        assertNotNull(closed.poll(5, TimeUnit.SECONDS))
    }

    @Test fun `refuses a PC with another certificate`() {
        serve(welcome(paired = true, pairing = false))
        val error = assertThrows(Exception::class.java) { runBlocking { transport(pin = pinOf(phone)).connect() } }
        val causes = generateSequence<Throwable>(error) { it.cause }
        assertTrue(error.toString(), causes.any { "not the PC" in it.message.orEmpty() })
    }

    @Test fun `understands what the PC says about this phone`() {
        serve(welcome(paired = false, pairing = false))
        assertThrows(NotPairedException::class.java) { runBlocking { transport().connect() } }
        serve(welcome(paired = false, pairing = false))
        assertThrows(IOException::class.java) { runBlocking { transport(pairing = true).connect() } }
        serve(welcome(paired = false, pairing = true))
        runBlocking { transport(pairing = true).connect() }
    }

    @Test fun `closes when the PC sends a message that is too long`() {
        serve(welcome(paired = true, pairing = false)) { DataOutputStream(it.outputStream).writeInt(Int.MAX_VALUE) }
        val closed = LinkedBlockingQueue<Unit>()
        val transport = transport()
        transport.onClose { closed += Unit }
        runBlocking { transport.connect() }
        assertNotNull(closed.poll(5, TimeUnit.SECONDS))
    }

    @Test fun `shrinks only large pictures`() {
        assertEquals(0.5f, Screen.shrinkFactor(1080, 2400), 0f)
        assertEquals(0.5f, Screen.shrinkFactor(2400, 1080), 0f)
        assertEquals(1f, Screen.shrinkFactor(600, 900), 0f)
    }
}
