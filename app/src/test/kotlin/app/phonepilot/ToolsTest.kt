package app.phonepilot

import app.phonepilot.protocol.PhoneException
import app.phonepilot.tools.PasswordRules
import app.phonepilot.tools.SharedFiles
import app.phonepilot.ui.decodeQr
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

class SharedFilesTest {
    @get:Rule val folder = TemporaryFolder()
    private val files by lazy { SharedFiles(folder.root) }
    private fun encode(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())
    private fun codeOf(action: () -> Unit) = assertThrows(PhoneException::class.java) { action() }.code

    @Test fun `copies in pieces and only shows the finished file`() {
        files.write("/sdcard/a.txt", "one", 0, encode("hel"), false)
        assertFalse(File(folder.root, "a.txt").exists())
        files.write("/sdcard/a.txt", "one", 3, encode("lo"), true)
        assertEquals("hello", File(folder.root, "a.txt").readText())
        assertEquals(listOf("a.txt"), folder.root.list()?.toList())
        assertArrayEquals("ell".toByteArray(), Base64.getDecoder().decode(files.read("/sdcard/a.txt", 1, 3)))
    }

    @Test fun `never overwrites, and cleans up after a wrong piece`() {
        folder.newFile("a.txt").writeText("mine")
        assertEquals("action_failed", codeOf { files.write("/sdcard/a.txt", "one", 0, encode("x"), true) })
        assertEquals("mine", File(folder.root, "a.txt").readText())
        files.write("/sdcard/b.txt", "two", 0, encode("abc"), false)
        assertEquals("action_failed", codeOf { files.write("/sdcard/b.txt", "two", 9, encode("x"), true) })
        files.write("/sdcard/c.txt", "three", 0, encode("abc"), false)
        files.clearUploads()
        assertEquals(listOf("a.txt"), folder.root.list()?.toList())
    }

    @Test fun `stays inside shared storage`() {
        listOf(
            "/sdcard/../x", "/data/x", "/sdcard/", "/sdcard/Android/data/x", "/sdcard/android/x",
            "/sdcard/Download/../Android/x", "/sdcard/a\u202Eb",
        ).forEach { path -> assertEquals(path, "invalid_request", codeOf { files.resolve(path) }) }
        files.resolve("/sdcard/Download/Android.txt")
    }
}

class PasswordRulesTest {
    @Test fun `recognises password input types`() {
        listOf(0x81, 0x91, 0xe1, 0x12).forEach { assertTrue(PasswordRules.isPasswordType(it)) }
        listOf(0, 0x1, 0x21, 0x2, 0x3).forEach { assertFalse(PasswordRules.isPasswordType(it)) }
    }

    @Test fun `recognises names`() {
        listOf("password_entry", "Enter PIN", "login_pin", "OTP code", "Passphrase")
            .forEach { assertTrue(it, PasswordRules.soundsLikePassword(it)) }
        listOf("shipping address", "Search", "opinion", "null null null")
            .forEach { assertFalse(it, PasswordRules.soundsLikePassword(it)) }
    }
}

class QrTest {
    private fun picture(text: String, dark: Int, light: Int): ByteArray {
        val code = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, SIZE, SIZE)
        // Camera rows are often longer than the picture is wide.
        return ByteArray(STRIDE * SIZE) { i ->
            val x = i % STRIDE
            (if (x < SIZE && code[x, i / STRIDE]) dark else light).toByte()
        }
    }

    @Test fun `reads normal and inverted codes`() {
        val text = """{"phonepilot":1,"name":"My PC","secret":"${"s".repeat(43)}","pin":"${"p".repeat(43)}"}"""
        assertEquals(text, decodeQr(picture(text, 20, 230), STRIDE, SIZE, SIZE))
        assertEquals(text, decodeQr(picture(text, 230, 20), STRIDE, SIZE, SIZE))
        assertNull(decodeQr(ByteArray(STRIDE * SIZE) { 120 }, STRIDE, SIZE, SIZE))
    }

    private companion object {
        const val SIZE = 480
        const val STRIDE = 512
    }
}
