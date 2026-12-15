package app.phonepilot.net

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import app.phonepilot.tools.Access
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/** The PC announces PhonePilot under this ID. It is the same one as in bluetooth-link.ts. */
private val SERVICE = UUID.fromString("6f1c4d4e-7c0b-4a53-9b57-2f6d8c1e9a30")
private const val USB_PORT = 47822

object Bluetooth {
    private fun adapter(context: Context) = context.getSystemService(BluetoothManager::class.java)?.adapter

    fun isOn(context: Context) = Access.bluetooth(context) && adapter(context)?.isEnabled == true

    /** The PC, if the owner has paired it in Android's Bluetooth settings. PhonePilot never does that itself. */
    @SuppressLint("MissingPermission") // checked by isOn
    fun device(context: Context, address: String): BluetoothDevice? {
        if (!isOn(context)) return null
        return adapter(context)?.getRemoteDevice(address)?.takeIf { it.bondState == BluetoothDevice.BOND_BONDED }
    }
}

/** An RFCOMM connection. Android encrypts it too, but PhonePilot does not rely on that. */
@SuppressLint("MissingPermission") // without it, there is no device
private class BluetoothWire(device: BluetoothDevice) : Wire {
    private val socket: BluetoothSocket = device.createRfcommSocketToServiceRecord(SERVICE)
    override val input: InputStream get() = socket.inputStream
    override val output: OutputStream get() = socket.outputStream
    override fun connect() = socket.connect()
    override fun close() = socket.close()
}

/** Every way to reach a PC over one kind of link, best first. */
fun Pc.transports(context: Context, link: Link, pairing: Boolean): List<Transport> {
    fun web(host: String, port: Int) = WebSocketTransport(this, host, port, if (pairing) "/pair" else "/phone")
    return when (link) {
        // "adb reverse" forwards this port on the phone to the PC.
        Link.USB -> if (usbPort == 0) emptyList() else listOf(web("127.0.0.1", USB_PORT))
        Link.WIFI -> if (wifiPort == 0) emptyList() else hosts.map { web(it, wifiPort) }
        Link.BLUETOOTH -> {
            val device = bluetooth?.let { Bluetooth.device(context, it) } ?: return emptyList()
            val wire = try {
                BluetoothWire(device)
            } catch (_: IOException) {
                return emptyList()
            }
            listOf(FramedTransport(wire, pairing) { PinnedTrust(pin).engine(PhoneIdentity.keyManager()) })
        }
    }
}
