package top.niunaijun.blackboxa.util

import android.net.Uri
import android.util.Log
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import top.niunaijun.blackboxa.R
import kotlin.concurrent.thread

/**
 * Hooks "export problem log" into an activity. Must be constructed while the activity is
 * being created (it registers an activity-result launcher). The user picks where the file
 * is saved; nothing is sent anywhere automatically.
 */
class DiagnosticsUi(private val activity: AppCompatActivity) {
    @Volatile private var pending: String? = null

    private val launcher = activity.registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri: Uri? ->
        val text = pending
        pending = null
        if (uri == null || text == null) return@registerForActivityResult
        thread(name = "diag-write") {
            val ok = try {
                activity.contentResolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray(Charsets.UTF_8)) } != null
            } catch (e: Exception) {
                Log.e("DiagnosticsUi", "write failed: ${e.message}")
                false
            }
            activity.runOnUiThread {
                activity.toast(if (ok) R.string.diag_saved else R.string.diag_failed)
            }
        }
    }

    fun export() {
        activity.toast(R.string.diag_collecting)
        thread(name = "diag-build") {
            val report = try {
                DiagnosticsExporter.buildReport(activity.applicationContext)
            } catch (e: Throwable) {
                "report failed: ${e.javaClass.simpleName}: ${e.message}"
            }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                pending = LogRedactor.redact(report)
                launcher.launch(DiagnosticsExporter.suggestedFileName())
            }
        }
    }
}
