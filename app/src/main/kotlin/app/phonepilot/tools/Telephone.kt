package app.phonepilot.tools

import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.telephony.SmsManager
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import app.phonepilot.protocol.PhoneException
import app.phonepilot.service.ControlService
import kotlinx.coroutines.channels.Channel
import java.util.UUID

/** Text messages and calls. The PC asks the owner before it ever sends one of these. */
class Telephone(private val context: Context) {
    /** Returns only after Android reports that every part of the message was sent. */
    @SuppressLint("MissingPermission") // Access.unavailableTools() checked it
    suspend fun sendSms(to: String, body: String) {
        val manager = context.getSystemService(SmsManager::class.java)
        val parts = manager.divideMessage(body)
        val action = "app.phonepilot.SMS_SENT.${UUID.randomUUID()}"
        val results = Channel<Int>(Channel.UNLIMITED)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                results.trySend(resultCode)
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            val sent = parts.indices.map { index ->
                val intent = Intent(action).setPackage(context.packageName)
                PendingIntent.getBroadcast(context, index, intent, PendingIntent.FLAG_IMMUTABLE)
            }
            manager.sendMultipartTextMessage(to, null, parts, ArrayList(sent), null)
            repeat(parts.size) {
                if (results.receive() != Activity.RESULT_OK) {
                    throw PhoneException(
                        "action_failed",
                        "Android could not send the message.",
                        "Check the signal and the SIM. With two SIMs, choose a default one for messages.",
                    )
                }
            }
        } finally {
            context.unregisterReceiver(receiver)
        }
    }

    fun call(to: String) {
        // The accessibility service may open the call screen while the app is in the background.
        val from = ControlService.instance ?: context
        from.startActivity(Intent(Intent.ACTION_CALL, "tel:$to".toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
