package app.phonepilot.net

import app.phonepilot.protocol.Message
import app.phonepilot.protocol.PhoneException
import app.phonepilot.protocol.Protocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLEngine
import kotlin.concurrent.thread

/** An unprotected two-way stream. Closing it ends a connect() or read() that is still waiting. */
interface Wire {
    val input: InputStream
    val output: OutputStream
    fun connect()
    fun close()
}

/**
 * TLS over a plain stream, for Bluetooth. Inside it, every message is a 4-byte big-endian length and
 * then UTF-8 JSON. An empty message asks "still there?" and gets an empty one back.
 */
class FramedTransport(
    private val wire: Wire,
    private val pairing: Boolean,
    private val engine: () -> SSLEngine,
) : Transport {
    private val opened = CompletableDeferred<Unit>()
    private val closed = AtomicBoolean()
    private val writer = Executors.newSingleThreadExecutor()
    private val watchdog = Executors.newSingleThreadScheduledExecutor()

    @Volatile private var lastHeard = System.nanoTime()
    @Volatile private var tls: TlsStream? = null
    @Volatile private var messageHandler: (String) -> Unit = {}
    @Volatile private var closeHandler: () -> Unit = {}

    override suspend fun connect() {
        thread(name = "PhonePilot Bluetooth") { run() }
        try {
            withTimeoutOrNull(CONNECT_MS) { opened.await() } ?: throw IOException("The PC did not answer.")
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    private fun run() {
        try {
            wire.connect()
            val stream = TlsStream(wire.input, wire.output, engine())
            stream.handshake()
            val data = DataInputStream(stream)
            checkWelcome(readMessage(data))
            tls = stream
            lastHeard = System.nanoTime()
            watchdog.scheduleWithFixedDelay({
                if (System.nanoTime() - lastHeard > TimeUnit.MILLISECONDS.toNanos(SILENCE_MS)) close()
            }, 10, 10, TimeUnit.SECONDS)
            opened.complete(Unit)
            while (true) {
                val message = readMessage(data)
                lastHeard = System.nanoTime()
                if (message.isEmpty()) write(message) else messageHandler(message)
            }
        } catch (error: Exception) {
            opened.completeExceptionally(error)
        } finally {
            close()
        }
    }

    /** The PC says first whether it knows this phone. By now TLS has proved that it is the right PC. */
    private fun checkWelcome(text: String) {
        val message = Protocol.parse(text)
        if (message !is Message.Event || message.event != "welcome" ||
            !Protocol.isValid("event", "welcome", message.data)
        ) {
            throw IOException("The PC sent an unexpected answer.")
        }
        fun says(name: String) = (message.data[name] as JsonPrimitive).boolean
        if (pairing && !says("pairing")) throw IOException("The PC is not waiting for a phone.")
        if (!pairing && !says("paired")) throw NotPairedException()
    }

    private fun readMessage(data: DataInputStream): String {
        val length = data.readInt()
        if (length !in 0..MAX_MESSAGE) throw IOException("The PC sent a message that is too long.")
        return ByteArray(length).also(data::readFully).decodeToString()
    }

    private fun write(message: String) {
        val body = message.encodeToByteArray()
        val frame = ByteBuffer.allocate(4 + body.size).putInt(body.size).put(body).array()
        try {
            writer.execute {
                try {
                    tls?.write(frame)
                } catch (_: IOException) {
                    close()
                }
            }
        } catch (_: RejectedExecutionException) {
            throw PhoneException("connection_lost", "The PC is not connected.")
        }
    }

    override fun send(message: String) {
        if (tls == null) throw PhoneException("connection_lost", "The PC is not connected.")
        write(message)
    }

    override fun onMessage(handler: (String) -> Unit) {
        messageHandler = handler
    }

    override fun onClose(handler: () -> Unit) {
        closeHandler = handler
        if (closed.get()) handler()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            wire.close()
        } catch (_: IOException) {
            // It was already gone.
        }
        writer.shutdown()
        watchdog.shutdown()
        closeHandler()
    }

    private companion object {
        const val CONNECT_MS = 25_000L
        const val SILENCE_MS = 40_000L
        const val MAX_MESSAGE = 1024 * 1024
    }
}
