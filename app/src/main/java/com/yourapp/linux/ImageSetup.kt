package com.yourapp.linux

import android.content.Context
import android.os.Build
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL

object ImageSetup {

    // Set this to your pre-built image URL after running build-image/build.sh and uploading.
    // Leave null to fall back to Google's ferrochrome image (requires first-boot apt-get install).
    private val CUSTOM_IMAGE_URL: String? =
        "http://localhost:8765/alpine.tar.gz"  // adb reverse — served from Mac during dev
    // XFCE4 desktop build: xfce4-panel + thunar + mousepad + xfce4-terminal, 1920x1080

    private val FERROCHROME_URL = if (Build.SUPPORTED_ABIS.contains("x86_64"))
        "https://dl.google.com/android/ferrochrome/latest/x86_64/images.tar.gz"
    else
        "https://dl.google.com/android/ferrochrome/latest/aarch64/images.tar.gz"

    private val IMAGE_URL get() = CUSTOM_IMAGE_URL ?: FERROCHROME_URL

    const val ROOTFS_FILE = "root_part"

    fun rootfsFile(context: Context): File = File(context.filesDir, ROOTFS_FILE)

    fun isInstalled(context: Context): Boolean =
        rootfsFile(context).exists() &&
        File(context.filesDir, "vmlinuz").exists() &&
        File(context.filesDir, "initrd.img").exists()

    fun install(
        context: Context,
        onProgress: (String, Int) -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit
    ) {
        val tarGz = File(context.filesDir, "images.tar.gz")
        val extractDir = File(context.filesDir, "extract_tmp")

        try {
            val sizeMb = if (CUSTOM_IMAGE_URL != null) "~382 MB" else "~600 MB"
            onProgress("Downloading Linux image ($sizeMb)...", 0)
            download(IMAGE_URL, tarGz) { pct ->
                onProgress("Downloading... $pct%", pct * 8 / 10)
            }

            onProgress("Extracting...", 80)
            extractDir.mkdirs()
            extract(tarGz, extractDir)
            tarGz.delete()

            // Move extracted files to filesDir root
            extractDir.walkTopDown().filter { it.isFile }.forEach { f ->
                f.renameTo(File(context.filesDir, f.name))
            }
            extractDir.deleteRecursively()

            if (!rootfsFile(context).exists()) {
                throw Exception("root_part not found in archive")
            }

            // Align to 4096-byte boundary (required by crosvm)
            onProgress("Aligning disk images...", 95)
            listOf("root_part", "bios_part", "efi_part").forEach { name ->
                align4096(File(context.filesDir, name))
            }

            try {
                File("/sdcard/linux").mkdirs()
                File("/sdcard/linux/virglrenderer").createNewFile()
            } catch (_: Exception) {}

            onProgress("Done!", 100)
            onDone()

        } catch (e: Exception) {
            tarGz.delete()
            extractDir.deleteRecursively()
            onError(e.message ?: "Installation failed")
        }
    }

    private fun download(url: String, dest: File, onProgress: (Int) -> Unit) {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = true
        conn.connect()
        val total = conn.contentLengthLong
        var received = 0L

        conn.inputStream.use { input ->
            FileOutputStream(dest).use { output ->
                val buf = ByteArray(65536)
                var n: Int
                while (input.read(buf).also { n = it } != -1) {
                    output.write(buf, 0, n)
                    received += n
                    if (total > 0) onProgress(((received * 100) / total).toInt())
                }
            }
        }
    }

    private fun align4096(file: File) {
        if (!file.exists()) return
        val size = file.length()
        val aligned = ((size + 4095L) / 4096L) * 4096L
        if (size != aligned) {
            RandomAccessFile(file, "rw").use { it.setLength(aligned) }
        }
    }

    private fun extract(tarGz: File, destDir: File) {
        GzipCompressorInputStream(tarGz.inputStream().buffered(65536)).use { gzIn ->
            TarArchiveInputStream(gzIn).use { tarIn ->
                var entry = tarIn.nextEntry
                while (entry != null) {
                    val name = entry.name.trimStart('.', '/').ifBlank { null }
                    if (name != null) {
                        val outFile = File(destDir, name)
                        if (entry.isDirectory) {
                            outFile.mkdirs()
                        } else {
                            outFile.parentFile?.mkdirs()
                            FileOutputStream(outFile).use { tarIn.copyTo(it, bufferSize = 65536) }
                        }
                    }
                    entry = tarIn.nextEntry
                }
            }
        }
    }
}
