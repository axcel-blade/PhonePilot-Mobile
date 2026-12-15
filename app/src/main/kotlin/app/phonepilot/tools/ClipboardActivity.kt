package app.phonepilot.tools

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import app.phonepilot.protocol.PhoneException
import app.phonepilot.service.ControlService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Android only lets the app in front read the clipboard. So this opens for a moment, reads it, and
 * closes. The owner can see that: Android also shows its own "pasted from your clipboard" message.
 */
class ClipboardActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (waiting == null) finish()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        val clip = getSystemService(ClipboardManager::class.java).primaryClip
        waiting?.complete(runCatching { textOf(clip) })
        finish()
    }

    /** Password managers mark what they copy as sensitive. */
    private fun textOf(clip: ClipData?): String {
        if (clip?.description?.extras?.getBoolean(SENSITIVE) == true) {
            throw PhoneException("password_field", "The clipboard holds something marked as sensitive.")
        }
        if (clip == null || clip.itemCount == 0) return ""
        val text = clip.getItemAt(0).text
        if (text == null && !clip.description.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN)) {
            throw PhoneException("unsupported", "The clipboard does not hold text.")
        }
        return text?.toString().orEmpty().take(MAX_LENGTH)
    }

    companion object {
        private const val SENSITIVE = "android.content.extra.IS_SENSITIVE"
        private const val MAX_LENGTH = 100_000

        @Volatile private var waiting: CompletableDeferred<Result<String>>? = null

        suspend fun read(): String {
            // Android lets an accessibility service open a screen from the background.
            val context: Context = ControlService.instance
                ?: throw PhoneException("unsupported", "Phone control is turned off.")
            val answer = CompletableDeferred<Result<String>>().also { waiting = it }
            try {
                val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                context.startActivity(Intent(context, ClipboardActivity::class.java).addFlags(flags))
                val result = withTimeoutOrNull(5000) { answer.await() } ?: throw PhoneException(
                    "unsupported",
                    "Android did not let PhonePilot read the clipboard in the background.",
                    "Unlock the phone and open the PhonePilot app, then try again.",
                )
                return result.getOrThrow()
            } finally {
                waiting = null
            }
        }
    }
}
