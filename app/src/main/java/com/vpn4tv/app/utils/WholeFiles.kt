package com.vpn4tv.app.utils

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Files that are replaced whole or not at all. Written in place, a file is cut short when the storage is full or the
 * TV is unplugged at that moment, and a key that had worked until then does not start any more.
 */
object WholeFiles {
    // One name for each file: what a power cut left behind is overwritten by the next write.
    private const val TEMP_SUFFIX = ".upgrade.tmp"

    fun write(target: File, text: String) = writeAll(listOf(target to text))

    /**
     * Files that belong together: each gets its text, null takes it away. All the new texts are on the disk before
     * the first old file is touched, so a full storage leaves every one of them as it was, and all that a power cut
     * can fall between are a few renames, in the order given. Written and synced to a temporary file in the same
     * directory, then renamed over the old one (rename(2) within one file system). No java.nio: minSdk 23.
     */
    @Synchronized
    fun writeAll(files: List<Pair<File, String?>>) {
        val written = ArrayList<Pair<File, File>>()
        try {
            for ((target, text) in files) {
                if (text == null) continue
                val temp = File(target.parentFile, target.name + TEMP_SUFFIX)
                written += temp to target
                FileOutputStream(temp).use { out ->
                    out.write(text.toByteArray(Charsets.UTF_8))
                    out.flush()
                    out.fd.sync()
                }
            }
            for ((temp, target) in written) {
                if (!temp.renameTo(target)) throw IOException("rename to ${target.name} failed")
            }
        } catch (e: Exception) {
            written.forEach { (temp, _) -> temp.delete() }
            throw e
        }
        for ((target, text) in files) if (text == null && target.exists()) target.delete()
    }
}
