package app.phonepilot.net

import app.phonepilot.protocol.Message
import app.phonepilot.protocol.PhoneException
import app.phonepilot.protocol.Protocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.ConcurrentHashMap

/** Runs the PC's requests that arrive on one connection, and sends back the answers. */
class Session(
    private val scope: CoroutineScope,
    private val transport: Transport,
    private val handle: suspend (method: String, params: JsonObject) -> JsonObject,
    private val onEvent: (name: String, data: JsonObject) -> Unit = { _, _ -> },
) {
    /** Cancels a request, but still tells the PC why. */
    private class Interrupted(val error: PhoneException) : CancellationException(error.message)

    private class Running(val method: String, val job: Job)

    private val running = ConcurrentHashMap<String, Running>()
    private val closed = CompletableDeferred<Unit>()

    init {
        transport.onMessage(::receive)
        transport.onClose {
            closed.complete(Unit)
            cancelAll()
        }
    }

    suspend fun awaitClose() = closed.await()

    fun notify(event: String, data: JsonObject) {
        transport.send(Protocol.encode(Message.Event(event, data)))
    }

    fun cancelAll() = running.values.forEach { it.job.cancel() }

    fun cancelAll(reason: (method: String) -> PhoneException) =
        running.values.forEach { it.job.cancel(Interrupted(reason(it.method))) }

    private fun receive(text: String) {
        val message = try {
            Protocol.parse(text)
        } catch (_: PhoneException) {
            transport.close()
            return
        }
        when (message) {
            is Message.Request -> start(message)
            is Message.Cancel -> running[message.id]?.job?.cancel()
            is Message.Event -> if (Protocol.isValid("event", message.event, message.data)) {
                onEvent(message.event, message.data)
            }
            is Message.Success, is Message.Failure -> Unit
        }
    }

    private fun start(request: Message.Request) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val reply = try {
                if (!Protocol.isKnownMethod(request.method)) {
                    throw PhoneException("unsupported", "This version of the app does not know ${request.method}.")
                }
                if (!Protocol.isValid("params", request.method, request.params)) {
                    throw PhoneException("invalid_request", "Invalid parameters for ${request.method}.")
                }
                Message.Success(request.id, withTimeout(request.timeoutMs) { handle(request.method, request.params) })
            } catch (error: PhoneException) {
                Message.Failure(request.id, error)
            } catch (_: TimeoutCancellationException) {
                Message.Failure(request.id, PhoneException("timeout", "The phone took too long."))
            } catch (error: Interrupted) {
                Message.Failure(request.id, error.error)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // The details could contain private text, so they stay on the phone.
                Message.Failure(request.id, PhoneException("internal", "Something went wrong in the PhonePilot app."))
            }
            try {
                transport.send(Protocol.encode(reply))
            } catch (_: PhoneException) {
                // The connection is gone, and so is whoever was waiting for the answer.
            }
        }
        // A repeated ID would run an action twice, so it is ignored.
        val entry = Running(request.method, job)
        if (running.putIfAbsent(request.id, entry) != null) return
        job.invokeOnCompletion { running.remove(request.id, entry) }
        job.start()
    }
}
