package app.phonepilot.update

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.IntentCompat
import androidx.core.content.edit
import app.phonepilot.R
import app.phonepilot.tools.Access
import app.phonepilot.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

enum class Activity { IDLE, CHECKING, DOWNLOADING, INSTALLING }

data class UpdateState(
    /** The version that is running. */
    val version: String = "",
    val automatic: Boolean = true,
    /** A newer version, if there is one. */
    val available: Release? = null,
    val activity: Activity = Activity.IDLE,
    val percent: Int = 0,
    /** When GitHub last answered. */
    val checkedAt: Long? = null,
    val problem: String? = null,
    /** Android's own question, which the owner has to answer. */
    val question: Intent? = null,
)

/** Looks for new versions on GitHub. Nothing is downloaded or installed unless the owner asks. */
@SuppressLint("StaticFieldLeak") // the application context lives as long as the process
object Updates {
    private const val CHANNEL = "updates"
    private const val NOTIFICATION_ID = 2
    private const val DAY_MS = 24 * 60 * 60 * 1000L

    private lateinit var context: Context
    private val store by lazy { context.getSharedPreferences("updates", Context.MODE_PRIVATE) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http by lazy {
        OkHttpClient.Builder().followSslRedirects(false).readTimeout(60, TimeUnit.SECONDS).build()
    }
    private val current = MutableStateFlow(UpdateState())
    val state: StateFlow<UpdateState> = current.asStateFlow()

    fun start(application: Context) {
        context = application
        current.value = UpdateState(Access.appVersion(context), store.getBoolean("automatic", true))
    }

    fun setAutomatic(value: Boolean) {
        store.edit { putBoolean("automatic", value) }
        current.update { it.copy(automatic = value) }
        checkIfDue()
    }

    /** Checks at most once a day, for as long as the owner leaves it on. */
    fun checkIfDue() {
        val since = System.currentTimeMillis() - store.getLong("triedAt", 0)
        // Negative when the clock was changed.
        if (current.value.automatic && since !in 0..<DAY_MS) check()
    }

    fun check() {
        if (!begin(Activity.CHECKING)) return
        store.edit { putLong("triedAt", System.currentTimeMillis()) }
        scope.launch {
            try {
                val release = get(Release.LATEST).use {
                    Release.parse(Json.parseToJsonElement(it.body.string()).jsonObject)
                }
                val newer = release.takeIf { Release.isNewer(it.version, current.value.version) }
                current.update {
                    it.copy(activity = Activity.IDLE, available = newer, checkedAt = System.currentTimeMillis())
                }
                if (newer != null) tellOnce(newer.version)
            } catch (error: IOException) {
                fail("Could not check for updates. ${explain(error)}")
            } catch (_: SerializationException) {
                fail("Could not check for updates. GitHub sent an answer that PhonePilot does not understand.")
            } catch (_: IllegalArgumentException) {
                fail("Could not check for updates. GitHub sent an answer that PhonePilot does not understand.")
            }
        }
    }

    /**
     * Downloads the app file straight into Android's installer, and checks it before Android may use it.
     * Android then asks the owner, and refuses a file that is signed with another key.
     */
    fun install() {
        val release = current.value.available ?: return
        if (!begin(Activity.DOWNLOADING)) return
        scope.launch {
            val installer = context.packageManager.packageInstaller
            var id: Int? = null
            try {
                // Left over from an attempt that was interrupted.
                installer.mySessions.forEach { installer.abandonSession(it.sessionId) }
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(context.packageName)
                    setSize(release.size)
                }
                id = installer.createSession(params)
                installer.openSession(id).use { session ->
                    get(release.url).use { response ->
                        session.openWrite("PhonePilot.apk", 0, release.size).use { file ->
                            release.copyChecked(response.body.byteStream(), file) { percent ->
                                current.update { it.copy(percent = percent) }
                            }
                            session.fsync(file)
                        }
                    }
                    current.update { it.copy(activity = Activity.INSTALLING) }
                    session.commit(answer(id))
                }
            } catch (error: IOException) {
                id?.let(installer::abandonSession)
                fail("Could not update. ${explain(error)}")
            } catch (error: SecurityException) {
                fail("Could not update. Android does not allow it: ${error.message}")
            }
        }
    }

    /** What Android says about the installation. */
    internal fun onAnswer(intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> current.update {
                it.copy(question = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java))
            }
            PackageInstaller.STATUS_SUCCESS -> Unit // Android closes this version.
            PackageInstaller.STATUS_FAILURE_ABORTED -> fail(null) // The owner said no.
            PackageInstaller.STATUS_FAILURE_STORAGE -> fail("Could not update. The phone has too little free space.")
            PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> fail(
                "Could not update. The new version does not fit this one, for example because this is a test build. " +
                    "Uninstall PhonePilot and install the new version by hand.",
            )
            else -> fail(
                "Could not update. Android says: ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}",
            )
        }
    }

    /** The question is on the screen now, so do not show it again. */
    fun questionShown() = current.update { it.copy(question = null) }

    private fun begin(activity: Activity): Boolean {
        val before = current.value
        return before.activity == Activity.IDLE &&
            current.compareAndSet(before, before.copy(activity = activity, percent = 0, problem = null))
    }

    private fun fail(problem: String?) =
        current.update { it.copy(activity = Activity.IDLE, problem = problem, question = null) }

    private fun get(url: String): Response {
        val response = http.newCall(Request.Builder().url(url).header("User-Agent", "PhonePilot").build()).execute()
        if (response.isSuccessful) return response
        response.close()
        throw IOException(
            if (response.code == 403 || response.code == 429) {
                "GitHub gets too many requests from your network. Try again in an hour."
            } else {
                "GitHub answered with error ${response.code}. Try again later."
            },
        )
    }

    private fun explain(error: IOException) = when (error) {
        is UnknownHostException -> "Check your internet connection."
        else -> error.message ?: "The connection was lost."
    }

    private fun answer(session: Int) = PendingIntent.getBroadcast(
        context,
        session,
        Intent(context, UpdateReceiver::class.java),
        // Android adds its answer to this intent. It is explicit, so only our receiver gets it.
        PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0,
    ).intentSender

    private fun tellOnce(version: String) {
        if (store.getString("told", null) == version || !Access.notificationsAllowed(context)) return
        store.edit { putString("told", version) }
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                context.getString(R.string.channel_updates),
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
        val open = PendingIntent.getActivity(
            context,
            2,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        @Suppress("MissingPermission") // checked above
        NotificationManagerCompat.from(context).notify(
            NOTIFICATION_ID,
            NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.update_title, version))
                .setContentText(context.getString(R.string.update_text))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build(),
        )
    }
}

/** Not exported: only Android's installer can reach it, through our own PendingIntent. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Updates.onAnswer(intent)
}
