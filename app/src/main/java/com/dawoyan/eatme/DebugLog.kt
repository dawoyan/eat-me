package com.dawoyan.eatme

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The app's own debug log: every line goes to logcat (tag "EatMe") and to files/debug.log (kept under ~1 MB).
 * [export] gives the last minutes of it plus this app's logcat (which also has the native model runtime's lines),
 * to save from Settings and send for fixing.
 */
object DebugLog {
    private const val TAG = "EatMe"
    private var file: File? = null
    private val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    fun init(context: Context) {
        file = File(context.filesDir, "debug.log")
        d("app start ${context.packageManager.getPackageInfo(context.packageName, 0).versionName} · " +
            "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) · " +
            "ABIs ${Build.SUPPORTED_ABIS.joinToString()}")
    }

    fun d(message: String) = write("D", message, null)
    fun e(message: String, error: Throwable? = null) = write("E", message, error)

    @Synchronized private fun write(level: String, message: String, error: Throwable?) {
        if (level == "E") Log.e(TAG, message, error) else Log.d(TAG, message)
        val f = file ?: return
        runCatching {
            if (f.length() > 1_000_000) {
                val keep = f.readText().takeLast(500_000)
                f.writeText(keep.substring(keep.indexOf('\n') + 1))
            }
            val trace = error?.let { "\n" + Log.getStackTraceString(it).lines().take(12).joinToString("\n") }.orEmpty()
            f.appendText("${stamp.format(Date())} $level $message$trace\n")
        }
    }

    /** The last [minutes] of the app log and of this process's logcat, as one text. */
    fun export(context: Context, minutes: Int = 5): String {
        val since = System.currentTimeMillis() - minutes * 60_000L
        val own = file?.takeIf { it.exists() }?.readLines().orEmpty().filter { line ->
            runCatching { stamp.parse(line.take(23))!!.time >= since }.getOrDefault(true)
        }
        val logcat = runCatching {
            val start = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date(since))
            val p = ProcessBuilder("logcat", "-d", "-v", "time", "-T", start, "--pid", android.os.Process.myPid().toString())
                .redirectErrorStream(true).start()
            p.inputStream.bufferedReader().readText().takeLast(1_500_000)
        }.getOrElse { "logcat unavailable: ${it.message}" }
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()
        return buildString {
            appendLine("Eat-me $version · ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} · exported ${stamp.format(Date())}")
            appendLine("===== app log, last $minutes min =====")
            own.forEach { appendLine(it) }
            appendLine("===== logcat (this app), last $minutes min =====")
            append(logcat)
        }
    }
}
