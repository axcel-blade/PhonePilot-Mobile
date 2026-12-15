package app.phonepilot.update

import app.phonepilot.protocol.string
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

private const val REPOSITORY = "axcel-blade/PhonePilot-Mobile"
private const val MAX_BYTES = 1L shl 30

data class Release(val version: String, val url: String, val size: Long, val sha256: String) {
    val page get() = "https://github.com/$REPOSITORY/releases/tag/v$version"

    companion object {
        const val LATEST = "https://api.github.com/repos/$REPOSITORY/releases/latest"
        private val VERSION = Regex("""v?(\d{1,6})\.(\d{1,6})\.(\d{1,6})""")
        private val DIGEST = Regex("sha256:([0-9a-f]{64})")

        private fun numbers(version: String) =
            VERSION.matchEntire(version)?.groupValues?.drop(1)?.map(String::toInt)

        fun isNewer(version: String, than: String): Boolean {
            val new = numbers(version) ?: return false
            val old = numbers(than) ?: return false
            return new.zip(old).firstOrNull { (a, b) -> a != b }?.let { (a, b) -> a > b } ?: false
        }

        /** Accepts only an app file that belongs to this exact release of this repository. */
        fun parse(json: JsonObject): Release {
            val tag = json.string("tag_name")?.takeIf { numbers(it) != null }
                ?: throw IOException("GitHub sent an answer that PhonePilot does not understand.")
            val version = tag.removePrefix("v")
            val name = "PhonePilot-$version.apk"
            val url = "https://github.com/$REPOSITORY/releases/download/$tag/$name"
            val asset = (json["assets"] as? JsonArray)?.filterIsInstance<JsonObject>()
                ?.find { it.string("name") == name && it.string("browser_download_url") == url }
            val size = (asset?.get("size") as? JsonPrimitive)?.longOrNull?.takeIf { it in 1..MAX_BYTES }
            val sha256 = asset?.string("digest")?.let(DIGEST::matchEntire)?.groupValues?.get(1)
            if (size == null || sha256 == null) {
                throw IOException("Version $version has no app file that PhonePilot can check.")
            }
            return Release(version, url, size, sha256)
        }
    }

    /** Throws unless everything that was copied is exactly the file of this release. */
    fun copyChecked(from: InputStream, to: OutputStream, onPercent: (Int) -> Unit = {}) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var received = 0L
        while (received <= size) {
            val count = from.read(buffer)
            if (count < 0) break
            received += count
            digest.update(buffer, 0, count)
            to.write(buffer, 0, count)
            onPercent((received * 100 / size).toInt().coerceAtMost(100))
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        if (received != size || hash != sha256) {
            throw IOException("The download is damaged or was changed, so it was deleted. Try again.")
        }
    }
}
