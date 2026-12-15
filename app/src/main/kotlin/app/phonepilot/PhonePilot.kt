package app.phonepilot

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import androidx.core.content.edit
import app.phonepilot.net.Link
import app.phonepilot.net.Pc
import app.phonepilot.net.PhoneIdentity
import app.phonepilot.tools.Access
import app.phonepilot.update.Updates
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class RecentAction(val time: Long, val tool: String, val outcome: String)

/** What the whole app needs to know: the paired PC, the connections, STOP and what is allowed. */
@SuppressLint("StaticFieldLeak") // the application context lives as long as the process
object PhonePilot {
    private lateinit var context: Context
    private val store by lazy { context.getSharedPreferences("phonepilot", Context.MODE_PRIVATE) }

    private val pcState = MutableStateFlow<Pc?>(null)
    private val stoppedState = MutableStateFlow(false)
    private val linkState = MutableStateFlow(emptySet<Link>())
    private val problemState = MutableStateFlow<String?>(null)
    private val recentState = MutableStateFlow(emptyList<RecentAction>())
    private val unavailableState = MutableStateFlow(emptyMap<String, String>())

    val pc: StateFlow<Pc?> = pcState.asStateFlow()
    val stopped: StateFlow<Boolean> = stoppedState.asStateFlow()
    val links: StateFlow<Set<Link>> = linkState.asStateFlow()
    val problem: StateFlow<String?> = problemState.asStateFlow()
    val recent: StateFlow<List<RecentAction>> = recentState.asStateFlow()

    /** Tool name -> what the owner has to do to make it work. */
    val unavailable: StateFlow<Map<String, String>> = unavailableState.asStateFlow()

    fun start(application: Application) {
        context = application
        stoppedState.value = store.getBoolean("stopped", false)
        val pin = store.getString("pin", null) ?: return
        pcState.value = Pc(
            store.getString("name", null).orEmpty(),
            pin,
            store.getInt("usbPort", 0),
            store.getInt("wifiPort", 0),
            store.getString("hosts", null).orEmpty().split(',').filter(String::isNotEmpty),
            store.getString("bluetooth", null),
        )
    }

    fun savePc(pc: Pc) {
        store.edit {
            putString("name", pc.name)
            putString("pin", pc.pin)
            putInt("usbPort", pc.usbPort)
            putInt("wifiPort", pc.wifiPort)
            putString("hosts", pc.hosts.joinToString(","))
            putString("bluetooth", pc.bluetooth)
        }
        problemState.value = null
        pcState.value = pc
    }

    /** Forgets the PC and this phone's key, so the old pairing can never be used again. */
    fun unpair(reason: String? = null) {
        store.edit { listOf("name", "pin", "usbPort", "wifiPort", "hosts", "bluetooth").forEach(::remove) }
        pcState.value = null
        problemState.value = reason
        PhoneIdentity.reset()
    }

    fun setStopped(value: Boolean) {
        stoppedState.value = value
        // Written at once, so STOP survives even if the process is killed right after.
        store.edit(commit = true) { putBoolean("stopped", value) }
    }

    fun setLink(link: Link, connected: Boolean) {
        linkState.update { if (connected) it + link else it - link }
        if (connected) problemState.value = null
    }

    fun setProblem(text: String?) {
        problemState.value = text
    }

    /** Only the tool's name and outcome are kept, never what was typed or read. */
    fun record(tool: String, outcome: String) {
        recentState.update { (listOf(RecentAction(System.currentTimeMillis(), tool, outcome)) + it).take(50) }
    }

    /** Call this whenever a permission or service may have changed. */
    fun refreshAccess() {
        unavailableState.value = Access.unavailableTools(context)
    }
}

class PhonePilotApp : Application() {
    override fun onCreate() {
        super.onCreate()
        PhonePilot.start(this)
        Updates.start(this)
        PhonePilot.refreshAccess()
    }
}
