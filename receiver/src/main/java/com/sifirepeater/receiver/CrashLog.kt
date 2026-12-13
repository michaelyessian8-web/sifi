package com.sifirepeater.receiver

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Records uncaught exceptions to a text file in Downloads (via MediaStore)
 * so a crash on a TV without adb/logcat access can still be diagnosed:
 * reproduce the crash, then read sifi-<tag>-crash-*.txt from Downloads.
 * The previous default handler still runs afterwards, so the process still
 * terminates exactly as it would without this logger.
 */
object CrashLog {
    @Volatile
    private var installed = false

    fun install(context: Context, tag: String) {
        if (installed) return
        installed = true
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { writeCrash(context.applicationContext, tag, thread, error) }
            previous?.uncaughtException(thread, error)
        }
    }

    private fun writeCrash(context: Context, tag: String, thread: Thread, error: Throwable) {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val text = buildString {
            appendLine("=== Sifi $tag crash $stamp thread=${thread.name} ===")
            appendLine(Log.getStackTraceString(error))
        }
        val fileName = "sifi-$tag-crash-$stamp.txt"
        if (Build.VERSION.SDK_INT >= 29) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return
            resolver.openOutputStream(uri)?.use { output ->
                output.write(text.toByteArray(Charsets.UTF_8))
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS,
            )
            File(dir, fileName).writeText(text)
        }
    }
}
