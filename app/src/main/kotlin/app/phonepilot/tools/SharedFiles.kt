package app.phonepilot.tools

import app.phonepilot.protocol.PhoneException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.util.Base64

/** Copies files in pieces. Only shared storage is allowed, and nothing is ever overwritten. */
class SharedFiles(private val root: File) {
    /** Temporary files of copies that have not finished, by upload ID. */
    private val uploads = mutableMapOf<String, File>()

    /** The PC checks the path too. This repeats it, because the phone should not have to trust the PC. */
    fun resolve(remotePath: String): File {
        val file = File(root, remotePath.removePrefix(PREFIX)).canonicalFile
        val base = root.canonicalFile
        val top = file.relativeToOrNull(base)?.path?.split('/', '\\')?.first()
        val hidden = Regex("[\\p{Cc}\\p{Cf}]")
        val allowed = remotePath.startsWith(PREFIX) && file.startsWith(base) && file != base &&
            !top.equals("Android", ignoreCase = true) && !hidden.containsMatchIn(remotePath)
        if (!allowed) throw PhoneException("invalid_request", "That path is not allowed.")
        return file
    }

    private fun existing(remotePath: String) = resolve(remotePath).also {
        if (!it.isFile) throw PhoneException("not_found", "There is no file at that path on the phone.")
    }

    fun size(remotePath: String): Long = existing(remotePath).length()

    fun read(remotePath: String, offset: Long, length: Int): String {
        val buffer = ByteArray(length)
        val count = RandomAccessFile(existing(remotePath), "r").use { file ->
            file.seek(offset)
            var total = 0
            while (total < length) {
                val read = file.read(buffer, total, length - total)
                if (read < 0) break
                total += read
            }
            total
        }
        return Base64.getEncoder().encodeToString(buffer.copyOf(count))
    }

    @Synchronized
    fun write(remotePath: String, uploadId: String, offset: Long, data: String, last: Boolean) {
        val target = resolve(remotePath)
        val part = File(target.parentFile, ".phonepilot-$uploadId.part")
        try {
            if (target.exists()) {
                throw PhoneException(
                    "action_failed",
                    "Something already exists at that path on the phone.",
                    "Choose another name, and make sure the path ends in a file name.",
                )
            }
            if (offset == 0L) {
                if (!part.createNewFile()) throw PhoneException("action_failed", "That copy already started.")
                uploads[uploadId] = part
            } else if (uploads[uploadId] != part || part.length() != offset) {
                throw PhoneException("action_failed", "The copy was interrupted.", "Start again.")
            }
            part.appendBytes(Base64.getDecoder().decode(data))
            if (last) {
                // Fails rather than replacing a file that appeared in the meantime.
                Files.move(part.toPath(), target.toPath())
                uploads.remove(uploadId)
            }
        } catch (error: Exception) {
            uploads.remove(uploadId)?.delete()
            throw when (error) {
                is PhoneException -> error
                is FileAlreadyExistsException -> PhoneException("action_failed", "That file already exists.")
                is IOException, is IllegalArgumentException -> PhoneException(
                    "action_failed",
                    "The file could not be written.",
                    "Check that the folder exists and that the phone has free space.",
                )
                else -> error
            }
        }
    }

    fun delete(remotePath: String) {
        val file = existing(remotePath)
        if (!file.delete() || file.exists()) throw PhoneException("action_failed", "Android kept the file.")
    }

    /** Removes what is left of unfinished copies. */
    @Synchronized
    fun clearUploads() {
        uploads.values.forEach(File::delete)
        uploads.clear()
    }

    private companion object {
        // The name the PC uses for shared storage. Real paths start at "root".
        @Suppress("SdCardPath")
        const val PREFIX = "/sdcard/"
    }
}
