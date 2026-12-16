package top.niunaijun.blackboxa.util

import android.content.Context
import android.os.Build
import top.niunaijun.blackboxa.data.SpaceRepository
import java.io.BufferedReader
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Builds a plain-text problem report: environment, resource usage and the recent log.
 * Everything passes through [LogRedactor] before it leaves this class. Space names and
 * group names (which users may fill with personal data) are deliberately NOT included.
 */
object DiagnosticsExporter {
    private const val MAX_LOG_CHARS = 1_500_000
    private const val LOG_LINES = 3000

    fun suggestedFileName(): String =
        "maxcloner-diagnostics-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".txt"

    /** Blocking; call off the main thread. */
    fun buildReport(context: Context): String {
        val sb = StringBuilder()
        sb.append("MaxCloner diagnostics\n")
        sb.append("Generated: ").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date())).append('\n')
        sb.append("Passwords, tokens, cookies, e-mail addresses and long token-like strings are masked ")
            .append("automatically. Please still skim the file before sharing it.\n\n")

        sb.append("== App ==\n")
        try {
            val pi = context.packageManager.getPackageInfo(context.packageName, 0)
            sb.append("version=").append(pi.versionName).append('\n')
        } catch (e: Exception) {
            sb.append("version=unknown\n")
        }
        sb.append("package=").append(context.packageName).append('\n')

        sb.append("\n== Device ==\n")
        sb.append("android=").append(Build.VERSION.RELEASE).append(" (sdk ").append(Build.VERSION.SDK_INT).append(")\n")
        sb.append("model=").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n')
        sb.append("abis=").append(Build.SUPPORTED_ABIS.joinToString(",")).append('\n')

        sb.append("\n== Resources ==\n")
        try {
            val o = SpaceRepository.loadOverview(context)
            sb.append("spaces=").append(o.spaces.size).append('\n')
            sb.append("clone_apps=").append(o.totalCloneApps).append('\n')
            sb.append("running_processes=").append(o.runningProcesses).append('/').append(o.slotsTotal).append('\n')
            sb.append("clone_ram=").append(SpaceFilter.formatBytes(o.ramKb * 1024)).append('\n')
            sb.append("clone_storage=").append(SpaceFilter.formatBytes(o.cloneStorageBytes)).append('\n')
            sb.append("free_storage=").append(SpaceFilter.formatBytes(o.freeStorageBytes))
                .append(" of ").append(SpaceFilter.formatBytes(o.totalStorageBytes)).append('\n')
            sb.append("\n== Spaces (ids only) ==\n")
            for (s in o.spaces) {
                sb.append("space ").append(s.id).append(": apps=").append(s.appCount)
                    .append(" storage=").append(SpaceFilter.formatBytes(s.storageBytes))
                    .append(" processes=").append(s.runningProcesses)
                    .append(" ram=").append(SpaceFilter.formatBytes(s.ramKb * 1024))
                    .append(" packages=").append(s.packages.joinToString(",")).append('\n')
            }
        } catch (e: Throwable) {
            sb.append("resource snapshot failed: ").append(e.javaClass.simpleName).append(": ").append(e.message).append('\n')
        }

        sb.append("\n== Recent log (logcat, this app and its clones) ==\n")
        sb.append(readLogcat())
        return LogRedactor.redact(sb.toString())
    }

    private fun readLogcat(): String {
        return try {
            val p = ProcessBuilder("logcat", "-d", "-v", "threadtime", "-t", LOG_LINES.toString())
                .redirectErrorStream(true).start()
            val out = StringBuilder()
            BufferedReader(InputStreamReader(p.inputStream)).use { r ->
                val buf = CharArray(8192)
                while (out.length < MAX_LOG_CHARS) {
                    val n = r.read(buf)
                    if (n < 0) break
                    out.append(buf, 0, n)
                }
            }
            p.waitFor(3, TimeUnit.SECONDS)
            p.destroy()
            out.toString()
        } catch (e: Throwable) {
            "log unavailable: ${e.javaClass.simpleName}: ${e.message}\n"
        }
    }
}
