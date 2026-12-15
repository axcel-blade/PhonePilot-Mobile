package app.phonepilot.net

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLEngineResult.Status

/**
 * TLS over any pair of streams. Android's TLS sockets need a network socket, which Bluetooth does not
 * have. All of the cryptography is done by the engine; this only moves its bytes.
 */
class TlsStream(
    private val input: InputStream,
    private val output: OutputStream,
    private val engine: SSLEngine,
) : InputStream() {
    // Both are kept ready for reading.
    private val encrypted = ByteBuffer.allocate(engine.session.packetBufferSize * 2).apply { flip() }
    private val plain = ByteBuffer.allocate(engine.session.applicationBufferSize).apply { flip() }

    /** Returns once the PC has proved who it is. */
    fun handshake() {
        engine.beginHandshake()
        while (true) {
            when (engine.handshakeStatus) {
                HandshakeStatus.FINISHED, HandshakeStatus.NOT_HANDSHAKING, null -> return
                HandshakeStatus.NEED_WRAP -> write(ByteArray(0))
                HandshakeStatus.NEED_TASK -> runTasks()
                else -> if (!decrypt()) throw IOException("The PC closed the connection.")
            }
        }
    }

    /** Safe to call while another thread reads. */
    @Synchronized
    fun write(data: ByteArray) {
        val source = ByteBuffer.wrap(data)
        val packet = ByteBuffer.allocate(engine.session.packetBufferSize)
        do {
            packet.clear()
            if (engine.wrap(source, packet).status != Status.OK) throw IOException("The connection is closed.")
            output.write(packet.array(), 0, packet.position())
        } while (source.hasRemaining())
        output.flush()
    }

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(target: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        while (!plain.hasRemaining()) {
            if (!decrypt()) return -1
            // TLS 1.3 may still have something to do after the handshake, such as new keys.
            if (engine.handshakeStatus == HandshakeStatus.NEED_TASK) runTasks()
            if (engine.handshakeStatus == HandshakeStatus.NEED_WRAP) write(ByteArray(0))
        }
        return minOf(length, plain.remaining()).also { plain.get(target, offset, it) }
    }

    private fun runTasks() {
        while (true) (engine.delegatedTask ?: return).run()
    }

    /** Decrypts one packet into [plain]. Returns false at the end of the stream. */
    private fun decrypt(): Boolean {
        while (true) {
            plain.clear()
            val status = engine.unwrap(encrypted, plain).status
            plain.flip()
            when (status) {
                Status.OK -> return true
                Status.CLOSED -> return false
                Status.BUFFER_UNDERFLOW -> if (!fill()) return false
                else -> throw IOException("A packet was too large.")
            }
        }
    }

    private fun fill(): Boolean {
        encrypted.compact()
        val count = input.read(encrypted.array(), encrypted.position(), encrypted.remaining())
        if (count > 0) encrypted.position(encrypted.position() + count)
        encrypted.flip()
        return count > 0
    }
}
