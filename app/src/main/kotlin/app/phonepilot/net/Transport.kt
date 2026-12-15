package app.phonepilot.net

import app.phonepilot.protocol.PhoneException
import kotlinx.coroutines.CompletableDeferred
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.TlsVersion
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

enum class Link(val label: String) { USB("USB"), WIFI("Wi-Fi"), BLUETOOTH("Bluetooth") }

/** The PC answered, proved who it is, and said that this phone is not paired. */
class NotPairedException : Exception("This PC no longer recognises the phone.")

/** One connection to the PC. Each message is one JSON document. */
interface Transport {
    suspend fun connect()
    fun send(message: String)
    fun onMessage(handler: (String) -> Unit)
    fun onClose(handler: () -> Unit)
    fun close()
}

/** A WebSocket over TLS 1.3 in which both sides prove who they are. */
class WebSocketTransport(pc: Pc, host: String, port: Int, path: String) : Transport {
    private val client = OkHttpClient.Builder()
        .connectionSpecs(
            listOf(ConnectionSpec.Builder(ConnectionSpec.RESTRICTED_TLS).tlsVersions(TlsVersion.TLS_1_3).build()),
        )
        .sslSocketFactory(PinnedTrust(pc.pin).socketFactory(), PinnedTrust(pc.pin))
        // The pinned certificate identifies the PC. Its address does not matter and can change.
        .hostnameVerifier { _, _ -> true }
        .protocols(listOf(Protocol.HTTP_1_1))
        .followRedirects(false)
        .proxy(java.net.Proxy.NO_PROXY)
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()
    private val request = Request.Builder().url("wss://$host:$port$path").build()
    private val opened = CompletableDeferred<Unit>()

    @Volatile private var socket: WebSocket? = null
    @Volatile private var messageHandler: (String) -> Unit = {}
    @Volatile private var closeHandler: () -> Unit = {}

    override suspend fun connect() {
        socket = client.newWebSocket(request, Listener())
        try {
            opened.await()
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    override fun send(message: String) {
        if (socket?.send(message) != true) throw PhoneException("connection_lost", "The PC is not connected.")
    }

    override fun onMessage(handler: (String) -> Unit) {
        messageHandler = handler
    }

    override fun onClose(handler: () -> Unit) {
        closeHandler = handler
    }

    override fun close() {
        socket?.cancel()
        client.dispatcher.executorService.shutdown()
    }

    private inner class Listener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            opened.complete(Unit)
        }

        override fun onMessage(webSocket: WebSocket, text: String) = messageHandler(text)

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = ended(null)

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
            ended(if (response?.code == 401) NotPairedException() else t)

        private fun ended(error: Throwable?) {
            opened.completeExceptionally(error ?: PhoneException("connection_lost", "The PC closed the connection."))
            closeHandler()
        }
    }
}
