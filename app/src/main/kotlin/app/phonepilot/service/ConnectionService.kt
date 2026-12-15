package app.phonepilot.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.phonepilot.PhonePilot
import app.phonepilot.R
import app.phonepilot.net.Bluetooth
import app.phonepilot.net.Link
import app.phonepilot.net.NotPairedException
import app.phonepilot.net.PairingCode
import app.phonepilot.net.Pc
import app.phonepilot.net.PhoneIdentity
import app.phonepilot.net.Session
import app.phonepilot.net.transports
import app.phonepilot.protocol.PhoneException
import app.phonepilot.protocol.Protocol
import app.phonepilot.protocol.int
import app.phonepilot.protocol.string
import app.phonepilot.tools.Access
import app.phonepilot.tools.ToolRunner
import app.phonepilot.ui.MainActivity
import app.phonepilot.update.Updates
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.FileDescriptor
import java.io.PrintWriter
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Keeps the phone connected to the paired PC, always with a visible notification that has a STOP
 * button. USB, Wi-Fi and Bluetooth are separate connections, so if one drops the PC can use another.
 */
class ConnectionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sessions = CopyOnWriteArraySet<Session>()
    private val charging = MutableStateFlow(false)
    private val network = MutableStateFlow(false)
    private val bluetooth = MutableStateFlow(false)
    private lateinit var tools: ToolRunner

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            charging.value = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        }
    }
    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            bluetooth.value = Bluetooth.isOn(context)
        }
    }
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        private val available = mutableSetOf<Network>()
        override fun onAvailable(network: Network) {
            available += network
            this@ConnectionService.network.value = true
        }
        override fun onLost(network: Network) {
            available -= network
            this@ConnectionService.network.value = available.isNotEmpty()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        tools = ToolRunner(this)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW),
        )
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )
        ContextCompat.registerReceiver(
            this,
            batteryReceiver,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        ContextCompat.registerReceiver(
            this,
            bluetoothReceiver,
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        val local = NetworkRequest.Builder()
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .build()
        getSystemService(ConnectivityManager::class.java).registerNetworkCallback(local, networkCallback)

        scope.launch {
            // Android does not announce it when the owner allows Bluetooth in the settings.
            while (true) {
                bluetooth.value = Bluetooth.isOn(this@ConnectionService)
                delay(15_000)
            }
        }
        scope.launch {
            while (true) {
                Updates.checkIfDue()
                delay(60 * 60_000)
            }
        }
        scope.launch {
            // Starts again whenever the PC changes, and stops when it is unpaired.
            PhonePilot.pc.map { it?.pin }.distinctUntilChanged().collectLatest { pin ->
                if (pin == null) {
                    stopSelf()
                    return@collectLatest
                }
                coroutineScope {
                    launch { keepConnected(Link.USB, charging) }
                    launch { keepConnected(Link.WIFI, network) }
                    launch { keepConnected(Link.BLUETOOTH, bluetooth) }
                }
            }
        }
        scope.launch {
            combine(PhonePilot.stopped, PhonePilot.unavailable) { _, _ -> }.drop(1).collect {
                if (PhonePilot.stopped.value) sessions.forEach { it.cancelAll(::stoppedDuring) }
                for (session in sessions) {
                    try {
                        session.notify("status", status())
                    } catch (_: PhoneException) {
                        // This connection just ended. The next one starts with the current status.
                    }
                }
            }
        }
        scope.launch {
            combine(PhonePilot.stopped, PhonePilot.links, PhonePilot.pc) { _, _, _ -> }.collect {
                val manager = NotificationManagerCompat.from(this@ConnectionService)
                if (Access.notificationsAllowed(this@ConnectionService)) {
                    @Suppress("MissingPermission") // checked just above
                    manager.notify(NOTIFICATION_ID, notification())
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) PhonePilot.setStopped(true)
        bluetooth.value = Bluetooth.isOn(this)
        return if (PhonePilot.pc.value == null) START_NOT_STICKY else START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        unregisterReceiver(batteryReceiver)
        unregisterReceiver(bluetoothReceiver)
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkCallback)
        tools.close()
        super.onDestroy()
    }

    /** Lets the PC recognise, through "adb shell dumpsys", that this is the paired phone. */
    override fun dump(fd: FileDescriptor?, writer: PrintWriter, args: Array<out String>?) {
        if (PhonePilot.pc.value != null) writer.println("phonepilot-id=${PhoneIdentity.id}")
    }

    private suspend fun keepConnected(link: Link, possible: Flow<Boolean>) {
        var failures = 0
        while (true) {
            possible.first { it }
            if (!Access.notificationsAllowed(this)) {
                // Never work without the visible notification.
                PhonePilot.setProblem(getString(R.string.problem_notifications))
                delay(5000)
                continue
            }
            val pc = PhonePilot.pc.value ?: return
            if (connectOnce(link, pc)) failures = 0 else failures++
            delay((1000L shl failures.coerceAtMost(5)).coerceAtMost(link.longestWait()))
        }
    }

    private fun Link.longestWait(): Long = when (this) {
        Link.USB -> 4000
        Link.WIFI -> 15_000
        Link.BLUETOOTH -> 30_000 // looking for a PC that is away uses the radio, and so the battery
    }

    /** Stays in here for as long as the connection lasts. Returns false if there never was one. */
    private suspend fun connectOnce(link: Link, pc: Pc): Boolean {
        for (transport in pc.transports(this, link, pairing = false)) {
            val run: suspend (String, JsonObject) -> JsonObject =
                { method, params -> tools.run(method, params, slow = link == Link.BLUETOOTH) }
            val session = Session(scope, transport, run, ::handleEvent)
            try {
                transport.connect()
                PhonePilot.refreshAccess()
                session.notify("hello", hello())
                sessions += session
                PhonePilot.setLink(link, true)
                // The state may have changed between building "hello" and joining the list.
                session.notify("status", status())
                session.awaitClose()
                return true
            } catch (error: CancellationException) {
                throw error
            } catch (_: NotPairedException) {
                // Only the real PC can say this, because its certificate was checked first.
                withContext(NonCancellable) { PhonePilot.unpair(getString(R.string.problem_unpaired, pc.name)) }
                return false
            } catch (_: Exception) {
                // Not reachable here. Try the next address, or later again.
            } finally {
                if (sessions.remove(session)) PhonePilot.setLink(link, false)
                session.cancelAll()
                transport.close()
            }
        }
        return false
    }

    /** The PC sends its current addresses, so a new one is learnt over any working connection. */
    private fun handleEvent(name: String, data: JsonObject) {
        val pc = PhonePilot.pc.value ?: return
        if (name != "pc_info") return
        val hosts = PairingCode.parseHosts(data["hosts"])
        val known = if (hosts.isEmpty()) pc else pc.copy(wifiPort = data.int("wifiPort") ?: 0, hosts = hosts)
        val updated = known.copy(bluetooth = PairingCode.parseBluetooth(data.string("bluetooth")) ?: pc.bluetooth)
        if (updated != pc) PhonePilot.savePc(updated)
    }

    private fun hello(): JsonObject = buildJsonObject {
        put("name", Access.phoneName(this@ConnectionService))
        put("model", Build.MODEL)
        put("androidVersion", Build.VERSION.RELEASE)
        put("appVersion", Access.appVersion(this@ConnectionService))
        put("status", status())
    }

    private fun status(): JsonObject = buildJsonObject {
        put("stopped", PhonePilot.stopped.value)
        putJsonObject("unavailable") {
            for ((tool, reason) in PhonePilot.unavailable.value) if (tool in Protocol.toolNames) put(tool, reason)
        }
    }

    private fun notification(): Notification {
        val stopped = PhonePilot.stopped.value
        val links = PhonePilot.links.value
        val name = PhonePilot.pc.value?.name.orEmpty()
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val title = when {
            stopped -> getString(R.string.status_stopped)
            links.isEmpty() -> getString(R.string.status_waiting, name)
            else -> getString(R.string.status_connected, name, links.sorted().joinToString { it.label })
        }
        val text = getString(if (stopped) R.string.notification_stopped else R.string.notification_running)
        val builder = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (!stopped) {
            val stop = PendingIntent.getService(
                this,
                1,
                Intent(this, ConnectionService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE,
            )
            val small = RemoteViews(packageName, R.layout.notification).apply {
                setTextViewText(R.id.title, title)
                setTextViewText(R.id.text, text)
                setOnClickPendingIntent(R.id.stop, stop)
            }
            builder.addAction(0, getString(R.string.stop), stop)
                .setCustomContentView(small)
                .setStyle(NotificationCompat.DecoratedCustomViewStyle())
        }
        return builder.build()
    }

    companion object {
        private const val CHANNEL = "connection"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP = "app.phonepilot.STOP"

        /** Does nothing unless a PC is paired and the notification can be shown. */
        fun start(context: Context) {
            if (PhonePilot.pc.value == null || !Access.notificationsAllowed(context)) return
            ContextCompat.startForegroundService(context, Intent(context, ConnectionService::class.java))
        }

        /** Android may refuse a start from the background. Opening the app then connects. */
        fun startFromBackground(context: Context) = try {
            start(context)
        } catch (_: IllegalStateException) {
            PhonePilot.setProblem(context.getString(R.string.problem_boot))
        }
    }
}

/** Connects again after the phone restarts or the app is updated. The notification shows that it is running. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            ConnectionService.startFromBackground(context)
        }
    }
}

/** An action that was already running may have had an effect, and the PC has to know that. */
private fun stoppedDuring(method: String) = if (method in Protocol.actions) {
    PhoneException(
        "outcome_unknown",
        "STOP was pressed on the phone while this was running. It may or may not have happened.",
        "Check the phone first. Only the owner can lift STOP, in the PhonePilot app.",
    )
} else {
    stoppedError()
}

internal fun stoppedError() = PhoneException(
    "stopped",
    "STOP was pressed on the phone: all actions are blocked.",
    "Only the owner can lift it, in the PhonePilot app on the phone.",
)
