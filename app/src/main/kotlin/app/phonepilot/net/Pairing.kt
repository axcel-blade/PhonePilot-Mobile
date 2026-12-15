package app.phonepilot.net

import android.content.Context
import app.phonepilot.protocol.Message
import app.phonepilot.protocol.PhoneException
import app.phonepilot.protocol.Protocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/** Shows the PC the secret from the QR code. The PC then remembers this phone's certificate. */
suspend fun pair(context: Context, code: PairingCode, phoneName: String) {
    var lastError: Exception? = null
    for (transport in Link.entries.flatMap { code.pc.transports(context, it, pairing = true) }) {
        try {
            transport.connect()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            lastError = error
            continue
        }
        try {
            return claim(transport, code.secret, phoneName)
        } finally {
            transport.close()
        }
    }
    throw PhoneException(
        "connection_lost",
        "Could not reach ${code.pc.name}.",
        "Connect the USB cable with USB debugging on, or join the same Wi-Fi and allow PhonePilot through " +
            "Windows Firewall. Bluetooth works if it is on and set up on both sides. The code may also have expired: show a new one on the PC." +
            lastError?.message?.let { "\n\nDetails: $it" }.orEmpty(),
    )
}

private suspend fun claim(transport: Transport, secret: String, phoneName: String) {
    val answer = CompletableDeferred<Message>()
    transport.onMessage { text -> runCatching { Protocol.parse(text) }.onSuccess(answer::complete) }
    transport.onClose { answer.completeExceptionally(PhoneException("connection_lost", "The PC closed the connection.")) }
    val params = buildJsonObject {
        put("secret", secret)
        put("name", phoneName.take(200))
    }
    transport.send(Protocol.encode(Message.Request(UUID.randomUUID().toString(), "pair", params, 10_000)))
    val message = withTimeoutOrNull(10_000) { answer.await() }
        ?: throw PhoneException("timeout", "The PC did not answer.", "Show a new code on the PC and try again.")
    when (message) {
        is Message.Success -> Unit
        is Message.Failure -> throw message.error
        else -> throw PhoneException("invalid_request", "The PC sent an unexpected answer.")
    }
}
