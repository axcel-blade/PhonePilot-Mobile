package app.phonepilot

import app.phonepilot.update.Release
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest

class ReleaseTest {
    private val app = "a pretend app".toByteArray()
    private val sha256 = MessageDigest.getInstance("SHA-256").digest(app).joinToString("") { "%02x".format(it) }
    private val url = "https://github.com/axcel-blade/PhonePilot-Mobile/releases/download/v1.2.0/PhonePilot-1.2.0.apk"

    private fun parse(
        tag: String = "v1.2.0",
        name: String = "PhonePilot-1.2.0.apk",
        address: String = url,
        digest: String = "\"sha256:$sha256\"",
        size: Long = app.size.toLong(),
    ) = Release.parse(
        Json.parseToJsonElement(
            """{"tag_name":"$tag","assets":[{"name":"$name","size":$size,"digest":$digest,
                "browser_download_url":"$address"}]}""",
        ).jsonObject,
    )

    @Test fun `compares versions as numbers`() {
        assertTrue(Release.isNewer("1.10.0", "1.9.9"))
        assertTrue(Release.isNewer("2.0.0", "1.9.9"))
        assertFalse(Release.isNewer("1.0.0", "1.0.0"))
        assertFalse(Release.isNewer("1.0.9", "1.1.0"))
        assertFalse(Release.isNewer("1.2.0-beta", "1.0.0"))
    }

    @Test fun `accepts only the app file of that release`() {
        assertEquals(Release("1.2.0", url, app.size.toLong(), sha256), parse())
        listOf<() -> Unit>(
            { parse(tag = "../../x") },
            { parse(name = "Other.apk") },
            { parse(address = "https://example.com/a.apk") },
            { parse(digest = "null") },
            { parse(size = 0) },
            { Release.parse(Json.parseToJsonElement("{}").jsonObject) },
        ).forEach { assertThrows(IOException::class.java) { it() } }
    }

    @Test fun `refuses a download that is not exactly that file`() {
        val release = parse()
        val copy = ByteArrayOutputStream()
        release.copyChecked(app.inputStream(), copy)
        assertArrayEquals(app, copy.toByteArray())
        listOf("A pretend app".toByteArray(), app + app, app.copyOf(4)).forEach { wrong ->
            assertThrows(IOException::class.java) { release.copyChecked(wrong.inputStream(), ByteArrayOutputStream()) }
        }
    }
}
