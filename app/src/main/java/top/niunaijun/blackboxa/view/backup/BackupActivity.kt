package top.niunaijun.blackboxa.view.backup

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.Toolbar
import com.afollestad.materialdialogs.MaterialDialog
import com.afollestad.materialdialogs.input.input
import com.afollestad.materialdialogs.list.listItemsMultiChoice
import com.afollestad.materialdialogs.list.listItemsSingleChoice
import com.maxcloner.backup.compat.CompatStatus
import com.maxcloner.backup.compat.Compatibility
import com.maxcloner.backup.core.BackupException
import com.maxcloner.backup.crypto.RepoKeys
import com.maxcloner.backup.job.Progress
import com.maxcloner.backup.job.Stage
import com.maxcloner.backup.repo.BackupSet
import com.maxcloner.backup.repo.SnapshotInfo
import com.maxcloner.backup.restore.Conflict
import com.maxcloner.backup.restore.ConflictType
import com.maxcloner.backup.restore.PlanAction
import com.maxcloner.backup.restore.RestoreMode
import com.maxcloner.backup.restore.RestorePlan
import com.maxcloner.backup.restore.RestorePlanner
import com.maxcloner.backup.restore.RestoreRequest
import com.maxcloner.backup.restore.Resolution
import com.maxcloner.backup.restore.WarningCode
import com.maxcloner.backup.snapshot.SnapshotReader
import com.maxcloner.backup.space.BackupCatalog
import com.maxcloner.backup.space.SpaceCatalog
import com.maxcloner.backup.verify.VerifyLevel
import top.niunaijun.blackbox.core.env.BEnvironment
import top.niunaijun.blackboxa.R
import top.niunaijun.blackboxa.backup.AndroidEngine
import top.niunaijun.blackboxa.backup.AndroidFsOps
import top.niunaijun.blackboxa.backup.Job
import top.niunaijun.blackboxa.backup.JobHub
import top.niunaijun.blackboxa.backup.JobResult
import top.niunaijun.blackboxa.backup.Jobs
import top.niunaijun.blackboxa.backup.SafStorage
import top.niunaijun.blackboxa.data.SpaceRepository
import top.niunaijun.blackboxa.util.DiagnosticsUi
import top.niunaijun.blackboxa.util.SpaceFilter
import top.niunaijun.blackboxa.util.toast
import top.niunaijun.blackboxa.view.base.BaseActivity
import java.text.DateFormat
import java.util.Date
import kotlin.concurrent.thread

/**
 * Backup & restore screen. Everything the user can do is a button here; every step that can lose or
 * overwrite something is a confirmation that says what will happen first. Long work runs in [top.niunaijun.blackboxa.backup.BackupService].
 *
 * The UI is built in code (no layout file) to keep the flow readable in one place. It has not been run on a
 * device yet: see docs/design/M2_TEST_REPORT_TH.md for what has and has not been tested.
 */
class BackupActivity : BaseActivity(), JobHub.Listener {
    private lateinit var tvFolder: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvDetail: TextView
    private lateinit var tvResult: TextView
    private lateinit var bar: ProgressBar
    private lateinit var btnCancel: Button
    private lateinit var actions: List<Button>
    private val diagnostics = DiagnosticsUi(this)

    private var treeUri: Uri? = null
    private var pendingAfterFolder: (() -> Unit)? = null
    @Volatile private var busy = false

    private val pickFolder = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val uri = r.data?.data
        if (r.resultCode == Activity.RESULT_OK && uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            } catch (e: Exception) {
                toast(R.string.bk_folder_perm_failed)
                return@registerForActivityResult
            }
            treeUri = uri
            prefs().edit().putString(KEY_TREE, uri.toString()).apply()
            refreshFolder()
            pendingAfterFolder?.invoke()
        }
        pendingAfterFolder = null
    }

    // ------------------------------------------------------------------------------------------ UI

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val toolbar = layoutInflater.inflate(R.layout.view_toolbar, root, false) as Toolbar
        root.addView(toolbar)
        initToolbar(toolbar, R.string.bk_title, true)

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(8), px(16), px(24))
        }
        val scroll = ScrollView(this).apply { addView(body) }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        fun label(text: Int, size: Float = 14f) = TextView(this).apply {
            setText(text)
            textSize = size
            setPadding(0, px(6), 0, px(6))
            body.addView(this)
        }

        label(R.string.bk_intro)
        tvFolder = TextView(this).apply { textSize = 15f; setPadding(0, px(8), 0, px(8)); body.addView(this) }
        fun button(text: Int, onClick: () -> Unit) = Button(this).apply {
            setText(text)
            setOnClickListener { onClick() }
            body.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val bFolder = button(R.string.bk_choose_folder) { chooseFolder(null) }
        val bBackup = button(R.string.bk_backup_now) { needFolder { startBackupFlow() } }
        val bRestore = button(R.string.bk_restore) { needFolder { startRestoreFlow() } }
        val bVerify = button(R.string.bk_verify) { needFolder { startVerifyFlow() } }
        val bRollback = button(R.string.bk_rollback_last) { startRollbackFlow() }
        val bDiag = button(R.string.diag_export) { diagnostics.export() }
        actions = listOf(bFolder, bBackup, bRestore, bVerify, bRollback, bDiag)

        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000; visibility = View.GONE }
        body.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = px(16) })
        tvStatus = TextView(this).apply { textSize = 15f; body.addView(this) }
        tvDetail = TextView(this).apply { textSize = 12f; body.addView(this) }
        btnCancel = Button(this).apply {
            setText(R.string.bk_cancel)
            visibility = View.GONE
            setOnClickListener { JobHub.cancelCurrent(); tvDetail.setText(R.string.bk_cancelling) }
            body.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.END })
        }
        tvResult = TextView(this).apply { textSize = 14f; setPadding(0, px(12), 0, 0); body.addView(this) }
        label(R.string.bk_honest_note, 12f)

        treeUri = prefs().getString(KEY_TREE, null)?.let { Uri.parse(it) }?.takeIf { hasPermission(it) }
        refreshFolder()
        // Undo a restore that was cut short by a crash, power loss or a killed app.
        thread(name = "mcb-recover") {
            val n = try {
                Jobs.recoverInterruptedRestore()
            } catch (e: Throwable) {
                0
            }
            if (n > 0) runOnUiThread { MaterialDialog(this).show { title(R.string.bk_recovered_title); message(R.string.bk_recovered_msg); positiveButton(R.string.done) } }
        }
    }

    override fun onResume() {
        super.onResume()
        JobHub.addListener(this)
        val cur = JobHub.current
        if (cur != null) showRunning(cur, JobHub.lastProgress) else {
            setIdle()
            JobHub.lastResult?.let { showResult(it) }
        }
    }

    override fun onPause() {
        JobHub.removeListener(this)
        super.onPause()
    }

    private fun prefs() = getSharedPreferences("mcb_prefs", Context.MODE_PRIVATE)

    private fun hasPermission(uri: Uri) = contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission && it.isWritePermission }

    private fun refreshFolder() {
        val u = treeUri
        tvFolder.text = if (u == null) getString(R.string.bk_no_folder) else getString(R.string.bk_folder_is, Uri.decode(u.lastPathSegment ?: u.toString()))
    }

    private fun setBusy(b: Boolean) {
        busy = b
        runOnUiThread {
            actions.forEach { it.isEnabled = !b }
            if (b && !JobHub.running) {
                bar.visibility = View.VISIBLE
                bar.isIndeterminate = true
            } else if (!JobHub.running) {
                bar.visibility = View.GONE
            }
        }
    }

    private fun setIdle() {
        actions.forEach { it.isEnabled = !busy }
        btnCancel.visibility = View.GONE
        bar.visibility = View.GONE
        tvStatus.text = ""
        tvDetail.text = ""
    }

    private fun showRunning(job: Job, p: Progress?) {
        actions.forEach { it.isEnabled = false }
        btnCancel.visibility = View.VISIBLE
        btnCancel.isEnabled = job.kind != "restore" || p?.stage != Stage.FINALIZING
        bar.visibility = View.VISIBLE
        tvResult.text = ""
        tvStatus.text = job.title
        if (p == null) {
            bar.isIndeterminate = true
            return
        }
        bar.isIndeterminate = p.bytesTotal <= 0 && p.filesTotal <= 0
        bar.progress = (p.fraction * 1000).toInt()
        val sb = StringBuilder(stageName(p.stage))
        if (p.filesTotal > 0) sb.append("  ").append(p.filesDone).append('/').append(p.filesTotal).append(' ').append(getString(R.string.bk_files))
        if (p.bytesTotal > 0) sb.append("  ").append(SpaceFilter.formatBytes(p.bytesDone)).append('/').append(SpaceFilter.formatBytes(p.bytesTotal))
        val elapsed = (System.currentTimeMillis() - JobHub.startedAt) / 1000
        if (elapsed > 5 && p.bytesDone > 0 && p.bytesTotal > p.bytesDone) {
            val rate = p.bytesDone / elapsed
            if (rate > 0) sb.append("  ").append(getString(R.string.bk_eta, formatDuration((p.bytesTotal - p.bytesDone) / rate)))
        }
        tvDetail.text = sb.toString() + (p.currentPath?.let { "\n" + it.takeLast(70) } ?: "")
        if (job.kind == "restore" && p.stage == Stage.FINALIZING) tvDetail.append("\n" + getString(R.string.bk_no_cancel_now))
    }

    private fun formatDuration(s: Long) = if (s >= 3600) "${s / 3600} h ${(s % 3600) / 60} min" else if (s >= 60) "${s / 60} min" else "$s s"

    private fun stageName(s: Stage) = getString(
        when (s) {
            Stage.PREPARING -> R.string.bk_stage_preparing
            Stage.CHECKING_SPACE -> R.string.bk_stage_space
            Stage.SCANNING -> R.string.bk_stage_scan
            Stage.WRITING -> R.string.bk_stage_write
            Stage.VERIFYING -> R.string.bk_stage_verify
            Stage.EXTRACTING -> R.string.bk_stage_extract
            Stage.FINALIZING -> R.string.bk_stage_finalize
            Stage.DONE -> R.string.bk_done
        },
    )

    override fun onProgress(job: Job, p: Progress?) {
        runOnUiThread { showRunning(job, p) }
    }

    override fun onFinished(job: Job, result: JobResult) {
        runOnUiThread {
            setIdle()
            showResult(result)
        }
    }

    private fun showResult(r: JobResult) {
        val head = getString(if (r.ok) R.string.bk_result_ok else if (r.cancelled) R.string.bk_cancelled else R.string.bk_result_failed)
        tvResult.text = buildString {
            append(head).append(": ").append(r.title)
            r.errorCode?.let { append("\n").append(getString(R.string.bk_error_code, it)) }
            if (r.details.isNotEmpty()) append("\n").append(r.details.joinToString("\n"))
            if (r.rollbackTxn != null) append("\n\n").append(getString(R.string.bk_rollback_hint))
            if (!r.ok && !r.cancelled) append("\n\n").append(getString(R.string.bk_report_hint))
        }
    }

    // --------------------------------------------------------------------------------- helpers

    private fun chooseFolder(then: (() -> Unit)?) {
        pendingAfterFolder = then
        pickFolder.launch(
            Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
            ),
        )
    }

    private fun needFolder(then: () -> Unit) {
        if (JobHub.running) return
        if (treeUri == null) chooseFolder(then) else then()
    }

    /** Runs [work] off the main thread with the screen locked and shows any failure in a dialog. */
    private fun <T> bg(work: () -> T, done: (T) -> Unit) {
        setBusy(true)
        thread(name = "mcb-ui") {
            try {
                val r = work()
                runOnUiThread { setBusy(false); done(r) }
            } catch (t: Throwable) {
                runOnUiThread { setBusy(false); showError(t) }
            }
        }
    }

    private fun showError(t: Throwable) {
        val code = (t as? BackupException)?.errorCode
        MaterialDialog(this).show {
            title(R.string.bk_result_failed)
            message(text = (code?.let { "${it.code}\n${it.summary}" } ?: (t.javaClass.simpleName + (t.message?.let { ": $it" } ?: ""))) + "\n\n" + getString(R.string.bk_report_hint))
            positiveButton(R.string.done)
        }
    }

    private fun askPassword(titleRes: Int, hintRes: Int = R.string.bk_password, extra: Int? = null, onPassword: (CharArray) -> Unit, onExtra: (() -> Unit)? = null) {
        MaterialDialog(this).show {
            title(titleRes)
            input(hintRes = hintRes, inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, allowEmpty = false) { _, text ->
                onPassword(text.toString().toCharArray())
            }
            positiveButton(R.string.done)
            negativeButton(R.string.cancel)
            if (extra != null && onExtra != null) neutralButton(extra) { onExtra() }
        }
    }

    private fun unlock(storage: SafStorage, onKeys: (RepoKeys) -> Unit) {
        fun withRecovery() {
            MaterialDialog(this).show {
                title(R.string.bk_enter_recovery)
                input(hintRes = R.string.bk_recovery_hint, inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS, allowEmpty = false) { _, text ->
                    bg({ BackupSet.unlockWithRecovery(storage, text.toString()) }, onKeys)
                }
                positiveButton(R.string.done)
                negativeButton(R.string.cancel)
            }
        }
        askPassword(R.string.bk_enter_password, extra = R.string.bk_use_recovery, onPassword = { pw ->
            bg({ BackupSet.unlockWithPassword(storage, pw).also { pw.fill('\u0000') } }, onKeys)
        }, onExtra = ::withRecovery)
    }

    private fun fmtDate(ms: Long) = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(ms))

    // -------------------------------------------------------------------------------- backup

    private fun startBackupFlow() {
        val uri = treeUri ?: return
        val storage = SafStorage(this, uri)
        bg({ BackupSet.exists(storage) }) { exists ->
            if (exists) unlock(storage) { keys -> chooseSpacesForBackup(uri, keys) } else createSet(storage, uri)
        }
    }

    private fun createSet(storage: SafStorage, uri: Uri) {
        MaterialDialog(this).show {
            title(R.string.bk_new_set_title)
            message(R.string.bk_new_set_msg)
            positiveButton(R.string.bk_continue) {
                askPassword(R.string.bk_choose_password, onPassword = { p1 ->
                    if (p1.size < 8) {
                        toast(R.string.bk_password_short)
                        return@askPassword
                    }
                    askPassword(R.string.bk_confirm_password, onPassword = { p2 ->
                        if (!p1.contentEquals(p2)) {
                            toast(R.string.bk_password_mismatch)
                            p1.fill('\u0000'); p2.fill('\u0000')
                            return@askPassword
                        }
                        p2.fill('\u0000')
                        bg({ BackupSet.create(storage, p1).also { p1.fill('\u0000') } }) { created ->
                            showRecoveryKey(created.recoveryKey) { chooseSpacesForBackup(uri, created.keys) }
                        }
                    })
                })
            }
            negativeButton(R.string.cancel)
        }
    }

    private fun showRecoveryKey(key: String, then: () -> Unit) {
        MaterialDialog(this).show {
            cancelable(false)
            title(R.string.bk_recovery_title)
            message(text = getString(R.string.bk_recovery_msg) + "\n\n" + key)
            positiveButton(R.string.bk_recovery_saved) { then() }
            negativeButton(R.string.bk_copy) {
                (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("MaxCloner recovery key", key))
                toast(R.string.bk_copied)
                showRecoveryKey(key, then)
            }
        }
    }

    private fun chooseSpacesForBackup(uri: Uri, keys: RepoKeys) {
        bg({
            AndroidEngine.spaceIds().map { id ->
                Triple(id, SpaceRepository.nameOf(id), AndroidEngine.existingSpaces().firstOrNull { it.userId == id }?.apps?.size ?: 0)
            }
        }) { spaces ->
            if (spaces.isEmpty()) {
                keys.wipe()
                toast(R.string.bk_nothing_to_backup)
                return@bg
            }
            val labels = spaces.map { "${it.second}  (${getString(R.string.bk_n_apps, it.third)})" }
            MaterialDialog(this).show {
                title(R.string.bk_choose_spaces)
                listItemsMultiChoice(items = labels, initialSelection = IntArray(spaces.size) { it }, allowEmptySelection = false) { _, idx, _ ->
                    confirmBackup(uri, keys, idx.map { spaces[it].first }.toSet())
                }
                positiveButton(R.string.bk_continue)
                negativeButton(R.string.cancel) { keys.wipe() }
            }
        }
    }

    private fun confirmBackup(uri: Uri, keys: RepoKeys, ids: Set<Int>) {
        bg({
            val storage = SafStorage(this, uri)
            val bytes = ids.sumOf { SpaceRepository.dirSize(BEnvironment.getUserDir(it)) + SpaceRepository.dirSize(BEnvironment.getExternalUserDir(it)) }
            bytes to storage.freeBytes()
        }) { (bytes, free) ->
            val freeTxt = if (free < 0) getString(R.string.bk_free_unknown) else SpaceFilter.formatBytes(free)
            MaterialDialog(this).show {
                title(R.string.bk_confirm_backup_title)
                message(text = getString(R.string.bk_confirm_backup_msg, ids.size, SpaceFilter.formatBytes(bytes), freeTxt))
                positiveButton(R.string.bk_start) {
                    val job = Jobs.Backup(uri, keys, ids, getString(R.string.bk_job_backup))
                    if (!JobHub.submit(this@BackupActivity, job)) toast(R.string.bk_job_running)
                }
                negativeButton(R.string.cancel) { keys.wipe() }
            }
        }
    }

    // -------------------------------------------------------------------------------- verify

    private fun startVerifyFlow() {
        val uri = treeUri ?: return
        val storage = SafStorage(this, uri)
        bg({ BackupSet.exists(storage) }) { exists ->
            if (!exists) { toast(R.string.bk_no_set); return@bg }
            unlock(storage) { keys -> chooseSnapshot(storage, keys) { snap ->
                val levels = listOf(R.string.bk_level_quick, R.string.bk_level_standard, R.string.bk_level_deep).map { getString(it) }
                MaterialDialog(this).show {
                    title(R.string.bk_verify_level)
                    listItemsSingleChoice(items = levels, initialSelection = 1) { _, i, _ ->
                        val level = listOf(VerifyLevel.QUICK, VerifyLevel.STANDARD, VerifyLevel.DEEP)[i]
                        if (!JobHub.submit(this@BackupActivity, Jobs.Verify(uri, keys, snap.dir, level, getString(R.string.bk_job_verify)))) toast(R.string.bk_job_running)
                    }
                    positiveButton(R.string.bk_start)
                    negativeButton(R.string.cancel) { keys.wipe() }
                }
            } }
        }
    }

    private fun chooseSnapshot(storage: SafStorage, keys: RepoKeys, onChosen: (SnapshotInfo) -> Unit) {
        bg({ BackupSet.listSnapshots(storage, keys) to BackupSet.incompleteSnapshots(storage) }) { (list, incomplete) ->
            val usable = list.filter { it.error == null }
            if (usable.isEmpty()) {
                keys.wipe()
                MaterialDialog(this).show {
                    title(R.string.bk_no_snapshots)
                    message(text = getString(R.string.bk_no_snapshots_msg) + (if (incomplete.isNotEmpty()) "\n" + getString(R.string.bk_incomplete_found, incomplete.size) else ""))
                    positiveButton(R.string.done)
                }
                return@bg
            }
            val labels = usable.map { "${fmtDate(it.createdAt)}\n${SpaceFilter.formatBytes(it.totalBytes)} · ${it.files} ${getString(R.string.bk_files)} · v${it.appVersion}" }
            MaterialDialog(this).show {
                title(R.string.bk_choose_snapshot)
                listItemsSingleChoice(items = labels, initialSelection = 0) { _, i, _ -> onChosen(usable[i]) }
                positiveButton(R.string.bk_continue)
                negativeButton(R.string.cancel) { keys.wipe() }
            }
        }
    }

    // ------------------------------------------------------------------------------- restore

    private fun startRestoreFlow() {
        val uri = treeUri ?: return
        val storage = SafStorage(this, uri)
        bg({ BackupSet.exists(storage) }) { exists ->
            if (!exists) { toast(R.string.bk_no_set); return@bg }
            unlock(storage) { keys -> chooseSnapshot(storage, keys) { snap -> openForRestore(uri, storage, keys, snap) } }
        }
    }

    private class Opened(val reader: SnapshotReader, val catalog: BackupCatalog, val compat: com.maxcloner.backup.compat.CompatReport)

    private fun openForRestore(uri: Uri, storage: SafStorage, keys: RepoKeys, snap: SnapshotInfo) {
        bg({
            val r = SnapshotReader.open(storage, snap.dir, keys)
            Opened(r, SpaceCatalog.read(r), Compatibility.check(r.meta, AndroidEngine.ENGINE_SCHEMA, AndroidEngine.appVersion(this)))
        }) { o ->
            if (o.compat.status == CompatStatus.NEEDS_APP_UPDATE || o.compat.status == CompatStatus.UNSUPPORTED) {
                keys.wipe()
                MaterialDialog(this).show { title(R.string.bk_needs_update); message(R.string.bk_needs_update_msg); positiveButton(R.string.done) }
                return@bg
            }
            val spaces = o.catalog.spaces
            val labels = spaces.map { "${it.name.ifBlank { "User ${it.userId}" }}  (${getString(R.string.bk_n_apps, it.apps.size)})" }
            MaterialDialog(this).show {
                title(R.string.bk_choose_spaces_restore)
                listItemsMultiChoice(items = labels, initialSelection = IntArray(spaces.size) { it }, allowEmptySelection = false) { _, idx, _ ->
                    chooseRestoreMode(uri, keys, snap, o, idx.map { spaces[it].userId })
                }
                positiveButton(R.string.bk_continue)
                negativeButton(R.string.cancel) { keys.wipe() }
            }
        }
    }

    private fun chooseRestoreMode(uri: Uri, keys: RepoKeys, snap: SnapshotInfo, o: Opened, ids: List<Int>) {
        val modes = listOf(R.string.bk_mode_new, R.string.bk_mode_same, R.string.bk_mode_merge).map { getString(it) }
        MaterialDialog(this).show {
            title(R.string.bk_choose_mode)
            listItemsSingleChoice(items = modes, initialSelection = 0) { _, i, _ ->
                val selection = ids.associateWith { null as Set<String>? }
                when (i) {
                    0 -> previewPlan(uri, keys, snap, o, RestoreRequest(RestoreMode.NEW_SPACES, selection), emptyMap())
                    1 -> previewPlan(uri, keys, snap, o, RestoreRequest(RestoreMode.SAME_IDS, selection), emptyMap())
                    else -> chooseMergeTargets(uri, keys, snap, o, ids, selection)
                }
            }
            positiveButton(R.string.bk_continue)
            negativeButton(R.string.cancel) { keys.wipe() }
        }
    }

    private fun chooseMergeTargets(uri: Uri, keys: RepoKeys, snap: SnapshotInfo, o: Opened, ids: List<Int>, selection: Map<Int, Set<String>?>) {
        val existing = AndroidEngine.spaceIds()
        if (existing.isEmpty()) {
            previewPlan(uri, keys, snap, o, RestoreRequest(RestoreMode.NEW_SPACES, selection), emptyMap())
            return
        }
        val targets = HashMap<Int, Int>()
        fun next(i: Int) {
            if (i >= ids.size) {
                previewPlan(uri, keys, snap, o, RestoreRequest(RestoreMode.MERGE_INTO_EXISTING, selection, targets), emptyMap())
                return
            }
            val bid = ids[i]
            val bname = o.catalog.spaces.first { it.userId == bid }.name.ifBlank { "User $bid" }
            val labels = existing.map { SpaceRepository.nameOf(it) }
            MaterialDialog(this).show {
                title(text = getString(R.string.bk_merge_into, bname))
                listItemsSingleChoice(items = labels, initialSelection = 0) { _, idx, _ ->
                    targets[bid] = existing[idx]
                    next(i + 1)
                }
                positiveButton(R.string.bk_continue)
                negativeButton(R.string.cancel) { keys.wipe() }
            }
        }
        next(0)
    }

    private fun previewPlan(uri: Uri, keys: RepoKeys, snap: SnapshotInfo, o: Opened, req: RestoreRequest, resolutions: Map<String, Resolution>) {
        bg({
            val free = AndroidFsOps().freeBytes(BEnvironment.getVirtualRoot())
            RestorePlanner.plan(o.catalog.spaces, AndroidEngine.existingSpaces(), req, AndroidEngine.deviceAbis(), free, resolutions, o.catalog.unstableFiles > 0)
        }) { plan ->
            val open = plan.conflicts.firstOrNull { it.key !in resolutions }
            if (open != null) askConflict(open) { res -> previewPlan(uri, keys, snap, o, req, resolutions + (open.key to res)) } else showPreview(uri, keys, snap, o, plan, resolutions)
        }
    }

    private fun askConflict(c: Conflict, onResolved: (Resolution) -> Unit) {
        val title = when (c.type) {
            ConflictType.SPACE_ID_IN_USE -> getString(R.string.bk_conflict_space, c.backupUserId)
            ConflictType.APP_ALREADY_PRESENT -> getString(R.string.bk_conflict_app, c.pkg ?: "")
            ConflictType.ABI_INCOMPATIBLE -> getString(R.string.bk_conflict_abi, c.pkg ?: "")
        }
        val labels = c.options.map {
            getString(
                when (it) {
                    Resolution.KEEP_EXISTING -> R.string.bk_res_keep
                    Resolution.REPLACE_WITH_BACKUP -> R.string.bk_res_replace
                    Resolution.RESTORE_AS_NEW_SPACE -> R.string.bk_res_new
                    Resolution.SKIP -> R.string.bk_res_skip
                },
            )
        }
        MaterialDialog(this).show {
            cancelable(false)
            title(text = title)
            listItemsSingleChoice(items = labels, initialSelection = c.options.indexOf(c.default).coerceAtLeast(0)) { _, i, _ -> onResolved(c.options[i]) }
            positiveButton(R.string.bk_continue)
        }
    }

    private fun showPreview(uri: Uri, keys: RepoKeys, snap: SnapshotInfo, o: Opened, plan: RestorePlan, resolutions: Map<String, Resolution>) {
        val sb = StringBuilder()
        val byAction = plan.items.groupBy { it.action }
        fun line(a: PlanAction, res: Int) = byAction[a]?.let { sb.append(getString(res, it.size)).append('\n') }
        line(PlanAction.RESTORE_INTO_NEW_SPACE, R.string.bk_plan_new)
        line(PlanAction.RESTORE_INTO_SAME_ID, R.string.bk_plan_same)
        line(PlanAction.ADD_TO_EXISTING_SPACE, R.string.bk_plan_add)
        line(PlanAction.REPLACE_EXISTING, R.string.bk_plan_replace)
        line(PlanAction.SKIP, R.string.bk_plan_skip)
        sb.append('\n').append(getString(R.string.bk_plan_size, SpaceFilter.formatBytes(plan.totalBytes), SpaceFilter.formatBytes(plan.neededBytes), if (plan.availableBytes < 0) getString(R.string.bk_free_unknown) else SpaceFilter.formatBytes(plan.availableBytes)))
        if (plan.items.any { it.needsRollbackPoint }) sb.append("\n\n").append(getString(R.string.bk_plan_rollback))
        for (w in plan.warnings) sb.append("\n\n• ").append(getString(warningText(w)))
        o.compat.notes.forEach { sb.append("\n\n• ").append(it) }
        for (b in plan.blockers) sb.append("\n\n⛔ ").append(if (b == "INSUFFICIENT_SPACE") getString(R.string.bk_blocker_space) else getString(R.string.bk_blocker_nothing))
        MaterialDialog(this).show {
            title(R.string.bk_preview_title)
            message(text = sb.toString())
            if (plan.canRun) positiveButton(R.string.bk_start_restore) {
                if (!JobHub.submit(this@BackupActivity, Jobs.Restore(uri, keys, snap.dir, o.catalog, plan, getString(R.string.bk_job_restore)))) toast(R.string.bk_job_running)
            }
            negativeButton(R.string.cancel) { keys.wipe() }
        }
    }

    private fun warningText(w: WarningCode) = when (w) {
        WarningCode.LOGIN_MAY_NEED_VERIFICATION -> R.string.bk_warn_login
        WarningCode.WEBVIEW_BOUND_TO_SPACE_ID -> R.string.bk_warn_webview
        WarningCode.DOWNGRADE_ON_REPLACE -> R.string.bk_warn_downgrade
        WarningCode.UNSTABLE_BACKUP_DATA -> R.string.bk_warn_unstable
    }

    // ------------------------------------------------------------------------------- rollback

    private fun startRollbackFlow() {
        bg({ Jobs.restorer().listRollbackPoints() }) { points ->
            if (points.isEmpty()) { toast(R.string.bk_no_rollback); return@bg }
            val p = points.first()
            MaterialDialog(this).show {
                title(R.string.bk_rollback_title)
                message(text = getString(R.string.bk_rollback_msg, fmtDate(p.createdAt), p.apps))
                positiveButton(R.string.bk_rollback_do) {
                    bg({ Jobs.exclusive { Jobs.restorer().rollback(p.id) } }) { toast(R.string.bk_rollback_done) }
                }
                neutralButton(R.string.bk_rollback_discard) {
                    bg({ Jobs.exclusive { Jobs.restorer().discardRollbackPoint(p.id) } }) { toast(R.string.bk_rollback_discarded) }
                }
                negativeButton(R.string.cancel)
            }
        }
    }

    companion object {
        private const val KEY_TREE = "tree"
        fun intent(context: Context) = Intent(context, BackupActivity::class.java)
    }
}
