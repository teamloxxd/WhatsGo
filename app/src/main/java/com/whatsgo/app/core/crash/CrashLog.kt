package com.whatsgo.app.core.crash

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.system.Os
import android.util.Log
import com.whatsgo.app.BuildConfig
import java.io.File
import java.util.Date

private const val LIMIT_CHARS = 64 * 1024

/** Errors kept on this phone only, so they can be shared by hand. Nothing is uploaded. */
object CrashLog {
    fun file(context: Context): File = File(context.filesDir, "crash_log.txt")

    /** Records crashes, then lets Android handle them as before. */
    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            record(app, "crash on ${thread.name}", error)
            previous?.uncaughtException(thread, error)
        }
    }

    fun record(context: Context, what: String, error: Throwable) {
        runCatching {
            val header = "${Date()} $what, version ${BuildConfig.VERSION_NAME}, Android ${Build.VERSION.SDK_INT}"
            val entry = "$header\n${redact(error.stackTraceToString())}\n"
            append(file(context), entry)
            // arm32 diagnostic: also drop a copy in Downloads, so the log can be
            // shared by hand when the app dies before any screen appears.
            copyToDownloads(context, entry)
        }
    }

    // kept referenced so the stderr descriptor is never closed while the app runs
    @Volatile private var stderrPfd: ParcelFileDescriptor? = null

    /** arm32 diagnostic: point the process's native stderr (fd 2) at a file in
        Downloads, so Go runtime fatal errors are captured instead of vanishing
        when the engine dies. Call before the engine is opened. */
    fun redirectStderrToDownloads(context: Context) {
        val status = StringBuilder()
        runCatching {
            val name = "whatsgo-stderr.txt"
            val pfd = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: run { status.append("insert null; "); return@runCatching }
                context.contentResolver.openFileDescriptor(uri, "w")
            } else {
                @Suppress("DEPRECATION")
                val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                downloads.mkdirs()
                ParcelFileDescriptor.open(
                    File(downloads, name),
                    ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE
                )
            } ?: run { status.append("openFileDescriptor null; "); return@runCatching }
            // write the starter line straight to the fd: proves the file is writable
            // without depending on System.err reaching fd 2.
            val line = "stderr capture started, Android ${Build.VERSION.SDK_INT}, ${Date()}\n".toByteArray()
            Os.write(pfd.fileDescriptor, line, 0, line.size)
            status.append("fd write ok; ")
            stderrPfd = pfd
            Os.dup2(pfd.fileDescriptor, 2)
            // proves the fd-2 redirect works: if the file later holds only these lines,
            // Go wrote nothing and the crash is a pure native fault.
            System.err.println("stderr fd2 redirect ok")
            status.append("dup2 ok")
        }.onFailure { status.append("FAILED: ${it.message}") }
        // marker 7 reports whether the redirect itself worked.
        writeMarker(context, "whatsgo-marker-7-stderr.txt", "stderr redirect: $status")
    }

    /** arm32 diagnostic: drop a small marker file in Downloads, so we can see
        how far startup got before a crash. */
    fun writeMarker(context: Context, fileName: String, text: String) {
        copyToDownloads(context, fileName, text)
    }

    private fun copyToDownloads(context: Context, entry: String) {
        copyToDownloads(context, "whatsgo-crash-log.txt", entry)
    }

    private fun copyToDownloads(context: Context, name: String, entry: String) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return
                context.contentResolver.openOutputStream(uri, "w")?.use { it.write(entry.toByteArray()) }
            } else {
                val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                File(downloads, name).writeText(entry)
            }
        }
    }

    /** Adds to the end, dropping the oldest text once the file is full. */
    @Synchronized
    internal fun append(file: File, entry: String, limit: Int = LIMIT_CHARS) {
        val old = if (file.exists()) file.readText() else ""
        file.writeText((old + entry).takeLast(limit))
    }

    /** Takes out chat addresses and long numbers, which could name a person or a message. */
    internal fun redact(text: String): String = text
        .replace(Regex("""[\w.:+-]+@(s\.whatsapp\.net|g\.us|lid|newsletter|broadcast)"""), "<address>")
        .replace(Regex("""\+?\d{7,}"""), "<number>")
        .replace(Regex("""\b[0-9A-F]{16,}\b"""), "<id>")

    fun logUncaught(context: Context, tag: String, error: Throwable) {
        Log.e(tag, "background work failed", error)
        record(context, "background error in $tag", error)
    }
}
