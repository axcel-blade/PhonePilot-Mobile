package app.phonepilot.net

import app.phonepilot.protocol.int
import app.phonepilot.protocol.string
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Where a PC is, and the SHA-256 fingerprint (base64url) of the only certificate to accept from it. */
data class Pc(
    val name: String,
    val pin: String,
    val usbPort: Int,
    val wifiPort: Int,
    val hosts: List<String>,
    /** Not known until the PC has told it, for example because its Bluetooth was off. */
    val bluetooth: String? = null,
)

/** The contents of the QR code. The secret works once and expires quickly. */
class PairingCode(val pc: Pc, val secret: String) {
    companion object {
        private val KEY = Regex("[A-Za-z0-9_-]{43}")
        private val BLUETOOTH = Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}")

        /** Returns null for anything that is not a PhonePilot code. */
        fun parse(text: String): PairingCode? {
            if (text.length > 4096) return null
            val value = try {
                Json.parseToJsonElement(text) as? JsonObject
            } catch (_: SerializationException) {
                null
            } ?: return null
            val name = value.string("name")?.trim().orEmpty().take(100)
            val pin = value.string("pin").orEmpty()
            val secret = value.string("secret").orEmpty()
            val usbPort = value.int("usbPort") ?: 0
            val wifiPort = value.int("wifiPort") ?: 0
            val valid = value.int("phonepilot") == 1 && name.isNotEmpty() && KEY.matches(pin) &&
                KEY.matches(secret) && usbPort in 0..65535 && wifiPort in 0..65535
            if (!valid) return null
            return PairingCode(
                Pc(name, pin, usbPort, wifiPort, parseHosts(value["hosts"]), parseBluetooth(value.string("bluetooth"))),
                secret,
            )
        }

        fun parseBluetooth(value: String?): String? = value?.takeIf(BLUETOOTH::matches)

        /** Accepts plain IPv4 addresses only, so nothing has to be looked up in DNS. */
        fun parseHosts(value: Any?): List<String> = (value as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.content }
            .filter { host ->
                val parts = host.split('.')
                parts.size == 4 && parts.all { it.length in 1..3 && it.all(Char::isDigit) && it.toInt() <= 255 }
            }
            .take(8)
    }
}
